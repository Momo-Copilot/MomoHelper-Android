package fun.yierbubu.ttxyy;

import android.content.ContentValues;
import android.content.pm.ApplicationInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Base64;
import android.view.View;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;

import com.getcapacitor.BridgeActivity;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 远程模式壳。
 *
 * 除了加载线上站点，只补了三件 WebView 默认做不好的事：
 *   1. 返回键 —— 默认按一下直接退出 App，改成先网页回退
 *   2. 文件下载 —— 页面导出备份/日志/图片走的是 URL.createObjectURL(blob) + <a download>，
 *      WebView 的 DownloadListener 拿到的却是 blob: 地址，系统下载器处理不了
 *   3. WebView 调试 —— 只在 debuggable 构建里打开，正式包不留远程调试入口
 *
 * 系统栏（沉浸式）不在这里管：
 * 页面带 viewport-fit=cover，Capacitor 9 内置的 SystemBars 插件识别到之后就让
 * WebView 铺满全屏，inset 交给页面自己用 env(safe-area-inset-*) 留白；
 * 状态栏图标的明暗也由网页在主题切换时调 SystemBars.setStyle 同步。
 * 所以这里删掉了旧版的 applyStatusBar()：targetSdk 35 起 setStatusBarColor()
 * 已经是空操作，留着只会让「颜色到底谁说了算」更难查。
 */
