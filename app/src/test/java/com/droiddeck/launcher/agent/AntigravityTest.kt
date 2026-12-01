package com.droiddeck.launcher.agent

import com.droiddeck.launcher.agent.AgentHost.Entry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class AntigravityTest {
    private val session = "13d3249b-7c15-4c44-a704-ae88318d3ad1"

    private fun json(line: String) = JSONObject(line)
    private fun update(u: String) = """{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"$session","update":$u}}"""

    private fun opened(options: AgentHarness.Options = AgentHarness.Options()): Pair<Antigravity.Protocol, Int> {
        val p = Antigravity.Protocol()
        var line = p.input("hi", null, options, started = true).single()
        var result = "{}"
        while (true) {
            val request = json(line)
            if (request.getString("method") == "session/prompt") return p to request.getInt("id")
            if (request.getString("method") == "session/new") result = """{"sessionId":"$session"}"""
            line = p.parse("""{"jsonrpc":"2.0","id":${request.getInt("id")},"result":$result}""")!!.reply.single()
        }
    }

    @Test fun registeredAsAHarnessWithExpectedMetadata() {
        assertTrue(Antigravity in AgentHarness.all)
        assertEquals(Antigravity, AgentHarness.byId("antigravity"))
        assertEquals("/root/.local/bin/agy", Antigravity.binary)
        assertEquals("root/.gemini/config/skills", Antigravity.skills)
        assertEquals("root/.gemini/AGENTS.md", Antigravity.instructions)
        assertTrue(Antigravity.plans)
        assertEquals(listOf("low", "medium", "high", "xhigh", "max"), Antigravity.efforts)
        assertTrue(Antigravity.providers.isEmpty())
    }

    @Test fun turnFlagsRespectPermissionAndPlanMode() {
        val ask = Antigravity.turn("hi", null, AgentHarness.Options(permission = AgentHarness.ASK))
        assertTrue(Antigravity.binary in ask)
        assertTrue("acp" in ask)
        assertFalse("--dangerously-skip-permissions" in ask)

        val edits = Antigravity.turn("hi", null, AgentHarness.Options(permission = AgentHarness.EDITS))
        assertFalse("--dangerously-skip-permissions" in edits)

        val full = Antigravity.turn("hi", null, AgentHarness.Options(permission = AgentHarness.FULL))
        assertTrue("--dangerously-skip-permissions" in full)

        val fullPlan = Antigravity.turn("hi", null, AgentHarness.Options(permission = AgentHarness.FULL, plan = true))
        assertFalse("--dangerously-skip-permissions" in fullPlan)
    }

    @Test fun newSessionSetsModelThoughtLevelAndModeBeforePrompt() {
        val p = Antigravity.Protocol()
        val init = json(p.input("hi", null, AgentHarness.Options(model = "gemini-4-neon", effort = "xhigh", permission = AgentHarness.EDITS, brief = "brief", workdir = "/root/DroidDeck"), started = true).single())
        assertEquals("initialize", init.getString("method"))
        val newReq = json(p.parse("""{"jsonrpc":"2.0","id":${init.getInt("id")},"result":{"protocolVersion":1}}""")!!.reply.single())
        assertEquals("session/new", newReq.getString("method"))
        assertEquals("/root/DroidDeck", newReq.getJSONObject("params").getString("cwd"))
        val created = p.parse("""{"jsonrpc":"2.0","id":${newReq.getInt("id")},"result":{"sessionId":"$session","configOptions":[]}}""")!!
        assertEquals(session, created.conversation)

        val sent = mutableListOf<JSONObject>()
        var line = created.reply.single()
        while (true) {
            val request = json(line)
            sent += request
            if (request.getString("method") == "session/prompt") break
            // A refused thought_level does not stop the turn.
            val refused = request.getJSONObject("params").getString("configId") == "thought_level"
            val answer = if (refused) """"error":{"code":-32602,"message":"unsupported"}""" else """"result":{}"""
            line = p.parse("""{"jsonrpc":"2.0","id":${request.getInt("id")},$answer}""")!!.reply.single()
        }
        assertEquals(
            listOf("model" to "gemini-4-neon", "thought_level" to "xhigh", "mode" to "accept-edits"),
            sent.dropLast(1).map { it.getJSONObject("params").let { o -> o.getString("configId") to o.getString("value") } },
        )
        assertEquals("brief\n\nhi", sent.last().getJSONObject("params").getJSONArray("prompt").getJSONObject(0).getString("text"))

        val next = json(p.input("two", session, AgentHarness.Options(brief = "brief"), started = false).single())
        assertEquals("session/prompt", next.getString("method"))
        assertEquals("two", next.getJSONObject("params").getJSONArray("prompt").getJSONObject(0).getString("text"))
    }

    @Test fun resumedSessionUsesPlanModeAndFailsIfModeIsRefused() {
        val p = Antigravity.Protocol()
        val init = json(p.input("hi", session, AgentHarness.Options(plan = true), started = true).single())
        val resume = json(p.parse("""{"jsonrpc":"2.0","id":${init.getInt("id")},"result":{}}""")!!.reply.single())
        assertEquals("session/resume", resume.getString("method"))
        assertEquals(session, resume.getJSONObject("params").getString("sessionId"))
        val resumed = p.parse("""{"jsonrpc":"2.0","id":${resume.getInt("id")},"result":{"sessionId":"$session"}}""")!!
        assertEquals(session, resumed.conversation)
        val mode = json(resumed.reply.single())
        assertEquals("mode", mode.getJSONObject("params").getString("configId"))
        assertEquals("plan", mode.getJSONObject("params").getString("value"))
        assertEquals(
            listOf(Entry.Finished("Invalid mode")),
            p.parse("""{"jsonrpc":"2.0","id":${mode.getInt("id")},"error":{"code":-32602,"message":"Invalid mode"}}""")!!.entries,
        )
    }

    @Test fun toolCallsDiffsAndUsageMapToEntries() {
        val (p, prompt) = opened()
        assertEquals("Checking", p.parse(update("""{"sessionUpdate":"agent_thought_chunk","content":{"type":"text","text":"Checking"}}"""))!!.thinking)

        val runStart = p.parse(update(
            """{"sessionUpdate":"tool_call","toolCallId":"c1","name":"run_command","status":"in_progress","kind":"execute","title":"echo hi","rawInput":{"CommandLine":"echo hi","WaitMsBeforeAsync":5000}}""",
        ))!!
        assertEquals(listOf(Entry.Thought("Checking"), Entry.Used("c1", "Bash", "echo hi", "echo hi")), runStart.entries)

        val runDone = p.parse(update(
            """{"sessionUpdate":"tool_call_update","toolCallId":"c1","name":"run_command","status":"completed","kind":"execute","title":"echo hi","rawInput":{"CommandLine":"echo hi"},"rawOutput":{"output":"hi\n","exit_code":0}}""",
        ))!!
        assertEquals(Entry.Result("c1", "hi\n", false), runDone.entries[1])

        val runErr = p.parse(update(
            """{"sessionUpdate":"tool_call_update","toolCallId":"c1","name":"run_command","status":"completed","kind":"execute","rawInput":{"CommandLine":"false"},"rawOutput":{"output":"failed","exit_code":1}}""",
        ))!!
        assertEquals(Entry.Result("c1", "failed", true), runErr.entries[1])

        val readDone = p.parse(update(
            """{"sessionUpdate":"tool_call_update","toolCallId":"c2","name":"read_file","status":"completed","kind":"read","rawInput":{"Path":"/tmp/a.txt"},"rawOutput":"1: hello"}""",
        ))!!
        assertEquals("Read", (readDone.entries[0] as Entry.Used).tool)
        assertEquals("/tmp/a.txt", (readDone.entries[0] as Entry.Used).detail)
        assertEquals(Entry.Result("c2", "1: hello", false), readDone.entries[1])

        val editDone = p.parse(update(
            """{"sessionUpdate":"tool_call_update","toolCallId":"c3","name":"edit_file","status":"completed","kind":"edit","rawInput":{"Path":"/tmp/a.txt","Target":"hello","Replacement":"droiddeck"},"rawOutput":{},"content":[{"type":"diff","path":"/tmp/a.txt","oldText":"hello\n","newText":"droiddeck\n"}]}""",
        ))!!
        assertEquals(Entry.Used("c3", "Edit", "/tmp/a.txt", "/tmp/a.txt\n-hello\n+droiddeck"), editDone.entries[0])
        assertEquals(Entry.Result("c3", "", false), editDone.entries[1])

        val writeDone = p.parse(update(
            """{"sessionUpdate":"tool_call_update","toolCallId":"c3b","name":"write_file","status":"completed","kind":"edit","rawInput":{"Path":"/tmp/new.txt","Content":"first line\n"},"rawOutput":{},"content":[{"type":"diff","path":"/tmp/new.txt","oldText":null,"newText":"first line\n"}]}""",
        ))!!
        assertEquals(Entry.Used("c3b", "Write", "/tmp/new.txt", "/tmp/new.txt\n+first line"), writeDone.entries[0])

        val denied = p.parse(update(
            """{"sessionUpdate":"tool_call_update","toolCallId":"c4","name":"run_command","status":"failed","kind":"execute","rawInput":{"CommandLine":"rm -rf /"}}""",
        ))!!
        assertEquals(Entry.Result("c4", DENIED, true), denied.entries[1])

        assertEquals("Done.", p.parse(update("""{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"Done."}}"""))!!.text)
        val usage = p.parse(update("""{"sessionUpdate":"usage_update","used":12080,"size":1048576}"""))!!
        assertEquals(12080L, usage.context)
        assertEquals(1_048_576L, usage.window)

        val end = p.parse("""{"jsonrpc":"2.0","id":$prompt,"result":{"stopReason":"end_turn","usage":{"inputTokens":16104,"outputTokens":260,"cachedReadTokens":19191,"thoughtTokens":52}}}""")!!
        assertEquals(listOf(Entry.Said("Done."), Entry.Finished(null)), end.entries)
        assertEquals(16104L + 19191, end.usage!!.inputTokens)
        assertEquals(260L + 52, end.usage!!.outputTokens)
        assertFalse(Antigravity.sessionCost)
    }

    @Test fun permissionRequestsPreserveStringIdsAndUseServerOptionIds() {
        val (p, _) = opened()
        val bashReq = p.parse(
            """{"jsonrpc":"2.0","id":"1","method":"session/request_permission","params":{"sessionId":"$session","toolCall":{"toolCallId":"c1","name":"run_command","kind":"execute","title":"echo hi","rawInput":{"CommandLine":"echo hi"}},"options":[{"optionId":"allow","name":"Allow","kind":"allow_once"},{"optionId":"deny","name":"Deny","kind":"reject_once"}]}}""",
        )!!.approval!!
        assertEquals("1", bashReq.id)
        assertEquals("Bash", bashReq.tool)
        assertEquals("echo hi", bashReq.detail)
        assertEquals("echo hi", bashReq.input)

        val allow = json(p.answer(bashReq, allow = true))
        assertEquals("1", allow.get("id"))
        assertEquals("allow", allow.getJSONObject("result").getJSONObject("outcome").getString("optionId"))

        val deny = json(p.answer(bashReq, allow = false))
        assertEquals("1", deny.get("id"))
        assertEquals("deny", deny.getJSONObject("result").getJSONObject("outcome").getString("optionId"))

        val editReq = p.parse(
            """{"jsonrpc":"2.0","id":"2","method":"session/request_permission","params":{"sessionId":"$session","toolCall":{"toolCallId":"c2","name":"edit_file","kind":"edit","rawInput":{"Path":"/tmp/a.txt","Target":"old","Replacement":"new"},"content":[{"type":"diff","path":"/tmp/a.txt","oldText":"old\n","newText":"new\n"}]},"options":[{"optionId":"allow","kind":"allow_once"},{"optionId":"deny","kind":"reject_once"}]}}""",
        )!!.approval!!
        assertEquals("Edit", editReq.tool)
        assertEquals("/tmp/a.txt", editReq.detail)
        assertEquals("/tmp/a.txt\n-old\n+new", editReq.input)

        val unsupported = json(p.parse("""{"jsonrpc":"2.0","id":"3","method":"fs/write_text_file","params":{}}""")!!.reply.single())
        assertEquals("3", unsupported.get("id"))
        assertTrue(unsupported.has("error"))
        assertNull(p.parse("not json"))
    }

    @Test fun modelsAreParsedAndCachedFromAcpOptions() {
        val root = Files.createTempDirectory("rootfs").toFile()
        assertEquals(emptyList<AgentHarness.Model>(), Antigravity.models(root))
        val cache = File(root, "root/.cache/droiddeck/antigravity-models.json").apply { parentFile!!.mkdirs() }
        cache.writeText("""[{"value":"gemini-4-neon","name":"Gemini 4 Neon"},{"value":"gemini-4-carbon","name":"Gemini 4 Carbon"}]""")
        assertEquals(
            listOf(
                AgentHarness.Model("gemini-4-neon", "Gemini 4 Neon"),
                AgentHarness.Model("gemini-4-carbon", "Gemini 4 Carbon"),
            ),
            Antigravity.models(root),
        )
    }

    @Test fun signInAndSignedInUsePythonAcpOAuthFlow() {
        assertEquals("python3", Antigravity.signedIn[0])
        assertEquals(Antigravity.binary, Antigravity.signedIn[3])
        assertEquals("/root/.cache/droiddeck/antigravity-models.json", Antigravity.signedIn[4])
        assertTrue(Antigravity.signedIn[2].contains("session/new"))
        assertTrue(Antigravity.signedIn[2].contains("session/close"))

        assertEquals("python3", Antigravity.signIn[0])
        assertEquals(Antigravity.binary, Antigravity.signIn[3])
        assertEquals("/root/.local/bin/android-open", Antigravity.signIn[4])
        assertTrue(Antigravity.signIn[2].contains("oauth-personal"))
        assertTrue(Antigravity.signIn[2].contains("xdg-open"))
    }
}
