package com.ruobilin.remote

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.text.InputType
import android.util.Base64
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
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
 * 启动流程：探测 已保存地址 -> 局域网 192.168.1.3:8000 -> Tailscale 100.106.93.122:8000
 * 通则加载网页；全不通则显示原生错误页，可手填地址保存到 SharedPreferences。
 */
class MainActivity : Activity() {

    companion object {
        private const val PREFS_NAME = "ruobilin_prefs"
        private const val KEY_URL = "saved_url"
        private const val KEY_ONLINE = "pc_online"
        private const val DEFAULT_LAN = "http://192.168.1.3:8000"
        private const val DEFAULT_TAILSCALE = "http://100.106.93.122:8000"
        private const val PROBE_TIMEOUT_MS = 1500
        private const val REQ_WRITE = 1001
        // 网络唤醒（WoL）：电脑网卡 Realtek Gaming 2.5GbE 的 MAC 与局域网地址
        private const val WOL_MAC = "10-FF-E0-C2-EE-5C"
        private const val WOL_BROADCAST = "192.168.1.255"
        private const val WOL_IP = "192.168.1.3"
        private const val WAKE_RETRY_MS = 3000L
        private const val WAKE_RETRY_TIMES = 10
    }

    private val bgColor = Color.parseColor("#f2f2f7")
    private val accentColor = Color.parseColor("#007aff")
    private val textColor = Color.parseColor("#1c1c1e")
    private val subColor = Color.parseColor("#8e8e93")
    private val hintColor = Color.parseColor("#aeaeb2")

    private lateinit var webView: WebView
    private lateinit var swipe: SwipeRefreshLayout
    private lateinit var loadingView: View
    private lateinit var errorView: View
    private lateinit var errorDetail: TextView
    private lateinit var errorInput: EditText
    private lateinit var errorPowerBtn: TextView

    private val mainHandler = Handler(Looper.getMainLooper())

    /** 电脑在线状态：true=红色「关机」，false=绿色「开机」。 */
    private var pcOnline = false
    /** Android 9 及以下保存截图前等待存储权限的结果。 */
    private var pendingSave: Pair<String, String>? = null

    @Volatile
    private var probeSeq = 0
    private var pageError = false

