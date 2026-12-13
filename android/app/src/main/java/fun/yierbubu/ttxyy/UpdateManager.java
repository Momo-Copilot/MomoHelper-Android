package fun.yierbubu.ttxyy;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.DownloadManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.Settings;
import android.util.Log;
import android.widget.Toast;

import androidx.core.content.ContextCompat;
import androidx.core.content.FileProvider;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.Locale;

/**
 * 应用内自动更新。
 *
 * 数据源是自己站点上的 /api/app/latest（边缘函数读 GitHub 最新 Release），
 * 下载走 GitHub Release 的直链——仓库是 public，匿名可下、支持 Range，
 * 系统 DownloadManager 的断点续传能正常工作。
 *
 * 为什么不直接请求 api.github.com：
 *   匿名限流 60 次/小时/IP；而且 GitHub 的响应结构一变，老包就再也收不到
 *   更新提示——那等于把自己锁死在旧版本上。中间隔一层，源可以随时换。
 *
 * 节奏：
 *   启动后检查一次，24 小时内不重复检查（SharedPreferences 记时间）。
 *   用户点了「稍后」的版本不再提示，下次版本号变了才问。
 *
 * 装包：
 *   Android 8+ 需要「安装未知应用」授权，用户没给时跳系统设置页；
 *   回来时 onResume 会自动接着装，不用再点一次。
 *
 * 刻意没做的：静默安装（要 root 或设备管理员）、增量更新（自用没必要）。
 */
public class UpdateManager {

    private static final String TAG = "MomoUpdate";

    /** 版本信息接口。域名写死：这是壳自己的更新通道，不该跟着网页配置漂 */
    private static final String API = "https://ttxyy.yierbubu.fun/api/app/latest";

    private static final String PREFS = "momo_update";
    private static final String KEY_LAST_CHECK = "last_check_at";
    private static final String KEY_SKIP = "skip_version";
    private static final String KEY_DOWNLOAD_ID = "download_id";
    private static final String KEY_DOWNLOAD_VERSION = "download_version";
    private static final String KEY_DOWNLOAD_SHA = "download_sha256";

    /** 24 小时。自用壳两三个月才发一版，查得太勤只会浪费请求 */
    private static final long CHECK_INTERVAL_MS = 24L * 60 * 60 * 1000;

    /** 下载完、还没装上的包。等用户从授权页回来时用它续上 */
    private static File pendingApk;
    private static boolean awaitingPermission;

    /** 动态注册的「下载完成」广播，收到一次就注销，避免重复触发安装 */
    private static BroadcastReceiver downloadReceiver;

    private UpdateManager() {
    }

    /* ============================ 检查 ============================ */

    /**
     * 检查更新。应当从 Activity.onCreate 里调，非主线程操作都在内部完成。
     *
     * @param force true 表示忽略 24 小时节流（留给以后的「检查更新」按钮用）
     */
    public static void check(Activity activity, boolean force) {
        // debug 包不提示：本地装的版本号往往比线上新，提示了也没法装
        if (isDebuggable(activity)) return;

        SharedPreferences prefs = prefs(activity);

        if (!force) {
            long last = prefs.getLong(KEY_LAST_CHECK, 0L);
            if (System.currentTimeMillis() - last < CHECK_INTERVAL_MS) {
                Log.i(TAG, "跳过检查：距上次 " + (System.currentTimeMillis() - last) / 60000 + " 分钟，未满 24 小时");
                resumeDownloadIfAny(activity);
                return;
            }
        }

        // 先记时间再发请求：网络挂了也不至于每次进 App 都重试一遍
        prefs.edit().putLong(KEY_LAST_CHECK, System.currentTimeMillis()).apply();

        Context app = activity.getApplicationContext();

        new Thread(() -> {
            JSONObject info = fetchLatest();

            if (info == null) {
                Log.w(TAG, "检查失败：接口没返回可用数据");
                return;
            }

            String version = clean(info.optString("version", ""));
            String url = info.optString("url", "");

            if (version.isEmpty() || url.isEmpty()) {
                Log.w(TAG, "检查失败：version / url 为空");
                return;
            }

            String current = currentVersion(app);

            if (!isNewer(version, current)) {
                Log.i(TAG, "已是最新：本地 " + current + "，线上 " + version);
                return;
            }

            // 用户点过「稍后」的版本，除非版本号变了，否则不再打扰
            if (version.equals(prefs(app).getString(KEY_SKIP, ""))) {
                Log.i(TAG, "用户已推迟过 " + version + "，不再提示");
                return;
            }

            Log.i(TAG, "发现新版本 " + version + "（本地 " + current + "）");
            activity.runOnUiThread(() -> showDialog(activity, version, url, info));
        }).start();

        resumeDownloadIfAny(activity);
    }

