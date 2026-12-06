package ai.vibecafe.usage.data.quota

import ai.vibecafe.usage.data.quota.ExtraQuotaApi.Bar
import ai.vibecafe.usage.data.quota.ExtraQuotaApi.QuotaException
import ai.vibecafe.usage.data.quota.ExtraQuotaApi.Usage
import ai.vibecafe.usage.data.quota.ExtraQuotaApi.compact
import ai.vibecafe.usage.data.quota.ExtraQuotaApi.formatReset
import ai.vibecafe.usage.data.quota.ExtraQuotaApi.gson
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import kotlin.math.roundToInt

// ─── OpenDesign Go（go.open-design.ai 的模型订阅；开源控制台 + AMR 网关）───
//
// 凭据：控制台「API keys」页创建的 Cloud Key，单条 Bearer 即可。
// 网关：https://amr-api.open-design.ai/api/v1（官方文档的 media/models 示例也是这个域名）。
//
// 端点（无 Key 实测 401 而非 404，说明路由存在）：
//   GET /api/v1/workspaces/current        → workspaceId（session/Bearer 均可读）
//   GET /api/v1/me                        → 工作空间身份兜底
//   GET /api/v1/billing/summary           → 账号级摘要兜底
//   GET /api/v1/workspaces/{id}/billing/snapshot
//        → Coding Plan 窗口 + 钱包余额 + 套餐档位
//   GET /api/v1/models                    → 该工作空间可用模型（带 Key）
//   GET /api/v1/public/model-prices       → 官方公开模型目录（无需 Key，兜底）
//
// snapshot 的字段口径来自 OpenDesign 开源仓库
// apps/daemon/src/integrations/vela-billing.ts 的 parseWorkspaceBillingSnapshot：
//   {
//     schemaVersion: 1, workspaceId, workspaceMemberId, billingScopeVersion: 2,
//     billing: { billingState, planId },
//     wallet:  { balanceUsd, expiresAt, updatedAt },
//     designPlanWindows: [
//       { kind: "5h"|"7d", remainingCredits: "123", limitCredits: "456",
//         windowStart, resetsAt }   // 两个窗口分别按 5 小时 / 7 天重置
//     ]
//   }
// 注意：remainingCredits/limitCredits 是「模型用量价值」的额度，不是 token 数，
// 也不是 wallet 的美元余额；所以窗口只画百分比，金额单独放到「月度总额度」组。
//
// 月度上限取官方套餐页的常规月付口径（Go $220 / Plus $310 / Pro $780 / Max $1410），
// 仅用于把钱包余额换算成一个可比的百分比；首月优惠、年付、充值余额都不改变这个刻度，
// 文案里也写明是「常规月额度上限」，避免和真实账单混淆。
object OpenDesign {

    private const val API = "https://amr-api.open-design.ai/api/v1"
    private const val UA = "VibeUsage/2.26"

    /** 工作空间身份探测路径，按命中率排序；任何一条拿到 workspaceId 就用。 */
    private val IDENTITY_PATHS = listOf("workspaces/current", "workspaces", "me")

    /** 模型列表探测路径；前两条带 Key，最后一条是公开目录兜底。 */
    private val MODEL_PATHS = listOf("models", "quick-setup/models?agent=opencode", "public/model-prices")

    internal data class Window(
        val kind: String,
        val remaining: Double,
        val limit: Double,
        val resetsAt: String?
    )

    internal data class Snapshot(
        val workspaceId: String?,
        val workspaceMemberId: String?,
        val planId: String?,
        val billingState: String?,
        val balanceUsd: Double?,
        val windows: List<Window>,
        val allowedModels: Set<String> = emptySet(),
        /** 账号级 billing/summary 的兜底额度（snapshot 不可用或没有窗口时使用）。 */
        val summary: UsageWindow? = null
    )

    /** 账号级摘要里能直接用的额度窗口。 */
    internal data class UsageWindow(
        val label: String,
        val remaining: Double,
        val limit: Double,
        val resetsAt: String?
    )

