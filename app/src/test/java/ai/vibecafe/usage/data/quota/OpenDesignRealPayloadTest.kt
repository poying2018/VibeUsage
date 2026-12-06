package ai.vibecafe.usage.data.quota

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 用真实服务端响应（2026-12-06，账号 3089501248@qq.com）锁住解析口径。
 * 这不是合成样例：字段名与金额都是接口原样返回。
 */
class OpenDesignRealPayloadTest {

    private fun obj(json: String) = JsonParser.parseString(json).asJsonObject

    @Test
    fun `real snapshot shows go plan windows and wallet`() {
        val snapshot = OpenDesign.parseSnapshot(
            obj(
                """
                {"schemaVersion":1,"billingScopeVersion":2,"billingMode":"shared",
                 "workspaceId":"ws_real","workspaceMemberId":"m_real",
                 "billing":{"billingState":"active","planId":"go"},
                 "plan":{"tier":"go","interval":"month","status":"active"},
                 "wallet":{"balanceUsd":"1.0000","expiresAt":"2027-01-05T10:42:39.000Z"},
                 "modelRestriction":null,
                 "designPlanWindows":[
                   {"kind":"5h","windowStart":"2026-12-06T01:42:39.000Z",
                    "resetsAt":"2026-12-06T06:42:39.000Z",
                    "remainingCredits":"47242","limitCredits":"50000"},
                   {"kind":"7d","windowStart":"2026-12-05T10:42:39.000Z",
                    "resetsAt":"2026-12-12T10:42:39.000Z",
                    "remainingCredits":"135537","limitCredits":"150000"}
                 ]}
                """.trimIndent()
            )
        )!!
        val groups = OpenDesign.buildGroups(snapshot)
        // 钱包只有 $1 赠额，不能画成「月度总额度 0%」；只保留真实窗口。
        assertEquals(listOf("Coding Plan 窗口"), groups.keys.toList())
        val windows = groups["Coding Plan 窗口"]!!
        assertEquals(2, windows.size)
        // 47242/50000 = 94.484% → 94
        assertEquals(94, windows[0].percentRemaining)
        // 135537/150000 = 90.358% → 90
        assertEquals(90, windows[1].percentRemaining)
        assertEquals("Go", OpenDesign.accountOf(snapshot)?.substringBefore(" ·"))
        // summary 走 membershipTier 时也要认成 Go，而不是 Free
        val summary = OpenDesign.parseSummary(
            obj(
                """
                {"balanceUsd":"1.0000","membershipTier":"go","billingInterval":"monthly",
                 "subscriptionStatus":"active","subscriptionEntitlementStatus":"active",
                 "creditsPerUsd":10000,"balances":{"totalAvailableCredits":"10000"}}
                """.trimIndent()
            )
        )!!
        assertEquals("go", summary.planId)
        assertEquals("active", summary.billingState)
        assertEquals(1.0, summary.balanceUsd!!, 0.0001)
    }

    @Test
    fun `summary without plan uses membership tier`() {
        val summary = OpenDesign.parseSummary(
            obj(
                """
                {"balanceUsd":"1.0000","membershipTier":"go","billingInterval":"monthly",
                 "subscriptionStatus":"active","subscriptionEntitlementStatus":"active"}
                """.trimIndent()
            )
        )!!
        assertEquals("go", summary.planId)
        assertTrue(OpenDesign.accountOf(summary)!!.startsWith("Go"))
    }

    @Test
    fun `real models payload shows names not public_model keys`() {
        val entries = OpenDesign.parseModelEntries(
            """
            {"object":"list","data":[
              {"id":"public_model_byteplus_tts_2","name":"byteplus-tts-2"},
              {"id":"public_model_claude_fable_5","name":"claude-fable-5"},
              {"id":"public_model_claude_haiku_5_5","name":"claude-haiku-5.5"}
            ]}
            """.trimIndent()
        )
        assertEquals(
            listOf("byteplus-tts-2", "claude-fable-5", "claude-haiku-5.5"),
            entries.map { it.name }
        )
        assertTrue(entries.none { it.name.startsWith("public_model_") })
    }
}
