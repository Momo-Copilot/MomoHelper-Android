# MomoHelper-Android

「天天学英语」的 Android 壳。用 [Capacitor](https://capacitorjs.com/) 把线上站点装进 WebView，产出一个可安装的 APK。

**这不是一个独立的应用实现**，网页本体在 [Momo-Copilot/MomoHelper](https://github.com/Momo-Copilot/MomoHelper)。这里只负责：

- 应用名、图标、启动图
- 全屏容器（无地址栏）
- 三件 WebView 默认做不好的事：返回键、文件导出、状态栏配色

## 运行模式：远程加载

```ts
server: {
  url: 'https://ttxyy.yierbubu.fun'
}
```

WebView 直接加载线上地址，所以：

| 场景 | 要不要动这个仓库 |
|---|---|
| 网页改代码、加功能、改样式 | **不用**，部署即生效 |
| 改应用名、图标、启动图 | 要，重新打包 |
| 改返回键 / 导出 / 状态栏 | 要，重新打包 |
| 升级 Capacitor | 要，重新打包 |

好处是网页保持单一真相源，永远不会出现「App 里是旧版本」这种事故。

## 出包

```bash
npm install
npx cap sync android        # 改过配置或插件后跑
npm run apk                 # → android/app/build/outputs/apk/debug/app-debug.apk
```

设备要求：Android 8.0（API 26）及以上。

### 需要本机有的东西

| 工具 | 版本 | 说明 |
|---|---|---|
| JDK | 21 | AGP 9.x 要求 |
| Android SDK | platform 37 + build-tools 37.0.0 + platform-tools | 用 sdkmanager 装 |
| Node | 20+ | |

SDK 路径写在 `android/local.properties`（已被 .gitignore 排除，换机器要重写）：

```
sdk.dir=/path/to/android-sdk
```

## 原生侧改了什么

全部在 `android/app/src/main/java/fun/yierbubu/ttxyy/MainActivity.java`：

**1. 返回键**
默认按一下直接退出 App。改成 WebView 能回退就回退，到根了才退出。用 `OnBackPressedDispatcher`，不碰已废弃的 `onBackPressed`。

**2. 文件导出**
网页里所有导出（备份 JSON、日志、词卡 PNG）都是 `URL.createObjectURL(blob)` + `<a download>`。WebView 的 `DownloadListener` 拿到的却是 `blob:` 地址，系统下载器处理不了，表现为「点了没反应」。

做法：在页面里把 blob 读成 base64，分块（200KB）通过 `addJavascriptInterface` 回传给原生拼装，再写进公共「下载/MomoHelper」。

必须分块 —— `evaluateJavascript` 的回调走 Binder，单次事务约 1MB，导出词库的 JSON 动辄几 MB，整串传回来必挂。`addJavascriptInterface` 是进程内直接调用，没有这个限制。

**3. 状态栏**
跟随系统明暗设置图标颜色（浅色底黑字 / 深色底白字）。

刻意**没有**启用 EdgeToEdge：网页没为状态栏留安全区，边缘到边缘会让「今天」页的标题被状态栏压住。

## 已知边界

- **必须联网**：这是远程壳，不是离线 App。断网时靠浏览器 HTTP 缓存，页面可能加载出来但接口全挂。
- **数据与手机浏览器不共享**：WebView 是独立存储池，首次打开要重填墨墨 Token、重拉词库（约 80 秒）。
- **GitHub OAuth 走不通**：WebView 里跳转 GitHub 登录后回跳不了，用 Personal Access Token 代替。
- **部分安卓 ROM 的 WebView 偏旧**：Next 16 的产物需要较新内核，Android 8 以下不保证。

## 为什么不做成能离线的内嵌模式

内嵌（`webDir` 指向上游的 `out/`）能离线，但要求把网页里 20 处 `/api/*` 改成绝对域名 —— 本地加载时同源失效，否则授权校验、墨墨同步全部 404。

对这个自用场景，收益不足以抵消「每次改前端都要重新打包」的成本。远程模式保持一行网页改动 = 立刻全端生效。

## 签名

当前用 debug keystore，够自用（可覆盖安装，安卓会提示「未知来源」）。

要正式签名：

```bash
keytool -genkey -v -keystore ttxyy-release.jks -keyalg RSA -keysize 2048 -validity 10000 -alias ttxyy
```

然后把 keystore 放在仓库外，配 `android/keystore.properties` 并在 `app/build.gradle` 里读取。

**keystore 绝不进 git**，泄露等于别人能签一个冒充这个 App 的包。

## 目录说明

```
capacitor.config.ts          壳的唯一配置：appId / 应用名 / 远程地址
www/index.html               占位（远程模式下不会显示，Capacitor 要求 webDir 存在）
android/                     完整的 Android 工程，可以丢进 Android Studio 打开
android/app/src/main/res/    图标（各 dpi）与启动图，由上游 logo.png 生成
```