    /* ============================ 提示 ============================ */

    private static void showDialog(Activity activity, String version, String url, JSONObject info) {
        if (activity.isFinishing() || (Build.VERSION.SDK_INT >= 17 && activity.isDestroyed())) return;

        String notes = info.optString("notes", "").trim();
        long size = info.optLong("size", 0L);

        StringBuilder message = new StringBuilder();

        if (size > 0) {
            message.append(String.format(Locale.US, "%.1f MB", size / 1048576.0));
        }

        if (!notes.isEmpty()) {
            if (message.length() > 0) message.append("\n\n");
            // CI 生成的 Release 说明通常只有一行 compare 链接，这种就别展示了
            message.append(notes.startsWith("**Full Changelog**") ? "包含若干修正与改进。" : notes);
        }

        if (message.length() == 0) message.append("包含若干修正与改进。");

        new AlertDialog.Builder(activity)
                .setTitle("发现新版本 " + version)
                .setMessage(message.toString())
                .setPositiveButton("立即更新", (dialog, which) ->
                        startDownload(activity, version, url, info.optString("sha256", "")))
                .setNegativeButton("稍后", (dialog, which) ->
                        prefs(activity).edit().putString(KEY_SKIP, version).apply())
                .setCancelable(true)
                .show();
    }

    /* ============================ 下载 ============================ */

    private static void startDownload(Activity activity, String version, String url, String sha256) {
        Context app = activity.getApplicationContext();

        try {
            File dir = app.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);

            // 兜底：极少数机器 getExternalFilesDir 返回 null
            if (dir == null) dir = app.getFilesDir();

            if (!dir.exists() && !dir.mkdirs()) {
                toast(activity, "下载失败：建不了目录");
                return;
            }

            String name = "ttxyy-" + version + ".apk";
            File target = new File(dir, name);

            // 同名旧包先删掉，否则 DownloadManager 会存成 xxx-1.apk，路径就对不上了
            if (target.exists() && !target.delete()) {
                toast(activity, "下载失败：旧安装包删不掉");
                return;
            }

            DownloadManager.Request request = new DownloadManager.Request(Uri.parse(url));
            request.setTitle("天天学英语 " + version);
            request.setDescription("正在下载更新");
            request.setMimeType("application/vnd.android.package-archive");
            request.setNotificationVisibility(
                    DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            request.setDestinationInExternalFilesDir(
                    app, Environment.DIRECTORY_DOWNLOADS, name);

            DownloadManager manager =
                    (DownloadManager) app.getSystemService(Context.DOWNLOAD_SERVICE);

            if (manager == null) {
                toast(activity, "下载失败：系统下载服务不可用");
                return;
            }

            long id = manager.enqueue(request);

            Log.i(TAG, "开始下载 " + version + " → " + target.getAbsolutePath() + "（id=" + id + "）");

            prefs(app).edit()
                    .putLong(KEY_DOWNLOAD_ID, id)
                    .putString(KEY_DOWNLOAD_VERSION, version)
                    .putString(KEY_DOWNLOAD_SHA, sha256 == null ? "" : sha256)
                    .apply();

            registerReceiver(app);
        } catch (Exception e) {
            Log.e(TAG, "下载失败", e);
            toast(activity, "下载失败：" + e.getMessage());
        }
    }

    private static void registerReceiver(Context app) {
        if (downloadReceiver != null) return;

        downloadReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                long id = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L);

                if (id <= 0 || id != prefs(context).getLong(KEY_DOWNLOAD_ID, -1L)) return;

                Log.i(TAG, "收到下载完成广播 id=" + id);

