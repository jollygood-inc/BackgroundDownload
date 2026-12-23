package com.unity3d.backgrounddownload;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.util.Log;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

/**
 * HttpURLConnection を使用したバックグラウンドダウンロードの実装。
 * DownloadManager ベースの BackgroundDownload と同じインターフェースを提供しますが、
 * HttpURLConnection を HTTP 通信に使用することで、進捗追跡やリクエストヘッダーの制御が可能です。
 *
 * 旧 OkHttp 版と同一の公開インターフェース（クラス名・メソッド名）を維持しているため、
 * C# 側の呼び出しコードは変更不要。OkHttp 依存を外すことで、Meta Horizon の
 * セキュリティ脆弱性審査で okhttp3 内部クラスが指摘される問題を回避する。
 * HTTPS のホスト名検証・証明書検証は Android 標準のデフォルトに任せる
 * （カスタム HostnameVerifier / TrustManager は一切設定しない）。
 */
public class BackgroundDownloadOkHttp {

    private static final String TAG = "BackgroundDownloadOkHttpJava";

    // ————————————————————————————————————
    // ステータス定数（DownloadManager のセマンティクスに準拠）
    // ————————————————————————————————————

    /** ダウンロードが進行中 */
    private static final int STATUS_RUNNING = 0;
    /** ダウンロードが正常完了 */
    private static final int STATUS_SUCCESS = 1;
    /** ダウンロードが失敗 */
    private static final int STATUS_FAILED  = -1;

    /** 接続・読み取りタイムアウト（ミリ秒） */
    private static final int TIMEOUT_MS = 30_000;
    /** リダイレクト追跡の最大回数 */
    private static final int MAX_REDIRECTS = 10;

    // ————————————————————————————————————
    // 静的共有状態
    // ————————————————————————————————————

    /**
     * ダウンロード実行用スレッドプール（旧 OkHttp ディスパッチャ相当）。
     * 同時実行数を制限し、大量のダウンロード要求でスレッドが無制限に増えないようにする。
     */
    private static final ExecutorService executor = Executors.newFixedThreadPool(8, r -> {
        Thread t = new Thread(r, "BackgroundDownload");
        t.setDaemon(true);
        return t;
    });

    /**
     * アクティブ／完了済みのダウンロードを ID をキーとして保持するインメモリレジストリ。
     * プロセスが再起動されるとこのマップは失われます。
     */
    private static final Map<Long, BackgroundDownloadOkHttp> registry = new HashMap<>();

    /** 次に発行するダウンロード ID */
    private static long nextId = 1;

    // ————————————————————————————————————
    // インスタンス状態
    // ————————————————————————————————————

    /** ダウンロード元 URL */
    private final Uri downloadUri;
    /** ダウンロード先ファイル URI */
    private final Uri destinationUri;
    /** このダウンロードの一意 ID */
    private final long id;

    /** ダウンロード開始前に追加する HTTP リクエストヘッダー */
    private final Map<String, String> requestHeaders = new HashMap<>();

    /** モバイルデータ接続を許可するか */
    private boolean allowMetered = false;
    /** ローミング接続を許可するか */
    private boolean allowRoaming = false;

    /** リモートファイルの合計バイト数（不明な場合は -1） */
    private final AtomicLong totalBytes = new AtomicLong(-1);
    /** これまでにディスクへ書き込んだバイト数 */
    private final AtomicLong downloadedSoFar = new AtomicLong(0);

    /** 現在のダウンロードステータス */
    private volatile int status = STATUS_RUNNING;
    /** エラー内容（失敗時のみ非 null） */
    private volatile String error = null;
    /** キャンセルが要求されたか */
    private volatile boolean cancelled = false;

    /** キャンセル用に保持する進行中の HttpURLConnection */
    private volatile HttpURLConnection activeConnection = null;

    // ————————————————————————————————————
    // 完了コールバック
    // ————————————————————————————————————

    /**
     * ダウンロード完了を C# レイヤーへ通知するコールバック。
     * ダウンロード実行スレッドから呼び出されます。
     */
    private static volatile CompletionReceiver.Callback completionCallback = null;

    /**
     * ダウンロード完了時に呼び出すコールバックを登録します。
     * 最初のダウンロード作成直後に C# レイヤーから呼び出してください。
     *
     * @param callback 完了時に呼び出すコールバック
     */
    public static void setCompletionCallback(CompletionReceiver.Callback callback) {
        completionCallback = callback;
    }

    // ————————————————————————————————————
    // ファクトリメソッド
    // ————————————————————————————————————

