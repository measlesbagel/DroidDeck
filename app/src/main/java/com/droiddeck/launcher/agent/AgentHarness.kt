package com.droiddeck.launcher.agent

import androidx.annotation.StringRes
import androidx.annotation.VisibleForTesting
import com.droiddeck.launcher.R
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** One coding agent CLI in the Linux userland, run as a process that takes its turns over stdin (see [AgentProtocol]). */
interface AgentHarness {
    val id: String
    val name: String
    /** Absolute guest path of the CLI. */
    val binary: String
    /** Guest paths of everything the CLI needs installed, [binary] included. */
    val files: List<String> get() = listOf(binary)
    /** A guest shell script that installs the CLI. */
    val install: String
    /** A guest command whose exit status is 0 when the CLI is signed in. */
    val signedIn: List<String>
    /** A guest command that signs in through $BROWSER. */
    val signIn: List<String>
    /**
     * APIs the CLI reaches with a key pasted into DroidDeck, for a CLI whose own sign-in is a terminal
     * prompt; empty when it signs in through [signIn].
     */
    val providers: List<Provider> get() = emptyList()
    /** Ids of the [providers] with a key saved under [rootfs]. */
    fun keys(rootfs: File): Set<String> = emptySet()
    /**
     * Saves [key] for [provider]. A [Provider.custom] one also takes the [endpoint] it is served from, and
     * [get] fetches a URL from the userland, with the key as a bearer token when it is not null.
     */
    fun saveKey(rootfs: File, provider: Provider, key: String, endpoint: String? = null, get: (String, String?) -> String = { url, _ -> error("Cannot reach $url") }) {}
    fun removeKey(rootfs: File, provider: Provider) {}
    /** Whether the CLI has models that need no account; [useFree] then counts as signed in. */
    val free: Boolean get() = false
    fun useFree(rootfs: File) {}
    /** Usage reports the conversation's whole cost rather than the turn's. */
    val sessionCost: Boolean get() = false
    /** Whether [Options.plan] means anything to this CLI. */
    val plans: Boolean
    /** Reasoning effort levels the CLI accepts, lowest first; empty when it has none. */
    val efforts: List<String>
    /** Models to offer besides the CLI's default; [rootfs] is where the CLI's own files can be read. */
    fun models(rootfs: File): List<Model>
    /** How the CLI may run its tools, the one that asks before each action first and the default. */
    val permissions: List<Permission>
    /** The guest command of the process that runs the conversation's turns; [conversation] is null for a new one. */
    fun turn(message: String, conversation: String?, options: Options): List<String>
    /** A new reader for one [turn] process; it keeps what that process has said so far. */
    fun protocol(): AgentProtocol
    /** The folder, under the userland's root, where the CLI loads user skills (`<name>/SKILL.md`). */
    val skills: String
    /** The CLI's global instructions file under the userland's root, where DroidDeck keeps its rules in a marked block. */
    val instructions: String
    /** Sets the CLI's own defaults in the userland before it runs; [rootfs] is the userland's root. */
    fun prepare(rootfs: File) {}
    /** Context and plan limits the CLI keeps on disk rather than printing, read once a turn of [conversation] is done. */
    fun usage(rootfs: File, conversation: String?): AgentEvent? = null

    data class Model(val id: String, val label: String)

    /** An API reached with a key; [keyPage] is where the key is made, and a [custom] one is any OpenAI-compatible server. */
    data class Provider(val id: String, val name: String, val keyPage: String? = null, val custom: Boolean = false)

    /** A permission mode; [id] is DroidDeck's own name for it, which each CLI maps to its flags. */
    data class Permission(val id: String, @StringRes val label: Int, @StringRes val hint: Int)

    data class Options(
        val model: String? = null, val plan: Boolean = false, val brief: String? = null, val effort: String? = null,
        val permission: String = ASK, val workdir: String = "/root",
    )

    companion object {
        const val ASK = "ask"
        const val EDITS = "edits"
        const val AUTO = "auto"
        const val DONT_ASK = "dontask"
        const val FULL = "full"

        val all: List<AgentHarness> = listOf(ClaudeCode, Codex, OpenCode, Antigravity)
        fun byId(id: String?): AgentHarness = all.firstOrNull { it.id == id } ?: ClaudeCode
    }
}

/** What goes to one CLI process's stdin, and what its output lines mean. */
interface AgentProtocol {
    /**
     * The lines that start a turn of [message]; [started] is true for a process that has just been started. The
     * process stays open between turns, so work it started in the background can wake it.
     */
    fun input(message: String, conversation: String?, options: AgentHarness.Options, started: Boolean): List<String>
    /** One line of the process's output, or null when it carries nothing to show. */
    fun parse(line: String): AgentEvent?
    /** The line that answers [approval]. */
    fun answer(approval: AgentHost.Approval, allow: Boolean): String
}

/** The message a CLI tells its model when the user denies a tool call. */
internal const val DENIED = "The user denied this tool call."

/** What one line of output carries: whole entries, or text still being written. */
data class AgentEvent(
    val conversation: String? = null,
    val entries: List<AgentHost.Entry> = emptyList(),
    val text: String? = null,
    val thinking: String? = null,
    /** Tokens the conversation's context holds after this step. */
    val context: Long? = null,
    /** Tokens the model's context can hold. */
    val window: Long? = null,
    val limits: List<AgentHost.Limit>? = null,
    val usage: AgentHost.Usage? = null,
    /** This ends a turn the CLI started itself, such as the answer to a finished background task. */
    val background: Boolean = false,
    /** The error a background turn ended with, if it failed. */
    val backgroundError: String? = null,
    /** Lines to write to the process's stdin right away, the next step of a request it has answered. */
    val reply: List<String> = emptyList(),
    /** A tool call that waits for the user to allow it. */
    val approval: AgentHost.Approval? = null,
    /** The id of an approval the CLI no longer waits for. */
    val resolved: String? = null,
)

/** Shared Agent Client Protocol (ACP) v1 JSON-RPC client over stdio. */
internal abstract class AcpProtocol : AgentProtocol {
    private enum class Stage { INIT, SESSION, CONFIG, PROMPT, IDLE }

    private var next = 1
    private var stage = Stage.IDLE
    private var pending = -1
    private var session: String? = null
    private var resume: String? = null
    private var cwd = "/root"
    private val queue = ArrayDeque<(String) -> JSONObject>()
    private val said = StringBuilder()
    private val thought = StringBuilder()
    protected val names = mutableMapOf<String, String>()
    private val used = mutableMapOf<String, AgentHost.Entry.Used>()
    private var cost = 0.0
    private var started = 0L
    private var configuring = ""
    private var configured = false

    protected abstract fun configOptions(options: AgentHarness.Options): List<Pair<String, String>>
    protected abstract fun approval(id: Any, params: JSONObject): AgentHost.Approval
    protected abstract fun toolEntry(id: String, name: String, input: JSONObject, update: JSONObject): AgentHost.Entry.Used
    protected open fun toolNameFromUpdate(u: JSONObject): String? =
        if (u.optString("sessionUpdate") == "tool_call") u.optString("title") else null

    protected open fun resultOutput(u: JSONObject, rawObj: JSONObject?, failed: Boolean): Pair<String, Boolean> {
        if (failed) return (rawObj?.optString("error")?.ifEmpty { null } ?: content(u)) to true
        val exit = rawObj?.optJSONObject("metadata")?.opt("exit")
        val text = rawObj?.optString("output")?.ifEmpty { null } ?: content(u)
        return text to (exit is Number && exit.toInt() != 0)
    }

    override fun input(message: String, conversation: String?, options: AgentHarness.Options, started: Boolean): List<String> {
        val text = if (conversation == null && options.brief != null) "${options.brief}\n\n$message" else message
        val prompt = { id: String ->
            JSONObject().put("sessionId", id).put("prompt", JSONArray().put(JSONObject().put("type", "text").put("text", text)))
        }
        queue.clear()
        val known = session
        if (!started && known != null && configured) return listOf(send(Stage.PROMPT, "session/prompt", prompt(known)))
        for ((config, value) in configOptions(options)) {
            queue += { id: String -> JSONObject().put("sessionId", id).put("configId", config).put("value", value) }
        }
        queue += prompt
        // A session whose options were refused sets them all again before its next prompt.
        if (!started && known != null) return listOf(advance(known))
        resume = conversation
        cwd = options.workdir
        return listOf(send(Stage.INIT, "initialize", JSONObject().put("protocolVersion", 1).put("clientCapabilities", JSONObject())))
    }

    private fun send(stage: Stage, method: String, params: JSONObject): String {
        this.stage = stage
        pending = next++
        if (stage == Stage.PROMPT) started = System.currentTimeMillis()
        return JSONObject().put("jsonrpc", "2.0").put("id", pending).put("method", method).put("params", params).toString()
    }

    private fun advance(id: String): String {
        val make = queue.removeFirst()
        val params = make(id)
        configuring = params.optString("configId")
        configured = queue.isEmpty()
        return if (queue.isEmpty()) send(Stage.PROMPT, "session/prompt", params) else send(Stage.CONFIG, "session/set_config_option", params)
    }

