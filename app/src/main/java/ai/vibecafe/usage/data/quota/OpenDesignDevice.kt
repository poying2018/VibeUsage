package ai.vibecafe.usage.data.quota

import ai.vibecafe.usage.BuildConfig
import ai.vibecafe.usage.data.quota.ExtraQuotaApi.QuotaException
import ai.vibecafe.usage.data.quota.ExtraQuotaApi.gson
import com.google.gson.JsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody

// ─── OpenDesign Go 浏览器授权（Vela CLI 同款设备码流程）───
//
// 实测自官方 Vela CLI 0.1.11 的登录请求（本地 stub 抓包）：
//   POST https://amr-api.open-design.ai/api/v1/cli/device-authorizations
//        {"capabilities":{"completionReceipt":true},"cliVersion":"...","host":"...","profile":"prod"}
//   → 201 {
//       "deviceId":"...", "userCode":"ABC123", "deviceSecret":"...",
//       "activationUrl":"https://open-design.ai/cloud/cli/activate?deviceId=...&userCode=...",
//       "expiresAt":"...Z", "pollIntervalSeconds":2, "status":"pending"
//     }
//   轮询（每 2 秒）：
//   POST /api/v1/cli/device-authorizations/{deviceId}/token
//        {"claimRegistrationInvite":true,"deviceSecret":"..."}
//   → pending 时 controlKey 为 null；用户在浏览器确认后返回 controlKey / runtimeKey / user。
//   取消：POST /api/v1/cli/device-authorizations/{deviceId}/cancel {"deviceSecret":"..."}
//
// 只把 controlKey 存进既有的 opendesign_key 槽位，用 [PREFIX] 前缀与手工粘贴的
// API Key 区分；两条通道的额度查询完全共用 OpenDesign.fetchUsage。
object OpenDesignDevice {

    /**
     * 轮询期间的传输层抖动（超时 / 连接重置）。
     * ViewModel 只把这个异常当作「本轮跳过」继续等；其它异常都是终止性的，
     * 不能继续空转到 15 分钟超时。
     */
    class PollTransientException(cause: Throwable) : Exception(cause.message, cause)

    const val PREFIX = "od_console:"

    private const val API = "https://amr-api.open-design.ai/api/v1"
    private const val PROFILE = "prod"
    private const val UA = "VibeUsage/" + BuildConfig.VERSION_NAME

    private val JSON_TYPE = "application/json; charset=utf-8".toMediaType()

    /** 设备码发起结果。 */
    data class DeviceCode(
        val deviceId: String,
        val userCode: String,
        val deviceSecret: String,
        val activationUrl: String,
        val expiresAtMs: Long,
        val intervalSec: Int
    )

    /** 浏览器确认后拿到的凭据。 */
    data class Token(
        val controlKey: String,
        val runtimeKey: String? = null,
        val controlKeyId: String? = null,
        val userId: String? = null,
        val linkUrl: String? = null,
        val apiUrl: String? = null,
        val profile: String? = null,
        val userEmail: String? = null
    )

    fun isLoginCred(cred: String): Boolean = cred.trim().startsWith(PREFIX)

    /** 发起设备码授权（在 IO 线程调用）。 */
    fun startDeviceCode(): DeviceCode {
        val caps = JsonObject().apply { addProperty("completionReceipt", true) }
        val body = JsonObject().apply {
            add("capabilities", caps)
            addProperty("cliVersion", BuildConfig.VERSION_NAME)
            addProperty("host", android.os.Build.MODEL?.takeIf { it.isNotBlank() } ?: "VibeUsage")
            addProperty("profile", PROFILE)
        }
        val resp = try {
            QuotaHttp.post(
                "$API/cli/device-authorizations",
                body.toString().toRequestBody(JSON_TYPE),
                bearer = null,
                proxyFirst = false,
                ua = UA
            )
        } catch (e: QuotaException) {
            throw QuotaException(e.code, "发起 OpenDesign 授权失败：${e.message}")
        }
        val obj = gson.fromJson(resp, JsonObject::class.java)
            ?: throw QuotaException(0, "OpenDesign 授权接口返回空响应")
        return parseDeviceCode(obj)
            ?: throw QuotaException(0, "OpenDesign 授权接口未返回完整的设备码数据")
    }

    /** 纯函数，便于单测锁定字段口径。 */
    internal fun parseDeviceCode(obj: JsonObject?): DeviceCode? {
        if (obj == null) return null
        val deviceId = jstr(obj, "deviceId")?.takeIf { it.isNotBlank() } ?: return null
        val userCode = jstr(obj, "userCode")?.takeIf { it.isNotBlank() } ?: return null
        val secret = jstr(obj, "deviceSecret")?.takeIf { it.isNotBlank() } ?: return null
        val activation = jstr(obj, "activationUrl")?.takeIf { it.isNotBlank() }
            ?: "https://open-design.ai/cloud/cli/activate?deviceId=${OAuthFlow.enc(deviceId)}" +
                "&userCode=${OAuthFlow.enc(userCode)}"
        val expiresAt = jstr(obj, "expiresAt")?.let(::parseIsoMillis)
            ?: (System.currentTimeMillis() + 15 * 60_000L)
        val interval = (jnum(obj, "pollIntervalSeconds") ?: 2.0).toInt().coerceIn(2, 10)
        return DeviceCode(deviceId, userCode, secret, activation, expiresAt, interval)
    }