    fun fetchUsage(apiKey: String): Usage {
        // 一键授权存的是 od_console: 前缀的令牌包；手工粘贴的 Key 原样使用。
        val key = OpenDesignDevice.decode(apiKey)?.controlKey
            ?: apiKey.trim().removePrefix("Bearer ").trim()
        if (key.isEmpty()) throw QuotaException(0, "请填写 OpenDesign API Key 或使用一键授权")

        val workspaceId = resolveWorkspaceId(key)
            ?: throw QuotaException(
                0,
                "无法从 API Key 识别工作空间：请确认 Key 有效且来自 go.open-design.ai 控制台（需额度读取权限）"
            )

        // 身份兜底放在 summary 之后：/me 的 plan 字段实测是 free（余额账户），
        // 真实订阅档位在 summary.membershipTier；先读 /me 会把 Go 显示成 Free。
        val snapshot = fetchSnapshot(key, workspaceId)
            ?: fetchSummaryFallback(key, workspaceId)
            ?: fetchIdentityFallback(key, workspaceId)
            ?: throw QuotaException(0, "OpenDesign 额度响应格式无法识别（工作空间 $workspaceId）")

        val groups = buildGroups(snapshot)
        // 钱包余额也是有效额度：免费套餐的免费额度 / 充值余额都能查，
        // 不能把它们当成「未订阅」报错。
        val hasBalance = snapshot.balanceUsd?.let { it > 0 } == true
        val isFree = snapshot.planId?.equals("free", ignoreCase = true) == true ||
            snapshot.billingState?.equals("free", ignoreCase = true) == true
        if (groups.isEmpty() && !isFree && !hasBalance) {
            throw QuotaException(
                0,
                "OpenDesign 未返回额度窗口：请确认已订阅 Go / Plus / Pro / Max，且 Key 有额度读取权限"
            )
        }
        return Usage(
            account = accountOf(snapshot),
            groups = groups,
            models = filterModels(fetchModels(key), snapshot.allowedModels).map { it.name },
            modelsLabel = "OpenDesign 可用模型"
        )
    }

    /**
     * 读取 workspace snapshot；401 原样抛出（那是 Key 无效，不是「格式不认识」）。
     * 其它失败（无权限 / 无订阅 / 路由不存在）返回 null，交给账号级摘要兜底。
     */
    private fun fetchSnapshot(apiKey: String, workspaceId: String): Snapshot? {
        val text = try {
            QuotaHttp.get(
                "$API/workspaces/${encode(workspaceId)}/billing/snapshot",
                bearer = apiKey,
                proxyFirst = false,
                ua = UA,
                extraHeaders = mapOf("x-vela-workspace-id" to workspaceId)
            )
        } catch (e: QuotaException) {
            if (e.code == 401) {
                throw QuotaException(401, "OpenDesign API Key 无效，或没有该工作空间的额度读取权限")
            }
            return null
        } catch (_: java.io.IOException) {
            return null
        }
        val obj = runCatching { gson.fromJson(text, JsonObject::class.java) }.getOrNull() ?: return null
        return parseSnapshot(obj)
    }

    /**
     * 账号级摘要兜底：`billing/summary` 可能给套餐档位/钱包，也可能给一个额度窗口。
     * 只接住有明确「剩余 / 上限」的字段；没有就返回 null，不拿账号 id 或订阅状态硬凑额度。
     */
    private fun fetchSummaryFallback(apiKey: String, workspaceId: String): Snapshot? {
        val text = try {
            QuotaHttp.get(
                "$API/billing/summary",
                bearer = apiKey,
                proxyFirst = false,
                ua = UA,
                extraHeaders = mapOf("x-vela-workspace-id" to workspaceId)
            )
        } catch (e: QuotaException) {
            if (e.code == 401) {
                throw QuotaException(401, "OpenDesign API Key 无效，或没有该工作空间的额度读取权限")
            }
            return null
        } catch (_: java.io.IOException) {
            return null
        }
        val obj = runCatching { gson.fromJson(text, JsonObject::class.java) }.getOrNull() ?: return null
        return parseSummary(obj)
    }

    /**
     * snapshot 解析失败时的身份兜底：/me 会带 plan 与 balanceUsd（第三方 odquota 实测）。
     * 只在连 wallet 都读不到时调用，避免为了一份身份把正常的钱包账户打回空快照。
     */
    private fun fetchIdentityFallback(apiKey: String, workspaceId: String): Snapshot? {
        val text = try {
            QuotaHttp.get("$API/me", bearer = apiKey, proxyFirst = false, ua = UA)
        } catch (e: QuotaException) {
            if (e.code == 401) throw QuotaException(401, "OpenDesign API Key 无效或已过期")
            return null
        } catch (_: java.io.IOException) {
            return null
        }
        val obj = runCatching { gson.fromJson(text, JsonObject::class.java) }.getOrNull() ?: return null
        val plan = jstr(obj, "plan")?.takeIf { it.isNotBlank() }
        val balance = jnum(obj, "balanceUsd")
        if (plan == null && balance == null) return null
        return Snapshot(
            workspaceId = workspaceId,
            workspaceMemberId = null,
            planId = plan,
            billingState = jstr(obj, "status")?.takeIf { it.isNotBlank() },
            balanceUsd = balance,
            windows = emptyList()
        )
    }