public class MainActivity extends BridgeActivity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        /*
         * WebView 远程调试：只给 debuggable 构建开。
         *
         * 顺序不能提到 super.onCreate() 之前 —— Capacitor 的 Bridge 会在那里
         * 按 config 里的 webContentsDebuggingEnabled（现在不配，默认 false）
         * 调用一次静态开关，先设会被它覆盖掉，所以放在后面再盖一次。
         *
         * 用 ApplicationInfo.FLAG_DEBUGGABLE 而不是 BuildConfig.DEBUG：
         * AGP 9 默认不生成 BuildConfig，为这一个常量去开 buildFeatures 不划算。
         */
        if ((getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            WebView.setWebContentsDebuggingEnabled(true);
        }

        WebView webView = getBridge().getWebView();
        if (webView == null) return;

        // 注入给 blob 下载用的桥，必须在页面加载前挂上
        webView.addJavascriptInterface(new DownloadBridge(), "MomoDownload");

        // 返回键：能回退就回退，到根了再退出
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                WebView wv = getBridge() == null ? null : getBridge().getWebView();
                if (wv != null && wv.canGoBack()) {
                    wv.goBack();
                } else {
                    setEnabled(false);
                    getOnBackPressedDispatcher().onBackPressed();
                }
            }
        });

        webView.setDownloadListener((url, userAgent, contentDisposition, mimeType, contentLength) -> {
            if (url != null && (url.startsWith("blob:") || url.startsWith("data:"))) {
                // blob 只能在本页 JS 里读出来，再分块回传给原生拼装
                readBlobInJs(webView, url, mimeType);
            } else {
                Toast.makeText(this, "这个链接需要联网下载，暂不支持", Toast.LENGTH_SHORT).show();
            }
        });

        // 自动更新：启动时查一次（24 小时内不重复），有新版本会弹窗
        UpdateManager.check(this, false);
    }

    @Override
    public void onResume() {
        super.onResume();

        /*
         * 用户从「安装未知应用」授权页回来时，接着把包装上。
         *
         * 不做这一步的话，授权完回到 App 什么都不会发生——用户以为更新失败，
         * 而实际只是需要再点一次（还得等 24 小时或者重启）。
         */
        UpdateManager.onResume(this);
    }

    /**
     * 在页面里把 blob 读成 base64 后分块回传。
     *
     * 不分块会死：evaluateJavascript 的回调走 Binder，单次事务约 1MB，
     * 导出词库的 JSON 动辄几 MB，整串传回来必然失败。这里改成 JS 主动调用
     * addJavascriptInterface 挂的方法——同一进程内的直接调用，没有事务大小限制。
     *
     * 每块 200KB base64（约 150KB 原始数据），兼顾调用次数和字符串长度。
     */
    private void readBlobInJs(WebView webView, String url, String mimeType) {
        String js =
                "(async function(){" +
                "  try{" +
                "    const r = await fetch('" + url + "');" +
                "    const b = await r.blob();" +
                "    const buf = await b.arrayBuffer();" +
                "    const bytes = new Uint8Array(buf);" +
                "    let bin = '';" +
                "    const STEP = 0x8000;" +
                "    for (let i = 0; i < bytes.length; i += STEP) {" +
                "      bin += String.fromCharCode.apply(null, bytes.subarray(i, i + STEP));" +
                "    }" +
                "    const b64 = btoa(bin);" +
                "    window.MomoDownload.begin('" + (mimeType == null ? "" : mimeType) + "');" +
                "    const CH = 200000;" +
                "    for (let i = 0; i < b64.length; i += CH) {" +
                "      window.MomoDownload.chunk(b64.slice(i, i + CH));" +
                "    }" +
                "    window.MomoDownload.finish();" +
                "  } catch (e) {" +
                "    window.MomoDownload.fail(String(e));" +
                "  }" +
                "})();";

        webView.evaluateJavascript(js, null);
    }

    /** JS 侧调用的接口。所有方法都在 WebView 线程，切 UI 一律走 runOnUiThread */
    private class DownloadBridge {

        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        private String mime = "";

        @JavascriptInterface
        public void begin(String mimeType) {
            buffer.reset();
            mime = mimeType == null ? "" : mimeType;
        }

        @JavascriptInterface
        public void chunk(String base64) {
            try {
                buffer.write(Base64.decode(base64, Base64.DEFAULT));
            } catch (Exception ignored) {
            }
        }

        @JavascriptInterface
        public void fail(String message) {
            runOnUiThread(() ->
                    Toast.makeText(MainActivity.this, "导出失败：" + message, Toast.LENGTH_LONG).show());
        }

        @JavascriptInterface
        public void finish() {
            byte[] data = buffer.toByteArray();
            buffer.reset();

            String filename = buildFileName(mime);
            String result = saveToDownloads(filename, data, mime);

            runOnUiThread(() ->
                    Toast.makeText(MainActivity.this, result, Toast.LENGTH_LONG).show());
        }

        /** blob 没有文件名，只能按 MIME 猜扩展名 + 时间戳 */
        private String buildFileName(String mime) {
            String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());

            if (mime == null || mime.isEmpty()) return "ttxyy-" + stamp + ".bin";

            if (mime.contains("json")) return "ttxyy-" + stamp + ".json";
            if (mime.contains("png")) return "ttxyy-" + stamp + ".png";
            if (mime.contains("jpeg") || mime.contains("jpg")) return "ttxyy-" + stamp + ".jpg";
            if (mime.contains("csv")) return "ttxyy-" + stamp + ".csv";
            if (mime.contains("markdown")) return "ttxyy-" + stamp + ".md";
            if (mime.startsWith("text/")) return "ttxyy-" + stamp + ".txt";

            return "ttxyy-" + stamp + ".bin";
        }
    }

    /**
     * 写进公共「下载/MomoHelper」目录。
     *
     * Android 10 起必须走 MediaStore（分区存储不让直接写公共目录）；
     * 更老的系统退回到 App 私有目录——那条路不需要申请存储权限，
     * 代价是文件管理器里藏得深一点，但 26~28 的机器已经很少了。
     */
    private String saveToDownloads(String filename, byte[] data, String mime) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ContentValues values = new ContentValues();
                values.put(MediaStore.Downloads.DISPLAY_NAME, filename);
                values.put(MediaStore.Downloads.MIME_TYPE, mime == null || mime.isEmpty()
                        ? "application/octet-stream" : mime);
                values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/MomoHelper");

                Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                if (uri == null) return "保存失败：系统没给下载目录";

                try (OutputStream os = getContentResolver().openOutputStream(uri)) {
                    if (os == null) return "保存失败：写不进去";
                    os.write(data);
                }

                return "已保存到「下载/MomoHelper/" + filename + "」";
            }

            File dir = new File(getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "");
            if (!dir.exists() && !dir.mkdirs()) return "保存失败：建不了目录";

            File out = new File(dir, filename);
            try (FileOutputStream fos = new FileOutputStream(out)) {
                fos.write(data);
            }

            return "已保存到 " + out.getAbsolutePath();
        } catch (Exception e) {
            return "保存失败：" + e.getMessage();
        }
    }
}
