package ai.vibecafe.usage.data.quota

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * OpenDesign Go 额度解析回归测试。
 *
 * 这些函数都是纯函数（不碰网络/Context），锁的是官方 snapshot 契约：
 * 5h/7d 窗口 credits、钱包余额、套餐月额度上限，以及工作空间 id 的提取。
 */
class OpenDesignTest {

    private fun obj(json: String) = JsonParser.parseString(json).asJsonObject

    @Test
    fun `workspace id is read from workspace object not account id`() {
        assertEquals(
            "ws_123",
            OpenDesign.findWorkspaceId(obj("""{"workspace":{"workspaceId":"ws_123"},"userId":"u_1"}"""))
        )
        assertEquals(
            "ws_456",
            OpenDesign.findWorkspaceId(obj("""{"data":{"workspaceId":"ws_456"}}"""))
        )
        assertEquals(
            "ws_789",
            OpenDesign.findWorkspaceId(obj("""{"context":{"workspaceId":"ws_789"}}"""))
        )
        assertEquals(
            "ws_list",
            OpenDesign.findWorkspaceId(obj("""{"items":[{"workspaceId":"ws_list"}]}""")))
        assertEquals(
            "ws_active",
            OpenDesign.findWorkspaceId(obj("""{"activeWorkspaceId":"ws_active"}""")))
        assertNull(OpenDesign.findWorkspaceId(obj("""{"userId":"u_1"}""")))
    }

    @Test
    fun `snapshot parses coding plan windows and wallet`() {
        val snapshot = OpenDesign.parseSnapshot(
            obj(
                """
                {
                  "schemaVersion": 1,
                  "workspaceId": "ws_1",
                  "workspaceMemberId": "m_1",
                  "billing": {"billingState": "active", "planId": "go_plus"},
                  "wallet": {"balanceUsd": "123.45", "expiresAt": null, "updatedAt": null},
                  "modelRestriction": {"allowedModels": ["public_model_a"]},
                  "designPlanWindows": [
                    {"kind":"5h","remainingCredits":"18","limitCredits":"55",
                     "windowStart":"2026-11-28T10:00:00Z","resetsAt":"2026-11-28T15:00:00Z"},
                    {"kind":"7d","remainingCredits":"100","limitCredits":"220",
                     "windowStart":null,"resetsAt":null}
                  ]
                }
                """.trimIndent()
            )
        )!!
        assertEquals("go_plus", snapshot.planId)
        assertEquals(123.45, snapshot.balanceUsd!!, 0.0001)
        assertEquals(2, snapshot.windows.size)
        assertEquals("5h", snapshot.windows[0].kind)
        assertEquals(18.0, snapshot.windows[0].remaining, 0.0001)
        assertEquals(55.0, snapshot.windows[0].limit, 0.0001)
        assertEquals("7d", snapshot.windows[1].kind)
        assertEquals(setOf("public_model_a"), snapshot.allowedModels)
    }

    @Test
    fun `malformed snapshot is rejected`() {
        assertNull(
            OpenDesign.parseSnapshot(obj("""{"schemaVersion":2,"billing":{}}"""))
        )
        assertNull(
            OpenDesign.parseSnapshot(
                obj("""{"schemaVersion":1,"billing":{"planId":"go"}}""")
            )
        )
        // remaining > limit 是脏数据，不能画成「剩余 200%」
        val bad = OpenDesign.parseSnapshot(
            obj(
                """
                {"schemaVersion":1,"billing":{"planId":"go"},
                 "wallet":{"balanceUsd":"1.00"},
                 "designPlanWindows":[{"kind":"5h","remainingCredits":"100","limitCredits":"50"}]}
                """.trimIndent()
            )
        )!!
        assertTrue(bad.windows.isEmpty())
    }

    @Test
    fun `snapshot schema version is optional and plan tier can name the subscription`() {
        // 当前服务端已把 schemaVersion 改成可选；缺字段不能让整份额度失效。
        val snapshot = OpenDesign.parseSnapshot(
            obj(
                """
                {
                  "workspaceId": "ws_1",
                  "plan": {"tier": "go_plus", "status": "active"},
                  "wallet": {"balanceUsd": "12.00"},
                  "designPlanWindows": [
                    {"kind":"5h","remainingCredits":"5","limitCredits":"55"}
                  ]
                }
                """.trimIndent()
            )
        )!!
        assertEquals("go_plus", snapshot.planId)
        assertEquals("active", snapshot.billingState)
        assertEquals(listOf("5h"), snapshot.windows.map { it.kind })
    }