    /**
     * 指定 URL のリソースを destUri へ保存する新しいダウンロードを作成します。
     * 実際の HTTP リクエストは {@link #start(Context)} で開始されます。
     *
     * @param url     ダウンロードするリソースの URL
     * @param destUri 保存先ファイルを示す {@code file://} URI
     * @return 新しい {@link BackgroundDownloadOkHttp} インスタンス
     */
    public static BackgroundDownloadOkHttp create(String url, String destUri) {
        synchronized (registry) {
            long id = nextId++;
            BackgroundDownloadOkHttp dl = new BackgroundDownloadOkHttp(id, Uri.parse(url), Uri.parse(destUri));
            registry.put(id, dl);
            return dl;
        }
    }

    /**
     * 実行中のプロセス内で以前に開始したダウンロードを ID で再取得します。
     *
     * <p><b>注意:</b> registry はインメモリの {@link HashMap} であるため、
     * プロセスが再起動されると内容は失われます。
     * その場合、このメソッドは常に {@code null} を返します。
     * DownloadManager ベースの実装とは異なり、本実装は
     * プロセスをまたいだダウンロードの復元をサポートしていません。
     * C# 側の LoadDownloads/SaveDownloads は互換性のために存在しますが、
     * プロセス再起動後の復元には機能しません。</p>
     *
     * @param context Android コンテキスト（未使用、API 互換のために保持）
     * @param id      {@link #start(Context)} が返したダウンロード ID
     * @return 同一プロセス内であれば対応するインスタンス、プロセス再起動後は {@code null}
     */
    public static BackgroundDownloadOkHttp recreate(Context context, long id) {
        synchronized (registry) {
            return registry.get(id);
        }
    }

    // ————————————————————————————————————
    // コンストラクタ
    // ————————————————————————————————————

    private BackgroundDownloadOkHttp(long id, Uri url, Uri dest) {
        this.id             = id;
        this.downloadUri    = url;
        this.destinationUri = dest;
    }

    // ————————————————————————————————————
    // 設定（start() 呼び出し前に行うこと）
    // ————————————————————————————————————

    /**
     * モバイルデータ接続でのダウンロードを許可するか設定します。
     *
     * @param allow {@code true} でモバイルデータ接続を許可
     */
    public void setAllowMetered(boolean allow) {
        this.allowMetered = allow;
    }

    /**
     * ローミング接続でのダウンロードを許可するか設定します。
     *
     * @param allow {@code true} でローミング接続を許可
     */
    public void setAllowRoaming(boolean allow) {
        this.allowRoaming = allow;
    }

    /**
     * ダウンロードリクエストに付与するカスタム HTTP ヘッダーを追加します。
     * 同じ名前で複数回呼び出した場合、最後の値が使われます。
     *
     * @param name  HTTP ヘッダー名（例: {@code "Authorization"})
     * @param value HTTP ヘッダー値
     */
    public void addRequestHeader(String name, String value) {
        requestHeaders.put(name, value);
    }

    // ————————————————————————————————————
    // ライフサイクル
    // ————————————————————————————————————

    /**
     * バックグラウンドスレッドでダウンロードリクエストをエンキューします。
     * ファイルは {@link #create} で指定した保存先パスへ直接ストリーミングされます。
     *
     * @param context Android コンテキスト（ネットワーク種別チェックに使用、保持しない）
     * @return 後で {@link #recreate} に渡せる一意のダウンロード ID
     */
    public long start(Context context) {
        downloadedSoFar.set(0);

        final File destFile;
        try {
            // Uri.getPath() は一部の Android バージョンで file:// URI に対し null を返すことがある。
            // destinationUri.getPath() を使って確実に絶対パスを取得する。
            String destPath = destinationUri.getPath();
            if (destPath == null || destPath.isEmpty()) {
                throw new IllegalStateException("Destination path is null or empty. destinationUri=" + destinationUri);
            }
            destFile = new File(destPath);
        } catch (Exception e) {
            fail("Invalid destination URI: " + e.getMessage(), e);
            return id;
        }

        // ネットワークポリシーを確認してからリクエストをエンキューする
        String policyError = checkNetworkPolicy(context);
        if (policyError != null) {
            fail(policyError, null);
            return id;
        }

        executor.execute(() -> download(destFile));
        return id;
    }