    /**
     * billing/summary → 可展示快照。字段名在不同环境可能是
     * `remaining/limit`、`remainingCredits/limitCredits`、`balance/limit`；
     * 只接受 limit > 0 且 remaining 在 [0, limit] 内，避免把无限额度或负值画成百分比。
     */
    internal fun parseSummary(obj: JsonObject): Snapshot? {
        val billing = obj.optObject("billing") ?: obj
        val planId = jstr(billing, "planId")
            ?: jstr(billing, "plan")
            ?: jstr(obj, "planId")
            ?: jstr(obj, "plan")
            // billing/summary 实测字段：membershipTier=go，没有 planId。
            ?: jstr(obj, "membershipTier")
            ?: jstr(obj, "tier")
        val billingState = jstr(billing, "billingState")
            ?: jstr(billing, "state")
            ?: jstr(obj, "billingState")
            ?: jstr(obj, "subscriptionStatus")
            ?: jstr(obj, "subscriptionEntitlementStatus")
        val balance = jnum(billing, "balanceUsd")
            ?: jnum(obj.optObject("wallet"), "balanceUsd")
            ?: jnum(obj, "balanceUsd")

        val window = findUsageWindow(obj)
        if (window == null && balance == null && planId == null && billingState == null) return null
        return Snapshot(
            workspaceId = jstr(obj, "workspaceId")?.takeIf { it.isNotBlank() },
            workspaceMemberId = jstr(obj, "workspaceMemberId")?.takeIf { it.isNotBlank() },
            planId = planId?.takeIf { it.isNotBlank() },
            billingState = billingState?.takeIf { it.isNotBlank() },
            balanceUsd = balance,
            windows = emptyList(),
            summary = window,
            allowedModels = allowedModelsOf(obj)
        )
    }

    /** 在摘要的常见包裹层里找一条「剩余 / 上限」窗口；同名多层级只取第一个合法值。 */
    private fun findUsageWindow(obj: JsonObject): UsageWindow? {
        val candidates = listOf(
            obj,
            obj.optObject("billing"),
            obj.optObject("quota"),
            obj.optObject("usage"),
            obj.optObject("wallet"),
            obj.optObject("data"),
            obj.optObject("billing")?.optObject("quota")
        )
        for (c in candidates) {
            if (c == null) continue
            val remaining = jnum(c, "remainingCredits")
                ?: jnum(c, "remaining")
                ?: jnum(c, "balance")
                ?: jnum(c, "available")
            val limit = jnum(c, "limitCredits")
                ?: jnum(c, "limit")
                ?: jnum(c, "total")
                ?: jnum(c, "monthlyLimit")
            if (remaining == null || limit == null || limit <= 0 || remaining < 0 || remaining > limit) continue
            val label = jstr(c, "window") ?: jstr(c, "kind") ?: jstr(c, "period") ?: "账号额度"
            return UsageWindow(
                label = when (label.trim().lowercase()) {
                    "5h", "5h_rolling", "5-hour" -> "5 小时窗口"
                    "7d", "7d_rolling", "weekly", "week" -> "7 天窗口"
                    else -> "账号额度"
                },
                remaining = remaining,
                limit = limit,
                resetsAt = jstr(c, "resetsAt")
                    ?: jstr(c, "resetAt")
                    ?: jstr(c, "nextResetAt")
            )
        }
        return null
    }

    /** 用同一把 Key 依次试身份端点，拿到 workspaceId 即止；全部失败返回 null。 */
    internal fun resolveWorkspaceId(apiKey: String): String? {
        var authError: QuotaException? = null
        for (path in IDENTITY_PATHS) {
            val obj = try {
                gson.fromJson(
                    QuotaHttp.get("$API/$path", bearer = apiKey, proxyFirst = false, ua = UA),
                    JsonObject::class.java
                )
            } catch (e: QuotaException) {
                if (e.code == 401) authError = e
                continue
            } catch (_: Exception) {
                continue
            } ?: continue
            findWorkspaceId(obj)?.let { return it }
        }
        // 所有身份端点都 401 时，直接说 Key 无效；不要让用户去猜「工作空间识别失败」。
        authError?.let { throw QuotaException(401, "OpenDesign API Key 无效或已过期") }
        return null
    }