    @Test
    fun `billing summary fallback accepts wallet and one explicit window`() {
        val viaWallet = OpenDesign.parseSummary(
            obj("""{"workspaceId":"ws_1","plan":"go_plus","wallet":{"balanceUsd":"3.50"}}""")
        )!!
        assertEquals("go_plus", viaWallet.planId)
        assertEquals(3.5, viaWallet.balanceUsd!!, 0.0001)
        assertNull(viaWallet.summary)

        val viaWindow = OpenDesign.parseSummary(
            obj(
                """
                {"workspaceId":"ws_2","usage":{"kind":"5h","remainingCredits":"7",
                 "limitCredits":"10","resetsAt":"2026-12-05T12:00:00Z"}}
                """.trimIndent()
            )
        )!!
        assertEquals("ws_2", viaWindow.workspaceId)
        assertEquals("5 小时窗口", viaWindow.summary!!.label)
        assertEquals(7.0, viaWindow.summary!!.remaining, 0.0001)

        // 没有可用额度字段的摘要不能硬凑成 0% / 100%
        assertNull(OpenDesign.parseSummary(obj("""{"userId":"u_1","status":"active"}""")))
        val groups = OpenDesign.buildGroups(viaWindow)
        assertEquals("账号额度窗口", groups.keys.single())
        assertEquals(70, groups.values.single().single().percentRemaining)
    }

    @Test
    fun `groups use remaining percent and official monthly caps`() {
        val snapshot = OpenDesign.Snapshot(
            workspaceId = "ws_1",
            workspaceMemberId = "m_1",
            planId = "go_plus",
            billingState = "active",
            balanceUsd = 123.45,
            windows = listOf(
                OpenDesign.Window("5h", 18.0, 55.0, null),
                OpenDesign.Window("7d", 100.0, 220.0, null)
            )
        )
        val groups = OpenDesign.buildGroups(snapshot)
        assertEquals(listOf("Coding Plan 窗口", "月度总额度"), groups.keys.toList())

        val coding = groups["Coding Plan 窗口"]!!
        assertEquals(2, coding.size)
        assertEquals("5 小时窗口", coding[0].label)
        assertEquals(33, coding[0].percentRemaining) // 18/55 ≈ 32.7
        assertEquals(67, coding[0].usedPercent)
        assertTrue(coding[0].counts!!.contains("18"))
        assertEquals("7 天窗口", coding[1].label)
        assertEquals(45, coding[1].percentRemaining) // 100/220 ≈ 45.5

        val month = groups["月度总额度"]!!.single()
        assertEquals(40, month.percentRemaining) // 123.45/310 ≈ 39.8
        assertEquals(60, month.usedPercent)
        assertTrue(month.counts!!.contains("\$123.45"))
        assertTrue(month.counts!!.contains("\$310.00"))
    }

    @Test
    fun `small wallet balance is not drawn as an exhausted monthly bar`() {
        // 真实 Go 账号：钱包只有 $1 赠额，5h/7d 窗口却有 94%/90%。
        // 把 $1/$220 画成 0% 会让用户误以为额度耗尽。
        val groups = OpenDesign.buildGroups(
            OpenDesign.Snapshot(
                workspaceId = "ws_1", workspaceMemberId = "m_1",
                planId = "go", billingState = "active", balanceUsd = 1.0,
                windows = listOf(
                    OpenDesign.Window("5h", 47242.0, 50000.0, null),
                    OpenDesign.Window("7d", 135537.0, 150000.0, null)
                )
            )
        )
        assertEquals(listOf("Coding Plan 窗口"), groups.keys.toList())
    }

    @Test
    fun `zero wallet does not draw a misleading zero percent monthly bar`() {
        val groups = OpenDesign.buildGroups(
            OpenDesign.Snapshot(
                workspaceId = "ws_1", workspaceMemberId = "m_1",
                planId = "go", billingState = "active", balanceUsd = 0.0,
                windows = listOf(OpenDesign.Window("5h", 10.0, 55.0, null))
            )
        )
        assertEquals(listOf("Coding Plan 窗口"), groups.keys.toList())
        assertEquals("Go", OpenDesign.accountOf(
            OpenDesign.Snapshot("ws_1", "m_1", "go", "active", 0.0, emptyList())
        ))
        assertEquals("Free", OpenDesign.accountOf(
            OpenDesign.Snapshot("ws_1", "m_1", "free", "free", 0.0, emptyList())
        ))
    }