    /**
     * ダウンロード本体。バックグラウンドスレッドで実行されます。
     * HTTPレスポンス受信・ファイル書き込み・サイズ照合を行い、
     * ネットワーク障害時は失敗ステータスへ遷移します。
     *
     * @param destFile 保存先ファイル
     */
    private void download(File destFile) {
        HttpURLConnection connection = null;
        try {
            connection = openWithRedirects(downloadUri.toString());
            activeConnection = connection;

            int code = connection.getResponseCode();
            if (code < 200 || code >= 300) {
                fail("HTTP error: " + code, null);
                return;
            }

            // 合計サイズを保存（不明な場合は -1）
            long total = connection.getContentLengthLong();
            totalBytes.set(total);

            // 親ディレクトリが存在しなければ作成する
            File parent = destFile.getParentFile();
            if (parent != null && !parent.exists() && !parent.mkdirs() && !parent.exists()) {
                fail("Failed to create parent directory: " + parent.getAbsolutePath(), null);
                return;
            }

            try (InputStream in = connection.getInputStream();
                 FileOutputStream fos = new FileOutputStream(destFile);
                 BufferedOutputStream out = new BufferedOutputStream(fos, 131072)) {

                byte[] buffer = new byte[131072];
                int read;
                while ((read = in.read(buffer)) != -1) {
                    if (cancelled) {
                        throw new IOException("Aborted");
                    }
                    out.write(buffer, 0, read);
                    downloadedSoFar.addAndGet(read);
                }
                // ストリームが close される前にディスクへ確実にフラッシュする
                out.flush();
                fos.getFD().sync();
            }

            // コンテンツ長が判明している場合は書き込みバイト数と照合する
            long written = downloadedSoFar.get();
            if (total > 0) {
                if (written != total) {
                    // 失敗時は中途半端なファイルを削除する
                    destFile.delete();
                    fail("Size mismatch: expected=" + total + " actual=" + written, null);
                    return;
                }
            } else if (written <= 0) {
                // 失敗時は中途半端なファイルを削除する
                destFile.delete();
                fail("Downloaded zero bytes", null);
                return;
            }

            status = STATUS_SUCCESS;
            Log.d(TAG, "Download succeeded. id=" + id + ", path=" + destFile.getAbsolutePath());
            notifyCompletion();
        } catch (IOException e) {
            // 失敗時は中途半端なファイルを削除する
            destFile.delete();
            if (!cancelled) {
                fail(e.getMessage() != null ? e.getMessage() : "Network failure", e);
            }
        } finally {
            activeConnection = null;
            // 成功時は disconnect() せず、Keep-Alive 接続をプールへ返して再利用させる。
            // 失敗・キャンセル時のみ切断する。
            if (connection != null && status != STATUS_SUCCESS) {
                connection.disconnect();
            }
        }
    }

    /**
     * リダイレクトを手動で追跡しながら接続を開く。
     * HttpURLConnection の自動リダイレクトは同一プロトコル間のみのため、
     * http→https 等のケースも扱えるよう手動で処理する（旧 OkHttp の挙動に合わせる）。
     * Authorization ヘッダーは別ホストへのリダイレクト時に引き継がない。
     *
     * @param urlString ダウンロード元 URL
     * @return リダイレクト追跡後の接続
     * @throws IOException 接続またはリダイレクト処理に失敗した場合
     */
    private HttpURLConnection openWithRedirects(String urlString) throws IOException {
        String currentUrl = urlString;
        for (int i = 0; i <= MAX_REDIRECTS; i++) {
            URL url = new URL(currentUrl);
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(TIMEOUT_MS);
            conn.setReadTimeout(TIMEOUT_MS);
            conn.setInstanceFollowRedirects(false);
            conn.setRequestMethod("GET");

            boolean sameHost = url.getHost().equalsIgnoreCase(new URL(urlString).getHost());
            for (Map.Entry<String, String> entry : requestHeaders.entrySet()) {
                if (!sameHost && "Authorization".equalsIgnoreCase(entry.getKey())) {
                    continue;
                }
                conn.setRequestProperty(entry.getKey(), entry.getValue());
            }

            int code = conn.getResponseCode();
            if (code == HttpURLConnection.HTTP_MOVED_PERM
                    || code == HttpURLConnection.HTTP_MOVED_TEMP
                    || code == HttpURLConnection.HTTP_SEE_OTHER
                    || code == 307 || code == 308) {
                String location = conn.getHeaderField("Location");
                conn.disconnect();
                if (location == null || location.isEmpty()) {
                    throw new IOException("Redirect without Location header. code=" + code);
                }
                currentUrl = new URL(url, location).toString();
                continue;
            }
            return conn;
        }
        throw new IOException("Too many redirects");
    }

    /**
     * ダウンロードを失敗状態にし、完了コールバックへ通知します。
     *
     * @param message エラー内容
     * @param cause   原因となった例外（なければ {@code null}）
     */
    private void fail(String message, Exception cause) {
        error  = message;
        status = STATUS_FAILED;
        if (cause != null) {
            Log.e(TAG, "Download failed. id=" + id + ", error=" + message, cause);
        } else {
            Log.e(TAG, "Download failed. id=" + id + ", error=" + message);
        }
        notifyCompletion();
    }