    /**
     * 轮询一次。null = 用户还没在浏览器确认；非 pending 的终止状态直接抛，
     * 避免 ViewModel 把「已拒绝 / 已过期」当网络抖动空转到超时。
     */
    fun pollToken(dc: DeviceCode): Token? {
        val body = JsonObject().apply {
            addProperty("claimRegistrationInvite", true)
            addProperty("deviceSecret", dc.deviceSecret)
        }
        val url = "$API/cli/device-authorizations/${OAuthFlow.enc(dc.deviceId)}/token"
        val resp = try {
            QuotaHttp.post(url, body.toString().toRequestBody(JSON_TYPE), null, false, UA)
        } catch (e: QuotaException) {
            // 4xx 是服务端明确拒绝（设备码无效 / 已消费 / 授权被撤销），
            // 继续轮询只会让界面一直停在“等待浏览器授权…”。
            // 5xx 与网络错误才是可重试抖动。
            if (isTerminalPollError(e.code)) {
                val msg = e.message ?: "HTTP ${e.code}"
                throw QuotaException(e.code, terminalPollMessage(e.code, msg))
            }
            throw e
        } catch (e: java.io.IOException) {
            // 官方插件的轮询遇到传输层抖动会继续等；这里保持同一语义，
            // 否则用户刚在浏览器点完“批准”时的一次断连会让整个授权终止。
            throw PollTransientException(e)
        }
        val obj = gson.fromJson(resp, JsonObject::class.java)
            ?: throw QuotaException(0, "OpenDesign 授权轮询返回空响应")
        val status = jstr(obj, "status")
        val controlKey = jstr(obj, "controlKey") ?: jstr(obj, "control_key")
        val runtimeKey = jstr(obj, "runtimeKey") ?: jstr(obj, "runtime_key")
        // 官方插件要求 controlKey + runtimeKey 同时存在；我们把 controlKey 当主凭据，
        // 但确认后只给 runtimeKey 的异常响应也要能认出来，而不是误报“未返回有效凭据”。
        if (controlKey.isNullOrBlank()) {
            when (status) {
                "pending" -> return null
                "canceled" -> throw QuotaException(0, "已取消 OpenDesign 授权")
                "expired" -> throw QuotaException(0, "OpenDesign 授权码已过期，请重新发起")
                "consumed" -> throw QuotaException(0, "该 OpenDesign 授权已被使用，请重新发起")
                "denied", "rejected", "cancelled" ->
                    throw QuotaException(0, "已在浏览器拒绝 OpenDesign 授权")
                "approved" -> {
                    throw QuotaException(
                        0,
                        "OpenDesign 已确认授权，但服务端未返回 controlKey；请重新发起授权"
                    )
                }
                else -> {
                    if (!runtimeKey.isNullOrBlank()) {
                        throw QuotaException(
                            0,
                            "OpenDesign 授权已确认，但只返回了 runtimeKey，未返回 controlKey；请重新发起授权"
                        )
                    }
                    // 授权确认了但服务端没按预期下发凭据：把字段名带出来，
                    // 让用户/维护者能看出是「字段变了」而不是干等超时。
                    val fields = obj.keySet().take(8).joinToString(",")
                    throw QuotaException(
                        0,
                        "OpenDesign 授权状态异常：${status ?: "未知"}" +
                            (if (fields.isNotEmpty()) "（响应字段: $fields）" else "")
                    )
                }
            }
        }
        return parseToken(obj)
            ?: throw QuotaException(0, "OpenDesign 授权未返回有效凭据")
    }

    /**
     * 设备码轮询的 4xx 是终止错误；429 是限流（慢一点还能好），5xx / 网络错误可重试。
     * 单列成内部函数是为了用单测锁住「不要把所有异常都当抖动」这条语义。
     */
    internal fun isTerminalPollError(code: Int): Boolean = code in 400..499 && code != 429

    /** 4xx 的真实错误值 → 用户可读文案（纯函数，便于单测）。 */
    internal fun terminalPollMessage(code: Int, raw: String): String = when {
        code == 401 || code == 403 -> "OpenDesign 授权已失效，请重新发起授权"
        raw.contains("expired", ignoreCase = true) -> "OpenDesign 授权码已过期，请重新发起"
        raw.contains("consumed", ignoreCase = true) -> "该 OpenDesign 授权已被使用，请重新发起"
        raw.contains("cancel", ignoreCase = true) -> "已取消 OpenDesign 授权"
        raw.contains("invalid_device_secret", ignoreCase = true) -> "OpenDesign 授权码已失效，请重新发起"
        raw.contains("device_authorization_not_found", ignoreCase = true) ->
            "OpenDesign 授权记录不存在或已过期，请重新发起"
        else -> "OpenDesign 授权失败：$raw"
    }