                unregisterReceiver(context);
                handleDownloadFinished(context, id);
            }
        };

        IntentFilter filter = new IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE);

        // Android 14 起必须显式声明导出标志；下载完成是系统广播，走 EXPORTED
        ContextCompat.registerReceiver(
                app, downloadReceiver, filter, ContextCompat.RECEIVER_EXPORTED);
    }

    private static void unregisterReceiver(Context context) {
        if (downloadReceiver == null) return;

        try {
            context.unregisterReceiver(downloadReceiver);
        } catch (Exception ignored) {
            // 没注册成功过就注销会抛，忽略
        }

        downloadReceiver = null;
    }

    /** 进程被杀过的情况：回到前台时用存下来的 downloadId 查一次状态 */
    private static void resumeDownloadIfAny(Activity activity) {
        Context app = activity.getApplicationContext();
        long id = prefs(app).getLong(KEY_DOWNLOAD_ID, -1L);

        if (id <= 0) return;

        handleDownloadFinished(app, id);
    }

    private static void handleDownloadFinished(Context context, long downloadId) {
        DownloadManager manager =
                (DownloadManager) context.getSystemService(Context.DOWNLOAD_SERVICE);

        if (manager == null) return;

        int status;

        try (Cursor cursor = manager.query(
                new DownloadManager.Query().setFilterById(downloadId))) {
            if (cursor == null || !cursor.moveToFirst()) return;

            status = cursor.getInt(
                    cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS));
        } catch (Exception e) {
            return;
        }

        if (status == DownloadManager.STATUS_RUNNING || status == DownloadManager.STATUS_PENDING) {
            return;
        }

        Log.i(TAG, "下载结束 status=" + status + "（8=成功，16=失败，4=暂停）");

        String version = prefs(context).getString(KEY_DOWNLOAD_VERSION, "");
        String expected = prefs(context).getString(KEY_DOWNLOAD_SHA, "");

        prefs(context).edit()
                .remove(KEY_DOWNLOAD_ID)
                .remove(KEY_DOWNLOAD_VERSION)
                .remove(KEY_DOWNLOAD_SHA)
                .apply();

        if (status != DownloadManager.STATUS_SUCCESSFUL) {
            toast(context, "更新包下载失败，请稍后重试");
            return;
        }

        File apk = downloadedFile(context, version);

        if (apk == null || !apk.exists() || apk.length() == 0) {
            toast(context, "更新包不完整，请重试");
            return;
        }

        /*
         * 校验 sha256。
         *
         * DownloadManager 报「成功」只代表它把字节写完了，不代表文件完整
         * （存储满、被清理、中间被中断都可能留下半包）。半包装上去报的是
         * 「解析包时出现问题」，用户根本不知道该怎么处理。
         * 摘要来自 GitHub 的 asset.digest，由边缘函数透传。
         */
        if (expected != null && !expected.isEmpty()) {
            String actual = sha256(apk);

            Log.i(TAG, "校验 sha256 期望 " + expected.substring(0, Math.min(8, expected.length())) + "… 实际 "
                    + (actual == null ? "null" : actual.substring(0, Math.min(8, actual.length())) + "…"));

            if (actual != null && !actual.equalsIgnoreCase(expected)) {
                // 删掉坏包，让用户重来时重新下载
                if (!apk.delete()) {
                    // 删不掉也没关系，下次下载前会再删一次
                }

                toast(context, "更新包校验失败，已删除，请重试");
                return;
            }
        }

        install(context, apk);
    }

    /** 目标路径是我们自己定的（ttxyy-<版本>.apk），所以直接拼，不依赖 DownloadManager 的 uri */
    private static File downloadedFile(Context context, String version) {
        if (version == null || version.isEmpty()) return null;

        File dir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);

        if (dir == null) dir = context.getFilesDir();

        return new File(dir, "ttxyy-" + version + ".apk");
    }

    /* ============================ 安装 ============================ */

    private static void install(Context context, File apk) {
        Activity activity = context instanceof Activity ? (Activity) context : null;

        // Android 8+：必须先在系统设置里允许「安装未知应用」，否则安装器直接拒
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                && !context.getPackageManager().canRequestPackageInstalls()) {

            Log.i(TAG, "还没有「安装未知应用」权限，跳设置页");
            pendingApk = apk;
            awaitingPermission = true;

            try {
                Intent intent = new Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + context.getPackageName()));
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                context.startActivity(intent);

                toast(context, "请允许安装后返回，会自动继续");
            } catch (Exception e) {
                toast(context, "请在系统设置里允许本应用安装应用");
            }

            return;
        }

        launchInstaller(context, apk);
    }

    private static void launchInstaller(Context context, File apk) {
        try {
            Uri uri = FileProvider.getUriForFile(
                    context, context.getPackageName() + ".fileprovider", apk);

            Log.i(TAG, "拉起系统安装器 " + apk.getName());
            Intent intent = new Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, "application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);

            context.startActivity(intent);
        } catch (Exception e) {
            toast(context, "打开安装器失败：" + e.getMessage());
        }
    }

    /**
     * 从「安装未知应用」设置页回来时接着装。
     *
     * MainActivity.onResume 里调。不做这一步的话，用户授权完回来还得
     * 重新等一天（或再点一次更新），体验上等于失败了。
     */
    public static void onResume(Activity activity) {
        if (!awaitingPermission || pendingApk == null) return;

        awaitingPermission = false;

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                && !activity.getPackageManager().canRequestPackageInstalls()) {
            return;
        }

        File apk = pendingApk;
        pendingApk = null;

        launchInstaller(activity, apk);
    }

    /* ============================ 版本 ============================ */

    private static String currentVersion(Context context) {
        try {
            PackageInfo info = context.getPackageManager()
                    .getPackageInfo(context.getPackageName(), 0);

            return clean(info.versionName == null ? "0" : info.versionName);
        } catch (Exception e) {
            return "0";
        }
    }

    /** CI 写进 APK 的 versionName 带 v 前缀（tag 名），比较前统一去掉 */
    private static String clean(String raw) {
        String text = String.valueOf(raw == null ? "" : raw).trim();

        return text.startsWith("v") || text.startsWith("V") ? text.substring(1) : text;
    }

    /**
     * remote 是否比 current 新。
     *
     * 按点分段比数字，缺位当 0——"1.0" 与 "1.0.0" 视为相同。
     * 不用 versionCode 比较：它来自 CI 的 run_number，Release 里没有这个字段；
     * 真装上去时系统会按 versionCode 拒绝降级，不会出现「比较错了装个旧的」。
     */
    private static boolean isNewer(String remote, String current) {
        int[] a = parts(remote);
        int[] b = parts(current);
        int size = Math.max(a.length, b.length);

        for (int i = 0; i < size; i++) {
            int left = i < a.length ? a[i] : 0;
            int right = i < b.length ? b[i] : 0;

            if (left != right) return left > right;
        }

        return false;
    }

    private static int[] parts(String version) {
        String[] segments = version.split("\\.");
        int[] out = new int[segments.length];

        for (int i = 0; i < segments.length; i++) {
            try {
                out[i] = Integer.parseInt(segments[i].replaceAll("[^0-9]", ""));
            } catch (Exception e) {
                out[i] = 0;
            }
        }

        return out;
    }

    /* ============================ 杂项 ============================ */

    private static JSONObject fetchLatest() {
        HttpURLConnection connection = null;

        try {
            connection = (HttpURLConnection) new URL(API).openConnection();
            connection.setConnectTimeout(10_000);
            connection.setReadTimeout(10_000);
            connection.setRequestProperty("Accept", "application/json");
            connection.setRequestProperty("User-Agent", "momo-android/" + Build.VERSION.RELEASE);

            if (connection.getResponseCode() != 200) return null;

            StringBuilder text = new StringBuilder();

            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(connection.getInputStream(), "UTF-8"))) {
                String line;

                while ((line = reader.readLine()) != null) text.append(line);
            }

            JSONObject body = new JSONObject(text.toString());

            return body.optBoolean("ok") ? body : null;
        } catch (Exception e) {
            return null;
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    /** 检查包完整性用。目前只用于诊断，不阻断安装——sha 对不上时给个提示就好 */
    private static String sha256(File file) {
        try (FileInputStream in = new FileInputStream(file)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[8192];
            int read;

            while ((read = in.read(buffer)) > 0) digest.update(buffer, 0, read);

            StringBuilder hex = new StringBuilder();

            for (byte b : digest.digest()) hex.append(String.format("%02x", b));

            return hex.toString();
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean isDebuggable(Context context) {
        return (context.getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0;
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static void toast(Context context, String message) {
        try {
            Toast.makeText(context, message, Toast.LENGTH_LONG).show();
        } catch (Exception ignored) {
            // 后台线程里 Toast 失败无所谓，不能因此崩掉更新流程
        }
    }
}
