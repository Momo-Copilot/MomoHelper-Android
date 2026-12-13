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
| 改 `allowNavigation`（外部域留在 WebView 的名单） | 要，重新打包 |
| 升级 Capacitor | 要，重新打包 |

好处是网页保持单一真相源，永远不会出现「App 里是旧版本」这种事故。

### 为什么要有 allowNavigation

Capacitor 的 `Bridge.launchIntent()` 有一条硬规则：**顶层导航的目标 host 只要不是 `server.url` 的 host、又不在 `allowNavigation` 里，就用 `Intent.ACTION_VIEW` 甩给系统浏览器**，并且 return true 让 WebView 别加载。

对远程壳来说这意味着「所有站外链接都会跳到浏览器」——大部分时候正好是我们想要的（备案号、外链文档）。但墨墨账号登录是一个**必须留在本进程内**的跨域流程：

```
ttxyy.yierbubu.fun/login  --点登录-->  accounts.maimemo.com/oidc/auth
                                       accounts.maimemo.com/interaction/xxx（登录表单）
                                       302 → ttxyy.yierbubu.fun/oauth/callback
```

一旦中间那段被甩到 Chrome：登录是成功的，但 302 落在 Chrome 里，App 既没有 intent-filter 把用户接回来（没做 App Links），会话 Cookie 也进了 Chrome 的 cookie jar —— WebView 是独立存储池，进 App 依然是未登录。这就是「跳浏览器，登完回不去」的完整解释。

所以 `capacitor.config.ts` 里列了 `['*.maimemo.com', 'maimemo.com']`。匹配规则来自 Capacitor 的 `HostMask`：按点分段、逐段精确比较，`*` 只吃掉一段，所以 `*.maimemo.com` 匹配 `accounts.maimemo.com`，不匹配 `a.b.maimemo.com`。

**副作用**：白名单域内的页面能拿到注入的 JS 桥（`MomoDownload`）。墨墨官方域可信任；不要图省事往里加 `*` 或 `*.com`。

## 出包

```bash
npm install
npx cap sync android        # 改过配置或插件后跑
npm run apk                 # → android/app/build/outputs/apk/debug/ttxyy-1.0-debug.apk
```

产物名由 `app/build.gradle` 里的 variant 改名规则决定：`ttxyy-<版本>.apk`（release）、`ttxyy-<版本>-debug.apk`（debug）。版本号来自 CI 注入的 `VERSION_NAME`（tag 名，带 v 会去掉），本地没有该变量时回落到 `1.0`。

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

**4. 自动更新**
`UpdateManager.java`：查版本、下载、校验、调安装器。详见下面的「自动更新」一节。

## 自动更新

壳自己会检查新版本，不用手动去 GitHub 下载。

```
启动 → GET https://ttxyy.yierbubu.fun/api/app/latest
        （自家边缘函数读 GitHub 最新 Release，KV 缓存 10 分钟）
     → 版本比当前新？弹窗「立即更新 / 稍后」
     → DownloadManager 下载 GitHub Release 资产（仓库是 public，匿名可下）
     → 校验 sha256 → 调系统安装器
```

实现全在 `UpdateManager.java`，`MainActivity.onCreate` 里调一次 `check()`，
`onResume` 里调 `onResume()`（从「安装未知应用」授权页回来时接着装）。

几条必须知道的：

- **24 小时节流**：SharedPreferences 记 `last_check_at`。自用壳两三个月才发一版，
  查得太勤只是浪费请求。用户点了「稍后」的版本也不再提示，版本号变了才问。
- **debug 包不提示**：本地装的版本号往往比线上新，提示了也装不上。
- **sha256 校验**：摘要来自 GitHub 的 `asset.digest`，经边缘函数透传。
  DownloadManager 报「成功」只代表字节写完了，存储满或被中断都可能留半包——
  半包装上去报的是「解析包时出现问题」，用户根本不知道怎么办。
- **`REQUEST_INSTALL_PACKAGES` + `file_paths.xml` 的 `<external-files-path>`**：
  前者让「安装未知应用」入口存在（仍要用户手动允许），后者不给就会在
  `getUriForFile` 抛 `Failed to find configured root`。
- **两个前提靠流程保证，代码保证不了**：覆盖安装要签名一致（CI 用固定 keystore），
  versionCode 要单调递增（CI 用 `run_number`）。换 keystore 等于所有已装机用户
  必须卸载重装，数据全丢。

没做的：静默安装（要 root / 设备管理员）、增量更新（4 MB 全量够快）、
下载走自家 CDN（EdgeOne Blob 不支持公开读，见上游仓库的讨论）。

## 已知边界

- **必须联网**：这是远程壳，不是离线 App。断网时靠浏览器 HTTP 缓存，页面可能加载出来但接口全挂。
- **数据与手机浏览器不共享**：WebView 是独立存储池，首次打开要重填墨墨 Token、重拉词库（约 80 秒）。
- **墨墨账号登录只在 WebView 内闭环**：靠 `server.allowNavigation` 放行 `*.maimemo.com`（见下文），别把这条删掉，删了就是「点登录跳浏览器，登完回不来」。
- **GitHub OAuth 走不通**：同样的机制（Capacitor 会把非白名单域甩给系统浏览器），但 GitHub 侧对 WebView 登录不友好，即使加进白名单也不建议改，用 Personal Access Token。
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
