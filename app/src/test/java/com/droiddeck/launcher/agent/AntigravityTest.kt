package com.droiddeck.launcher.agent

import com.droiddeck.launcher.agent.AgentHost.Entry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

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

    private fun configSent(options: AgentHarness.Options, refuseConfig: String? = null): Pair<List<Pair<String, String>>, AgentEvent?> {
        val p = Antigravity.Protocol()
        val init = json(p.input("hi", null, options, started = true).single())
        val newReq = json(p.parse("""{"jsonrpc":"2.0","id":${init.getInt("id")},"result":{"protocolVersion":1}}""")!!.reply.single())
        var line = p.parse("""{"jsonrpc":"2.0","id":${newReq.getInt("id")},"result":{"sessionId":"$session"}}""")!!.reply.single()
        val configs = mutableListOf<Pair<String, String>>()
        while (true) {
            val request = json(line)
            if (request.getString("method") == "session/prompt") return configs to null
            val params = request.getJSONObject("params")
            val id = params.getString("configId")
            configs += id to params.getString("value")
            val answer = if (id == refuseConfig) """"error":{"code":-32602,"message":"refused $id"}""" else """"result":{}"""
            val event = p.parse("""{"jsonrpc":"2.0","id":${request.getInt("id")},$answer}""")!!
            if (event.reply.isEmpty()) return configs to event
            line = event.reply.single()
        }
    }

    @Test fun turnFlagsOnlySkipPermissionsOutsidePlanMode() {
        assertEquals(Antigravity, AgentHarness.byId("antigravity"))
        val ask = Antigravity.turn("hi", null, AgentHarness.Options(permission = AgentHarness.ASK))
        assertTrue(Antigravity.binary in ask)
        assertTrue("acp" in ask)
        assertFalse("--dangerously-skip-permissions" in ask)

        val edits = Antigravity.turn("hi", null, AgentHarness.Options(permission = AgentHarness.EDITS))
        assertFalse("--dangerously-skip-permissions" in edits)

        val full = Antigravity.turn("hi", null, AgentHarness.Options(permission = AgentHarness.FULL))
        assertTrue("--dangerously-skip-permissions" in full)

        // Plan mode overrides FULL so a planning turn never bypasses permissions.
        val fullPlan = Antigravity.turn("hi", null, AgentHarness.Options(permission = AgentHarness.FULL, plan = true))
        assertFalse("--dangerously-skip-permissions" in fullPlan)
    }

    @Test fun configOptionsMapThoughtLevelAndModesAndSurviveRefusedEffort() {
        val (editsConfigs, editsErr) = configSent(
            AgentHarness.Options(model = "gemini-4-neon", effort = "xhigh", permission = AgentHarness.EDITS),
            refuseConfig = "thought_level",
        )
        assertEquals(listOf("model" to "gemini-4-neon", "thought_level" to "xhigh", "mode" to "accept-edits"), editsConfigs)
        assertEquals(null, editsErr)

        val (askConfigs, _) = configSent(AgentHarness.Options(permission = AgentHarness.ASK))
        assertEquals(listOf("mode" to "default"), askConfigs)

        val (planConfigs, planErr) = configSent(AgentHarness.Options(permission = AgentHarness.EDITS, plan = true), refuseConfig = "mode")
        assertEquals(listOf("mode" to "plan"), planConfigs)
        assertEquals(listOf(Entry.Finished("refused mode")), planErr!!.entries)
    }

    @Test fun toolCallsMapAntigravityPayloadsDiffsAndExitCodes() {
        val (p, _) = opened()

        val runOk = p.parse(update(
            """{"sessionUpdate":"tool_call_update","toolCallId":"c1","name":"run_command","status":"completed","kind":"execute","rawInput":{"CommandLine":"echo hi"},"rawOutput":{"output":"hi\n","exit_code":0}}""",
        ))!!
        assertEquals(Entry.Used("c1", "Bash", "echo hi", "echo hi"), runOk.entries[0])
        assertEquals(Entry.Result("c1", "hi\n", false), runOk.entries[1])

        val runErr = p.parse(update(
            """{"sessionUpdate":"tool_call_update","toolCallId":"c1b","name":"run_command","status":"completed","kind":"execute","rawInput":{"CommandLine":"false"},"rawOutput":{"output":"failed","exit_code":1}}""",
        ))!!
        assertEquals(Entry.Result("c1b", "failed", true), runErr.entries[1])

        // read_file returns rawOutput as a JSON string rather than an object.
        val readDone = p.parse(update(
            """{"sessionUpdate":"tool_call_update","toolCallId":"c2","name":"read_file","status":"completed","kind":"read","rawInput":{"Path":"/tmp/a.txt"},"rawOutput":"1: hello"}""",
        ))!!
        assertEquals("Read", (readDone.entries[0] as Entry.Used).tool)
        assertEquals("/tmp/a.txt", (readDone.entries[0] as Entry.Used).detail)
        assertEquals(Entry.Result("c2", "1: hello", false), readDone.entries[1])

        val editFromDiff = p.parse(update(
            """{"sessionUpdate":"tool_call_update","toolCallId":"c3","name":"edit_file","status":"completed","kind":"edit","rawInput":{"Path":"/tmp/a.txt","Target":"hello","Replacement":"droiddeck"},"rawOutput":{},"content":[{"type":"diff","path":"/tmp/a.txt","oldText":"hello\n","newText":"droiddeck\n"}]}""",
        ))!!
        assertEquals(Entry.Used("c3", "Edit", "/tmp/a.txt", "/tmp/a.txt\n-hello\n+droiddeck"), editFromDiff.entries[0])

        val editFromRaw = p.parse(update(
            """{"sessionUpdate":"tool_call","toolCallId":"c3b","name":"edit_file","status":"in_progress","kind":"edit","rawInput":{"Path":"/tmp/b.txt","Target":"old","Replacement":"new"}}""",
        ))!!
        assertEquals(Entry.Used("c3b", "Edit", "/tmp/b.txt", "/tmp/b.txt\n-old\n+new"), editFromRaw.entries.single())

        // New files arrive with oldText: null in ACP diff blocks; org.json optString would turn null into "null".
        val writeFromNullOld = p.parse(update(
            """{"sessionUpdate":"tool_call_update","toolCallId":"c4","name":"write_file","status":"completed","kind":"edit","rawInput":{"Path":"/tmp/new.txt","Content":"first line\n"},"rawOutput":{},"content":[{"type":"diff","path":"/tmp/new.txt","oldText":null,"newText":"first line\n"}]}""",
        ))!!
        assertEquals(Entry.Used("c4", "Write", "/tmp/new.txt", "/tmp/new.txt\n+first line"), writeFromNullOld.entries[0])

        val writeFromRaw = p.parse(update(
            """{"sessionUpdate":"tool_call","toolCallId":"c4b","name":"write_file","status":"in_progress","kind":"edit","rawInput":{"Path":"/tmp/new2.txt","Content":"alpha\nbeta"}}""",
        ))!!
        assertEquals(Entry.Used("c4b", "Write", "/tmp/new2.txt", "/tmp/new2.txt\n+alpha\n+beta"), writeFromRaw.entries.single())

        val customTool = p.parse(update(
            """{"sessionUpdate":"tool_call","toolCallId":"c5","name":"custom_probe","status":"in_progress","kind":"other","rawInput":{"DirectoryPath":"/root/DroidDeck"}}""",
        ))!!
        assertEquals("CustomProbe", (customTool.entries.single() as Entry.Used).tool)
        assertEquals("/root/DroidDeck", (customTool.entries.single() as Entry.Used).detail)

        val failedWithReason = p.parse(update(
            """{"sessionUpdate":"tool_call_update","toolCallId":"c6","name":"run_command","status":"failed","kind":"execute","rawInput":{"CommandLine":"bad"},"rawOutput":{"error":"command timed out"}}""",
        ))!!
        assertEquals(Entry.Result("c6", "command timed out", true), failedWithReason.entries[1])

        val deniedWithoutOutput = p.parse(update(
            """{"sessionUpdate":"tool_call_update","toolCallId":"c7","name":"run_command","status":"failed","kind":"execute","rawInput":{"CommandLine":"rm -rf /"}}""",
        ))!!
        assertEquals(Entry.Result("c7", DENIED, true), deniedWithoutOutput.entries[1])
    }

    @Test fun permissionRequestsPreserveStringIdsAndReadServerOptionIds() {
        val (p, _) = opened()
        val bashReq = p.parse(
            """{"jsonrpc":"2.0","id":"req-1","method":"session/request_permission","params":{"sessionId":"$session","toolCall":{"toolCallId":"c1","name":"run_command","kind":"execute","title":"echo hi","rawInput":{"CommandLine":"echo hi"}},"options":[{"optionId":"allow_this_once","name":"Allow","kind":"allow_once"},{"optionId":"reject_this_once","name":"Deny","kind":"reject_once"}]}}""",
        )!!.approval!!
        assertEquals("req-1", bashReq.id)
        assertEquals("Bash", bashReq.tool)
        assertEquals("echo hi", bashReq.detail)
        assertEquals("echo hi", bashReq.input)

        val allow = json(p.answer(bashReq, allow = true))
        assertEquals("req-1", allow.get("id"))
        assertEquals("allow_this_once", allow.getJSONObject("result").getJSONObject("outcome").getString("optionId"))

        val deny = json(p.answer(bashReq, allow = false))
        assertEquals("req-1", deny.get("id"))
        assertEquals("reject_this_once", deny.getJSONObject("result").getJSONObject("outcome").getString("optionId"))

        val editReq = p.parse(
            """{"jsonrpc":"2.0","id":"req-2","method":"session/request_permission","params":{"sessionId":"$session","toolCall":{"toolCallId":"c2","name":"edit_file","kind":"edit","rawInput":{"Path":"/tmp/a.txt"},"content":[{"type":"diff","path":"/tmp/a.txt","oldText":"old\n","newText":"new\n"}]},"options":[{"optionId":"allow","kind":"allow_once"},{"optionId":"deny","kind":"reject_once"}]}}""",
        )!!.approval!!
        assertEquals("Edit", editReq.tool)
        assertEquals("/tmp/a.txt\n-old\n+new", editReq.input)

        val writeReq = p.parse(
            """{"jsonrpc":"2.0","id":"req-3","method":"session/request_permission","params":{"sessionId":"$session","toolCall":{"toolCallId":"c3","name":"write_file","kind":"edit","rawInput":{"Path":"/tmp/new.txt"},"content":[{"type":"diff","path":"/tmp/new.txt","oldText":null,"newText":"hello\n"}]},"options":[{"optionId":"allow","kind":"allow_once"},{"optionId":"deny","kind":"reject_once"}]}}""",
        )!!.approval!!
        assertEquals("Write", writeReq.tool)
        assertEquals("/tmp/new.txt\n+hello", writeReq.input)
    }

    @Test fun modelsCacheParsesFallbacksIgnoresCorruptJsonAndRefreshesOnChange() {
        val root = Files.createTempDirectory("rootfs").toFile()
        assertEquals(emptyList<AgentHarness.Model>(), Antigravity.models(root))

        val cache = File(root, "root/.cache/droiddeck/antigravity-models.json").apply { parentFile!!.mkdirs() }
        cache.writeText("{not json")
        assertEquals(emptyList<AgentHarness.Model>(), Antigravity.models(root))

        cache.writeText("""[{"value":"gemini-4-neon","name":"Gemini 4 Neon"},{"modelId":"gemini-4-carbon"}]""")
        cache.setLastModified(1_000_000L)
        assertEquals(
            listOf(
                AgentHarness.Model("gemini-4-neon", "Gemini 4 Neon"),
                AgentHarness.Model("gemini-4-carbon", "gemini-4-carbon"),
            ),
            Antigravity.models(root),
        )

        cache.writeText("""[{"value":"gemini-4-hydrogen","name":"Gemini 4 Hydrogen"}]""")
        cache.setLastModified(2_000_000L)
        assertEquals(listOf(AgentHarness.Model("gemini-4-hydrogen", "Gemini 4 Hydrogen")), Antigravity.models(root))
    }

    private fun hasPython3(): Boolean = runCatching {
        ProcessBuilder("python3", "--version").start().waitFor(5, TimeUnit.SECONDS)
    }.getOrDefault(false)

    @Test fun signedInScriptCachesModelsCleansSessionAndFailsWhenUnauthenticated() {
        assumeTrue("python3 required", hasPython3())
        val root = Files.createTempDirectory("agy-signedin").toFile()
        val home = File(root, "root").apply { mkdirs() }
        val cache = File(home, ".cache/droiddeck/antigravity-models.json")
        val fakeAgy = File(root, "fake-agy").apply {
            writeText(
                """
                #!/usr/bin/env python3
                import json, os, sys
                mode = os.environ.get("FAKE_AGY_MODE", "auth")
                for line in sys.stdin:
                    msg = json.loads(line)
                    m, i = msg.get("method"), msg.get("id")
                    if m == "initialize":
                        print(json.dumps({"jsonrpc": "2.0", "id": i, "result": {"protocolVersion": 1}}), flush=True)
                    elif m == "session/new":
                        if mode != "auth":
                            print(json.dumps({"jsonrpc": "2.0", "id": i, "error": {"code": -32000, "message": "Authentication required"}}), flush=True)
                        else:
                            cdir = os.path.expanduser("~/.gemini/antigravity-cli/conversations")
                            os.makedirs(cdir, exist_ok=True)
                            for s in ("", "-wal", "-shm"):
                                open(os.path.join(cdir, f"probe-1.db{s}"), "w").close()
                            print(json.dumps({"jsonrpc": "2.0", "id": i, "result": {
                                "sessionId": "probe-1",
                                "configOptions": [{"id": "model", "options": [{"value": "gemini-4-neon", "name": "Gemini 4 Neon"}]}],
                            }}), flush=True)
                    elif m == "session/close":
                        print(json.dumps({"jsonrpc": "2.0", "id": i, "result": {}}), flush=True)
                """.trimIndent() + "\n",
            )
            setExecutable(true)
        }

        fun runCheck(mode: String): Pair<Int, String> {
            val pb = ProcessBuilder(Antigravity.signedIn.dropLast(2) + listOf(fakeAgy.path, cache.path))
            pb.redirectErrorStream(true)
            pb.environment()["HOME"] = home.path
            pb.environment()["FAKE_AGY_MODE"] = mode
            val proc = pb.start()
            val out = proc.inputStream.bufferedReader().readText().trim()
            assertTrue(proc.waitFor(10, TimeUnit.SECONDS))
            return proc.exitValue() to out
        }

        val (unauthCode, unauthOut) = runCheck("unauth")
        assertEquals(1, unauthCode)
        assertEquals("Authentication required", unauthOut)
        assertFalse(cache.exists())

        val (authCode, _) = runCheck("auth")
        assertEquals(0, authCode)
        assertEquals(listOf(AgentHarness.Model("gemini-4-neon", "Gemini 4 Neon")), Antigravity.models(root))
        assertEquals(emptyList<String>(), File(home, ".gemini/antigravity-cli/conversations").list()?.toList().orEmpty())
    }

    @Test fun signInScriptShimsXdgOpenWithDisplayAndReportsAuthResult() {
        assumeTrue("python3 required", hasPython3())
        val root = Files.createTempDirectory("agy-signin").toFile()
        val home = File(root, "root").apply { mkdirs() }
        val opened = File(root, "opened-url")
        val fakeOpener = File(root, "android-open").apply {
            writeText("#!/bin/sh\nprintf '%s' \"\$1\" > '${opened.path}'\n")
            setExecutable(true)
        }
        val fakeAgy = File(root, "fake-agy").apply {
            writeText(
                """
                #!/usr/bin/env python3
                import json, os, subprocess, sys
                for line in sys.stdin:
                    msg = json.loads(line)
                    m, i = msg.get("method"), msg.get("id")
                    if m == "initialize":
                        print(json.dumps({"jsonrpc": "2.0", "id": i, "result": {"protocolVersion": 1}}), flush=True)
                    elif m == "authenticate":
                        assert msg["params"]["methodId"] == "oauth-personal"
                        assert os.environ.get("DISPLAY"), "DISPLAY not set"
                        subprocess.check_call(["xdg-open", "https://accounts.google.com/o/oauth2/auth?probe=1"])
                        if os.environ.get("FAKE_AGY_FAIL") == "1":
                            print(json.dumps({"jsonrpc": "2.0", "id": i, "error": {"code": -32800, "message": "Sign-in was cancelled."}}), flush=True)
                        else:
                            print(json.dumps({"jsonrpc": "2.0", "id": i, "result": {}}), flush=True)
                """.trimIndent() + "\n",
            )
            setExecutable(true)
        }

        fun runSignIn(fail: Boolean): Pair<Int, String> {
            val pb = ProcessBuilder(Antigravity.signIn.dropLast(2) + listOf(fakeAgy.path, fakeOpener.path))
            pb.redirectErrorStream(true)
            pb.environment().remove("DISPLAY")
            pb.environment()["HOME"] = home.path
            if (fail) pb.environment()["FAKE_AGY_FAIL"] = "1"
            val proc = pb.start()
            val out = proc.inputStream.bufferedReader().readText().trim()
            assertTrue(proc.waitFor(10, TimeUnit.SECONDS))
            return proc.exitValue() to out
        }

        val (okCode, okOut) = runSignIn(fail = false)
        assertEquals(0, okCode)
        assertTrue(okOut.contains("Opening browser"))
        assertEquals("https://accounts.google.com/o/oauth2/auth?probe=1", opened.readText())

        val (failCode, failOut) = runSignIn(fail = true)
        assertEquals(1, failCode)
        assertTrue(failOut.contains("Sign-in was cancelled."))
    }
}
