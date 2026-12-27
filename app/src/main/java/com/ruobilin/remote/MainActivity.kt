package com.ruobilin.remote

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.DownloadManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Rect
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Base64
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject

/**
 * 若比邻·远程控制 —— 单 Activity 全屏 WebView 套壳。
 *
 * 启动流程：App 永远先加载内置的本地页面（assets/index.html），打开即主操作界面；
 * 后台并行探测电脑地址（已保存地址 -> 局域网 192.168.1.3:8000 -> Tailscale 100.106.93.122:8000），
 * 通了就把地址与令牌交给网页并刷新数据；全不通时主界面原地切为离线态（页头「电脑已离线」、
 * 电源键变绿色「开机」），每隔几秒自动重试，点「开机」后探测到上线自动整页刷新。
 * 上线后还会自动做两件事：从电脑端同步开机卡凭据（开机卡自配置）、检查 GitHub 最新版本并自动更新。
 */
class MainActivity : Activity() {

    companion object {
        private const val PREFS_NAME = "ruobilin_prefs"
        private const val KEY_URL = "saved_url"
        /** 网页当前配色是否深色（冷启动时先按它铺底色，避免闪白）。 */
        private const val KEY_DARK = "theme_dark"
        private const val KEY_ONLINE = "pc_online"
        private const val DEFAULT_LAN = "http://192.168.1.3:8000"
        private const val DEFAULT_TAILSCALE = "http://100.106.93.122:8000"
        private const val PROBE_TIMEOUT_MS = 1500
        /** 在线监控：每隔 MONITOR_INTERVAL_MS 探一次当前在用的地址，单次超时 MONITOR_TIMEOUT_MS（在后台时不探）。
         *  v3.29 起 1.5s -> 3s：在线时探头只是确认「还连着」，没必要这么密（省电、少占网络）；
         *  真断线时间可见延迟最多 3 秒，判离线仍要求连续 2 次不通，不影响误判。 */
        private const val MONITOR_INTERVAL_MS = 3000L
        private const val MONITOR_TIMEOUT_MS = 800
        /** 发出关机指令后等待离线：轮询间隔与单次探测超时（秒级发现已关机）。 */
        private const val OFFLINE_POLL_MS = 800L
        private const val OFFLINE_PROBE_TIMEOUT_MS = 700
        private const val REQ_WRITE = 1001
        /** 文件互传：网页 <input type="file"> 触发的选文件请求码。 */
        private const val REQ_FILE_PICK = 1002
        // 网络唤醒（WoL）：电脑网卡 Realtek Gaming 2.5GbE 的 MAC 与局域网地址
        private const val WOL_MAC = "10-FF-E0-C2-EE-5C"
        private const val WOL_BROADCAST = "192.168.1.255"
        private const val WOL_IP = "192.168.1.3"
        private const val WAKE_RETRY_MS = 3000L
        private const val WAKE_RETRY_TIMES = 10
        private const val RETRY_DELAY_MS = 3000L
        /** App 内置的离线主界面（与电脑端 hipc/index.html 同步） */
        private const val LOCAL_PAGE = "file:///android_asset/index.html"
        /** 与服务端 AUTH_TOKEN 一致：sha256("hipc-auth:" + PIN) */
        private const val AUTH_SEED = "hipc-auth:0326"

        /** 接口鉴权令牌：sha256("hipc-auth:" + PIN) 的十六进制，与电脑端 AUTH_TOKEN 一致。 */
        fun makeToken(): String {
            return try {
                val md = java.security.MessageDigest.getInstance("SHA-256")
                md.digest(AUTH_SEED.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
            } catch (e: Exception) {
                ""
            }
        }
    }

    private var bgColor = Color.parseColor("#f2f2f7")
    private val accentColor = Color.parseColor("#007aff")

    private lateinit var webView: WebView
    private lateinit var swipe: SwipeRefreshLayout

    private val mainHandler = Handler(Looper.getMainLooper())

    /** 电脑在线状态：true=红色「关机」，false=绿色「开机」。 */
    private var pcOnline = false
    /** 电脑接口基址（如 http://192.168.1.3:8000）：网页内所有接口都拼在它后面；离线时保留上次可用地址。 */
    @Volatile
    private var apiBase = ""
    /** Android 9 及以下保存截图前等待存储权限的结果。 */
    private var pendingSave: Pair<String, String>? = null
    /** 文件互传：<input type="file"> 选完文件后回传给网页的回调（WebView 默认不支持选文件）。 */
    private var fileChooserCallback: ValueCallback<Array<Uri>>? = null

    @Volatile
    private var probeSeq = 0

    @Volatile
    private var destroyed = false

    /** 是否在前台：在线监控只在前台轮询，App 切到后台就暂停探测省电。 */
    @Volatile
    private var foreground = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        // 先用上次连通的地址，网页可在探测完成前就渲染离线态；在线状态以本次探测为准
        apiBase = prefs.getString(KEY_URL, null)?.trim().orEmpty()
        pcOnline = false
        setupWindow()
        buildUi()
        // 秒开主界面：先加载本地页面，再后台探测电脑
        webView.loadUrl(LOCAL_PAGE)
        startAutoDetect()
    }

