package com.ruobilin.remote

import android.content.Context
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import org.json.JSONArray
import org.json.JSONObject

/**
 * 移动爱家（和家亲）智能插座直连客户端：手机 App 直接访问 andlink 云，不经过电脑。
 *
 * 凭据（hjq_token / api_key）由电脑端 /api/aijia-cred 自动下发并存入 App 私有 SharedPreferences，
 * 所以电脑关机后依然可以查询、开关移动插座；api_key 失效时用 hjq_token 自动换新 key。
 */
object AijiaBridge {

    private const val PREFS = "ruobilin_prefs"
    private const val KEY_CRED = "aijia_cred"
    private const val UA = "zhihuiguanjia/8.4.0 (iPhone; iOS 17.5.1; Scale/3.00);UniApp"
    private const val API_KEY_URL = "https://andlink.komect.com/espapi/cloud/json/loginByApp?cloudName=CMCC&keyType=0"
    private const val DEVICE_BASE = "https://andlink.komect.com/espapi/v3/cloud/json/family/devices"
    private val READING_KEYS = setOf("power", "volts", "current", "powerConsumption", "firmware", "softVersion", "ipAddress")

    /** 云端返回鉴权类错误（api_key / token 失效），可尝试用 hjq_token 换新 key。 */
    private class NeedAuth(message: String) : Exception(message)

    private class Plug(
        val id: String,
        val rawName: String,
        val connected: Boolean,
        val channels: List<JSONObject>,
        val readings: JSONObject
    )

    // ---------------- 凭据（App 私有目录） ----------------