    /**
     * 从身份响应里挖 workspaceId，兼容几种包裹形状。
     * 纯函数，便于单测锁定「不要拿账号 id 当工作空间 id」。
     */
    internal fun findWorkspaceId(obj: JsonObject?): String? {
        if (obj == null) return null
        val candidates = listOfNotNull(
            jstr(obj, "workspaceId"),
            jstr(obj.optObject("workspace"), "workspaceId"),
            jstr(obj.optObject("workspace"), "id"),
            jstr(obj.optObject("data"), "workspaceId"),
            jstr(obj.optObject("currentWorkspace"), "workspaceId"),
            jstr(obj.optObject("context"), "workspaceId"),
            // GET /workspaces 返回 {items:[{workspaceId,...}]}，没有 current 时取默认项。
            obj.optArray("items")
                ?.mapNotNull { (it as? JsonObject)?.let { w -> jstr(w, "workspaceId") } }
                ?.firstOrNull { it.isNotBlank() },
            // /me 可能只给一个 currentWorkspaceId 或 activeWorkspaceId。
            jstr(obj, "currentWorkspaceId"),
            jstr(obj, "activeWorkspaceId")
        )
        return candidates.firstOrNull { it.isNotBlank() }?.trim()
    }

    /** snapshot JSON → 强类型；schema/窗口字段不合法就返回 null（宁可不画，也不画错的）。 */
    internal fun parseSnapshot(obj: JsonObject): Snapshot? {
        // schemaVersion 当前服务端已改为可选（第三方 odquota 也按 Option 解析）。
        // 不能因为字段缺失就把整份额度判死；窗口/钱包本身就是强类型校验。
        val schema = jnum(obj, "schemaVersion")
        if (schema != null && schema != 1.0) return null
        val billing = obj.optObject("billing")
        val wallet = obj.optObject("wallet")
        val windows = mutableListOf<Window>()
        obj.optArray("designPlanWindows")?.forEach { el ->
            val w = el as? JsonObject ?: return@forEach
            val kind = jstr(w, "kind") ?: return@forEach
            if (kind != "5h" && kind != "7d") return@forEach
            val remaining = jnum(w, "remainingCredits")?.takeIf { it >= 0 } ?: return@forEach
            val limit = jnum(w, "limitCredits")?.takeIf { it > 0 } ?: return@forEach
            if (remaining > limit) return@forEach
            windows += Window(kind, remaining, limit, jstr(w, "resetsAt"))
        }
        // 既没有钱包也没有任一合法窗口：这份快照毫无可用信息，直接判无效。
        // 有窗口但钱包缺失是允许的（Go 套餐常见）。
        if (wallet == null && windows.isEmpty()) return null
        return Snapshot(
            workspaceId = jstr(obj, "workspaceId")?.takeIf { it.isNotBlank() },
            workspaceMemberId = jstr(obj, "workspaceMemberId")?.takeIf { it.isNotBlank() },
            // 套餐档位在 billing.planId 或 plan.tier 两处都出现过：
            // 前者是 billing 状态，后者是订阅快照的 tier，不能只认一种。
            planId = (jstr(billing, "planId") ?: jstr(obj.optObject("plan"), "tier"))
                ?.takeIf { it.isNotBlank() },
            billingState = (jstr(billing, "billingState") ?: jstr(obj.optObject("plan"), "status"))
                ?.takeIf { it.isNotBlank() },
            balanceUsd = wallet?.let { jnum(it, "balanceUsd") },
            windows = windows,
            allowedModels = allowedModelsOf(obj)
        )
    }

    /** snapshot 与账号摘要共用同一套 modelRestriction 解析。 */
    private fun allowedModelsOf(obj: JsonObject): Set<String> =
        obj.optObject("modelRestriction")?.optArray("allowedModels")
            ?.mapNotNull { el -> (el as? com.google.gson.JsonPrimitive)?.takeIf { it.isString }?.asString }
            ?.map { it.trim() }
            ?.filter { it.isNotBlank() }
            ?.toSet()
            .orEmpty()