    @Volatile
    private var destroyed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pcOnline = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean(KEY_ONLINE, false)
        setupWindow()
        buildUi()
        startAutoDetect()
    }

    @Suppress("DEPRECATION")
    private fun setupWindow() {
        window.statusBarColor = bgColor
        window.navigationBarColor = bgColor
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }
        window.decorView.systemUiVisibility =
            View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun roundedBg(color: Int, radiusDp: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(radiusDp).toFloat()
        setColor(color)
    }

    private fun lp(w: Int, h: Int, top: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(w, h).apply { topMargin = dp(top) }

    @SuppressLint("SetJavaScriptEnabled")
    private fun buildUi() {
        val root = FrameLayout(this).apply { setBackgroundColor(bgColor) }

        // ---------- WebView ----------
        webView = WebView(this).apply {
            setBackgroundColor(bgColor)
            visibility = View.INVISIBLE
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            settings.loadWithOverviewMode = true
            settings.useWideViewPort = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
        }
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(webView, true)
        }
        webView.addJavascriptInterface(WebBridge(), "AndroidBridge")
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url.toString()
                // 站内 http/https 一律留在 WebView 里；其它协议交给系统前先拦截掉
                return !(url.startsWith("http://") || url.startsWith("https://"))
            }

            override fun onPageFinished(view: WebView, url: String?) {
                CookieManager.getInstance().flush()
                swipe.isRefreshing = false
                if (!pageError) showWeb()
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) {
                    pageError = true
                    swipe.isRefreshing = false
                    CookieManager.getInstance().flush()
                    showError(request.url.toString())
                }
            }
        }
        // ---------- 下拉刷新：WebView 外包一层 SwipeRefreshLayout ----------
        swipe = SwipeRefreshLayout(this).apply {
            setBackgroundColor(bgColor)
            setColorSchemeColors(accentColor)
            setProgressBackgroundColorSchemeColor(Color.WHITE)
            isEnabled = false
            setOnRefreshListener { webView.reload() }
        }
        swipe.addView(
            webView,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        root.addView(
            swipe,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )

        // ---------- 加载中 ----------
        val loading = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }
        loading.addView(ProgressBar(this), LinearLayout.LayoutParams(dp(36), dp(36)))
        loading.addView(
            TextView(this).apply {
                text = getString(R.string.loading)
                setTextColor(textColor)
                textSize = 16f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
            },
            lp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, 16)
        )
        loading.addView(
            TextView(this).apply {
                text = getString(R.string.loading_sub)
                setTextColor(subColor)
                textSize = 13f
                gravity = Gravity.CENTER
            },
            lp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, 8)
        )
        loadingView = loading
        root.addView(
            loadingView,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )

        // ---------- 错误页 ----------
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(28), dp(56), dp(28), dp(28))
        }
        box.addView(
            ImageView(this).apply { setImageResource(R.mipmap.ic_launcher) },
            LinearLayout.LayoutParams(dp(76), dp(76))
        )
        box.addView(
            TextView(this).apply {
                text = getString(R.string.error_title)
                setTextColor(textColor)
                textSize = 22f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
            },
            lp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, 18)
        )
        // ---------- 电源控制：关机状态下显示绿色「开机」（与网页里红色「关机」组成同一按钮双状态） ----------
        box.addView(
            TextView(this).apply {
                text = "电源控制"
                setTextColor(subColor)
                textSize = 12f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
            },
            lp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, 4)
        )
        errorPowerBtn = TextView(this).apply {
            text = "开机"
            setTextColor(Color.WHITE)
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = roundedBg(Color.parseColor("#34c759"), 16)
            setPadding(dp(28), dp(13), dp(28), dp(13))
            isClickable = true
            isFocusable = true
            setOnClickListener { wakeAndRetry() }
        }
        box.addView(
            errorPowerBtn,
            lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 8)
        )
        box.addView(
            TextView(this).apply {
                text = "按一下米家插座电源键，远程唤醒电脑"
                setTextColor(subColor)
                textSize = 11.5f
                gravity = Gravity.CENTER
            },
            lp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, 6)
        )

        errorDetail = TextView(this).apply {
            setTextColor(subColor)
            textSize = 13f
            gravity = Gravity.CENTER
            setLineSpacing(0f, 1.3f)
        }
        box.addView(
            errorDetail,
            lp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, 8)
        )
        errorInput = EditText(this).apply {
            hint = getString(R.string.error_addr_hint)
            setHintTextColor(hintColor)
            setTextColor(textColor)
            textSize = 15f
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_ACTION_GO
            background = roundedBg(Color.WHITE, 14)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_GO) {
                    connectFromInput()
                    true
                } else {
                    false
                }
            }
        }
        box.addView(
            errorInput,
            lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 20)
        )
        box.addView(
            TextView(this).apply {
                text = getString(R.string.error_tip)
                setTextColor(subColor)
                textSize = 13f
                gravity = Gravity.CENTER
                setLineSpacing(0f, 1.3f)
            },
            lp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, 14)
        )
        box.addView(
            TextView(this).apply {
                text = getString(R.string.btn_connect)
                setTextColor(Color.WHITE)
                textSize = 16f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                background = roundedBg(accentColor, 14)
                setPadding(dp(16), dp(14), dp(16), dp(14))
                isClickable = true
                isFocusable = true
                setOnClickListener { connectFromInput() }
            },
            lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 10)
        )
        box.addView(
            TextView(this).apply {
                text = getString(R.string.btn_auto)
                setTextColor(accentColor)
                textSize = 15f
                gravity = Gravity.CENTER
                setPadding(dp(16), dp(14), dp(16), dp(14))
                isClickable = true
                isFocusable = true
                setOnClickListener { startAutoDetect() }
            },
            lp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, 4)
        )

        errorView = ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(bgColor)
            visibility = View.GONE
            addView(
                box,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            )
        }
        root.addView(
            errorView,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )

        setContentView(root)
    }

    /** 记住电脑在线状态：网页「电源控制」用它决定红色「关机」/绿色「开机」。 */
    private fun setPcOnline(online: Boolean) {
        pcOnline = online
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().putBoolean(KEY_ONLINE, online).apply()
    }

    /** 关机指令发出后轮询服务，确认断开就把电源胶囊切成绿色「开机」。 */
    private fun waitForOffline() {
        Thread.sleep(2500L)
        for (i in 0 until 20) {
            if (destroyed) return
            if (!isReachable(DEFAULT_LAN) && !isReachable(DEFAULT_TAILSCALE)) {
                mainHandler.post {
                    if (!destroyed) showError(listOf(DEFAULT_LAN, DEFAULT_TAILSCALE).joinToString("\n"))
                }
                return
            }
            Thread.sleep(3000L)
        }
    }

    private fun showLoading() {
        errorView.visibility = View.GONE
        webView.visibility = View.INVISIBLE
        loadingView.visibility = View.VISIBLE
        swipe.isEnabled = false
        swipe.isRefreshing = false
    }

    private fun showWeb() {
        loadingView.visibility = View.GONE
        errorView.visibility = View.GONE
        webView.visibility = View.VISIBLE
        swipe.isEnabled = true
        swipe.isRefreshing = false
        setPcOnline(true)
    }

    private fun showError(tried: String) {
        errorDetail.text = getString(R.string.error_detail, tried)
        loadingView.visibility = View.GONE
        webView.visibility = View.INVISIBLE
        errorView.visibility = View.VISIBLE
        swipe.isEnabled = false
        swipe.isRefreshing = false
        setPcOnline(false)
    }

    /** 依次探测：已保存地址（如有）→ 局域网 → Tailscale；任一通则加载，全失败显示错误页。 */
    private fun startAutoDetect() {
        showLoading()
        val seq = ++probeSeq
        val saved = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getString(KEY_URL, null)
        val candidates = ArrayList<String>()
        if (!saved.isNullOrBlank()) candidates.add(saved.trim())
        if (!candidates.contains(DEFAULT_LAN)) candidates.add(DEFAULT_LAN)
        if (!candidates.contains(DEFAULT_TAILSCALE)) candidates.add(DEFAULT_TAILSCALE)

        Thread {
            var found: String? = null
            for (c in candidates) {
                if (probeSeq != seq || destroyed) return@Thread
                if (isReachable(c)) {
                    found = c
                    break
                }
            }
            val hit = found
            mainHandler.post {
                if (destroyed || probeSeq != seq) return@post
                if (hit != null) {
                    loadTarget(hit)
                } else {
                    showError(candidates.joinToString("\n"))
                }
            }
        }.start()
    }

    private fun isReachable(base: String): Boolean {
        var conn: HttpURLConnection? = null
        return try {
            val c = (URL(base).openConnection() as HttpURLConnection).apply {
                connectTimeout = PROBE_TIMEOUT_MS
                readTimeout = PROBE_TIMEOUT_MS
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

    /** 发魔术封包唤醒电脑，随后 30 秒内反复探测，通了自动进入页面。 */
    private fun wakeAndRetry() {
        showLoading()
        val seq = ++probeSeq
        Thread {
            val msg = wakeByBest()
            mainHandler.post {
                if (destroyed || probeSeq != seq) return@post
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            }
            for (i in 0 until WAKE_RETRY_TIMES) {
                if (destroyed || probeSeq != seq) return@Thread
                if (i > 0) Thread.sleep(WAKE_RETRY_MS)
                if (destroyed || probeSeq != seq) return@Thread
                for (c in listOf(DEFAULT_LAN, DEFAULT_TAILSCALE)) {
                    if (probeSeq != seq || destroyed) return@Thread
                    if (isReachable(c)) {
                        mainHandler.post {
                            if (destroyed || probeSeq != seq) return@post
                            loadTarget(c)
                        }
                        return@Thread
                    }
                }
            }
            mainHandler.post {
                if (destroyed || probeSeq != seq) return@post
                showError(listOf(DEFAULT_LAN, DEFAULT_TAILSCALE).joinToString("\n"))
            }
        }.start()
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

    private fun loadTarget(url: String) {
        pageError = false
        showLoading()
        webView.loadUrl(url)
    }

    private fun normalizeUrl(raw: String): String? {
        var s = raw.trim()
        if (s.isEmpty()) return null
        if (!s.startsWith("http://", ignoreCase = true) && !s.startsWith("https://", ignoreCase = true)) {
            s = "http://$s"
        }
        return try {
            val u = URL(s)
            if (u.host.isNullOrEmpty()) null else s.trimEnd('/')
        } catch (e: Exception) {
            null
        }
    }

    private fun connectFromInput() {
        val url = normalizeUrl(errorInput.text.toString())
        if (url == null) {
            Toast.makeText(this, R.string.error_bad_url, Toast.LENGTH_SHORT).show()
            return
        }
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().putString(KEY_URL, url).apply()
        hideKeyboard()
        loadTarget(url)
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(errorInput.windowToken, 0)
    }

    // ---------- JS 桥：保存截图 / 开机卡云控制 / 网络唤醒 ----------
    inner class WebBridge {
        /** 供网页调用（仅在本 App 内可用）：优先走米家开机卡，未绑定则在同一 WiFi 发魔术封包。 */
        @JavascriptInterface
        fun wakePc(): String {
            Thread {
                val msg = wakeByBest()
                mainHandler.post { Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show() }
            }.start()
            return "正在发送开机指令…"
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

        /** 网页发出关机指令后调用：轮询确认电脑离线，自动切到错误页的绿色「开机」。 */
        @JavascriptInterface
        fun notifyPowerOff(): String {
            Thread { waitForOffline() }.start()
            return "正在等待电脑关闭…"
        }

        /** 网页侧绿色「开机」按钮：走米家插座 / 开机卡并等待上线。 */
        @JavascriptInterface
        fun powerWake(): String {
            wakeAndRetry()
            return "正在唤醒电脑…"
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
            Thread {
                val msg = MiCloudBridge.power(this@MainActivity, on)
                mainHandler.post { Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show() }
            }.start()
            return if (on) "正在通过开机卡开机…" else "正在通过开机卡关机…"
        }

        @JavascriptInterface
        fun miCardRestart(): String {
            Thread {
                val msg = MiCloudBridge.restart(this@MainActivity)
                mainHandler.post { Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show() }
            }.start()
            return "正在通过开机卡重启…"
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
        if (errorView.visibility != View.VISIBLE && webView.visibility == View.VISIBLE && webView.canGoBack()) {
            webView.goBack()
        } else {
            super.onBackPressed()
        }
    }

    /** 返回键优先关闭截图全屏查看器/弹层，回到上层菜单，而不是直接退出App或回退页面 */
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (errorView.visibility != View.VISIBLE && webView.visibility == View.VISIBLE) {
            webView.evaluateJavascript(
                "(function(){try{return !!(window.__rbBack&&window.__rbBack());}catch(e){return false;}})()"
            ) { ret -> mainHandler.post { if (ret != "true") fallbackBack() } }
        } else {
            fallbackBack()
        }
    }

    override fun onResume() {
        super.onResume()
        webView.onResume()
    }

    override fun onPause() {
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