    fun getCred(ctx: Context): JSONObject? {
        val s = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_CRED, null) ?: return null
        return try { JSONObject(s) } catch (e: Exception) { null }
    }

    private fun putCred(ctx: Context, cred: JSONObject) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_CRED, cred.toString()).apply()
    }

    fun clearCred(ctx: Context) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(KEY_CRED).apply()
    }

    /** 判断是否已同步过移动爱家登录（供网页决定是否走桥）。 */
    fun hasCred(ctx: Context): Boolean {
        val c = getCred(ctx) ?: return false
        return c.optString("api_key").isNotBlank() && c.optString("hjq_token").isNotBlank()
    }

    /**
     * 电脑端下发的凭据自动写入（api_key / hjq_token 齐全才生效）。
     * 返回 true 表示本地凭据有变化，需要通知网页刷新插座状态。
     */
    fun applyRemoteCred(ctx: Context, src: JSONObject): Boolean {
        val apiKey = clean(src.optString("api_key"))
        val token = clean(src.optString("hjq_token"))
        if (apiKey.isBlank() || token.isBlank()) return false
        val cur = getCred(ctx)
        if (cur != null && cur.optString("api_key") == apiKey && cur.optString("hjq_token") == token) return false
        putCred(ctx, JSONObject()
            .put("phone", clean(src.optString("phone")))
            .put("hjq_token", token)
            .put("api_key", apiKey))
        return true
    }

    private fun clean(s: String?): String {
        val t = (s ?: "").trim()
        return if (t == "null") "" else t
    }

    // ---------------- 对外：查询 / 开关（返回给网页的 JSON 字符串） ----------------

    /** 查询移动插座状态：{ok:true, plug:{...}} 或 {ok:false, needSync?:true, error:"..."}。 */
    @Synchronized
    fun refresh(ctx: Context): JSONObject {
        val cred = getCred(ctx)
        if (cred == null || !hasCred(ctx)) {
            return JSONObject().put("ok", false).put("needSync", true).put("error", "未同步移动爱家登录")
        }
        return try {
            val plug = withAuth(ctx, cred) { key -> locate(key) }
                ?: return JSONObject().put("ok", false).put("error", "账号下没有智能插座")
            JSONObject().put("ok", true).put("plug", viewOf(plug, null))
        } catch (e: NeedAuth) {
            JSONObject().put("ok", false).put("error", e.message ?: "移动爱家登录已过期")
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", friendly(e))
        }
    }

    /** 开关移动插座：{ok:true, plug:{...}} 或 {ok:false, error:"..."}。 */
    @Synchronized
    fun setPower(ctx: Context, on: Boolean): JSONObject {
        val cred = getCred(ctx)
        if (cred == null || !hasCred(ctx)) {
            return JSONObject().put("ok", false).put("needSync", true).put("error", "未同步移动爱家登录")
        }
        return try {
            val plug = withAuth(ctx, cred) { key -> toggle(key, on) }
                ?: return JSONObject().put("ok", false).put("error", "账号下没有智能插座")
            JSONObject().put("ok", true).put("plug", viewOf(plug, on))
        } catch (e: NeedAuth) {
            JSONObject().put("ok", false).put("error", e.message ?: "移动爱家登录已过期")
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", friendly(e))
        }
    }

    // ---------------- 云端调用 ----------------

    /** 先按当前 api_key 执行；鉴权失败则用 hjq_token 换新 key、存回并重试一次。 */
    private fun <T> withAuth(ctx: Context, cred: JSONObject, fn: (String) -> T): T {
        val key = cred.optString("api_key")
        return try {
            fn(key)
        } catch (e: NeedAuth) {
            val token = cred.optString("hjq_token")
            if (token.isBlank()) throw NeedAuth("移动爱家登录已过期：请让电脑在线后重新登录移动爱家")
            val newKey = try {
                loginByApp(token)
            } catch (e2: NeedAuth) {
                throw NeedAuth("移动爱家登录已过期：请在电脑在线时重新登录移动爱家，App 会自动同步")
            }
            cred.put("api_key", newKey)
            putCred(ctx, cred)
            fn(newKey)
        }
    }

    private fun loginByApp(hjqToken: String): String {
        val resp = callJson("GET", API_KEY_URL, mapOf("API_KEY" to "$hjqToken:010108:15"), null)
        val code = resp.opt("resultCode")?.toString()?.toIntOrNull() ?: -1
        if (code != 0) {
            val shown = resp.optString("resultCodeMessage").ifBlank {
                resp.optString("resultCodeDesc").ifBlank { "resultCode=$code" }
            }
            throw NeedAuth("移动爱家登录已过期（$shown）")
        }
        val key = resp.optString("key").ifBlank { resp.optJSONObject("data")?.optString("key") ?: "" }
        if (key.isBlank()) throw IllegalStateException("loginByApp 未返回 key")
        return key
    }

    /** 找到第一个带插孔通道的插座，并读出通道与读数。 */
    private fun locate(apiKey: String): Plug? {
        val list = callJson("GET", DEVICE_BASE + "/list", mapOf("API_KEY" to apiKey), null)
        checkResult(list, "设备列表")
        val arr = findDeviceArray(list)
        for (i in 0 until arr.length()) {
            val d = arr.optJSONObject(i) ?: continue
            val id = firstNonEmpty(d, "id", "deviceId")
            if (id.isEmpty()) continue
            val detail = try { detailRaw(apiKey, id) } catch (e: NeedAuth) { throw e } catch (e: Exception) { continue }
            val parsed = parseDetail(detail)
            val channels = parsed.first
            if (channels.isEmpty()) continue
            val rawName = firstNonEmpty(detail, "desc", "name", "deviceDesc", "deviceName", "title")
                .ifBlank { firstNonEmpty(d, "desc", "name").ifBlank { "智能插座" } }
            return Plug(id, rawName, connectedOf(detail, d), channels, parsed.second)
        }
        return null
    }

    /** 开关并回读一次详情（刷新功率读数）。 */
    private fun toggle(apiKey: String, on: Boolean): Plug? {
        val plug = locate(apiKey) ?: return null
        val ch = plug.channels[0]
        val param = JSONObject().put("name", ch.optString("name", "outletStatus"))
        // index 0 云端会返回成功但设备不执行，仅多插孔 index>0 时才发送
        val idx = ch.optInt("index", 0)
        if (idx > 0) param.put("index", idx)
        // content 必须是字符串 "1"/"0"
        param.put("content", if (on) "1" else "0")
        val body = JSONObject()
            .put("deviceId", plug.id)
            .put("parameters", JSONObject().put("param", JSONArray().put(param)))
        val resp = callJson("POST", DEVICE_BASE + "/parameters/control", mapOf("API_KEY" to apiKey), body.toString())
        checkResult(resp, "控制")
        // 回读详情刷新功率；失败不影响开关结果
        return try {
            val detail = detailRaw(apiKey, plug.id)
            val parsed = parseDetail(detail)
            val channels = if (parsed.first.isNotEmpty()) parsed.first else plug.channels
            Plug(plug.id, plug.rawName, connectedOf(detail, JSONObject()), channels, parsed.second)
        } catch (e: NeedAuth) {
            throw e
        } catch (e: Exception) {
            plug
        }
    }

    private fun detailRaw(apiKey: String, deviceId: String): JSONObject {
        val url = DEVICE_BASE + "/detail/get?checkConnected=true&deviceId=" + URLEncoder.encode(deviceId, "UTF-8")
        val resp = callJson("GET", url, mapOf("API_KEY" to apiKey), null)
        checkResult(resp, "设备详情")
        return resp.optJSONObject("device") ?: resp
    }

    private fun findDeviceArray(resp: JSONObject): JSONArray {
        for (k in listOf("devices", "deviceList", "list")) {
            resp.optJSONArray(k)?.let { return it }
        }
        val data = resp.optJSONObject("data")
        if (data != null) {
            for (k in listOf("devices", "deviceList", "list")) {
                data.optJSONArray(k)?.let { return it }
            }
        }
        return JSONArray()
    }

    private fun checkResult(obj: JSONObject, tag: String) {
        val code = obj.opt("resultCode")?.toString()?.toIntOrNull() ?: -1
        if (code == 0) return
        val desc = obj.optString("resultCodeDesc")
        val msg = obj.optString("resultCodeMessage")
        val shown = msg.ifBlank { desc.ifBlank { "resultCode=$code" } }
        val both = (desc + " " + msg).lowercase()
        if (code == 2 || code == 401 || code == 403 || both.contains("api_key") || both.contains("token")
            || both.contains("认证") || both.contains("鉴权") || both.contains("过期")
        ) throw NeedAuth("$tag: $shown")
        throw IllegalStateException("$tag: $shown")
    }

    // ---------------- 数据整理（与电脑端 aijia_server.py 规则一致） ----------------

    private fun firstNonEmpty(o: JSONObject, vararg keys: String): String {
        for (k in keys) {
            val v = o.opt(k)
            if (v != null && v != JSONObject.NULL) {
                val s = v.toString()
                if (s.isNotEmpty() && s != "null") return s
            }
        }
        return ""
    }

    private fun parseOn(v: String): Boolean =
        v.trim().lowercase() in setOf("1", "true", "on", "open")

    private fun parseDetail(detail: JSONObject): Pair<List<JSONObject>, JSONObject> {
        val outlets = ArrayList<JSONObject>()
        var powerSwitch: JSONObject? = null
        val readings = JSONObject()
        val params = detail.optJSONArray("parameters")
        if (params != null) {
            for (i in 0 until params.length()) {
                val p = params.optJSONObject(i) ?: continue
                val pname = p.optString("name")
                val value = p.opt("value")?.toString() ?: ""
                var index = p.opt("index")?.toString()?.toIntOrNull() ?: -1
                when {
                    pname == "outletStatus" -> {
                        if (index < 0) index = outlets.size
                        outlets.add(JSONObject().put("name", pname).put("index", index).put("on", parseOn(value)))
                    }
                    pname == "powerSwitch" -> {
                        val cur = powerSwitch
                        powerSwitch = if (cur == null) {
                            JSONObject().put("name", pname).put("index", index).put("on", parseOn(value))
                        } else {
                            cur.put("on", parseOn(value))
                        }
                    }
                    READING_KEYS.contains(pname) -> readings.put(pname, value)
                }
            }
        }
        val ps = powerSwitch
        val channels: List<JSONObject> = when {
            outlets.isNotEmpty() -> outlets.sortedBy { it.optInt("index", 0) }
            ps != null -> listOf(ps)
            else -> emptyList()
        }
        return channels to readings
    }

    private fun connectedOf(detail: JSONObject, fallback: JSONObject): Boolean {
        for (src in listOf(detail, fallback)) {
            for (k in listOf("connected", "online", "isOnline")) {
                if (src.has(k) && src.opt(k) != JSONObject.NULL) return src.optBoolean(k, true)
            }
        }
        return true
    }

    private fun viewOf(plug: Plug, overrideOn: Boolean?): JSONObject {
        val ch = plug.channels[0]
        return JSONObject()
            .put("name", "移动插座")
            .put("raw_name", plug.rawName)
            .put("id", plug.id)
            .put("on", overrideOn ?: ch.optBoolean("on"))
            .put("connected", plug.connected)
            .put("channel", ch.optString("name", "outletStatus"))
            .put("index", ch.optInt("index", 0))
            .put("power", plug.readings.optString("power", ""))
            // 云端累计电量表（kWh）：电脑关机时网页用它继续累计用电度数
            .put("kwh", plug.readings.optString("powerConsumption", ""))
    }

    // ---------------- HTTP ----------------

    private fun callJson(method: String, url: String, headers: Map<String, String>, body: String?): JSONObject {
        var conn: HttpURLConnection? = null
        try {
            val c = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = 10000
                readTimeout = 15000
                useCaches = false
                // 不手动设 Accept-Encoding，交给系统自动处理 gzip
                setRequestProperty("User-Agent", UA)
                setRequestProperty("Accept", "*/*")
                setRequestProperty("Accept-Language", "zh-Hans_US")
                for ((k, v) in headers) setRequestProperty(k, v)
            }
            conn = c
            if (body != null) {
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val code = c.responseCode
            val stream = if (code in 200..299) c.inputStream else c.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            val t = text.trim()
            if (t.isEmpty()) throw IllegalStateException("服务端返回空响应")
            if (t[0] != '{' && t[0] != '[') throw IllegalStateException("服务端返回非 JSON（${t.take(60)}）")
            return JSONObject(t)
        } catch (e: NeedAuth) {
            throw e
        } catch (e: IllegalStateException) {
            throw e
        } catch (e: Exception) {
            throw IllegalStateException("网络请求失败：" + (e.message ?: e.javaClass.simpleName))
        } finally {
            conn?.disconnect()
        }
    }

    private fun friendly(e: Exception): String {
        val m = e.message ?: ""
        return if (m.startsWith("网络请求失败")) "网络连接失败，请检查手机网络" else m.ifBlank { "操作失败" }
    }
}