    /** 5h / 7d 窗口 → 展示分组。百分比是「剩余」，与项目里其它 provider 一致。 */
    internal fun buildGroups(snapshot: Snapshot): Map<String, List<Bar>> {
        val groups = linkedMapOf<String, MutableList<Bar>>()
        val coding = mutableListOf<Bar>()
        for (w in snapshot.windows) {
            val remainingPct = ((w.remaining / w.limit) * 100).roundToInt().coerceIn(0, 100)
            coding += Bar(
                label = if (w.kind == "5h") "5 小时窗口" else "7 天窗口",
                percentRemaining = remainingPct,
                usedPercent = 100 - remainingPct,
                counts = "剩余 ${compact(w.remaining)} / ${compact(w.limit)} 额度",
                reset = w.resetsAt?.let(::formatReset)
            )
        }
        if (coding.isNotEmpty()) groups["Coding Plan 窗口"] = coding

        // snapshot 不可用 / 没有窗口时，账号摘要里的一条窗口就是唯一可用额度：
        // 单独成组，避免被上面 5h/7d 的固定标签误导成「这一定是 Coding Plan」。
        snapshot.summary?.let { w ->
            if (coding.isEmpty()) {
                val remainingPct = ((w.remaining / w.limit) * 100).roundToInt().coerceIn(0, 100)
                groups["账号额度窗口"] = mutableListOf(
                    Bar(
                        label = w.label,
                        percentRemaining = remainingPct,
                        usedPercent = 100 - remainingPct,
                        counts = "剩余 ${compact(w.remaining)} / ${compact(w.limit)} 额度",
                        reset = w.resetsAt?.let(::formatReset)
                    )
                )
            }
        }

        // 月度总额度：钱包余额 ÷ 套餐常规月额度。
        //
        // 但钱包余额不是「本期已用 / 上限」：Go 账号实测钱包只有 $1 的赠额，
        // 套餐额度本身不体现在钱包里。拿 $1/$220 画成 0% 会让用户以为额度耗尽，
        // 实际 5h/7d 窗口还有 94%/90%。所以只在「钱包余额接近上限」时才画条，
        // 其余情况只把余额作为一条不带百分比的说明（见下方 monthly 分组）。
        val cap = monthlyCap(snapshot.planId)
        val balance = snapshot.balanceUsd
        if (cap != null && balance != null && balance > 0) {
            val ratio = balance / cap
            if (ratio >= 0.2) {
                // 余额接近上限：这多半是「充值时按整月额度充值」的账户，
                // 比例才有参考意义。低于 20% 的余额只是赠额/零钱，不代表额度耗尽。
                val remainingPct = (ratio * 100).roundToInt().coerceIn(0, 100)
                groups["月度总额度"] = mutableListOf(
                    Bar(
                        label = "钱包余额 / 常规月额度上限",
                        percentRemaining = remainingPct,
                        usedPercent = 100 - remainingPct,
                        counts = "余额 $${money(balance)} / 上限 $${money(cap)}",
                        reset = null
                    )
                )
            }
        }
        // 纯钱包账户（没有任何 Coding Plan 窗口）：
        // 余额本身就是可用额度，不能因为没有「上限」就不显示。
        // 余额没有上限，所以不画百分比条，只给一条 100% 的余额信息条。
        // 有窗口时不要画：余额可能是额外赠额，画成 100% 会掩盖窗口的消耗。
        if (cap == null && balance != null && balance > 0 && groups.isEmpty()) {
            groups["账户余额"] = mutableListOf(
                Bar(
                    label = "OpenDesign 钱包余额",
                    percentRemaining = 100,
                    usedPercent = 0,
                    counts = "余额 $${money(balance)}",
                    reset = null
                )
            )
        }
        return groups
    }

    /** 官方常规月付额度（USD）；planId 形如 go / go_plus / go-plus / team_pro。 */
    internal fun monthlyCap(planId: String?): Double? {
        val raw = planId?.trim()?.lowercase()?.replace('-', '_') ?: return null
        val tier = listOf("go_plus", "go_pro", "go_max", "plus", "pro", "max", "go")
            .firstOrNull { raw.contains(it) } ?: return null
        return when (tier) {
            "go" -> 220.0
            "plus", "go_plus" -> 310.0
            "pro", "go_pro" -> 780.0
            "max", "go_max" -> 1410.0
            else -> null
        }
    }