    override fun parse(line: String): AgentEvent? {
        val o = runCatching { JSONObject(line) }.getOrNull() ?: return null
        val method = o.optString("method")
        val params = o.optJSONObject("params") ?: JSONObject()
        return when {
            method.isEmpty() -> response(o)
            o.has("id") -> request(o.get("id"), method, params)
            method == "session/update" -> update(params.optJSONObject("update") ?: return null)
            else -> null
        }
    }

    private fun response(o: JSONObject): AgentEvent? {
        if (o.optInt("id", -1) != pending) return null
        val error = o.optJSONObject("error")?.let { it.optJSONObject("data")?.optString("message")?.ifEmpty { null } ?: it.optString("message").ifEmpty { "error" } }
        val result = o.optJSONObject("result") ?: JSONObject()
        return when (stage) {
            Stage.INIT -> error?.let(::failed) ?: AgentEvent(reply = listOf(
                resume?.let { send(Stage.SESSION, "session/resume", JSONObject().put("sessionId", it).put("cwd", cwd).put("mcpServers", JSONArray())) }
                    ?: send(Stage.SESSION, "session/new", JSONObject().put("cwd", cwd).put("mcpServers", JSONArray())),
            ))
            Stage.SESSION -> {
                if (error != null) return failed(error)
                val id = result.optString("sessionId").ifEmpty { resume.orEmpty() }.takeIf { it.isNotEmpty() } ?: return failed("no session")
                session = id
                AgentEvent(id, reply = listOf(advance(id)))
            }
            // A model without effort levels refuses one and the turn goes on with its default; a refused
            // mode would run a plan turn as a build/default one, so it ends the turn instead.
            Stage.CONFIG -> if (error != null && configuring == "mode") failed(error) else AgentEvent(reply = listOf(advance(session ?: return null)))
            Stage.PROMPT -> {
                stage = Stage.IDLE
                val usage = result.optJSONObject("usage")
                val reason = result.optString("stopReason")
                AgentEvent(
                    session,
                    flush() + AgentHost.Entry.Finished(error ?: if (reason == "refusal") "refused" else null),
                    usage = AgentHost.Usage(
                        System.currentTimeMillis() - started, cost,
                        (usage?.optLong("inputTokens") ?: 0) + (usage?.optLong("cachedReadTokens") ?: 0),
                        (usage?.optLong("outputTokens") ?: 0) + (usage?.optLong("thoughtTokens") ?: 0),
                    ),
                )
            }
            Stage.IDLE -> null
        }
    }

    private fun failed(error: String): AgentEvent {
        stage = Stage.IDLE
        configured = false
        return AgentEvent(session, flush() + AgentHost.Entry.Finished(error))
    }

    private fun request(id: Any, method: String, params: JSONObject): AgentEvent {
        if (method != "session/request_permission") {
            // File writes and terminals stay with the CLI, which does them itself when the client declines.
            return AgentEvent(reply = listOf(JSONObject().put("id", id).put("jsonrpc", "2.0")
                .put("error", JSONObject().put("code", -32601).put("message", "DroidDeck cannot answer $method")).toString()))
        }
        return AgentEvent(session, flush(), approval = approval(id, params))
    }

    private fun update(u: JSONObject): AgentEvent? = when (u.optString("sessionUpdate")) {
        "agent_message_chunk" -> chunk(u)?.let { said.append(it); AgentEvent(session, text = it) }
        "agent_thought_chunk" -> chunk(u)?.let { thought.append(it); AgentEvent(session, thinking = it) }
        "tool_call", "tool_call_update" -> AgentEvent(session, flush() + tool(u))
        "usage_update" -> {
            u.optJSONObject("cost")?.optDouble("amount")?.takeIf { !it.isNaN() }?.let { cost = it }
            AgentEvent(session, context = u.optLong("used").takeIf { it > 0 }, window = u.optLong("size").takeIf { it > 0 })
        }
        else -> null
    }

    private fun chunk(u: JSONObject) = u.optJSONObject("content")?.takeIf { it.optString("type") == "text" }?.optString("text")?.takeIf { it.isNotEmpty() }

    private fun flush(): List<AgentHost.Entry> = buildList {
        thought.toString().trim().takeIf { it.isNotEmpty() }?.let { add(AgentHost.Entry.Thought(it)) }
        said.toString().trim().takeIf { it.isNotEmpty() }?.let { add(AgentHost.Entry.Said(it)) }
        thought.clear()
        said.clear()
    }

    private fun tool(u: JSONObject): List<AgentHost.Entry> {
        val id = u.optString("toolCallId")
        toolNameFromUpdate(u)?.let { names[id] = it }
        val input = u.optJSONObject("rawInput")?.takeIf { it.length() > 0 }
        val hasDiff = diffContent(u) != null
        val entry = if (input != null || hasDiff || used[id] == null) toolEntry(id, names[id].orEmpty(), input ?: JSONObject(), u) else used.getValue(id)
        used[id] = entry
        val raw = u.optJSONObject("rawOutput")
        return when (u.optString("status")) {
            "completed" -> {
                val (text, isError) = resultOutput(u, raw, failed = false)
                listOf(entry, AgentHost.Entry.Result(id, text, isError))
            }
            "failed" -> {
                val (text, _) = resultOutput(u, raw, failed = true)
                listOf(entry, AgentHost.Entry.Result(id, text, true))
            }
            else -> listOf(entry)
        }
    }

    protected fun content(u: JSONObject): String {
        val list = u.optJSONArray("content") ?: return ""
        return (0 until list.length()).mapNotNull { list.optJSONObject(it)?.optJSONObject("content")?.optString("text") }.joinToString("\n")
    }

    protected fun diffContent(u: JSONObject): Triple<String, String, String>? {
        val list = u.optJSONArray("content") ?: return null
        for (i in 0 until list.length()) {
            val block = list.optJSONObject(i)?.takeIf { it.optString("type") == "diff" } ?: continue
            val oldText = if (block.isNull("oldText")) "" else block.optString("oldText")
            val newText = if (block.isNull("newText")) "" else block.optString("newText")
            return Triple(block.optString("path"), oldText, newText)
        }
        return null
    }
}

/** Claude Code: `claude -p` with stream-json input and output, resumed by session id. */
object ClaudeCode : AgentHarness {
    override val id = "claude"
    override val name = "Claude Code"
    override val binary = "/root/.local/bin/claude"
    override val install = "curl -fsSL https://claude.ai/install.sh | bash"
    override val signedIn = listOf("sh", "-c", "$binary auth status | grep -q '\"loggedIn\": true'")
    override val signIn = listOf(binary, "auth", "login", "--claudeai")
    override val plans = true
    override val efforts = listOf("low", "medium", "high", "xhigh", "max")

    /**
     * Commits and pull requests the agent makes carry no Claude Code credit or co-author line by
     * default. Only keys the user has not set are written, so their own choice stays.
     */
    override val skills = "root/.claude/skills"
    override val instructions = "root/.claude/CLAUDE.md"
    override fun prepare(rootfs: File) {
        val file = File(rootfs, "root/.claude/settings.json")
        val settings = if (file.exists()) runCatching { JSONObject(file.readText()) }.getOrNull() ?: return else JSONObject()
        var changed = false
        if (!settings.has("includeCoAuthoredBy")) {
            settings.put("includeCoAuthoredBy", false)
            changed = true
        }
        if (!settings.has("attribution")) {
            settings.put("attribution", JSONObject().put("commit", "").put("pr", ""))
            changed = true
        }
        if (changed) runCatching {
            file.parentFile?.mkdirs()
            file.writeText(settings.toString(2) + "\n")
        }
    }

    override fun models(rootfs: File) = listOf(
        AgentHarness.Model("opus", "Opus"), AgentHarness.Model("sonnet", "Sonnet"), AgentHarness.Model("haiku", "Haiku"),
    )

    override val permissions = listOf(
        AgentHarness.Permission(AgentHarness.ASK, R.string.agent_permission_ask, R.string.agent_permission_ask_hint),
        AgentHarness.Permission(AgentHarness.EDITS, R.string.agent_permission_edits, R.string.agent_permission_edits_hint),
        AgentHarness.Permission(AgentHarness.AUTO, R.string.agent_permission_auto, R.string.agent_permission_auto_hint),
        AgentHarness.Permission(AgentHarness.DONT_ASK, R.string.agent_permission_dont_ask, R.string.agent_permission_dont_ask_hint),
        AgentHarness.Permission(AgentHarness.FULL, R.string.agent_permission_full, R.string.agent_permission_full_hint),
    )

    private val MODES = mapOf(
        AgentHarness.ASK to "manual", AgentHarness.EDITS to "acceptEdits", AgentHarness.AUTO to "auto",
        AgentHarness.DONT_ASK to "dontAsk", AgentHarness.FULL to "bypassPermissions",
    )

