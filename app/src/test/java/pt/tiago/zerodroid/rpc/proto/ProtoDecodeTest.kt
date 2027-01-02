package pt.tiago.zerodroid.rpc.proto

import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import pt.tiago.zerodroid.rpc.ZdJson
import pt.tiago.zerodroid.rpc.decodeInbound
import pt.tiago.zerodroid.rpc.encodeRequest

class ProtoDecodeTest {
    private fun fixture(name: String): String =
        javaClass.getResourceAsStream("/fixtures/$name.json")!!
            .bufferedReader().use { it.readText() }

    private fun updateFrom(name: String): SessionUpdate {
        val frame = fixture(name)
        val inbound = decodeInbound(frame)
        assertTrue("fixture $name is a notification", inbound is pt.tiago.zerodroid.rpc.Inbound.Notification)
        val params = (inbound as pt.tiago.zerodroid.rpc.Inbound.Notification).params.jsonObject
        return ZdJson.decodeFromJsonElement(SessionUpdate.serializer(), kotlinx.serialization.json.JsonObject(params))
    }

    @Test
    fun decodesEverySessionUpdateVariant() {
        assertTrue(updateFrom("session_update_agent_message_chunk") is SessionUpdate.AgentMessageChunk)
        assertTrue(updateFrom("session_update_agent_thought_chunk") is SessionUpdate.AgentThoughtChunk)
        assertTrue(updateFrom("session_update_tool_call") is SessionUpdate.ToolCall)
        assertTrue(updateFrom("session_update_tool_result") is SessionUpdate.ToolResult)
        val approval = updateFrom("session_update_approval_request") as SessionUpdate.ApprovalRequest
        assertEquals("req-9", approval.requestId)
        assertEquals(120L, approval.timeoutSecs)
        assertTrue(updateFrom("session_update_context_usage") is SessionUpdate.ContextUsage)
        assertTrue(updateFrom("session_update_plan") is SessionUpdate.Plan)
        assertTrue(updateFrom("session_update_turn_complete") is SessionUpdate.TurnComplete)
        assertTrue(updateFrom("session_update_budget_warning") is SessionUpdate.BudgetWarning)
        assertTrue(updateFrom("session_update_history_trimmed") is SessionUpdate.HistoryTrimmed)
    }

    @Test
    fun unknownSessionUpdateTypeDecodesToUnknown() {
        val unknown = updateFrom("session_update_future") as SessionUpdate.Unknown
        assertEquals("brand_new_thing", unknown.type)
        assertEquals(42, unknown.raw["extra"]!!.jsonPrimitive.content.toInt())
    }

    @Test
    fun extraFieldsAreIgnored() {
        val agents = ZdJson.decodeFromString(
            AgentsStatusResult.serializer(),
            fixture("agents_status_extra_fields")
        )
        assertEquals(1, agents.agents.size)
        assertEquals("coder", agents.agents[0].alias)
        assertEquals(2, agents.agents[0].liveSessions)
    }

    @Test
    fun sessionNewParamsOmitsNulls() {
        val encoded = ZdJson.encodeToString(SessionNewParams.serializer(), SessionNewParams("coder"))
        assertEquals("""{"agent_alias":"coder","keep_siblings":true}""", encoded)
    }

    @Test
    fun decodesDelegateActivityStartedAndFinished() {
        val started = ZdJson.decodeFromString(
            SessionUpdate.serializer(),
            """{"type":"delegate_activity","session_id":"s1","parent_tool_call_id":"p1","agent":"research","depth":0,"tool_call_id":"c1","tool_name":"web_search","phase":"started","arguments_summary":"q=zeroclaw"}""",
        ) as SessionUpdate.DelegateActivity
        assertEquals("s1", started.sessionId)
        assertEquals("p1", started.parentToolCallId)
        assertEquals("research", started.agent)
        assertEquals(0, started.depth)
        assertEquals("started", started.phase)
        assertEquals("q=zeroclaw", started.argumentsSummary)

        val finished = ZdJson.decodeFromString(
            SessionUpdate.serializer(),
            """{"type":"delegate_activity","session_id":"s1","parent_tool_call_id":"p1","agent":"research","depth":1,"tool_call_id":"c1","tool_name":"web_search","phase":"finished","success":true,"output_preview":"ok"}""",
        ) as SessionUpdate.DelegateActivity
        assertEquals("finished", finished.phase)
        assertEquals(true, finished.success)
        assertEquals("ok", finished.outputPreview)
    }

    @Test
    fun decodesMessageEntryCreatedAt() {
        val entry = ZdJson.decodeFromString(
            MessageEntry.serializer(),
            """{"role":"assistant","content":"hi","created_at":"2026-12-14T18:24:26Z"}""",
        )
        assertEquals("2026-12-14T18:24:26Z", entry.createdAt)
    }

    @Test
    fun decodesSessionReloadContextResult() {
        val result = ZdJson.decodeFromString(
            SessionReloadContextResult.serializer(),
            """{"session_id":"s1","live":true,"changed":true}""",
        )
        assertEquals("s1", result.sessionId)
        assertTrue(result.live)
        assertTrue(result.changed)
    }

    @Test
    fun encodesOidcDeviceAuthParamsAndRedactsRefreshResult() {
        val params = ZdJson.encodeToString(
            OidcDeviceAuthParams.serializer(),
            OidcDeviceAuthParams("oidc.corp"),
        )
        assertEquals("""{"auth_provider":"oidc.corp"}""", params)

        val refresh = ZdJson.decodeFromString(
            OidcRefreshResult.serializer(),
            """{"access_token":"secret-token-value","expires_in":3600}""",
        )
        assertEquals("secret-token-value", refresh.accessToken)
        assertEquals(3600L, refresh.expiresIn)
        assertTrue("token must be redacted from toString", "secret-token-value" !in refresh.toString())

        val signOut = ZdJson.decodeFromString(OidcSignOutResult.serializer(), "{}")
        org.junit.Assert.assertNotNull(signOut)
    }
}