    /** 账号胶囊：档位 + 钱包余额，都不泄漏内部 id。 */
    internal fun accountOf(snapshot: Snapshot): String? {
        val tier = when (monthlyCap(snapshot.planId)) {
            220.0 -> "Go"
            310.0 -> "Go Plus"
            780.0 -> "Go Pro"
            1410.0 -> "Go Max"
            else -> if (snapshot.planId?.equals("free", true) == true ||
                snapshot.billingState?.equals("free", true) == true
            ) "Free" else null
        }
        val balance = snapshot.balanceUsd?.takeIf { it > 0 }?.let { "余额 $${money(it)}" }
        return listOfNotNull(tier, balance).joinToString(" · ").takeIf { it.isNotBlank() }
    }

    /** 公开目录里的一项：id 是内部目录键，name 才是调用方使用的模型名。 */
    internal data class ModelEntry(val key: String, val name: String)

    /** /models 是公开全目录；snapshot.modelRestriction 非空时只保留账号可用项。 */
    internal fun filterModels(models: List<ModelEntry>, allowed: Set<String>): List<ModelEntry> {
        if (allowed.isEmpty()) return models
        return models.filter { m ->
            m.key in allowed || m.name in allowed ||
                m.key.removePrefix("public_model_") in allowed
        }
    }

    /** 可用模型：优先账号维度，失败退回公开目录；任何异常都不拖垮额度展示。 */
    internal fun fetchModels(apiKey: String): List<ModelEntry> {
        for (path in MODEL_PATHS) {
            val withAuth = path != "public/model-prices"
            val text = runCatching {
                QuotaHttp.get(
                    "$API/$path",
                    bearer = if (withAuth) apiKey else null,
                    proxyFirst = false,
                    ua = UA
                )
            }.getOrNull() ?: continue
            val entries = parseModelEntries(text)
            if (entries.isNotEmpty()) return entries
        }
        return emptyList()
    }

    /**
     * 兼容 data[].{id,name} / data[].model / models[].model / 顶层字符串数组。
     *
     * OpenDesign 的 `/models` 返回 `{"data":[{"id":"public_model_claude_fable_5",
     * "name":"claude-fable-5"}]}`：id 是目录键，name 才是实际模型名。
     * 之前直接取 id，界面就会显示一串 `public_model_*`。
     */
    internal fun parseModelEntries(json: String): List<ModelEntry> {
        val root = runCatching { gson.fromJson(json, JsonElement::class.java) }.getOrNull()
            ?: return emptyList()
        val entries = mutableListOf<ModelEntry>()
        if (root.isJsonArray) {
            root.asJsonArray.forEach { el -> modelEntry(el)?.let(entries::add) }
        } else if (root.isJsonObject) {
            val obj = root.asJsonObject
            val arrays = listOfNotNull(
                obj.optArray("data"), obj.optArray("models"), obj.optArray("results")
            )
            arrays.forEach { arr -> arr.forEach { el -> modelEntry(el)?.let(entries::add) } }
            // public/model-prices 的形状是 {"data":[{"model":"gpt-..."}]}
            obj.optObject("data")?.let { data -> jstr(data, "model")?.let { ModelEntry(it, it) }?.let(entries::add) }
        }
        return entries
            .map { ModelEntry(it.key.trim(), it.name.trim()) }
            .filter { it.name.isNotBlank() }
            .distinctBy { it.name }
            .sortedBy { it.name }
    }

    /** 旧入口：只关心展示名的地方继续可用（返回 name，不再返回内部 id）。 */
    internal fun parseModelIds(json: String): List<String> =
        parseModelEntries(json).map { it.name }

    private fun modelEntry(el: JsonElement?): ModelEntry? = when {
        el == null || el.isJsonNull -> null
        el.isJsonPrimitive -> {
            val v = (el as com.google.gson.JsonPrimitive).asString.takeIf { it.isNotBlank() }
            v?.let { ModelEntry(it, it) }
        }
        el.isJsonObject -> {
            val o = el.asJsonObject
            val id = jstr(o, "id")
            val name = jstr(o, "name") ?: jstr(o, "model") ?: id
            val key = id ?: name
            if (name.isNullOrBlank() || key.isNullOrBlank()) null else ModelEntry(key, name)
        }
        else -> null
    }

    private fun money(v: Double): String = String.format(java.util.Locale.US, "%.2f", v)

    private fun encode(s: String): String = java.net.URLEncoder.encode(s, "UTF-8")
}