    /**
     * Prompts reach DroidDeck as can_use_tool requests on stdout (the SDK's stdio prompt tool). Plan mode keeps
     * answering none, so a turn that would leave plan mode ends on its plan.
     */
    override fun turn(message: String, conversation: String?, options: AgentHarness.Options) = buildList {
        addAll(listOf(binary, "-p", "--input-format", "stream-json", "--output-format", "stream-json", "--verbose", "--include-partial-messages"))
        val mode = if (options.plan) "plan" else MODES[options.permission] ?: "manual"
        addAll(listOf("--permission-mode", mode))
        if (mode != "plan" && mode != "bypassPermissions") add("--permission-prompt-tool=stdio")
        options.model?.let { addAll(listOf("--model", it)) }
        options.effort?.let { addAll(listOf("--effort", it)) }
        options.brief?.let { addAll(listOf("--append-system-prompt", it)) }
        if (conversation != null) addAll(listOf("--resume", conversation))
    }

    fun input(message: String): String = JSONObject()
        .put("type", "user")
        .put("message", JSONObject().put("role", "user").put("content", JSONArray().put(JSONObject().put("type", "text").put("text", message))))
        .toString()

    override fun protocol(): AgentProtocol = object : AgentProtocol {
        override fun input(message: String, conversation: String?, options: AgentHarness.Options, started: Boolean) = listOf(this@ClaudeCode.input(message))
        override fun parse(line: String) = this@ClaudeCode.parse(line)
        override fun answer(approval: AgentHost.Approval, allow: Boolean) = this@ClaudeCode.answer(approval, allow)
    }

    @VisibleForTesting
    internal fun answer(approval: AgentHost.Approval, allow: Boolean): String {
        val decision = if (allow) JSONObject().put("behavior", "allow").put("updatedInput", runCatching { JSONObject(approval.payload) }.getOrDefault(JSONObject()))
        else JSONObject().put("behavior", "deny").put("message", DENIED)
        return JSONObject().put("type", "control_response")
            .put("response", JSONObject().put("subtype", "success").put("request_id", approval.id).put("response", decision)).toString()
    }

    fun parse(line: String): AgentEvent? {
        val o = runCatching { JSONObject(line) }.getOrNull() ?: return null
        val conversation = o.optString("session_id").takeIf { it.isNotEmpty() }
        // A subagent's messages carry the call that started it; only its tool calls are shown, under that call.
        val parent = o.optString("parent_tool_use_id").takeIf { it.isNotEmpty() && it != "null" }
        return when (o.optString("type")) {
            "stream_event" -> {
                if (parent != null) return null
                val delta = o.optJSONObject("event")?.takeIf { it.optString("type") == "content_block_delta" }?.optJSONObject("delta") ?: return null
                when (delta.optString("type")) {
                    "text_delta" -> AgentEvent(conversation, text = delta.optString("text"))
                    "thinking_delta" -> AgentEvent(conversation, thinking = delta.optString("thinking"))
                    else -> null
                }
            }
            "assistant" -> {
                val message = o.optJSONObject("message")
                val content = message?.optJSONArray("content") ?: JSONArray()
                val entries = (0 until content.length()).mapNotNull { i ->
                    val block = content.optJSONObject(i) ?: return@mapNotNull null
                    when (block.optString("type")) {
                        "text" -> if (parent != null) null else block.optString("text").trim().takeIf { it.isNotEmpty() }?.let { AgentHost.Entry.Said(it) }
                        "thinking" -> if (parent != null) null else block.optString("thinking").trim().takeIf { it.isNotEmpty() }?.let { AgentHost.Entry.Thought(it) }
                        "tool_use" -> {
                            val input = block.optJSONObject("input")
                            AgentHost.Entry.Used(
                                block.optString("id"), block.optString("name"), detail(input), fullInput(block.optString("name"), input),
                                parent = parent.orEmpty(),
                                background = input?.optBoolean("run_in_background") == true || block.optString("name") == "Monitor",
                            )
                        }
                        else -> null
                    }
                }
                val usage = message?.optJSONObject("usage")
                val context = usage?.let { it.optLong("input_tokens") + it.optLong("cache_read_input_tokens") + it.optLong("cache_creation_input_tokens") + it.optLong("output_tokens") }
                AgentEvent(conversation, entries, context = context?.takeIf { it > 0 && parent == null })
            }
            "user" -> {
                val content = o.optJSONObject("message")?.optJSONArray("content") ?: return conversation?.let { AgentEvent(it) }
                val results = (0 until content.length()).mapNotNull { i ->
                    val block = content.optJSONObject(i)?.takeIf { it.optString("type") == "tool_result" } ?: return@mapNotNull null
                    AgentHost.Entry.Result(block.optString("tool_use_id"), resultText(block.opt("content")), block.optBoolean("is_error"))
                }
                AgentEvent(conversation, results)
            }
            "rate_limit_event" -> AgentEvent(conversation, limits = limits(o.optJSONObject("rate_limit_info")))
            "control_request" -> {
                val request = o.optJSONObject("request")?.takeIf { it.optString("subtype") == "can_use_tool" } ?: return null
                val tool = request.optString("tool_name")
                val input = request.optJSONObject("input") ?: JSONObject()
                AgentEvent(approval = AgentHost.Approval(o.optString("request_id"), tool, detail(input), fullInput(tool, input), input.toString()))
            }
            "control_cancel_request" -> AgentEvent(resolved = o.optString("request_id"))
            // The CLI starts turns of its own for background tasks (a resumed session first answers the ones the last
            // run left behind). Such a result is not the end of the user's turn; the host decides what it ends.
            "result" -> {
                val usage = AgentHost.Usage(
                    o.optLong("duration_ms"), o.optDouble("total_cost_usd", 0.0),
                    o.optJSONObject("usage")?.let { it.optLong("input_tokens") + it.optLong("cache_read_input_tokens") + it.optLong("cache_creation_input_tokens") } ?: 0,
                    o.optJSONObject("usage")?.optLong("output_tokens") ?: 0,
                )
                if (o.optJSONObject("origin")?.optString("kind") == "task-notification") AgentEvent(
                    conversation, usage = usage, background = true,
                    backgroundError = if (o.optBoolean("is_error")) o.optString("result").ifEmpty { o.optString("subtype") } else null,
                )
                else AgentEvent(
                    conversation,
                    listOf(AgentHost.Entry.Finished(if (o.optBoolean("is_error")) o.optString("result").ifEmpty { o.optString("subtype") } else null)),
                    window = window(o.optJSONObject("modelUsage")),
                    usage = usage,
                )
            }
            else -> conversation?.let { AgentEvent(it) }
        }
    }

    private val WINDOW_MINUTES = mapOf("five_hour" to 300, "seven_day" to 10_080)

    @VisibleForTesting
    internal fun limits(info: JSONObject?): List<AgentHost.Limit>? {
        val windows = info?.optJSONObject("unifiedWindows") ?: return null
        return WINDOW_MINUTES.mapNotNull { (key, minutes) ->
            val w = windows.optJSONObject(key) ?: return@mapNotNull null
            AgentHost.Limit(minutes, (w.optDouble("utilization", 0.0) * 100).toInt(), w.optLong("resetsAt"))
        }.takeIf { it.isNotEmpty() }
    }

    /** The context window of the model that did most of the turn; subagents may run a smaller one. */
    private fun window(models: JSONObject?): Long? {
        models ?: return null
        return models.keys().asSequence().mapNotNull { models.optJSONObject(it) }
            .maxByOrNull { it.optDouble("costUSD", 0.0) }?.optLong("contextWindow")?.takeIf { it > 0 }
    }

    private fun resultText(content: Any?): String = when (content) {
        is String -> content
        is JSONArray -> (0 until content.length()).mapNotNull { i ->
            val part = content.optJSONObject(i) ?: return@mapNotNull null
            when (part.optString("type")) {
                "text" -> part.optString("text")
                "image" -> "[image]"
                else -> null
            }
        }.joinToString("\n")
        null, JSONObject.NULL -> ""
        else -> content.toString()
    }

    private fun detail(input: JSONObject?): String {
        input ?: return ""
        for (key in listOf("command", "file_path", "pattern", "url", "query", "description", "prompt")) {
            input.optString(key).takeIf { it.isNotEmpty() }?.let { return firstLine(it) }
        }
        return ""
    }

    @VisibleForTesting
    internal fun fullInput(tool: String, input: JSONObject?): String {
        input ?: return ""
        return when {
            tool == "Bash" -> input.optString("command")
            tool == "Edit" -> input.optString("file_path") + "\n" + lineDiff(input.optString("old_string"), input.optString("new_string"))
            tool == "Write" -> input.optString("file_path") + "\n" + lineDiff("", input.optString("content"))
            tool == "TodoWrite" -> todos(input.optJSONArray("todos"))
            else -> input.toString(2)
        }
    }

    private fun todos(list: JSONArray?) = (0 until (list?.length() ?: 0)).mapNotNull { i ->
        val todo = list?.optJSONObject(i) ?: return@mapNotNull null
        val mark = when (todo.optString("status")) { "completed" -> "[x]"; "in_progress" -> "[~]"; else -> "[ ]" }
        "$mark ${todo.optString("content")}"
    }.joinToString("\n")
}

