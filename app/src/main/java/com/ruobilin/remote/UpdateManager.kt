package com.ruobilin.remote

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject

/**
 * App 自更新：向电脑端 /api/app-update 查询 GitHub 最新正式 Release（电脑代理，手机免翻墙），
 * 后台经 /api/app-download 下载 APK 到 cacheDir/updates/，校验包名与版本号后用系统安装器安装。
 */
object UpdateManager {
    private const val PREFS = "ruobilin_prefs"
    private const val KEY_LAST_CHECK = "update_last_check"
    private const val CHECK_INTERVAL_MS = 30 * 60 * 1000L

    /** 正在检查/下载中，避免重复触发。 */
    @Volatile
    private var busy = false

    /** 已下载的安装包：等用户从「允许安装未知应用」授权页返回后自动继续安装。 */
    @Volatile
    private var pendingApk: File? = null

    /** 当前安装包版本名，如 2.1 */
    fun currentVersion(ctx: Context): String = try {
        val info = if (Build.VERSION.SDK_INT >= 33)
            ctx.packageManager.getPackageInfo(ctx.packageName, android.content.pm.PackageManager.PackageInfoFlags.of(0))
        else @Suppress("DEPRECATION") ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        info.versionName ?: ""
    } catch (e: Exception) {
        ""
    }

    /** 版本号比较：按点分段逐段比数字（2.10 > 2.9）。 */
    fun newer(remote: String, local: String): Boolean {
        val a = remote.trim().removePrefix("v").removePrefix("V").split(".", "-").map { it.toIntOrNull() ?: 0 }
        val b = local.trim().removePrefix("v").removePrefix("V").split(".", "-").map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    /**
     * 检查更新。manual=false：静默检查（30 分钟限频），有新版自动下载并弹窗提示安装；
     * manual=true：页面上点版本号触发，给出明确结果提示。
     */
    fun check(activity: Activity, base: String, token: String, manual: Boolean) {
        if (base.isBlank()) {
            if (manual) toast(activity, "电脑离线，开机后再检查更新")
            return
        }
        if (busy) {
            if (manual) toast(activity, "正在检查更新，请稍候…")
            return
        }
        val prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (!manual && now - prefs.getLong(KEY_LAST_CHECK, 0L) < CHECK_INTERVAL_MS) return
        busy = true
        if (manual) toast(activity, "正在检查更新…")
        Thread { runCheck(activity, base, token, manual, prefs, now) }.start()
    }

    /** 后台检查 + 下载线程体（独立函数以便使用普通 return）。 */
    private fun runCheck(activity: Activity, base: String, token: String, manual: Boolean,
                         prefs: android.content.SharedPreferences, now: Long) {
        val appCtx = activity.applicationContext
        var info: JSONObject? = null
        try {
            val conn = URL("$base/api/app-update").openConnection() as HttpURLConnection
            conn.connectTimeout = 5000
            conn.readTimeout = 8000
            conn.setRequestProperty("X-RB-Token", token)
            if (conn.responseCode == 200) {
                val j = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
                if (j.optBoolean("ok")) info = j
            }
            conn.disconnect()
        } catch (e: Exception) {
        }
        prefs.edit().putLong(KEY_LAST_CHECK, now).apply()
        val cur = currentVersion(appCtx)
        val data: JSONObject? = info
        val remote = data?.optString("version")?.trim().orEmpty()
        if (data == null || remote.isBlank()) {
            busy = false
            if (manual) activity.runOnUiThread { toast(activity, "检查更新失败，请稍后再试") }
            return
        }
        if (!newer(remote, cur)) {
            busy = false
            if (manual) activity.runOnUiThread { toast(activity, "已是最新版本 v$cur") }
            return
        }
        val apk = File(File(appCtx.cacheDir, "updates"), "ruobilin-v$remote.apk")
        val expect = data.optLong("size", 0L)
        if (apk.exists() && apk.length() > 0L && (expect <= 0L || apk.length() == expect)) {
            busy = false
            activity.runOnUiThread { if (!activity.isFinishing) askInstall(activity, apk, remote) }
            return
        }
        if (manual) activity.runOnUiThread { toast(activity, "发现新版本 v$remote，正在下载…") }
        val dl = data.optString("download").ifBlank { "/api/app-download?tag=v$remote" }
        var lastErr = "未知错误"
        var saved = false
        for (attempt in 1..2) {
            try {
                downloadApk(base + dl, token, apk)
                saved = true
                break
            } catch (e: Exception) {
                lastErr = e.message ?: "未知错误"
                if (attempt < 2) {
                    try { Thread.sleep(1200L) } catch (ie: InterruptedException) { break }
                }
            }
        }
        if (!saved) {
            busy = false
            activity.runOnUiThread { if (manual) toast(activity, "下载新版本失败：" + lastErr) }
            return
        }
        try {
            // 校验：确实是本 App 的安装包，且版本确实比当前新
            @Suppress("DEPRECATION")
            val pi = appCtx.packageManager.getPackageArchiveInfo(apk.absolutePath, 0)
            val okPkg = pi != null && pi.packageName == appCtx.packageName
            val okVer = pi != null && newer(pi.versionName ?: "", cur)
            if (!okPkg || !okVer) {
                apk.delete()
                throw IllegalStateException("安装包校验未通过")
            }
            busy = false
            activity.runOnUiThread {
                if (!activity.isFinishing) askInstall(activity, apk, remote)
            }
        } catch (e: Exception) {
            busy = false
            activity.runOnUiThread { if (manual) toast(activity, "下载新版本失败：" + (e.message ?: "")) }
        }
    }

    /** 下载安装包到 apk 路径：先写 .part 再改名；非 200 时读服务端返回的 error 文案便于定位。 */
    private fun downloadApk(url: String, token: String, apk: File) {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 8000
            c.readTimeout = 60000
            c.setRequestProperty("X-RB-Token", token)
            if (c.responseCode != 200) throw IllegalStateException(readHttpError(c))
            apk.parentFile?.mkdirs()
            val tmp = File(apk.parentFile, apk.name + ".part")
            c.inputStream.use { input -> FileOutputStream(tmp).use { out -> input.copyTo(out) } }
            if (tmp.length() <= 0L) {
                tmp.delete()
                throw IllegalStateException("安装包为空")
            }
            if (apk.exists()) apk.delete()
            if (!tmp.renameTo(apk)) throw IllegalStateException("保存安装包失败")
        } finally {
            c.disconnect()
        }
    }

