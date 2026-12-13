import type { CapacitorConfig } from '@capacitor/cli'

/**
 * 远程模式壳工程。
 *
 * WebView 直接加载线上站点，因此：
 *   · 不改一行 web 代码，同源 /api/* 原样工作（授权校验、墨墨代理、AI 代理）
 *   · 线上部署即新版，无需重新打包
 *
 * 只有改图标 / 应用名 / 原生行为（返回键、下载、状态栏）时才需要重新出包。
 *
 * 若将来要转「内嵌离线」模式：
 *   1. webDir 指向 ../MomoHelper/apps/web/out，去掉 server.url
 *   2. 必须先把 web 里所有 /api/* 改成绝对域名，否则本地加载时同源失效
 */
const config: CapacitorConfig = {
  appId: 'fun.yierbubu.ttxyy',
  appName: '天天学英语',
  webDir: 'www',

  /**
   * 远程地址。必须 https —— Android 9+ 默认禁止明文流量，http 会直接白屏。
   *
   * 域名定下来就别再动：WebView 的存储按 origin 隔离，换域名 = 换 origin，
   * 已装机用户的 Token、词库、收藏全部读不到（跨 origin 访问不了），只能靠导备份迁移。
   */
  server: {
    url: 'https://ttxyy.yierbubu.fun',
    cleartext: false,

    /**
     * 墨墨 OAuth 授权页必须留在 WebView 里。
     *
     * 根因在 Capacitor 的 BridgeWebViewClient.shouldOverrideUrlLoading → Bridge.launchIntent()：
     * 只要目标 host 不是 server.url 的 host、又不在这个白名单里，它就用
     * Intent.ACTION_VIEW 把 URL 甩给系统浏览器，并 return true 阻止 WebView 自己加载。
     * 墨墨授权页在 accounts.maimemo.com，于是「点登录 → 跳浏览器」；
     * 登录完成后的 302 回到 ttxyy.yierbubu.fun/oauth/callback，就停在浏览器里——
     * App 收不到回跳（没有 App Links / intent-filter），会话 Cookie 也种在
     * Chrome 的 cookie jar 里，WebView 是另一个存储池，拿不到。
     *
     * 放行之后整条链闭合在同一个 WebView：
     *   accounts.maimemo.com/oidc/auth → /interaction/xxx 登录表单
     *   → 302 → ttxyy.yierbubu.fun/oauth/callback → 边缘函数换 token、种 momo_at
     *
     * 只列墨墨域（HostMask 按点分段精确匹配，*.maimemo.com 不匹配 a.b.maimemo.com），
     * 其它外部链接（备案号、GitHub 等）维持原行为，仍然交给系统浏览器。
     */
    allowNavigation: ['*.maimemo.com', 'maimemo.com']
  },

  android: {
    /** 线上站点是 https，混不了内容；关掉减少攻击面 */
    allowMixedContent: false,
    /** 用系统 WebView 自带调试，debug 包可用 chrome://inspect 排错 */
    webContentsDebuggingEnabled: true
  }
}

export default config