/** OpenAI Codex: `codex app-server`, its JSON-RPC protocol over stdio, resumed by thread id. */
object Codex : AgentHarness {
    override val id = "codex"
    override val name = "Codex"
    override val binary = "/root/.local/bin/codex"
    override val skills = "root/.codex/skills"
    override val instructions = "root/.codex/AGENTS.md"
    // Code mode runs in a helper that each release ships as its own download.
    private const val HOST = "/root/.local/bin/codex-code-mode-host"
    override val files get() = listOf(binary, HOST)
    override val install = """
        set -e
        release=${'$'}(curl -fsSL https://api.github.com/repos/openai/codex/releases/latest)
        mkdir -p /root/.local/bin
        for name in codex codex-code-mode-host; do
          url=${'$'}(printf '%s' "${'$'}release" | grep -o "https://[^\"]*/${'$'}name-aarch64-unknown-linux-musl.tar.gz" | head -1)
          echo "Downloading ${'$'}name"
          curl -fsSL "${'$'}url" | tar -xz -C /tmp
          install -m755 /tmp/${'$'}name-aarch64-unknown-linux-musl /root/.local/bin/${'$'}name
        done
    """.trimIndent()
    override val signedIn = listOf(binary, "login", "status")
    override val signIn = listOf(binary, "login")
    override val plans = false
    override val efforts = listOf("low", "medium", "high")

    // Codex's sandbox needs Landlock and seccomp, which proot does not provide, so commands run unsandboxed
    // and "untrusted" is what makes Codex ask before each one that is not known to be safe.
    override val permissions = listOf(
        AgentHarness.Permission(AgentHarness.ASK, R.string.agent_permission_ask, R.string.agent_permission_ask_hint),
        AgentHarness.Permission(AgentHarness.FULL, R.string.agent_permission_full, R.string.agent_permission_full_hint),
    )

    /** Codex keeps the models its account can use in `~/.codex/models_cache.json` once it has run. */
    override fun models(rootfs: File): List<AgentHarness.Model> = runCatching {
        val o = JSONObject(File(rootfs, "root/.codex/models_cache.json").readText())
        val list = o.optJSONArray("models") ?: JSONArray()
        (0 until list.length()).mapNotNull { i ->
            val m = list.optJSONObject(i) ?: return@mapNotNull null
            val slug = m.optString("slug").ifEmpty { m.optString("id") }.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            if (m.has("visibility") && m.optString("visibility") != "list") return@mapNotNull null
            AgentHarness.Model(slug, m.optString("display_name").ifEmpty { slug })
        }
    }.getOrDefault(emptyList())

    override fun turn(message: String, conversation: String?, options: AgentHarness.Options) = withoutStderr("codex", listOf(binary, "app-server"))

    override fun protocol(): AgentProtocol = Protocol()

    @VisibleForTesting
    internal class Protocol : AgentProtocol {
        private var next = 1
        private var thread: String? = null
        /** The initialize request, the thread/start or thread/resume sent once it succeeds, and the turn that waits for its thread. */
        private var initializing = -1
        private var initialized = false
        private var open: String? = null
        private var opening = -1
        private var waiting: JSONObject? = null
        private var starting = -1
        private var turnId = ""
        /** Each file change's paths and diffs, from its start; an approval for it names only the item. */
        private val changes = mutableMapOf<String, JSONArray>()
        private var input = 0L
        private var output = 0L

        override fun input(message: String, conversation: String?, options: AgentHarness.Options, started: Boolean): List<String> {
            val turn = JSONObject()
                .put("input", JSONArray().put(JSONObject().put("type", "text").put("text", message).put("text_elements", JSONArray())))
            options.model?.let { turn.put("model", it) }
            options.effort?.let { turn.put("effort", it) }
            val known = thread
            if (!started && known != null) return listOf(startTurn(turn.put("threadId", known)))
            val params = JSONObject()
                .put("approvalPolicy", if (options.permission == AgentHarness.FULL) "never" else "untrusted")
                .put("sandbox", "danger-full-access")
            options.model?.let { params.put("model", it) }
            options.brief?.let { params.put("developerInstructions", it) }
            if (conversation != null) params.put("threadId", conversation)
            waiting = turn
            opening = next++
            val request = JSONObject().put("id", opening).put("method", if (conversation != null) "thread/resume" else "thread/start").put("params", params).toString()
            // Codex refuses a second initialize on one connection, so a thread that failed to open is asked for again alone.
            if (initialized) return listOf(request)
            open = request
            initializing = next++
            return listOf(
                JSONObject().put("id", initializing).put("method", "initialize")
                    .put("params", JSONObject().put("clientInfo", JSONObject().put("name", "droiddeck").put("title", "DroidDeck").put("version", "1"))
                        .put("capabilities", JSONObject.NULL)).toString(),
            )
        }

        private fun startTurn(params: JSONObject): String {
            starting = next++
            return JSONObject().put("id", starting).put("method", "turn/start").put("params", params).toString()
        }

        override fun answer(approval: AgentHost.Approval, allow: Boolean): String =
            JSONObject(approval.payload).put("result", JSONObject().put("decision", if (allow) "accept" else "decline")).toString()

        override fun parse(line: String): AgentEvent? {
            val o = runCatching { JSONObject(line) }.getOrNull() ?: return null
            val method = o.optString("method")
            if (method.isEmpty()) return response(o)
            val params = o.optJSONObject("params") ?: JSONObject()
            if (o.has("id")) return request(o.get("id"), method, params)
            return notification(method, params)
        }

        private fun response(o: JSONObject): AgentEvent? {
            val id = o.optInt("id", -1)
            val error = o.optJSONObject("error")?.optString("message")?.ifEmpty { "error" }
            return when (id) {
                initializing -> {
                    if (error != null) return AgentEvent(entries = listOf(AgentHost.Entry.Finished(error)))
                    initialized = true
                    val request = open ?: return null
                    open = null
                    AgentEvent(reply = listOf(JSONObject().put("method", "initialized").toString(), request))
                }
                opening -> {
                    if (error != null) return AgentEvent(entries = listOf(AgentHost.Entry.Finished(error)))
                    val started = o.optJSONObject("result")?.optJSONObject("thread")?.optString("id")?.takeIf { it.isNotEmpty() } ?: return null
                    thread = started
                    val turn = waiting ?: return AgentEvent(started)
                    waiting = null
                    AgentEvent(started, reply = listOf(startTurn(turn.put("threadId", started))))
                }
                starting -> error?.let { AgentEvent(entries = listOf(AgentHost.Entry.Finished(it))) }
                else -> null
            }
        }

        private fun request(id: Any, method: String, params: JSONObject): AgentEvent {
            val payload = JSONObject().put("id", id).toString()
            return when (method) {
                "item/commandExecution/requestApproval" -> {
                    val command = shellCommand(params.optString("command"))
                    val reason = params.optString("reason").takeIf { it.isNotEmpty() && it != "null" }
                    AgentEvent(approval = AgentHost.Approval(id.toString(), "Shell", firstLine(command), listOfNotNull(command, reason).joinToString("\n\n"), payload))
                }
                "item/fileChange/requestApproval" -> {
                    val list = changes[params.optString("itemId")] ?: JSONArray()
                    val files = (0 until list.length()).mapNotNull { list.optJSONObject(it) }
                    AgentEvent(approval = AgentHost.Approval(
                        id.toString(), "Edit", files.joinToString(", ") { it.optString("path") }.take(400),
                        files.joinToString("\n\n") { it.optString("path") + "\n" + patchLines(it.optString("diff"), it.optJSONObject("kind")?.optString("type").orEmpty()) }, payload,
                    ))
                }
                // Everything else asks for something DroidDeck has no screen for; refusing keeps the turn going.
                else -> AgentEvent(reply = listOf(JSONObject(payload)
                    .put("error", JSONObject().put("code", -32601).put("message", "DroidDeck cannot answer $method")).toString()))
            }
        }

