package com.ruobilin.remote

import android.content.Context
import java.math.BigInteger
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.zip.GZIPInputStream
import org.json.JSONArray
import org.json.JSONObject
import kotlin.experimental.xor

/**
 * 直连小米云 api.io.mi.com 的 ENCRYPT-RC4 签名客户端。
 * 只用于按一次米家 Mesh PCIe 开机卡（模拟机箱电源键），凭据保存在 App 私有 SharedPreferences。
 */
object MiCloudBridge {

    private const val BASE = "https://api.io.mi.com/app"
    private const val PREFS = "ruobilin_prefs"
    private const val KEY_MI = "mi_card_config"
    private const val COOLDOWN_MS = 8000L

    @Volatile
    private var lastPowerAt = 0L

    /** 支持粘贴 Base64 配置码，也兼容直接粘贴 JSON；解析后只存入 App 私有 SharedPreferences。 */
    fun saveConfig(ctx: Context, raw: String): String {
        return try {
            val trimmed = raw.trim().replace(Regex("\\s+"), "")
            val json = if (trimmed.startsWith("{")) {
                trimmed
            } else {
                String(Base64.getDecoder().decode(trimmed), Charsets.UTF_8)
            }
            val o = JSONObject(json)
            for (k in listOf("userId", "ssecurity", "serviceToken", "did")) {
                if (o.optString(k).isBlank()) return "配置缺少 $k"
            }
            if (!o.has("siid")) o.put("siid", 2)
            if (!o.has("piid")) o.put("piid", 1)
            if (!o.has("statusPiid")) o.put("statusPiid", o.getInt("piid"))
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_MI, o.toString()).apply()
            "已绑定米家开机卡（${o.optString("did")}），开关机与唤醒将走开机卡"
        } catch (e: Exception) {
            "配置格式有误：" + (e.message ?: "")
        }
    }

    fun clearConfig(ctx: Context) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(KEY_MI).apply()
    }

    /**
     * 开机卡自配置：用电脑端下发的凭据自动写入（userId / ssecurity / serviceToken / did 齐全才生效）。
     * 返回 true 表示本地配置有变化（需要刷新网页绑定状态）。
     */
    fun applyRemoteConfig(ctx: Context, src: JSONObject): Boolean {
        val o = JSONObject(src.toString())
        for (k in listOf("userId", "ssecurity", "serviceToken", "did")) {
            if (o.optString(k).isBlank()) return false
        }
        if (!o.has("siid")) o.put("siid", 2)
        if (!o.has("piid")) o.put("piid", 1)
        if (!o.has("statusPiid")) o.put("statusPiid", o.optInt("piid", 1))
        val cur = getConfig(ctx)
        val same = cur != null &&
            cur.optString("userId") == o.optString("userId") &&
            cur.optString("ssecurity") == o.optString("ssecurity") &&
            cur.optString("serviceToken") == o.optString("serviceToken") &&
            cur.optString("did") == o.optString("did")
        if (same) return false
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_MI, o.toString()).apply()
        return true
    }

    fun getConfig(ctx: Context): JSONObject? {
        val s = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_MI, null) ?: return null
        return try { JSONObject(s) } catch (e: Exception) { null }
    }

    private fun sha1(s: String): String {
        val d = MessageDigest.getInstance("SHA-1").digest(s.toByteArray(Charsets.UTF_8))
        return Base64.getEncoder().encodeToString(d)
    }

    private fun genNonce(): String {
        val rnd = ByteArray(8)
        SecureRandom().nextBytes(rnd)
        val minutes = System.currentTimeMillis() / 60000L
        var m = BigInteger.valueOf(minutes).toByteArray()
        // BigInteger 可能带一个前导 0 符号字节，去掉它
        if (m.size > 1 && m[0] == 0.toByte()) m = m.copyOfRange(1, m.size)
        return Base64.getEncoder().encodeToString(rnd + m)
    }

    /** RC4，按米家协议丢弃前 1024 字节密钥流。 */
    private fun rc4(key: ByteArray, data: ByteArray, drop: Int = 1024): ByteArray {
        val s = IntArray(256) { it }
        var j = 0
        for (i in 0 until 256) {
            j = (j + s[i] + (key[i % key.size].toInt() and 0xFF)) and 0xFF
            val t = s[i]; s[i] = s[j]; s[j] = t
        }
        var i = 0
        j = 0
        repeat(drop) {
            i = (i + 1) and 0xFF
            j = (j + s[i]) and 0xFF
            val t = s[i]; s[i] = s[j]; s[j] = t
        }
        val out = ByteArray(data.size)
        for (n in data.indices) {
            i = (i + 1) and 0xFF
            j = (j + s[i]) and 0xFF
            val t = s[i]; s[i] = s[j]; s[j] = t
            out[n] = data[n] xor s[(s[i] + s[j]) and 0xFF].toByte()
        }
        return out
    }

    private fun sign(uri: String, signedNonce: String, params: LinkedHashMap<String, String>): String {
        val sb = StringBuilder("POST").append('&').append(uri)
        for ((k, v) in params) sb.append('&').append(k).append('=').append(v)
        sb.append('&').append(signedNonce)
        return sha1(sb.toString())
    }

    private fun request(ctx: Context, uri: String, dataObj: JSONObject): JSONObject {
        val cfg = getConfig(ctx) ?: throw IllegalStateException("尚未配置开机卡")
        val nonce = genNonce()
        val dec = Base64.getDecoder()
        val enc = Base64.getEncoder()
        val signedNonce = enc.encodeToString(
            MessageDigest.getInstance("SHA-256").run {
                update(dec.decode(cfg.getString("ssecurity")))
                update(dec.decode(nonce))
                digest()
            }
        )
        val params = linkedMapOf<String, String>()
        params["data"] = dataObj.toString().replace(" ", "")
        params["rc4_hash__"] = sign(uri, signedNonce, params)
        val key = dec.decode(signedNonce)
        for (k in listOf("data", "rc4_hash__")) {
            params[k] = enc.encodeToString(rc4(key, params[k]!!.toByteArray(Charsets.UTF_8)))
        }
        params["signature"] = sign(uri, signedNonce, params)
        params["ssecurity"] = cfg.getString("ssecurity")
        params["_nonce"] = nonce

        val body = params.entries.joinToString("&") { (k, v) ->
            "$k=${java.net.URLEncoder.encode(v, "UTF-8")}"
        }.toByteArray(Charsets.UTF_8)

        val conn = URL(BASE + uri).openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.connectTimeout = 12000
        conn.readTimeout = 15000
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
        conn.setRequestProperty("Accept-Encoding", "identity")
        conn.setRequestProperty("miot-accept-encoding", "GZIP")
        conn.setRequestProperty("miot-encrypt-algorithm", "ENCRYPT-RC4")
        conn.setRequestProperty("x-xiaomi-protocal-flag-cli", "PROTOCAL-HTTP2")
        conn.setRequestProperty(
            "User-Agent",
            cfg.optString("ua").ifBlank { "Android-15-11.0.701-Xiaomi-23046RP50C-OS2.0.212.0.VMYCNXM-CN-SmartHome" }
        )
        val uid = cfg.getString("userId")
        val cUid = cfg.optString("cUserId").ifBlank { uid }
        val st = cfg.getString("serviceToken")
        var cookie = "cUserId=$cUid; serviceToken=$st; yetAnotherServiceToken=$st; userId=$uid; locale=zh_CN;"
        val did = cfg.optString("deviceId")
        if (did.isNotBlank()) cookie += " PassportDeviceId=$did;"
        conn.setRequestProperty("Cookie", cookie)

        try {
            conn.outputStream.use { it.write(body) }
            val raw = conn.inputStream.use { it.readBytes() }
            val text = String(raw, Charsets.UTF_8)
            if (text.trimStart().startsWith("{")) return JSONObject(text)
            val plain = rc4(key, dec.decode(text.trim()))
            val jsonText = try {
                if (plain.size >= 2 && plain[0] == 0x1f.toByte() && plain[1] == 0x8b.toByte()) {
                    GZIPInputStream(java.io.ByteArrayInputStream(plain)).use { it.readBytes() }
                        .toString(Charsets.UTF_8)
                } else plain.toString(Charsets.UTF_8)
            } catch (e: Exception) {
                plain.toString(Charsets.UTF_8)
            }
            return JSONObject(jsonText)
        } finally {
            conn.disconnect()
        }
    }

    /** 按一下开机卡电源键：on=true 开机，on=false 关机；内置 8 秒防连按。 */
    @Synchronized
    fun power(ctx: Context, on: Boolean): String {
        val cfg = getConfig(ctx) ?: return "尚未配置米家开机卡，请先在设置中导入"
        val now = System.currentTimeMillis()
        if (now - lastPowerAt < COOLDOWN_MS) return "操作太频繁，请等几秒再按"
        lastPowerAt = now
        return try {
            val params = JSONArray().put(
                JSONObject()
                    .put("did", cfg.getString("did"))
                    .put("siid", cfg.optInt("siid", 2))
                    .put("piid", cfg.optInt("piid", 1))
                    .put("value", on)
            )
            val res = request(ctx, "/miotspec/prop/set", JSONObject().put("params", params))
            if (res.optInt("code", -1) != 0) {
                lastPowerAt = 0L
                return "开机卡指令失败（code=${res.optInt("code")} ${res.optString("message")}）"
            }
            // 实测 result.code（如 1）并不代表指令未生效：开机卡点一下即可稳定开关机，
            // 因此不再据此判定「未响应」，请求成功即视为已发出，结果由电脑上线/离线的自动探测确认。
            if (on) "已通过米家开机卡发出开机指令，正在等电脑上线…"
            else "已通过米家开机卡发出关机指令"
        } catch (e: Exception) {
            lastPowerAt = 0L
            "开机卡控制失败：" + (e.message ?: "")
        }
    }

    /** 重启：按一下电源键关机，等 8 秒（越过防连按并让系统走完关机）再按一下开机。 */
    @Synchronized
    fun restart(ctx: Context): String {
        if (getConfig(ctx) == null) return "尚未配置米家开机卡，请先在「设备」页绑定"
        val off = power(ctx, false)
        if (off.contains("失败") || off.contains("频繁") || off.contains("尚未")) return off
        try { Thread.sleep(8500L) } catch (_: InterruptedException) { return "重启已中断" }
        val on = power(ctx, true)
        return if (on.contains("失败")) "已关机，但开机指令失败：$on"
        else "已通过米家开机卡发出重启指令（关机后重新开机）"
    }

    /** 读取开机卡当前状态（云端缓存）。 */
    fun status(ctx: Context): JSONObject? {
        if (getConfig(ctx) == null) return null
        return try {
            val cfg = getConfig(ctx)!!
            val params = JSONArray().put(
                JSONObject()
                    .put("did", cfg.getString("did"))
                    .put("siid", cfg.optInt("siid", 2))
                    .put("piid", cfg.optInt("statusPiid", cfg.optInt("piid", 1)))
            )
            val res = request(ctx, "/miotspec/prop/get", JSONObject().put("params", params))
            res.optJSONArray("result")?.optJSONObject(0)
        } catch (e: Exception) {
            null
        }
    }
}