    @Test
    fun `wallet only account still shows a balance group`() {
        val groups = OpenDesign.buildGroups(
            OpenDesign.Snapshot(
                workspaceId = "ws_1", workspaceMemberId = "m_1",
                planId = null, billingState = null, balanceUsd = 5.0,
                windows = emptyList()
            )
        )
        assertEquals(listOf("账户余额"), groups.keys.toList())
        val bar = groups["账户余额"]!!.single()
        assertEquals(100, bar.percentRemaining)
        assertTrue(bar.counts!!.contains("\$5.00"))
    }

    @Test
    fun `monthly cap normalizes plan id and rejects unknown`() {
        assertEquals(220.0, OpenDesign.monthlyCap("go")!!, 0.0001)
        assertEquals(220.0, OpenDesign.monthlyCap("go_monthly")!!, 0.0001)
        assertEquals(310.0, OpenDesign.monthlyCap("go_plus")!!, 0.0001)
        assertEquals(310.0, OpenDesign.monthlyCap("go-plus")!!, 0.0001)
        assertEquals(780.0, OpenDesign.monthlyCap("team_pro")!!, 0.0001)
        assertEquals(1410.0, OpenDesign.monthlyCap("GO_MAX_YEARLY")!!, 0.0001)
        assertNull(OpenDesign.monthlyCap("free"))
        assertNull(OpenDesign.monthlyCap(null))
    }

    @Test
    fun `model ids accept id, model and plain string shapes`() {
        assertEquals(
            listOf("a", "b"),
            OpenDesign.parseModelIds("""{"data":[{"name":"b"},{"name":"a"},{"name":"a"}]}""")
        )
        assertEquals(
            listOf("gpt-6-luna", "hy4"),
            OpenDesign.parseModelIds("""{"data":[{"model":"hy4"},{"model":"gpt-6-luna"}]}""")
        )
        assertEquals(
            listOf("m1", "m2"),
            OpenDesign.parseModelIds("""["m2","m1"]""")
        )
        assertFalse(OpenDesign.parseModelIds("not json").isNotEmpty())
    }

    @Test
    fun `model catalog respects account restriction but empty means all`() {
        val all = listOf(
            OpenDesign.ModelEntry("public_model_a", "a"),
            OpenDesign.ModelEntry("public_model_b", "b"),
            OpenDesign.ModelEntry("c", "c")
        )
        assertEquals(
            listOf("a"),
            OpenDesign.filterModels(all, setOf("public_model_a")).map { it.name }
        )
        assertEquals(listOf("c"), OpenDesign.filterModels(all, setOf("c")).map { it.name })
        assertEquals(all, OpenDesign.filterModels(all, emptySet()))
    }

    @Test
    fun `model entries use display name not internal catalog key`() {
        val entries = OpenDesign.parseModelEntries(
            """
            {"object":"list","data":[
              {"id":"public_model_claude_fable_5","name":"claude-fable-5"},
              {"id":"public_model_claude_fable_5_1","name":"claude-fable-5.1"},
              {"id":"public_model_deepseek_v4_1_flash","name":"deepseek-v4.1-flash"}
            ]}
            """.trimIndent()
        )
        assertEquals(
            listOf("claude-fable-5", "claude-fable-5.1", "deepseek-v4.1-flash"),
            entries.map { it.name }
        )
        // 内部 key 仍保留用于 modelRestriction 匹配
        assertEquals("public_model_claude_fable_5", entries.first().key)
    }

    @Test
    fun `device code parses real activation response`() {
        val dc = OpenDesignDevice.parseDeviceCode(
            obj(
                """
                {"deviceId":"dev1","userCode":"ABC123","status":"pending",
                 "deviceSecret":"sec1",
                 "activationUrl":"https://open-design.ai/cloud/cli/activate?deviceId=dev1&userCode=ABC123",
                 "expiresAt":"2026-11-28T05:12:30.738Z","pollIntervalSeconds":2}
                """.trimIndent()
            )
        )!!
        assertEquals("dev1", dc.deviceId)
        assertEquals("ABC123", dc.userCode)
        assertEquals("sec1", dc.deviceSecret)
        assertTrue(dc.activationUrl.contains("userCode=ABC123"))
        assertEquals(2, dc.intervalSec)
        assertTrue(dc.expiresAtMs > 0)

        // 没有 activationUrl 时按官方格式拼出来，不能让用户只看到一串 code 无法跳转
        val fallback = OpenDesignDevice.parseDeviceCode(
            obj("""{"deviceId":"dev2","userCode":"XYZ","deviceSecret":"s"}""")
        )!!
        assertTrue(fallback.activationUrl.contains("deviceId=dev2"))
        assertEquals(2, fallback.intervalSec)
    }