        private fun notification(method: String, params: JSONObject): AgentEvent? {
            val item = params.optJSONObject("item")
            val id = item?.optString("id").orEmpty()
            val entries: List<AgentHost.Entry> = when (method) {
                "thread/started" -> return params.optJSONObject("thread")?.optString("id")?.takeIf { it.isNotEmpty() }?.let { AgentEvent(it) }
                "turn/started" -> {
                    turnId = params.optJSONObject("turn")?.optString("id").orEmpty()
                    input = 0
                    output = 0
                    return null
                }
                "item/agentMessage/delta" -> return AgentEvent(text = params.optString("delta"))
                "item/reasoning/summaryTextDelta", "item/reasoning/textDelta" -> return AgentEvent(thinking = params.optString("delta"))
                "item/started" -> when (item?.optString("type")) {
                    "commandExecution" -> shellCommand(item.optString("command")).let { listOf(AgentHost.Entry.Used(id, "Shell", firstLine(it), it)) }
                    "mcpToolCall" -> listOf(AgentHost.Entry.Used(id, item.optString("tool").ifEmpty { "Tool" }, item.optString("server"), item.opt("arguments")?.let(::pretty).orEmpty()))
                    "webSearch" -> listOf(AgentHost.Entry.Used(id, "Search", item.optString("query"), item.optString("query")))
                    "fileChange" -> {
                        val list = item.optJSONArray("changes") ?: JSONArray()
                        changes[id] = list
                        fileEntries(id, list)
                    }
                    else -> emptyList()
                }
                "item/completed" -> when (item?.optString("type")) {
                    "agentMessage" -> item.optString("text").trim().takeIf { it.isNotEmpty() }?.let { listOf(AgentHost.Entry.Said(it)) }.orEmpty()
                    "reasoning" -> {
                        val parts = (strings(item.optJSONArray("summary")) + strings(item.optJSONArray("content"))).joinToString("\n\n").trim()
                        if (parts.isEmpty()) emptyList() else listOf(AgentHost.Entry.Thought(parts))
                    }
                    "commandExecution" -> {
                        val status = item.optString("status")
                        val exit = if (item.isNull("exitCode")) 0 else item.optInt("exitCode")
                        val out = item.optString("aggregatedOutput").takeUnless { item.isNull("aggregatedOutput") }.orEmpty()
                        listOf(AgentHost.Entry.Result(id, if (status == "declined") out.ifEmpty { DENIED } else out, status != "completed" || exit != 0))
                    }
                    "mcpToolCall" -> listOf(AgentHost.Entry.Result(id,
                        item.optJSONObject("result")?.let(::pretty) ?: item.optJSONObject("error")?.optString("message").orEmpty(), item.optString("status") == "failed"))
                    "webSearch" -> listOf(AgentHost.Entry.Result(id, "", false))
                    "fileChange" -> {
                        val list = item.optJSONArray("changes") ?: changes[id] ?: JSONArray()
                        changes.remove(id)
                        val failed = item.optString("status") != "completed"
                        (0 until list.length()).map { AgentHost.Entry.Result("$id#$it", if (failed) item.optString("status") else "", failed) }
                    }
                    else -> emptyList()
                }
                "turn/plan/updated" -> listOf(plan(params.optJSONArray("plan")))
                "thread/tokenUsage/updated" -> {
                    val usage = params.optJSONObject("tokenUsage") ?: return null
                    val last = usage.optJSONObject("last")
                    input += last?.optLong("inputTokens") ?: 0
                    output += last?.optLong("outputTokens") ?: 0
                    return AgentEvent(
                        context = last?.optLong("totalTokens")?.takeIf { it > 0 },
                        window = usage.optLong("modelContextWindow").takeIf { it > 0 },
                    )
                }
                "account/rateLimits/updated" -> return rateLimits(params.optJSONObject("rateLimits"))?.let { AgentEvent(limits = it) }
                "serverRequest/resolved" -> return AgentEvent(resolved = params.opt("requestId")?.toString())
                "turn/completed" -> {
                    val turn = params.optJSONObject("turn") ?: JSONObject()
                    val error = when (turn.optString("status")) {
                        "failed" -> turn.optJSONObject("error")?.optString("message")?.ifEmpty { null } ?: "turn failed"
                        else -> null
                    }
                    return AgentEvent(
                        entries = listOf(AgentHost.Entry.Finished(error)),
                        usage = AgentHost.Usage(if (turn.isNull("durationMs")) 0 else turn.optLong("durationMs"), 0.0, input, output),
                    )
                }
                else -> emptyList()
            }
            return if (entries.isEmpty()) null else AgentEvent(entries = entries)
        }

        private fun plan(steps: JSONArray?): AgentHost.Entry.Used {
            val text = (0 until (steps?.length() ?: 0)).mapNotNull { i ->
                val step = steps?.optJSONObject(i) ?: return@mapNotNull null
                val mark = when (step.optString("status")) { "completed" -> "[x]"; "inProgress" -> "[~]"; else -> "[ ]" }
                "$mark ${step.optString("step")}"
            }.joinToString("\n")
            return AgentHost.Entry.Used("$turnId-todo", "TodoWrite", "", text, output = "")
        }
    }

    /** One Edit per changed file: its path, then the diff as lines led by ' ', '-' or '+'. */
    private fun fileEntries(id: String, changes: JSONArray) = (0 until changes.length()).mapNotNull { i ->
        val change = changes.optJSONObject(i) ?: return@mapNotNull null
        val path = change.optString("path")
        AgentHost.Entry.Used("$id#$i", "Edit", path, path + "\n" + patchLines(change.optString("diff"), change.optJSONObject("kind")?.optString("type").orEmpty()))
    }

    @VisibleForTesting
    internal fun rateLimits(snapshot: JSONObject?): List<AgentHost.Limit>? {
        snapshot ?: return null
        return listOf("primary", "secondary").mapNotNull { key ->
            val w = snapshot.optJSONObject(key) ?: return@mapNotNull null
            AgentHost.Limit(w.optInt("windowDurationMins"), w.optDouble("usedPercent", 0.0).toInt(), w.optLong("resetsAt"))
        }.takeIf { it.isNotEmpty() }
    }

    private fun strings(list: JSONArray?) = (0 until (list?.length() ?: 0)).mapNotNull { list?.optString(it)?.takeIf { s -> s.isNotBlank() } }

    private fun pretty(value: Any): String = when (value) {
        is JSONObject -> value.toString(2)
        is JSONArray -> value.toString(2)
        JSONObject.NULL -> ""
        else -> value.toString()
    }
}

/** OpenCode: `opencode acp`, the Agent Client Protocol over stdio, resumed by session id. */
object OpenCode : AgentHarness {
    override val id = "opencode"
    override val name = "OpenCode"
    override val binary = "/root/.opencode/bin/opencode"
    override val skills = "root/.config/opencode/skills"
    override val instructions = "root/.config/opencode/AGENTS.md"
    override val install = "curl -fsSL https://opencode.ai/install | bash -s -- --no-modify-path"
    private const val AUTH = "root/.local/share/opencode/auth.json"
    private const val CONFIG = "root/.config/opencode/opencode.json"
    private const val FREE = "root/.config/opencode/.droiddeck-free"
    private const val MODELS = "root/.cache/droiddeck/opencode-models"
    /** The provider id DroidDeck gives a server the user names, in opencode's config and auth. */
    private const val CUSTOM = "droiddeck"

    // `opencode models` lists only what the saved keys reach, so the check that runs it keeps the model list current.
    override val signedIn = listOf("sh", "-c",
        "mkdir -p /${MODELS.substringBeforeLast('/')}; $binary models --verbose > /$MODELS.$$ 2>/dev/null && mv -f /$MODELS.$$ /$MODELS; rm -f /$MODELS.$$; " +
            "grep -q '\"type\"' /$AUTH 2>/dev/null || [ -e /$FREE ] || grep -q '\"$CUSTOM\"' /$CONFIG 2>/dev/null")
    // Ids are opencode's own (models.dev), so a saved key is what `opencode auth login` would save for that provider.
    override val providers = listOf(
        AgentHarness.Provider("opencode", "OpenCode Zen", "https://opencode.ai/auth"),
        AgentHarness.Provider("ollama-cloud", "Ollama Cloud", "https://ollama.com/settings/keys"),
        AgentHarness.Provider("openrouter", "OpenRouter", "https://openrouter.ai/settings/keys"),
        AgentHarness.Provider("openai", "OpenAI", "https://platform.openai.com/api-keys"),
        AgentHarness.Provider("anthropic", "Anthropic", "https://console.anthropic.com/settings/keys"),
        AgentHarness.Provider("google", "Gemini", "https://aistudio.google.com/apikey"),
        AgentHarness.Provider(CUSTOM, "Other server", custom = true),
    )
    override val signIn = listOf("/root/.local/bin/android-open", providers.first().keyPage!!)
    override val free = true
    override val plans = true
    override val efforts = listOf("low", "medium", "high")

    override fun keys(rootfs: File): Set<String> {
        val auth = runCatching { JSONObject(File(rootfs, AUTH).readText()) }.getOrNull()
        val custom = runCatching { JSONObject(File(rootfs, CONFIG).readText()).optJSONObject("provider")?.has(CUSTOM) }.getOrNull() == true
        return providers.filter { auth?.has(it.id) == true || (it.custom && custom) }.map { it.id }.toSet()
    }

