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
  appId: 'fun.yierbubu.momo',
  appName: '天天学英语',
  webDir: 'www',

  /**
   * 远程地址。必须 https —— Android 9+ 默认禁止明文流量，http 会直接白屏。
   *
   * 用 ttxyy 这个域名而不是 momo：两者指向同一个 EdgeOne 项目（内容和 Etag 完全一致），
   * ttxyy 是给终端用户看的正式入口。换域名等于换 origin，WebView 的存储是按 origin
   * 隔离的，老用户换域名后 Token 要重填、词库要重拉——所以定下来之后别轻易改。
   */
  server: {
    url: 'https://ttxyy.yierbubu.fun',
    cleartext: false
  },

  android: {
    /** 线上站点是 https，混不了内容；关掉减少攻击面 */
    allowMixedContent: false,
    /** 用系统 WebView 自带调试，debug 包可用 chrome://inspect 排错 */
    webContentsDebuggingEnabled: true
  }
}

export default config