    /** 纯解析；controlKey 缺失即为无效响应。 */
    internal fun parseToken(obj: JsonObject?): Token? {
        if (obj == null) return null
        val key = (jstr(obj, "controlKey") ?: jstr(obj, "control_key"))
            ?.takeIf { it.isNotBlank() } ?: return null
        return Token(
            controlKey = key,
            runtimeKey = jstr(obj, "runtimeKey")?.takeIf { it.isNotBlank() },
            controlKeyId = jstr(obj, "controlKeyId")?.takeIf { it.isNotBlank() },
            userId = jstr(obj, "userId")?.takeIf { it.isNotBlank() },
            linkUrl = jstr(obj, "linkUrl")?.takeIf { it.isNotBlank() },
            apiUrl = jstr(obj, "apiUrl")?.takeIf { it.isNotBlank() },
            profile = jstr(obj, "profile")?.takeIf { it.isNotBlank() },
            userEmail = jstr(obj.optObject("user"), "email")?.takeIf { it.isNotBlank() }
        )
    }

    /**
     * 官方 CLI 拿到 approved 令牌后还会调一次 /complete 收尾；缺了这一步服务端
     * 可能仍未把凭据标记为生效。返回 completionReceipt，失败直接抛终止错误。
     */
    fun complete(dc: DeviceCode): String? {
        val body = JsonObject().apply { addProperty("deviceSecret", dc.deviceSecret) }
        val url = "$API/cli/device-authorizations/${OAuthFlow.enc(dc.deviceId)}/complete"
        val resp = QuotaHttp.post(url, body.toString().toRequestBody(JSON_TYPE), null, false, UA)
        val obj = gson.fromJson(resp, JsonObject::class.java)
            ?: throw QuotaException(0, "OpenDesign 授权收尾返回空响应")
        return parseCompletionReceipt(obj)
            ?: throw QuotaException(0, "OpenDesign 授权收尾失败，请重新授权")
    }

    internal fun parseCompletionReceipt(obj: JsonObject?): String? {
        if (obj == null) return null
        if (jstr(obj, "status") != "completed") return null
        return jstr(obj, "completionReceipt")?.takeIf { it.isNotBlank() }
    }

    /**
     * 授权成功后先用 controlKey 读一次身份。
     *
     * 这里只用于「提前发现明显无效的 Key」，不能挡住落盘：授权刚完成时
     * /me 偶发 5xx / 限流 / 新 Key 尚未生效都会让一次真实授权白费。
     * 401 仍然拒绝（那才是 Key 真的无效），其余错误交给首轮额度查询。
     */
    fun verify(token: Token) {
        try {
            QuotaHttp.get("$API/me", bearer = token.controlKey, proxyFirst = false, ua = UA)
        } catch (e: QuotaException) {
            if (e.code == 401) throw QuotaException(401, "OpenDesign 授权凭据无效，请重新授权")
        }
    }

    /** 令牌包 → 存盘字符串（与粘贴 Key 共用一条 prefs 槽位）。 */
    internal fun encode(t: Token): String = PREFIX + gson.toJson(JsonObject().apply {
        addProperty("c", t.controlKey)
        t.runtimeKey?.let { addProperty("r", it) }
        t.controlKeyId?.let { addProperty("k", it) }
        t.userId?.let { addProperty("i", it) }
        t.linkUrl?.let { addProperty("l", it) }
        t.apiUrl?.let { addProperty("u", it) }
        t.profile?.let { addProperty("p", it) }
        t.userEmail?.let { addProperty("e", it) }
    })

    /** 非登录态返回 null，粘贴的 API Key 原样交给 [OpenDesign]。 */
    internal fun decode(cred: String): Token? {
        val raw = cred.trim()
        if (!raw.startsWith(PREFIX)) return null
        val obj = runCatching {
            gson.fromJson(raw.removePrefix(PREFIX), JsonObject::class.java)
        }.getOrNull() ?: return null
        val key = jstr(obj, "c")?.takeIf { it.isNotBlank() } ?: return null
        return Token(
            controlKey = key,
            runtimeKey = jstr(obj, "r")?.takeIf { it.isNotBlank() },
            controlKeyId = jstr(obj, "k")?.takeIf { it.isNotBlank() },
            userId = jstr(obj, "i")?.takeIf { it.isNotBlank() },
            linkUrl = jstr(obj, "l")?.takeIf { it.isNotBlank() },
            apiUrl = jstr(obj, "u")?.takeIf { it.isNotBlank() },
            profile = jstr(obj, "p")?.takeIf { it.isNotBlank() },
            userEmail = jstr(obj, "e")?.takeIf { it.isNotBlank() }
        )
    }
}