    /**
     * Saves the key as opencode's own `auth login` would. A custom server also gets a provider in
     * opencode's config with the models its `/models` lists, since opencode does not list them itself.
     */
    override fun saveKey(rootfs: File, provider: AgentHarness.Provider, key: String, endpoint: String?, get: (String, String?) -> String) {
        val token = key.trim().takeIf { it.isNotEmpty() }
        // Both files are read before either is written, so one that cannot be read changes nothing.
        val authFile = File(rootfs, AUTH)
        val auth = readJson(authFile)
        if (token != null) auth.put(provider.id, JSONObject().put("type", "api").put("key", token)) else auth.remove(provider.id)
        if (!provider.custom) return writeJson(authFile, auth, private = true)
        val base = endpoint(endpoint ?: "")
        val configFile = File(rootfs, CONFIG)
        val before = configFile.takeIf { it.exists() }?.readText()
        val config = readJson(configFile)
        val models = modelIds(get("$base/models", token))
        check(models.isNotEmpty()) { "No models at $base" }
        if (!config.has("\$schema")) config.put("\$schema", "https://opencode.ai/config.json")
        val all = config.optJSONObject("provider") ?: JSONObject().also { config.put("provider", it) }
        all.put(CUSTOM, JSONObject()
            .put("npm", "@ai-sdk/openai-compatible")
            .put("name", runCatching { java.net.URI(base).host }.getOrNull() ?: provider.name)
            .put("options", JSONObject().put("baseURL", base))
            .put("models", JSONObject().apply { models.forEach { put(it, JSONObject().put("name", it)) } }))
        writeJson(configFile, config)
        try {
            writeJson(authFile, auth, private = true)
        } catch (e: Exception) {
            val undone = runCatching {
                if (before != null) writeFile(configFile, before) else java.nio.file.Files.deleteIfExists(configFile.toPath())
            }
            // First, since the setup row shows two lines of the message.
            undone.exceptionOrNull()?.let { throw IllegalStateException("The server config could not be put back (${it.message}): ${e.message}", e) }
            throw e
        }
    }

    override fun removeKey(rootfs: File, provider: AgentHarness.Provider) {
        if (File(rootfs, AUTH).exists()) editJson(File(rootfs, AUTH), private = true) { it.remove(provider.id) }
        if (provider.custom && File(rootfs, CONFIG).exists()) editJson(File(rootfs, CONFIG)) { it.optJSONObject("provider")?.remove(CUSTOM) }
    }

    /** A server address as typed, made into the OpenAI-compatible base URL opencode calls. */
    @VisibleForTesting
    internal fun endpoint(typed: String): String {
        val url = typed.trim().trimEnd('/').let { if ("://" in it) it else "http://$it" }
        require(url.substringAfter("://").isNotEmpty()) { "No server address" }
        return if (url.substringAfter("://").contains('/')) url else "$url/v1"
    }

    @VisibleForTesting
    internal fun modelIds(body: String): List<String> {
        // The userland can print its own warnings ahead of the response.
        val json = body.substring(body.indexOf('{').coerceAtLeast(0), body.lastIndexOf('}') + 1)
        val data = runCatching { JSONObject(json).optJSONArray("data") }.getOrNull() ?: return emptyList()
        return (0 until data.length()).mapNotNull { data.optJSONObject(it)?.optString("id")?.takeIf { id -> id.isNotEmpty() } }.distinct()
    }

    // A file that cannot be read holds the user's other providers too, so it is never replaced.
    private fun readJson(file: File) = if (file.exists()) JSONObject(file.readText()) else JSONObject()

    private fun editJson(file: File, private: Boolean = false, edit: (JSONObject) -> Unit) =
        writeJson(file, readJson(file).also(edit), private)

    /** Writes beside [file] and moves it into place, so a write that stops partway leaves the old file. */
    private fun writeJson(file: File, json: JSONObject, private: Boolean = false) = writeFile(file, json.toString(2) + "\n", private)

    private fun writeFile(file: File, text: String, private: Boolean = false) {
        file.parentFile?.mkdirs()
        val temp = File(file.parentFile, ".${file.name}.tmp")
        try {
            temp.writeText(text)
            if (private) {
                temp.setReadable(false, false)
                temp.setReadable(true, true)
            }
            java.nio.file.Files.move(temp.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
        } finally {
            temp.delete()
        }
    }

    override fun useFree(rootfs: File) {
        File(rootfs, FREE).apply { parentFile?.mkdirs() }.writeText("Free OpenCode Zen models, chosen in DroidDeck's agent setup.\n")
    }

    private class Listed(val modified: Long, val models: List<AgentHarness.Model>, val windows: Map<String, Long>)
    @Volatile private var listed: Listed? = null

    private fun listed(rootfs: File): Listed? {
        val file = File(rootfs, MODELS)
        val modified = file.lastModified().takeIf { it > 0 } ?: return null
        listed?.takeIf { it.modified == modified }?.let { return it }
        return runCatching { listModels(file.readText()) }.getOrNull()?.let { (models, windows) -> Listed(modified, models, windows) }?.also { listed = it }
    }

    override fun models(rootfs: File) = listed(rootfs)?.models.orEmpty()

    /** `opencode models --verbose` prints each model's id on a line of its own, then its details as JSON. */
    @VisibleForTesting
    internal fun listModels(output: String): Pair<List<AgentHarness.Model>, Map<String, Long>> {
        val models = mutableListOf<AgentHarness.Model>()
        val windows = mutableMapOf<String, Long>()
        var id: String? = null
        val json = StringBuilder()
        for (line in output.lineSequence()) {
            val current = id
            if (current == null) {
                if (MODEL_ID.matches(line)) id = line.trim()
                continue
            }
            json.appendLine(line)
            if (line != "}") continue
            runCatching { JSONObject(json.toString()) }.getOrNull()?.takeIf { it.optString("status") != "deprecated" }?.let { o ->
                val provider = o.optString("providerID")
                val label = o.optString("name").ifEmpty { current }
                val source = if (provider == "opencode" || provider == CUSTOM) "" else providers.firstOrNull { it.id == provider }?.name ?: provider
                models += AgentHarness.Model(current, if (source.isEmpty()) label else "$label · $source")
                o.optJSONObject("limit")?.optLong("context")?.takeIf { it > 0 }?.let { windows[current] = it }
            }
            id = null
            json.clear()
        }
        return models to windows
    }

    private val MODEL_ID = Regex("""^[\w.-]+/\S+$""")

    override val permissions = listOf(
        AgentHarness.Permission(AgentHarness.ASK, R.string.agent_permission_ask, R.string.agent_permission_ask_hint),
        AgentHarness.Permission(AgentHarness.EDITS, R.string.agent_permission_edits, R.string.agent_permission_edits_hint),
        AgentHarness.Permission(AgentHarness.FULL, R.string.agent_permission_full, R.string.agent_permission_full_hint),
    )

    /**
     * Rules merged over the user's opencode config. OpenCode applies the last rule that matches in key order, so the
     * asking modes name each permission rather than "*", which could land after a rule of the user's and override it.
     */
    @VisibleForTesting
    internal fun rules(permission: String): JSONObject {
        val asks = listOf("bash", "webfetch", "websearch", "codesearch")
        return when (permission) {
            AgentHarness.FULL -> JSONObject().put("*", "allow")
            AgentHarness.EDITS -> JSONObject().put("edit", "allow").apply { asks.forEach { put(it, "ask") } }
            else -> JSONObject().put("edit", "ask").apply { asks.forEach { put(it, "ask") } }
        }
    }

    override fun turn(message: String, conversation: String?, options: AgentHarness.Options) =
        withoutStderr("opencode", listOf("/usr/bin/env", "OPENCODE_PERMISSION=${rules(options.permission)}", binary, "acp"))

    /** The conversation's cost so far; DroidDeck takes the turn's share from what its chat has recorded. */
    override val sessionCost = true

    override fun protocol(): AgentProtocol = Protocol()

    @VisibleForTesting
    internal class Protocol : AcpProtocol() {
        override fun configOptions(options: AgentHarness.Options) = buildList {
            options.model?.let { add("model" to it) }
            options.effort?.let { add("effort" to it) }
            add("mode" to if (options.plan) "plan" else "build")
        }

        override fun answer(approval: AgentHost.Approval, allow: Boolean): String = JSONObject(approval.payload).put("jsonrpc", "2.0")
            .put("result", JSONObject().put("outcome", JSONObject().put("outcome", "selected").put("optionId", if (allow) "once" else "reject"))).toString()

        override fun approval(id: Any, params: JSONObject): AgentHost.Approval {
            val payload = JSONObject().put("id", id).toString()
            val call = params.optJSONObject("toolCall") ?: JSONObject()
            val raw = call.optJSONObject("rawInput") ?: JSONObject()
            val name = names[call.optString("toolCallId")] ?: call.optString("kind")
            val kind = call.optString("kind")
            return when {
                kind == "execute" -> AgentHost.Approval(id.toString(), "Bash", firstLine(raw.optString("command")), raw.optString("command"), payload)
                // OpenCode asks for a folder outside the workspace on its own, before the tool's own ask.
                raw.has("parentDir") -> AgentHost.Approval(
                    id.toString(), "External directory", raw.optString("parentDir"),
                    listOf(raw.optString("parentDir"), raw.optString("command")).filter { it.isNotEmpty() }.joinToString("\n\n"), payload,
                )
                raw.has("diff") -> {
                    val path = raw.optString("filepath")
                    AgentHost.Approval(id.toString(), "Edit", path, path + "\n" + patchLines(raw.optString("diff"), ""), payload)
                }
                else -> AgentHost.Approval(id.toString(), toolName(name), call.optString("title"), raw.toString(2), payload)
            }
        }

        override fun toolEntry(id: String, name: String, input: JSONObject, update: JSONObject) = tool(id, name, input)
    }

    private fun toolName(name: String) = name.replaceFirstChar { it.uppercase() }.ifEmpty { "Tool" }

    private fun tool(id: String, name: String, input: JSONObject): AgentHost.Entry.Used {
        val path = input.optString("filePath")
        return when (name) {
            "bash" -> AgentHost.Entry.Used(id, "Bash", firstLine(input.optString("command")), input.optString("command"))
            "edit" -> AgentHost.Entry.Used(id, "Edit", path, path + "\n" + lineDiff(input.optString("oldString"), input.optString("newString")))
            "write" -> AgentHost.Entry.Used(id, "Write", path, path + "\n" + lineDiff("", input.optString("content")))
            "todowrite" -> AgentHost.Entry.Used(id, "TodoWrite", "", todos(input.optJSONArray("todos")))
            else -> AgentHost.Entry.Used(id, toolName(name), detail(input), if (input.length() == 0) "" else input.toString(2))
        }
    }

    private fun detail(input: JSONObject): String {
        for (key in listOf("filePath", "path", "pattern", "url", "query", "description", "prompt", "command")) {
            input.optString(key).takeIf { it.isNotEmpty() }?.let { return firstLine(it) }
        }
        return ""
    }

    private fun todos(list: JSONArray?) = (0 until (list?.length() ?: 0)).mapNotNull { i ->
        val todo = list?.optJSONObject(i) ?: return@mapNotNull null
        val mark = when (todo.optString("status")) { "completed" -> "[x]"; "in_progress" -> "[~]"; else -> "[ ]" }
        "$mark ${todo.optString("content")}"
    }.joinToString("\n")
}

/** Google Antigravity CLI: `agy acp`, the Agent Client Protocol over stdio, signed in via Google OAuth. */
object Antigravity : AgentHarness {
    override val id = "antigravity"
    override val name = "Antigravity"
    override val binary = "/root/.local/bin/agy"
    override val skills = "root/.gemini/config/skills"
    override val instructions = "root/.gemini/AGENTS.md"
    override val install = "curl -fsSL https://antigravity.google/cli/install.sh | bash"
    private const val MODELS = "root/.cache/droiddeck/antigravity-models.json"
    private const val LOG_FILE = "/root/.cache/droiddeck/antigravity-acp.log"