    @Suppress("DEPRECATION")
    private fun setupWindow() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }
        // 主题：优先用上次网页选择的结果，没有记录就跟随系统深色设置（避免深色系统下冷启动闪白）
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val dark = if (prefs.contains(KEY_DARK)) prefs.getBoolean(KEY_DARK, false) else isSystemDark()
        applyDarkChrome(dark)
    }

    /** 系统当前是否处于深色模式（Android 10+ 深色模式为 true）。 */
    private fun isSystemDark(): Boolean {
        val mode = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        return mode == Configuration.UI_MODE_NIGHT_YES
    }

    /** 网页切换主题时同步状态栏 / 导航栏 / WebView / 下拉刷新底色，避免顶部和底部露出白边。 */
    @Suppress("DEPRECATION")
    private fun applyDarkChrome(dark: Boolean) {
        if (destroyed) return
        bgColor = Color.parseColor(if (dark) "#000000" else "#f2f2f7")
        window.statusBarColor = bgColor
        window.navigationBarColor = bgColor
        window.decorView.systemUiVisibility = if (dark) 0 else
            (View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR)
        if (this::webView.isInitialized) webView.setBackgroundColor(bgColor)
        if (this::swipe.isInitialized) {
            swipe.setBackgroundColor(bgColor)
            swipe.setProgressBackgroundColorSchemeColor(if (dark) Color.parseColor("#1c1c1e") else Color.WHITE)
        }
    }

    @SuppressLint("SetJavaScriptEnabled", "NewApi")
    private fun buildUi() {
        val root = FrameLayout(this).apply { setBackgroundColor(bgColor) }

        // ---------- WebView ----------
        webView = WebView(this).apply {
            setBackgroundColor(bgColor)
            visibility = View.VISIBLE
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            settings.loadWithOverviewMode = true
            settings.useWideViewPort = true
            // 本地页面（file:///android_asset/index.html）需要读资产文件，并允许跨源请求电脑接口
            settings.allowFileAccess = true
            // 文件互传：选文件返回的是 content:// URI，WebView 必须允许读 content 才能上传
            settings.allowContentAccess = true
            @Suppress("DEPRECATION")
            settings.allowUniversalAccessFromFileURLs = true
        }
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(webView, true)
        }
        webView.addJavascriptInterface(WebBridge(), "AndroidBridge")
        // 底部导航条（悬浮胶囊，底边离屏底只有约 12px）正好压在系统上滑手势区里。
        // 横着来回拖那团墨的时候，系统会判定成上滑/返回手势、把指针抢走并发 pointercancel，
        // 手感就是「拖到一半忽然停住」。把底部这一条带排除出系统手势范围，这段滑动交给页面自己处理。
        // 视图高度要等布局完成才知道，所以延后到 post；旋转不重建 Activity，onResume 里再补一次。
        webView.post { applyGestureExclusion() }
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url.toString()
                // 站内 http/https 一律留在 WebView 里；其它协议交给系统前先拦截掉
                return !(url.startsWith("http://") || url.startsWith("https://"))
            }

            override fun onPageFinished(view: WebView, url: String?) {
                CookieManager.getInstance().flush()
                swipe.isRefreshing = false
                if (url != null && url.startsWith(LOCAL_PAGE)) {
                    // 本地主界面就绪：隐藏加载层，把当前在线状态同步给网页（离线→在线时网页会自动重载）
                    showWeb()
                    applyOnlineState()
                }
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                // 主界面是本地资产不会失败；远程子页面（如移动爱家绑定页）加载失败时回到本地主界面
                if (request.isForMainFrame && !request.url.toString().startsWith("file://")) {
                    webView.post { if (!destroyed) webView.loadUrl(LOCAL_PAGE) }
                }
            }
        }
        // ---------- 文件互传：WebView 内选文件（上传）与下载 ----------
        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                view: WebView,
                callback: ValueCallback<Array<Uri>>,
                params: FileChooserParams
            ): Boolean {
                fileChooserCallback?.onReceiveValue(null)
                fileChooserCallback = callback
                return try {
                    val intent = params.createIntent()
                    intent.addCategory(Intent.CATEGORY_OPENABLE)
                    intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                    startActivityForResult(intent, REQ_FILE_PICK)
                    true
                } catch (e: Exception) {
                    fileChooserCallback = null
                    false
                }
            }
        }
        // 点网页里的文件：交给系统下载管理器存到手机「下载」目录
        webView.setDownloadListener { url, _, contentDisposition, mimeType, _ ->
            downloadToPhone(url, contentDisposition, mimeType)
        }
        // ---------- 下拉刷新：WebView 外包一层 SwipeRefreshLayout ----------
        swipe = SwipeRefreshLayout(this).apply {
            setBackgroundColor(bgColor)
            setColorSchemeColors(accentColor)
            setProgressBackgroundColorSchemeColor(bgColor)
            isEnabled = false
            setOnRefreshListener {
                if (pcOnline) webView.reload()
                else { swipe.isRefreshing = false; startAutoDetect() }
            }
        }
        swipe.addView(
            webView,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        root.addView(
            swipe,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )

        setContentView(root)
    }

    /** 记住电脑在线状态：网页「电源控制」用它决定红色「关机」/绿色「开机」。 */
    private fun setPcOnline(online: Boolean) {
        pcOnline = online
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().putBoolean(KEY_ONLINE, online).apply()
    }

    /** 关机指令发出后轮询服务；确认离线后不切页面，只把网页里的电源按钮切成绿色「开机」。 */
    private fun waitForOffline() {
        Thread.sleep(600L)
        for (i in 0 until 30) {
            if (destroyed) return
            if (!stillReachable()) {
                mainHandler.post {
                    if (destroyed) return@post
                    // 保留当前主界面，原地切为离线态（绿色「开机」），点击即可远程唤醒
                    markOffline()
                    startAutoDetect()
                }
                return
            }
            sleepQuietly(OFFLINE_POLL_MS)
        }
    }

    /** 当前电脑地址（局域网 / Tailscale）是否还有任一可达：先探正在用的地址，失败再兜底另一个。 */
    private fun stillReachable(): Boolean {
        val cur = apiBase
        if (cur.isNotBlank() && isReachable(cur, OFFLINE_PROBE_TIMEOUT_MS)) return true
        for (c in listOf(DEFAULT_LAN, DEFAULT_TAILSCALE)) {
            if (c == cur) continue
            if (isReachable(c, OFFLINE_PROBE_TIMEOUT_MS)) return true
        }
        return false
    }

    private fun sleepQuietly(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (e: InterruptedException) {
        }
    }

    /**
     * 让系统手势避开底部导航条：这条带里横拖不该被当成上滑/返回。
     * 只有 Android 10+ 有 systemGestureExclusionRects；系统上限 200dp，这里取 96dp。
     */
    private fun applyGestureExclusion() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val w = webView.width
        val hgt = webView.height
        if (w <= 0 || hgt <= 0) return
        val band = (96 * resources.displayMetrics.density).toInt().coerceAtMost(hgt)
        webView.systemGestureExclusionRects = listOf(Rect(0, hgt - band, w, hgt))
    }

    private fun showWeb() {
        webView.visibility = View.VISIBLE
        swipe.isEnabled = true
        swipe.isRefreshing = false
    }

    /** 把当前在线状态推给网页：网页据此切换在线/离线界面（离线→在线时自动整页刷新数据）。 */
    private fun applyOnlineState() {
        webView.evaluateJavascript(
            "window.__rbPcOnline&&window.__rbPcOnline(" + pcOnline + ")", null
        )
    }

    /** 探测到电脑可达：记住地址并把网页切到在线态，同时自动同步开机卡凭据、检查 App 新版本。 */
    private fun onReachable(base: String) {
        apiBase = base
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().putString(KEY_URL, base).apply()
        setPcOnline(true)
        applyOnlineState()
        // 确保在线监控循环在跑（首次探测 / 唤醒成功后都靠它及时发现关机）
        startAutoDetect()
        syncMiConfig(base)
        syncAijiaCred(base)
        UpdateManager.check(this, base, makeToken(), false)
    }

    /**
     * 移动插座自同步：从电脑端 /api/aijia-cred 拉取移动爱家登录凭据并写入 App（手机直连和家亲云用）。
     * 凭据有变化才覆盖，写入后通知网页刷新插座状态；同步过一次后电脑关机也能控制移动插座。
     */
    private fun syncAijiaCred(base: String) {
        val token = makeToken()
        Thread {
            var conn: HttpURLConnection? = null
            try {
                val c = (URL(base + "/api/aijia-cred").openConnection() as HttpURLConnection).apply {
                    connectTimeout = 4000
                    readTimeout = 6000
                    setRequestProperty("X-RB-Token", token)
                }
                conn = c
                if (c.responseCode == 200) {
                    val j = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
                    val cfg = j.optJSONObject("config")
                    if (j.optBoolean("ok") && cfg != null && AijiaBridge.applyRemoteCred(this, cfg)) {
                        mainHandler.post {
                            if (!destroyed) webView.evaluateJavascript(
                                "window.__rbAijiaSynced&&window.__rbAijiaSynced()", null
                            )
                        }
                    }
                }
            } catch (e: Exception) {
            } finally {
                conn?.disconnect()
            }
        }.start()
    }

    /**
     * 开机卡自配置：从电脑端 /api/mi-config 拉取米家开机卡凭据并写入 App（无需再手动粘贴配置码）。
     * 凭据与本地不同才覆盖，写入后通知网页刷新绑定状态。
     */
    private fun syncMiConfig(base: String) {
        val token = makeToken()
        Thread {
            var conn: HttpURLConnection? = null
            try {
                val c = (URL(base + "/api/mi-config").openConnection() as HttpURLConnection).apply {
                    connectTimeout = 4000
                    readTimeout = 6000
                    setRequestProperty("X-RB-Token", token)
                }
                conn = c
                if (c.responseCode == 200) {
                    val j = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
                    val cfg = j.optJSONObject("config")
                    if (j.optBoolean("ok") && cfg != null && MiCloudBridge.applyRemoteConfig(this, cfg)) {
                        mainHandler.post {
                            if (!destroyed) webView.evaluateJavascript(
                                "window.__rbMiSynced&&window.__rbMiSynced()", null
                            )
                        }
                    }
                }
            } catch (e: Exception) {
            } finally {
                conn?.disconnect()
            }
        }.start()
    }

    /** 本轮探测全不通：主界面原地切离线态（绿色「开机」），不遮罩、不跳页。 */
    private fun markOffline() {
        setPcOnline(false)
        applyOnlineState()
    }

    /**
     * 后台循环探测（常驻）：
     * - 离线时：已保存地址 → 局域网 → Tailscale 依次探测，任一可达即上线，全不通每隔 [RETRY_DELAY_MS] 重试；
     * - 在线时：只盯当前在用的地址，前台每 [MONITOR_INTERVAL_MS] 探一次、单次 800ms 超时，
     *   连续两次不通即判定关机（切离线态），随后自动转入离线探测等电脑重新上线。
     * 网页始终是本地主界面，探测过程不遮挡操作。
     */
    private fun startAutoDetect() {
        val seq = ++probeSeq
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        Thread {
            var monitoring: String? = if (pcOnline && apiBase.isNotBlank()) apiBase else null
            while (!destroyed && probeSeq == seq) {
                val cur = monitoring
                if (cur != null) {
                    // 在线监控：只在 App 前台时轮询，避免后台耗电
                    if (!foreground) {
                        sleepQuietly(400)
                        continue
                    }
                    var ok = isReachable(cur, MONITOR_TIMEOUT_MS)
                    if (!ok) {
                        sleepQuietly(200)
                        ok = isReachable(cur, MONITOR_TIMEOUT_MS)
                    }
                    if (ok) {
                        sleepQuietly(MONITOR_INTERVAL_MS)
                        continue
                    }
                    // 连续两次不通：电脑已关机 / 网络断了
                    monitoring = null
                    mainHandler.post {
                        if (destroyed || probeSeq != seq) return@post
                        markOffline()
                    }
                    continue
                }
                // 离线：依次探 保存地址 → 局域网 → Tailscale
                val candidates = ArrayList<String>()
                val saved = prefs.getString(KEY_URL, null)
                if (!saved.isNullOrBlank()) candidates.add(saved.trim())
                if (!candidates.contains(DEFAULT_LAN)) candidates.add(DEFAULT_LAN)
                if (!candidates.contains(DEFAULT_TAILSCALE)) candidates.add(DEFAULT_TAILSCALE)
                var hit: String? = null
                for (c in candidates) {
                    if (probeSeq != seq || destroyed) return@Thread
                    if (isReachable(c)) { hit = c; break }
                }
                if (hit != null) {
                    monitoring = hit
                    mainHandler.post {
                        if (destroyed || probeSeq != seq) return@post
                        onReachable(hit)
                    }
                    continue
                }
                sleepQuietly(RETRY_DELAY_MS)
            }
        }.start()
    }

    private fun isReachable(base: String, timeoutMs: Int = PROBE_TIMEOUT_MS): Boolean {
        var conn: HttpURLConnection? = null
        return try {
            val c = (URL(base).openConnection() as HttpURLConnection).apply {
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                instanceFollowRedirects = false
                requestMethod = "GET"
                useCaches = false
            }
            conn = c
            c.responseCode in 200..599
        } catch (e: Exception) {
            false
        } finally {
            conn?.disconnect()
        }
    }

    /** 6 字节 0xFF + 16 次重复 MAC，共 102 字节的魔术封包。 */
    private fun magicPacket(mac: String): ByteArray? {
        val parts = mac.split("-", ":")
        if (parts.size != 6) return null
        val hw = ByteArray(6)
        try {
            parts.forEachIndexed { i, s -> hw[i] = (s.toInt(16) and 0xFF).toByte() }
        } catch (e: Exception) {
            return null
        }
        val pkt = ByteArray(6 + 16 * 6)
        for (i in 0 until 6) pkt[i] = 0xFF.toByte()
        for (r in 0 until 16) System.arraycopy(hw, 0, pkt, 6 + r * 6, 6)
        return pkt
    }

    /** 取当前 WiFi 网络：把唤醒包绑定到它，避免 Tailscale 等 VPN 抢走默认路由导致包发进隧道。 */
    private fun wifiNetwork(): android.net.Network? {
        return try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
                ?: return null
            cm.allNetworks.firstOrNull { n ->
                cm.getNetworkCapabilities(n)?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true
            }
        } catch (e: Exception) {
            null
        }
    }

    /** 按 WiFi 实际 IP/掩码算出子网广播地址，适配非 192.168.1.x 的路由器。 */
    private fun wifiBroadcast(): String? {
        return try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
                ?: return null
            for (n in cm.allNetworks) {
                val cap = cm.getNetworkCapabilities(n) ?: continue
                if (!cap.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)) continue
                val lp = cm.getLinkProperties(n) ?: continue
                for (la in lp.linkAddresses) {
                    val a = la.address as? java.net.Inet4Address ?: continue
                    val p = la.prefixLength
                    if (p <= 0 || p >= 31) continue
                    var ip = 0
                    for (x in a.address) ip = (ip shl 8) or (x.toInt() and 0xFF)
                    val mask = ((0xFFFFFFFFL shl (32 - p)) and 0xFFFFFFFFL).toInt()
                    val bcast = (ip and mask) or mask.inv()
                    val bytes = byteArrayOf(
                        (bcast ushr 24).toByte(), (bcast ushr 16).toByte(),
                        (bcast ushr 8).toByte(), bcast.toByte()
                    )
                    return java.net.InetAddress.getByAddress(bytes).hostAddress
                }
            }
            null
        } catch (e: Exception) {
            null
        }
    }

    /** 向全网广播、实际子网广播、固定子网广播、定向地址各发端口 9/7，并强制绑定 WiFi。 */
    private fun sendWake(): String {
        val pkt = magicPacket(WOL_MAC) ?: return "唤醒配置有误"
        val wifi = wifiNetwork()
        val targets = LinkedHashSet<String>()
        targets.add("255.255.255.255")
        wifiBroadcast()?.let { targets.add(it) }
        targets.add(WOL_BROADCAST)
        targets.add(WOL_IP)
        var ok = 0
        for (host in targets) {
            for (port in intArrayOf(9, 7)) {
                var sock: java.net.DatagramSocket? = null
                try {
                    val socket = java.net.DatagramSocket().apply { broadcast = true }
                    sock = socket
                    if (wifi != null) {
                        // 绑定失败也继续按默认路由发，至少不比旧版差
                        try { wifi.bindSocket(socket) } catch (e: Exception) {}
                    }
                    socket.send(java.net.DatagramPacket(pkt, pkt.size, java.net.InetAddress.getByName(host), port))
                    ok++
                } catch (e: Exception) {
                    // 某些网络禁止全网广播，忽略并继续尝试其它目标
                } finally {
                    try { sock?.close() } catch (e: Exception) {}
                }
            }
        }
        return when {
            ok == 0 -> "唤醒包发送失败，请确认手机连的是家里 WiFi"
            wifi == null -> "未检测到 WiFi，唤醒包可能发不出去；请连上家里 WiFi 再试"
            else -> "已发送唤醒包，正在等电脑上线…"
        }
    }

    /** 已绑定开机卡时优先走米家云（家里/外地均可，电脑关机时也能发），否则回退同 WiFi 魔术包。 */
    private fun wakeByBest(): String {
        if (MiCloudBridge.getConfig(this) != null) {
            val r = MiCloudBridge.power(this, true)
            if (r.contains("操作太频繁")) return r
            if (!r.contains("失败") && !r.contains("未响应") && !r.contains("尚未")) return r
            val w = sendWake()
            return "$r；已同时尝试局域网唤醒：$w"
        }
        return sendWake()
    }

    /** 点绿色「开机」后：发开机指令（米家开机卡 / 魔术封包），随后反复探测，通了自动把主界面刷成在线。 */
    private fun wakeAndRetry() {
        val seq = ++probeSeq
        Thread {
            wakeByBest()
            for (i in 0 until WAKE_RETRY_TIMES) {
                if (destroyed || probeSeq != seq) return@Thread
                if (i > 0) Thread.sleep(WAKE_RETRY_MS)
                if (destroyed || probeSeq != seq) return@Thread
                for (c in listOf(DEFAULT_LAN, DEFAULT_TAILSCALE)) {
                    if (probeSeq != seq || destroyed) return@Thread
                    if (isReachable(c)) {
                        mainHandler.post {
                            if (!destroyed && probeSeq == seq) onReachable(c)
                        }
                        return@Thread
                    }
                }
            }
            mainHandler.post {
                if (destroyed || probeSeq != seq) return@post
                // 仍未上线：留在主界面离线态，交给后台探测循环继续等
                startAutoDetect()
            }
        }.start()
    }

    // ---------- JS 桥：保存截图 / 开机卡云控制 / 网络唤醒 ----------
    inner class WebBridge {
        /** 供网页调用（仅在本 App 内可用）：优先走米家开机卡，未绑定则在同一 WiFi 发魔术封包。 */
        @JavascriptInterface
        fun wakePc(): String {
            Thread { wakeByBest() }.start()
            return ""
        }

        @JavascriptInterface
        fun miCardStatus(): String {
            val cfg = MiCloudBridge.getConfig(this@MainActivity)
            return JSONObject().apply {
                put("bound", cfg != null)
                put("did", cfg?.optString("did") ?: "")
            }.toString()
        }

        /** 网页电源控制按钮据此决定显示红色「关机」还是绿色「开机」。 */
        @JavascriptInterface
        fun pcOnline(): Boolean = pcOnline

        /** 网页据此拼接电脑接口地址：为空表示同源（电脑浏览器直接打开的场景）。 */
        @JavascriptInterface
        fun apiBase(): String = apiBase

        /** 网页调用电脑接口时带的鉴权令牌（与服务端 AUTH_TOKEN 一致），免去 Cookie 跨源问题。 */
        @JavascriptInterface
        fun apiToken(): String = makeToken()

        /** 网页「跟随系统」用它判断系统深浅色：Android 10+ 深色模式下为 true。 */
        @JavascriptInterface
        fun systemDark(): Boolean = isSystemDark()

        /** 网页切换深色/浅色：记住选择并同步系统栏与 WebView 底色。 */
        @JavascriptInterface
        fun setDark(dark: Boolean) {
            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().putBoolean(KEY_DARK, dark).apply()
            mainHandler.post { applyDarkChrome(dark) }
        }

        /** 网页设备页点版本号：手动检查并更新 App。 */
        @JavascriptInterface
        fun checkUpdate(): String {
            mainHandler.post { UpdateManager.check(this@MainActivity, apiBase, makeToken(), true) }
            return ""
        }

        /** 网页发出关机指令后调用：轮询确认电脑离线，把网页电源按钮切为绿色「开机」。 */
        @JavascriptInterface
        fun notifyPowerOff(): String {
            Thread { waitForOffline() }.start()
            return "正在等待电脑关闭…"
        }

        /** 网页侧绿色「开机」按钮：走米家插座 / 开机卡并等待上线。 */
        @JavascriptInterface
        fun powerWake(): String {
            wakeAndRetry()
            return ""
        }

        @JavascriptInterface
        fun setupMiCard(code: String): String {
            val msg = MiCloudBridge.saveConfig(this@MainActivity, code)
            mainHandler.post { Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show() }
            return msg
        }

        @JavascriptInterface
        fun clearMiCard(): String {
            MiCloudBridge.clearConfig(this@MainActivity)
            mainHandler.post { Toast.makeText(this@MainActivity, "已解绑米家开机卡，恢复网络唤醒", Toast.LENGTH_SHORT).show() }
            return "已解绑"
        }

        @JavascriptInterface
        fun miCardPower(on: Boolean): String {
            Thread { MiCloudBridge.power(this@MainActivity, on) }.start()
            return ""
        }

        @JavascriptInterface
        fun miCardRestart(): String {
            Thread { MiCloudBridge.restart(this@MainActivity) }.start()
            return ""
        }

        /** 移动插座：App 直连和家亲云查询状态（电脑关机也能用），完成后回调网页 window.__rbAijiaState(json)。 */
        @JavascriptInterface
        fun aijiaRefresh(): String {
            Thread {
                val res = AijiaBridge.refresh(this@MainActivity)
                mainHandler.post {
                    if (!destroyed) webView.evaluateJavascript(
                        "window.__rbAijiaState&&window.__rbAijiaState(" + JSONObject.quote(res.toString()) + ")", null
                    )
                }
            }.start()
            return ""
        }

        /** 移动插座：App 直连和家亲云开关，完成后回调网页 window.__rbAijiaSetResult(json)。 */
        @JavascriptInterface
        fun aijiaSet(on: Boolean): String {
            Thread {
                val res = AijiaBridge.setPower(this@MainActivity, on)
                mainHandler.post {
                    if (!destroyed) webView.evaluateJavascript(
                        "window.__rbAijiaSetResult&&window.__rbAijiaSetResult(" + JSONObject.quote(res.toString()) + ")", null
                    )
                }
            }.start()
            return ""
        }

        /** 设备页底部版本信息：当前安装包的真实版本名（如 1.8）。 */
        @JavascriptInterface
        fun appVersion(): String {
            return try {
                val info = if (Build.VERSION.SDK_INT >= 33)
                    packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
                else @Suppress("DEPRECATION") packageManager.getPackageInfo(packageName, 0)
                info.versionName ?: ""
            } catch (e: Exception) { "" }
        }

        /** 设备页底部版本信息：当前安装包的真实 versionCode。 */
        @JavascriptInterface
        fun appBuild(): Int {
            return try {
                val info = if (Build.VERSION.SDK_INT >= 33)
                    packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
                else @Suppress("DEPRECATION") packageManager.getPackageInfo(packageName, 0)
                if (Build.VERSION.SDK_INT >= 28) info.longVersionCode.toInt() else @Suppress("DEPRECATION") info.versionCode
            } catch (e: Exception) { 0 }
        }

        @JavascriptInterface
        fun saveImage(base64: String, name: String): String {
            val safeName = name.replace(Regex("[^A-Za-z0-9._-]"), "_")
                .ifEmpty { "ruobilin_" + System.currentTimeMillis() + ".jpg" }
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
                checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                pendingSave = base64 to safeName
                mainHandler.post {
                    requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), REQ_WRITE)
                }
                return "请在弹窗中允许存储权限，允许后将自动保存"
            }
            return saveImageNow(base64, safeName)
        }
    }

    /** 保存 JPEG 到相册：Android 10+ 走 MediaStore（无需权限），9 及以下写 Pictures 目录并通知媒体库。 */
    private fun saveImageNow(base64: String, name: String): String {
        return try {
            val bytes = Base64.decode(base64, Base64.DEFAULT)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, name)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/若比邻")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
                val resolver = contentResolver
                val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    ?: return "保存失败"
                val out = resolver.openOutputStream(uri) ?: return "保存失败"
                out.use { it.write(bytes) }
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            } else {
                @Suppress("DEPRECATION")
                val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "若比邻")
                if (!dir.exists()) dir.mkdirs()
                val file = File(dir, name)
                FileOutputStream(file).use { it.write(bytes) }
                MediaScannerConnection.scanFile(this, arrayOf(file.absolutePath), arrayOf("image/jpeg"), null)
            }
            "已保存到手机相册（Pictures/若比邻）"
        } catch (e: Exception) {
            "保存失败：" + (e.message ?: "")
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_FILE_PICK) return
        val cb = fileChooserCallback
        fileChooserCallback = null
        if (cb == null) return
        var uris: Array<Uri>? = null
        if (resultCode == RESULT_OK && data != null) {
            val clip = data.clipData
            uris = if (clip != null && clip.itemCount > 0) {
                Array(clip.itemCount) { clip.getItemAt(it).uri }
            } else {
                data.data?.let { arrayOf(it) }
            }
        }
        cb.onReceiveValue(uris)
    }

    /** 文件互传下载：交给系统 DownloadManager。Android 10+ 直接存「下载」目录；更老的系统存 App 专属目录（免存储权限）。 */
    private fun downloadToPhone(url: String, contentDisposition: String?, mimeType: String?) {
        try {
            var name = ""
            if (!contentDisposition.isNullOrEmpty()) {
                val star = Regex("filename\\*\\s*=\\s*UTF-8''([^;]+)", RegexOption.IGNORE_CASE)
                    .find(contentDisposition)
                if (star != null) {
                    name = Uri.decode(star.groupValues[1].trim())
                } else {
                    val plain = Regex("filename\\s*=\\s*\"?([^\";]+)", RegexOption.IGNORE_CASE)
                        .find(contentDisposition)
                    if (plain != null) name = plain.groupValues[1].trim()
                }
            }
            if (name.isEmpty()) name = Uri.parse(url).lastPathSegment?.substringAfterLast('/').orEmpty()
            if (name.isEmpty()) name = "ruobilin-file"
            val req = DownloadManager.Request(Uri.parse(url))
                .setTitle(name)
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            if (!mimeType.isNullOrEmpty()) req.setMimeType(mimeType)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                req.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
            } else {
                req.setDestinationInExternalFilesDir(this, Environment.DIRECTORY_DOWNLOADS, name)
            }
            val dm = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            dm.enqueue(req)
            Toast.makeText(this, "开始下载：$name", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, "下载失败：" + (e.message ?: "未知原因"), Toast.LENGTH_LONG).show()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_WRITE) return
        val job = pendingSave
        pendingSave = null
        if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED && job != null) {
            val msg = saveImageNow(job.first, job.second)
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "未授予存储权限，无法保存到相册", Toast.LENGTH_SHORT).show()
        }
    }

    @Suppress("DEPRECATION")
    private fun fallbackBack() {
        if (webView.visibility == View.VISIBLE && webView.canGoBack()) {
            webView.goBack()
        } else {
            super.onBackPressed()
        }
    }

    /** 返回键优先关闭截图全屏查看器/弹层，回到上层菜单，而不是直接退出App或回退页面 */
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (webView.visibility == View.VISIBLE) {
            webView.evaluateJavascript(
                "(function(){try{return !!(window.__rbBack&&window.__rbBack());}catch(e){return false;}})()"
            ) { ret -> mainHandler.post { if (ret != "true") fallbackBack() } }
        } else {
            fallbackBack()
        }
    }

    override fun onResume() {
        super.onResume()
        foreground = true
        webView.onResume()
        // 旋转/分屏不重建 Activity，视图尺寸变了要重设手势排除带
        webView.post { applyGestureExclusion() }
        // 从「允许安装未知应用」授权页返回后，继续安装已下载的新版本
        UpdateManager.retryPending(this)
    }

    override fun onPause() {
        foreground = false
        super.onPause()
        webView.onPause()
        CookieManager.getInstance().flush()
    }

    override fun onDestroy() {
        destroyed = true
        probeSeq++
        CookieManager.getInstance().flush()
        (webView.parent as? ViewGroup)?.removeView(webView)
        webView.destroy()
        super.onDestroy()
    }
}