    @Test
    fun `device token pending is not a credential and authorized parses keys`() {
        assertNull(
            OpenDesignDevice.parseToken(
                obj("""{"status":"pending","controlKey":null,"runtimeKey":null}""")
            )
        )
        val token = OpenDesignDevice.parseToken(
            obj(
                """
                {"status":"approved","controlKey":"ctrl_1","runtimeKey":"run_1",
                 "controlKeyId":"keyid_1","userId":"user_1",
                 "linkUrl":"https://amr-link.open-design.ai",
                 "apiUrl":"https://amr-api.open-design.ai","profile":"prod",
                 "user":{"email":"me@example.com"}}
                """.trimIndent()
            )
        )!!
        assertEquals("ctrl_1", token.controlKey)
        assertEquals("run_1", token.runtimeKey)
        assertEquals("keyid_1", token.controlKeyId)
        assertEquals("user_1", token.userId)
        assertEquals("me@example.com", token.userEmail)

        // 服务端若以下划线形态下发 control_key，也要认
        assertEquals(
            "ctrl_2",
            OpenDesignDevice.parseToken(obj("""{"status":"approved","control_key":"ctrl_2"}"""))!!.controlKey
        )
        // 确认后仅返回 runtimeKey：不能误报“未返回有效凭据”，要给出可诊断的原因
        val onlyRuntime = runCatching {
            OpenDesignDevice.parseToken(obj("""{"status":"approved","runtimeKey":"sk-amr-x"}"""))
        }
        assertNull(onlyRuntime.getOrNull())

        // 官方 CLI 的收尾端点只认 status=completed + completionReceipt
        assertNull(OpenDesignDevice.parseCompletionReceipt(obj("""{"status":"approved"}""")))
        assertEquals(
            "receipt_1",
            OpenDesignDevice.parseCompletionReceipt(
                obj("""{"status":"completed","completionReceipt":"receipt_1"}""")
            )
        )
    }

    @Test
    fun `device poll 4xx is terminal but 5xx stays retryable`() {
        // 服务端明确拒绝（设备码无效 / 已消费）时不能当网络抖动继续等；
        // 5xx 才留给 ViewModel 重试。
        assertTrue(OpenDesignDevice.isTerminalPollError(400))
        assertTrue(OpenDesignDevice.isTerminalPollError(401))
        assertTrue(OpenDesignDevice.isTerminalPollError(404))
        assertTrue(OpenDesignDevice.isTerminalPollError(410))
        assertFalse(OpenDesignDevice.isTerminalPollError(429))
        assertFalse(OpenDesignDevice.isTerminalPollError(500))
        assertFalse(OpenDesignDevice.isTerminalPollError(503))
        // 传输层抖动是可重试异常，不能被 ViewModel 当终止错误
        assertTrue(OpenDesignDevice.PollTransientException(java.io.IOException("timeout")).message == "timeout")
    }

    @Test
    fun `invalid device secret surfaces a specific message`() {
        val msg = OpenDesignDevice.terminalPollMessage(401, "invalid_device_secret")
        assertTrue(msg.contains("失效"))
        assertTrue(msg.contains("重新发起"))
        assertTrue(
            OpenDesignDevice.terminalPollMessage(404, "device_authorization_not_found")
                .contains("不存在或已过期")
        )
    }

    @Test
    fun `login credential round trips and plain api key is untouched`() {
        val token = OpenDesignDevice.Token("ctrl_9", "run_9", profile = "prod")
        val stored = OpenDesignDevice.encode(token)
        assertTrue(OpenDesignDevice.isLoginCred(stored))
        assertEquals("ctrl_9", OpenDesignDevice.decode(stored)!!.controlKey)
        assertNull(OpenDesignDevice.decode("sk-plain-key"))
        assertFalse(OpenDesignDevice.isLoginCred("sk-plain-key"))
    }
}