    /**
     * 登録済みの {@link CompletionReceiver.Callback} を呼び出して C# レイヤーへ完了を通知します。
     * 任意のスレッドから安全に呼び出せます。
     */
    private void notifyCompletion() {
        CompletionReceiver.Callback cb = completionCallback;
        if (cb != null) {
            try {
                cb.downloadCompleted();
            } catch (Exception e) {
                // C# 側がすでに破棄されている場合は無視する
                Log.e(TAG, "Error while executing completion callback.", e);
            }
        }
    }

    /**
     * 現在のアクティブなネットワークが {@link #allowMetered} / {@link #allowRoaming}
     * のポリシーを満たしているか確認します。
     *
     * <p>DownloadManager と同等のネットワーク制約を HttpURLConnection でも実現するために使用します。
     * ポリシー違反の場合は人間が読めるエラー文字列を返し、問題なければ {@code null} を返します。</p>
     *
     * @param context ネットワーク状態の取得に使用する Android コンテキスト
     * @return ポリシー違反のエラーメッセージ、または問題なければ {@code null}
     */
    private String checkNetworkPolicy(Context context) {
        ConnectivityManager cm =
                (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) {
            // ConnectivityManager が取得できない場合は制限しない
            return null;
        }

        Network activeNetwork = cm.getActiveNetwork();
        if (activeNetwork == null) {
            return "No active network available";
        }

        NetworkCapabilities caps = cm.getNetworkCapabilities(activeNetwork);
        if (caps == null) {
            return "Unable to determine network capabilities";
        }

        // メーター接続チェック（モバイルデータ等）
        // NET_CAPABILITY_NOT_METERED が無ければメーター接続
        boolean isMetered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED);
        if (isMetered && !allowMetered) {
            return "Download not allowed on metered network";
        }

        // ローミングチェック
        // NET_CAPABILITY_NOT_ROAMING が無ければローミング接続（API 28 以上）
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
            boolean isRoaming = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING);
            if (isRoaming && !allowRoaming) {
                return "Download not allowed on roaming network";
            }
        }

        return null;
    }

    /**
     * 進行中のダウンロードをキャンセルし、レジストリから削除します。
     * すでに完了している場合はレジストリエントリのみ削除されます。
     */
    public void remove() {
        if (status == STATUS_RUNNING) {
            cancelled = true;
            error  = "Aborted";
            status = STATUS_FAILED;
            HttpURLConnection conn = activeConnection;
            if (conn != null) {
                conn.disconnect();
            }
        }
        synchronized (registry) {
            registry.remove(id);
        }
    }

    // ————————————————————————————————————
    // ステータス照会
    // ————————————————————————————————————

    /**
     * ダウンロードが完了しているか確認します。
     *
     * @return 正常完了なら {@code 1}、失敗なら {@code -1}、進行中なら {@code 0}
     */
    public int checkFinished() {
        return status;
    }

    /**
     * ダウンロード進捗を {@code [0.0, 1.0]} で返します。
     * 合計サイズ不明の場合は {@code -1.0}、完了済みの場合は {@code 1.0} を返します。
     *
     * @return 進捗の割合、サイズ不明なら {@code -1.0}、完了なら {@code 1.0}
     */
    public float getProgress() {
        if (status == STATUS_SUCCESS) {
            return 1.0f;
        }
        if (status == STATUS_FAILED) {
            return -1.0f;
        }
        long total = totalBytes.get();
        long done  = downloadedSoFar.get();
        if (done <= 0) {
            return 0.0f;
        }
        if (total <= 0) {
            return -1.0f;
        }
        return Math.min(done / (float) total, 1.0f);
    }

    /**
     * これまでにダウンロードされたバイト数を返します。
     * 失敗時は {@code -1}、未開始時は {@code 0} を返します。
     *
     * @return ディスクへ書き込んだバイト数、またはエラー時 {@code -1}
     */
    public long getBytesDownloaded() {
        if (status == STATUS_FAILED) {
            return -1;
        }
        return downloadedSoFar.get();
    }

    // ————————————————————————————————————
    // アクセサ
    // ————————————————————————————————————

    /**
     * 元のダウンロード URL を文字列で返します。
     *
     * @return {@link #create} に渡した URL
     */
    public String getDownloadUrl() {
        return downloadUri.toString();
    }

    /**
     * 保存先ファイルの URI を文字列で返します。
     *
     * @return {@link #create} に渡した保存先 URI
     */
    public String getDestinationUri() {
        return destinationUri.toString();
    }

    /**
     * ダウンロードが失敗した場合のエラーメッセージを返します。
     * エラーがなければ {@code null} を返します。
     *
     * @return 人間が読めるエラー文字列、またはエラーなしの場合 {@code null}
     */
    public String getError() {
        return error;
    }
}