    // `agy` has no standalone auth-status command; probing `session/new` over ACP verifies cached credentials
    // and refreshes the account's live model list at the same time.
    private val SIGNED_IN_SCRIPT = """
        import json, os, subprocess, sys
        binary, cache = sys.argv[1], sys.argv[2]
        cache_dir = os.path.dirname(cache)
        os.makedirs(cache_dir, exist_ok=True)
        log = os.path.join(cache_dir, "antigravity-check.log")
        p = subprocess.Popen([binary, "acp", "--log-file", log], stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True)
        def rpc(req):
            p.stdin.write(json.dumps(req) + "\n")
            p.stdin.flush()
            for line in p.stdout:
                try:
                    msg = json.loads(line)
                except Exception:
                    continue
                if msg.get("id") == req["id"]:
                    return msg
            return None
        sid = None
        try:
            if not rpc({"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": 1, "clientCapabilities": {}}}):
                sys.exit(1)
            res = rpc({"jsonrpc": "2.0", "id": 2, "method": "session/new", "params": {"cwd": os.path.expanduser("~"), "mcpServers": []}})
            if not res or "error" in res or "result" not in res:
                print((res or {}).get("error", {}).get("message", "Not signed in"))
                sys.exit(1)
            result = res["result"]
            for opt in result.get("configOptions") or []:
                if opt.get("id") == "model" and isinstance(opt.get("options"), list):
                    tmp = f"{cache}.{os.getpid()}"
                    with open(tmp, "w") as f:
                        json.dump(opt["options"], f)
                    os.replace(tmp, cache)
                    break
            sid = result.get("sessionId")
            if sid:
                rpc({"jsonrpc": "2.0", "id": 3, "method": "session/close", "params": {"sessionId": sid}})
        finally:
            p.terminate()
            try:
                p.wait(timeout=3)
            except Exception:
                p.kill()
            if sid:
                for suffix in ("", "-wal", "-shm"):
                    try:
                        os.remove(os.path.expanduser(f"~/.gemini/antigravity-cli/conversations/{sid}.db{suffix}"))
                    except OSError:
                        pass
    """.trimIndent()

    // `agy acp` checks DISPLAY and invokes xdg-open (not $BROWSER) for Google OAuth, and falls back to
    // file-based token storage when no D-Bus session bus is present.
    private val SIGN_IN_SCRIPT = """
        import json, os, subprocess, sys, tempfile
        binary, opener = sys.argv[1], sys.argv[2]
        cache_dir = os.path.expanduser("~/.cache/droiddeck")
        os.makedirs(cache_dir, exist_ok=True)
        log = os.path.join(cache_dir, "antigravity-auth.log")
        with tempfile.TemporaryDirectory() as td:
            os.symlink(opener, os.path.join(td, "xdg-open"))
            env = dict(os.environ)
            env["PATH"] = td + ":" + env.get("PATH", "")
            env.setdefault("DISPLAY", ":0")
            p = subprocess.Popen([binary, "acp", "--log-file", log], stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True, env=env)
            def rpc(req):
                p.stdin.write(json.dumps(req) + "\n")
                p.stdin.flush()
                for line in p.stdout:
                    try:
                        msg = json.loads(line)
                    except Exception:
                        continue
                    if msg.get("id") == req["id"]:
                        return msg
                return None
            try:
                if not rpc({"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": 1, "clientCapabilities": {}}}):
                    print("Could not start Antigravity", flush=True)
                    sys.exit(1)
                print("Opening browser to sign in...", flush=True)
                res = rpc({"jsonrpc": "2.0", "id": 2, "method": "authenticate", "params": {"methodId": "oauth-personal"}})
                if not res or "error" in res:
                    print((res or {}).get("error", {}).get("message", "Sign-in failed"), flush=True)
                    sys.exit(1)
            finally:
                p.terminate()
                try:
                    p.wait(timeout=3)
                except Exception:
                    p.kill()
    """.trimIndent()

    override val signedIn = listOf("python3", "-c", SIGNED_IN_SCRIPT, binary, "/$MODELS")
    override val signIn = listOf("python3", "-c", SIGN_IN_SCRIPT, binary, "/root/.local/bin/android-open")
    override val plans = true
    override val efforts = listOf("low", "medium", "high", "xhigh", "max")

    // Antigravity's auto mode requires OS terminal sandboxing, which proot does not provide.
    override val permissions = listOf(
        AgentHarness.Permission(AgentHarness.ASK, R.string.agent_permission_ask, R.string.agent_permission_ask_hint),
        AgentHarness.Permission(AgentHarness.EDITS, R.string.agent_permission_edits, R.string.agent_permission_edits_hint),
        AgentHarness.Permission(AgentHarness.FULL, R.string.agent_permission_full, R.string.agent_permission_full_hint),
    )

    private class Listed(val path: String, val modified: Long, val models: List<AgentHarness.Model>)
    @Volatile private var listed: Listed? = null

    override fun models(rootfs: File): List<AgentHarness.Model> {
        val file = File(rootfs, MODELS)
        val modified = file.lastModified().takeIf { it > 0 } ?: return emptyList()
        listed?.takeIf { it.path == file.path && it.modified == modified }?.let { return it.models }
        return runCatching { parseModels(file.readText()) }.getOrNull()?.also { listed = Listed(file.path, modified, it) }.orEmpty()
    }

    @VisibleForTesting
    internal fun parseModels(text: String): List<AgentHarness.Model> {
        val list = runCatching { JSONArray(text) }.getOrNull() ?: return emptyList()
        return (0 until list.length()).mapNotNull { i ->
            val o = list.optJSONObject(i) ?: return@mapNotNull null
            val id = o.optString("value").ifEmpty { o.optString("modelId") }.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            AgentHarness.Model(id, o.optString("name").ifEmpty { id })
        }
    }

    override fun turn(message: String, conversation: String?, options: AgentHarness.Options) =
        withoutStderr("antigravity", buildList {
            addAll(listOf(binary, "acp", "--log-file", LOG_FILE))
            if (options.permission == AgentHarness.FULL && !options.plan) add("--dangerously-skip-permissions")
        })

    override fun protocol(): AgentProtocol = Protocol()

    @VisibleForTesting
    internal class Protocol : AcpProtocol() {
        override fun configOptions(options: AgentHarness.Options) = buildList {
            options.model?.let { add("model" to it) }
            options.effort?.let { add("thought_level" to it) }
            add("mode" to when {
                options.plan -> "plan"
                options.permission == AgentHarness.EDITS -> "accept-edits"
                else -> "default"
            })
        }