    /** 读取失败响应里的 error 描述（服务端 JSON），读不到则退回 HTTP 状态码。 */
    private fun readHttpError(c: HttpURLConnection): String {
        val code = c.responseCode
        val text = try {
            c.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
        } catch (e: Exception) {
            ""
        }
        val msg = try {
            if (text.isNotBlank()) JSONObject(text).optString("error").trim() else ""
        } catch (e: Exception) {
            ""
        }
        return if (msg.isNotEmpty()) msg else "HTTP $code"
    }

    private fun askInstall(activity: Activity, apk: File, remote: String) {
        AlertDialog.Builder(activity)
            .setTitle("发现新版本 v$remote")
            .setMessage("新版本已下载完成（当前 v${currentVersion(activity)}），是否立即安装？")
            .setPositiveButton("立即安装") { _, _ -> install(activity, apk) }
            .setNegativeButton("稍后", null)
            .show()
    }

    /** 调起系统安装器；没有「安装未知应用」权限时先去授权页，返回后由 [retryPending] 自动继续。 */
    fun install(activity: Activity, apk: File) {
        if (Build.VERSION.SDK_INT >= 26 && !activity.packageManager.canRequestPackageInstalls()) {
            pendingApk = apk
            toast(activity, "请打开「允许安装未知应用」，返回后自动继续安装")
            try {
                activity.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + activity.packageName)))
            } catch (e: Exception) {
            }
            return
        }
        try {
            val uri = FileProvider.getUriForFile(activity, activity.packageName + ".fileprovider", apk)
            val it = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activity.startActivity(it)
        } catch (e: Exception) {
            toast(activity, "调起安装失败：" + (e.message ?: ""))
        }
    }

    /** 从系统授权页回到 App 时调用：授权已开启就继续安装已下载的安装包。 */
    fun retryPending(activity: Activity) {
        val apk = pendingApk ?: return
        if (apk.exists() && Build.VERSION.SDK_INT >= 26 && activity.packageManager.canRequestPackageInstalls()) {
            pendingApk = null
            install(activity, apk)
        }
    }

    private fun toast(ctx: Context, msg: String) {
        Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()
    }
}