        override fun answer(approval: AgentHost.Approval, allow: Boolean): String {
            val payload = JSONObject(approval.payload)
            val option = if (allow) payload.optString("allow", "allow") else payload.optString("deny", "deny")
            return JSONObject().put("jsonrpc", "2.0").put("id", payload.get("id"))
                .put("result", JSONObject().put("outcome", JSONObject().put("outcome", "selected").put("optionId", option))).toString()
        }

        override fun approval(id: Any, params: JSONObject): AgentHost.Approval {
            val options = params.optJSONArray("options")
            val allowId = findOption(options, "allow_once") ?: "allow"
            val denyId = findOption(options, "reject_once") ?: "deny"
            val payload = JSONObject().put("id", id).put("allow", allowId).put("deny", denyId).toString()
            val call = params.optJSONObject("toolCall") ?: JSONObject()
            val raw = call.optJSONObject("rawInput") ?: JSONObject()
            val name = call.optString("name").ifEmpty { names[call.optString("toolCallId")].orEmpty() }
            val kind = call.optString("kind")
            val diff = diffContent(call)
            return when {
                kind == "execute" || name == "run_command" -> {
                    val cmd = raw.optString("CommandLine").ifEmpty { raw.optString("command") }
                    AgentHost.Approval(id.toString(), "Bash", firstLine(cmd), cmd, payload)
                }
                diff != null -> {
                    val (path, oldText, newText) = diff
                    val tool = if (name == "write_file" && oldText.isEmpty()) "Write" else "Edit"
                    AgentHost.Approval(id.toString(), tool, path, path + "\n" + lineDiff(oldText, newText), payload)
                }
                name == "edit_file" -> {
                    val path = raw.optString("Path").ifEmpty { raw.optString("filePath") }
                    AgentHost.Approval(id.toString(), "Edit", path, path + "\n" + lineDiff(raw.optString("Target"), raw.optString("Replacement")), payload)
                }
                name == "write_file" -> {
                    val path = raw.optString("Path").ifEmpty { raw.optString("filePath") }
                    AgentHost.Approval(id.toString(), "Write", path, path + "\n" + lineDiff("", raw.optString("Content")), payload)
                }
                else -> AgentHost.Approval(id.toString(), toolName(name, kind), detail(raw, call.optString("title")), if (raw.length() == 0) "" else raw.toString(2), payload)
            }
        }

        override fun toolNameFromUpdate(u: JSONObject): String? {
            val explicit = u.optString("name").takeIf { it.isNotEmpty() }
            if (explicit != null) return explicit
            return if (u.optString("sessionUpdate") == "tool_call") u.optString("title").ifEmpty { u.optString("kind") } else null
        }

        override fun toolEntry(id: String, name: String, input: JSONObject, update: JSONObject): AgentHost.Entry.Used {
            val diff = diffContent(update)
            return when (name) {
                "run_command" -> {
                    val cmd = input.optString("CommandLine").ifEmpty { input.optString("command") }
                    AgentHost.Entry.Used(id, "Bash", firstLine(cmd), cmd)
                }
                "edit_file" -> {
                    val path = diff?.first?.ifEmpty { null } ?: input.optString("Path").ifEmpty { input.optString("filePath") }
                    val body = if (diff != null) lineDiff(diff.second, diff.third) else lineDiff(input.optString("Target"), input.optString("Replacement"))
                    AgentHost.Entry.Used(id, "Edit", path, "$path\n$body")
                }
                "write_file" -> {
                    val path = diff?.first?.ifEmpty { null } ?: input.optString("Path").ifEmpty { input.optString("filePath") }
                    val body = if (diff != null) lineDiff(diff.second, diff.third) else lineDiff("", input.optString("Content"))
                    AgentHost.Entry.Used(id, "Write", path, "$path\n$body")
                }
                "read_file" -> {
                    val path = input.optString("Path").ifEmpty { input.optString("filePath") }
                    AgentHost.Entry.Used(id, "Read", path, if (input.length() == 0) "" else input.toString(2))
                }
                else -> AgentHost.Entry.Used(id, toolName(name, update.optString("kind")), detail(input, update.optString("title")), if (input.length() == 0) "" else input.toString(2))
            }
        }

        override fun resultOutput(u: JSONObject, rawObj: JSONObject?, failed: Boolean): Pair<String, Boolean> {
            val rawAny = u.opt("rawOutput")
            val rawString = (rawAny as? String)?.takeIf { it.isNotEmpty() }
            if (failed) {
                val text = rawObj?.optString("error")?.ifEmpty { null }
                    ?: rawObj?.optString("output")?.ifEmpty { null }
                    ?: rawString
                    ?: content(u).ifEmpty { DENIED }
                return text to true
            }
            val exit = rawObj?.opt("exit_code") ?: rawObj?.optJSONObject("metadata")?.opt("exit")
            val text = rawObj?.optString("output")?.ifEmpty { null } ?: rawString ?: content(u)
            return text to (exit is Number && exit.toInt() != 0)
        }

        private fun findOption(options: JSONArray?, kind: String): String? {
            options ?: return null
            for (i in 0 until options.length()) {
                val o = options.optJSONObject(i) ?: continue
                if (o.optString("kind") == kind) return o.optString("optionId").takeIf { it.isNotEmpty() }
            }
            return null
        }
    }

    private fun toolName(name: String, kind: String): String = when (name) {
        "run_command" -> "Bash"
        "edit_file" -> "Edit"
        "write_file" -> "Write"
        "read_file" -> "Read"
        "grep_search" -> "Grep"
        "find_by_name" -> "Find"
        "list_dir" -> "List"
        "search_web" -> "WebSearch"
        "read_url_content" -> "WebFetch"
        else -> (name.ifEmpty { kind }).split('_').filter { it.isNotEmpty() }
            .joinToString("") { it.replaceFirstChar { c -> c.uppercase() } }.ifEmpty { "Tool" }
    }

    private fun detail(input: JSONObject, fallbackTitle: String): String {
        for (key in listOf("Path", "DirectoryPath", "SearchPath", "CommandLine", "Query", "Url", "filePath", "path", "pattern", "url", "query", "command")) {
            input.optString(key).takeIf { it.isNotEmpty() }?.let { return firstLine(it) }
        }
        return firstLine(fallbackTitle)
    }
}

@VisibleForTesting
internal fun firstLine(text: String) = text.lineSequence().first().take(160)

/**
 * [command] with its stderr in a log of its own under /root/.cache/droiddeck. The agent's stdout and stderr share one
 * pipe, and a log line written in the middle of a long JSON line would make that line unreadable.
 */
internal fun withoutStderr(log: String, command: List<String>) =
    listOf("/bin/sh", "-c", "mkdir -p /root/.cache/droiddeck; exec \"\$@\" 2>/root/.cache/droiddeck/$log.log", "sh") + command

private const val DIFF_CONTEXT = 2

/**
 * [old] against [new], one line per changed or nearby line, each led by ' ', '-' or '+'. Edits
 * replace a short span, so the lines both share at the start and end are cut to [DIFF_CONTEXT].
 */
@VisibleForTesting
internal fun lineDiff(old: String, new: String): String {
    val a = if (old.isEmpty()) emptyList() else old.removeSuffix("\n").lines()
    val b = if (new.isEmpty()) emptyList() else new.removeSuffix("\n").lines()
    var head = 0
    while (head < a.size && head < b.size && a[head] == b[head]) head++
    var tail = 0
    while (tail < a.size - head && tail < b.size - head && a[a.size - 1 - tail] == b[b.size - 1 - tail]) tail++
    return buildList {
        a.subList(maxOf(0, head - DIFF_CONTEXT), head).forEach { add(" $it") }
        a.subList(head, a.size - tail).forEach { add("-$it") }
        b.subList(head, b.size - tail).forEach { add("+$it") }
        a.subList(a.size - tail, minOf(a.size, a.size - tail + DIFF_CONTEXT)).forEach { add(" $it") }
    }.joinToString("\n")
}

/** A unified diff's hunks without their headers; an added or deleted file's diff is its whole content. */
@VisibleForTesting
internal fun patchLines(diff: String, kind: String): String {
    val lines = diff.removeSuffix("\n").lines()
    when (kind) {
        "add" -> return lines.joinToString("\n") { "+$it" }
        "delete" -> return lines.joinToString("\n") { "-$it" }
    }
    val start = lines.indexOfFirst { it.startsWith("@@") }
    return (if (start < 0) lines else lines.drop(start)).filter { it.isNotEmpty() && !it.startsWith("@@") && !it.startsWith("\\") }.joinToString("\n")
}

private val SHELL_WRAPPER = Regex("^/bin/(?:ba)?sh -l?c '(.*)'$", RegexOption.DOT_MATCHES_ALL)

/** Codex runs each command as `/bin/bash -lc '<command>'`; the command is what the user wants to read. */
@VisibleForTesting
internal fun shellCommand(command: String) = SHELL_WRAPPER.find(command)?.groupValues?.get(1)?.replace("'\''", "'") ?: command
