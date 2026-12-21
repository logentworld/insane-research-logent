package com.sleepysoong.logent.insanaresearch

import com.sleepysoong.logent.plugin.PluginContext
import com.sleepysoong.logent.plugin.PluginHost
import com.sleepysoong.logent.plugin.ProcessResult
import com.sleepysoong.logent.plugin.ToolResult
import com.sleepysoong.logent.plugin.shellQuote
import com.sleepysoong.logent.plugin.text
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * insane-research의 세션 상태와 결정론적 검증 게이트를 Termux에서 실행해요.
 *
 * 스킬 본문은 모델이 `skill read`로 읽고, 실제 게이트는 이 도구가 고정된 스크립트 경로와
 * 인자만 받아 실행해요. 세션 이름은 `RESEARCH/` 아래 한 단계 폴더만 허용해 경로 이탈을 막아요.
 */
internal class DeepResearchTool(private val runtime: ResearchRuntime) {
    private val lock = Mutex()

    suspend fun execute(
        arguments: JsonObject,
        host: PluginHost,
        context: PluginContext,
    ): ToolResult {
        val request = parseAndValidate(arguments)
        if (request.error != null) return ToolResult(request.error, isError = true)
        val workspace = resolveWorkspace(context.workspace)
            ?: return ToolResult("작업 디렉터리 경로가 올바르지 않아요.", isError = true)
        return lock.withLock {
            val action = request.action
            val topic = request.topic
            val session = request.session

            context.progress("insane-research 런타임을 확인하는 중이에요.")
            runtime.ensureReady(host).exceptionOrNull()?.let {
                return@withLock ToolResult("insane-research 런타임을 준비하지 못했어요: ${it.message}", isError = true)
            }

            val command = buildString(256) {
                append("source \"\$HOME/.logent/env\" 2>/dev/null || true\n")
                append("cd ")
                append(workspace.first)
                append(" || { printf '작업 디렉터리를 열지 못했어요: %s\\n' ")
                append(shellQuote(workspace.second))
                append("; exit 1; }\n")
                if (session != null && action != "start") {
                    append("test -f ")
                    append(shellQuote("RESEARCH/$session/state.json"))
                    append(" || { echo ")
                    append(shellQuote("RESEARCH/$session 세션을 찾지 못했어요. deep_research(status)로 세션을 확인하세요."))
                    append("; exit 78; }\n")
                }
                append("python3 ")
                append(scriptPath(scriptFor(action)))
                when (action) {
                    "start" -> {
                        append(" init --topic ").append(shellQuote(topic))
                        append(" --base RESEARCH")
                    }
                    "status" -> {
                        if (session != null) {
                            append(" status --session ").append(shellQuote(session)).append(" --base RESEARCH")
                        } else {
                            append(" list --base RESEARCH")
                        }
                    }
                    "resume" -> append(" resume --session ").append(shellQuote(session.orEmpty())).append(" --base RESEARCH")
                    "merge" -> append(" --session ").append(shellQuote("RESEARCH/${session.orEmpty()}"))
                    "snapshot" -> {
                        append(" --session ").append(shellQuote("RESEARCH/${session.orEmpty()}"))
                        append(" --engine-dir \"\$HOME/.logent/plugins/insane-search/engine\"")
                        request.browserManifest?.let {
                            append(" --browser-manifest ").append(shellQuote(it))
                        }
                    }
                    "validate", "verify", "eval" -> {
                        append(" --session ").append(shellQuote("RESEARCH/${session.orEmpty()}"))
                    }
                }
            }
            val timeout = if (action == "snapshot") 600 else 180
            val execution = runtime.execute(command, timeout).getOrElse { error ->
                return@withLock ToolResult(
                    "deep_research 실행 결과를 확인하지 못했어요: ${error.message}",
                    isError = true,
                )
            }
            result(action, session, execution)
        }
    }

    private fun result(action: String, session: String?, execution: ProcessResult): ToolResult {
        val rawOutput = execution.output
        var trimStart = 0
        var trimEnd = rawOutput.length
        while (trimStart < trimEnd && rawOutput[trimStart].isWhitespace()) trimStart++
        while (trimEnd > trimStart && rawOutput[trimEnd - 1].isWhitespace()) trimEnd--
        val isBlankBody = trimStart == trimEnd

        val exitCodeLine = if (execution.exitCode != 0) "\n종료 코드: ${execution.exitCode}" else ""
        val truncatedLine = if (execution.truncated) "\n응답이 출력 한도에서 잘렸어요." else ""
        val headerLength = HEADER_PREFIX.length + action.length + (if (session != null) 3 + session.length else 0) + 1
        val bodyLength = if (isBlankBody) EMPTY_OUTPUT_TEXT.length else trimEnd - trimStart
        val fullLength = headerLength + bodyLength + exitCodeLine.length + truncatedLine.length

        val limited = if (fullLength <= MAX_TOOL_TEXT) {
            buildString(fullLength) {
                append(HEADER_PREFIX).append(action)
                if (session != null) append(" · ").append(session)
                append('\n')
                if (isBlankBody) {
                    append(EMPTY_OUTPUT_TEXT)
                } else {
                    append(rawOutput, trimStart, trimEnd)
                }
                if (exitCodeLine.isNotEmpty()) append(exitCodeLine)
                if (truncatedLine.isNotEmpty()) append(truncatedLine)
            }
        } else {
            val cut = (MAX_TOOL_TEXT - TRUNCATED_SUFFIX.length).coerceAtLeast(0)
            val sb = StringBuilder(MAX_TOOL_TEXT)
            appendBounded(sb, HEADER_PREFIX, limit = cut)
            appendBounded(sb, action, limit = cut)
            if (session != null) {
                appendBounded(sb, " · ", limit = cut)
                appendBounded(sb, session, limit = cut)
            }
            appendBounded(sb, "\n", limit = cut)
            if (isBlankBody) {
                appendBounded(sb, EMPTY_OUTPUT_TEXT, limit = cut)
            } else {
                appendBounded(sb, rawOutput, trimStart, trimEnd, limit = cut)
            }
            if (exitCodeLine.isNotEmpty()) appendBounded(sb, exitCodeLine, limit = cut)
            if (truncatedLine.isNotEmpty()) appendBounded(sb, truncatedLine, limit = cut)
            while (sb.isNotEmpty() && sb[sb.length - 1].isWhitespace()) {
                sb.setLength(sb.length - 1)
            }
            sb.append(TRUNCATED_SUFFIX)
            sb.toString()
        }

        return ToolResult(
            limited,
            isError = !execution.success || execution.truncated || isBlankBody || fullLength > MAX_TOOL_TEXT,
        )
    }

    private fun appendBounded(
        target: StringBuilder,
        source: CharSequence,
        start: Int = 0,
        end: Int = source.length,
        limit: Int,
    ) {
        val remaining = limit - target.length
        if (remaining <= 0) return
        val length = end - start
        if (length <= 0) return
        val toCopy = if (length <= remaining) length else remaining
        target.append(source, start, start + toCopy)
    }

    private fun scriptFor(action: String): String = when (action) {
        "start", "status", "resume" -> "orchestrator.py"
        "merge" -> "merge_agent_returns.py"
        "snapshot" -> "snapshot_sources.py"
        "validate" -> "validate_ledger.py"
        "verify" -> "verify_report.py"
        "eval" -> "eval_report.py"
        else -> error("검증된 action이 아니에요: $action")
    }

    private fun scriptPath(name: String): String = "\"\$HOME/.logent/plugins/insane-research/scripts/$name\""

    private fun resolveWorkspace(rawWorkspace: String): Pair<String, String>? {
        if (rawWorkspace.any { it == '\u0000' || it == '\n' || it == '\r' }) return null
        val workspace = rawWorkspace.trim()
        val target = when {
            workspace.isEmpty() || workspace == "~" -> "\"\$HOME\""
            workspace.startsWith("~/") -> {
                val rest = workspace.removePrefix("~/")
                if (rest.isEmpty()) "\"\$HOME\"" else "\"\$HOME/\"${shellQuote(rest)}"
            }
            else -> shellQuote(workspace)
        }
        val display = if (workspace.isEmpty()) "~" else workspace
        return target to display
    }

    private fun parseAndValidate(arguments: JsonObject): ValidatedRequest {
        if (arguments.keys.any { it !in ALLOWED_ARGS }) {
            return ValidatedRequest.invalid("지원하지 않는 deep_research 인자가 있어요.")
        }
        val action = arguments.text("action")?.trim()
            ?: return ValidatedRequest.invalid("action이 필요해요.")
        if (action !in ACTIONS) {
            return ValidatedRequest.invalid("지원하지 않는 deep_research action이에요: $action")
        }
        var browserManifest: String? = null
        if ("browser_manifest" in arguments) {
            if (action != "snapshot") {
                return ValidatedRequest.invalid("browser_manifest는 snapshot에서만 쓸 수 있어요.")
            }
            val value = arguments["browser_manifest"] as? JsonPrimitive
            val path = value?.takeIf { it.isString }?.content
                ?: return ValidatedRequest.invalid("browser_manifest는 세션 기준 JSON 상대 경로 문자열이어야 해요.")
            if (!isValidBrowserManifestPath(path)) {
                return ValidatedRequest.invalid(
                    "browser_manifest는 세션 안의 JSON 상대 경로여야 해요. 절대 경로와 경로 이탈은 허용하지 않아요.",
                )
            }
            browserManifest = path
        }
        val topic = arguments.text("topic")?.trim().orEmpty()
        val session = arguments.text("session")?.trim()?.takeIf { it.isNotEmpty() }
        if (action == "start") {
            if (topic.isEmpty()) return ValidatedRequest.invalid("start에는 topic이 필요해요.")
            if (topic.length > 300 || '\u0000' in topic) {
                return ValidatedRequest.invalid("topic이 너무 길거나 올바르지 않아요.")
            }
            if (session != null) return ValidatedRequest.invalid("start에는 session을 함께 보낼 수 없어요.")
        } else {
            if (topic.isNotEmpty()) return ValidatedRequest.invalid("topic은 start에서만 쓸 수 있어요.")
            if (action != "status" && session == null) {
                return ValidatedRequest.invalid("$action 에는 session이 필요해요.")
            }
            if (session != null && !SESSION.matches(session)) {
                return ValidatedRequest.invalid(
                    "session은 RESEARCH 바로 아래 폴더 이름만 허용해요. 경로 구분자와 '..'는 쓸 수 없어요.",
                )
            }
        }
        return ValidatedRequest(action = action, topic = topic, session = session, browserManifest = browserManifest)
    }

    private fun isValidBrowserManifestPath(path: String): Boolean {
        if (path.isBlank() || !path.endsWith(".json") || path[0] == '/') return false
        var segmentStart = 0
        for (i in 0..path.length) {
            if (i == path.length || path[i] == '/') {
                val len = i - segmentStart
                if (len == 0) return false
                if (len == 1 && path[segmentStart] == '.') return false
                if (len == 2 && path[segmentStart] == '.' && path[segmentStart + 1] == '.') return false
                segmentStart = i + 1
            } else {
                val ch = path[i]
                if (ch == '\\' || ch == ':' || ch.isISOControl()) return false
            }
        }
        return true
    }

    private class ValidatedRequest(
        val action: String = "",
        val topic: String = "",
        val session: String? = null,
        val browserManifest: String? = null,
        val error: String? = null,
    ) {
        companion object {
            fun invalid(message: String) = ValidatedRequest(error = message)
        }
    }

    private companion object {
        const val MAX_TOOL_TEXT = 26_000
        const val HEADER_PREFIX = "deep_research "
        const val EMPTY_OUTPUT_TEXT = "출력이 없어요."
        const val TRUNCATED_SUFFIX = "\n… 도구 출력 한도에서 잘렸어요."
        val ACTIONS = setOf("start", "status", "resume", "merge", "snapshot", "validate", "verify", "eval")
        val ALLOWED_ARGS = setOf("action", "topic", "session", "browser_manifest")
        // orchestrator는 한글 주제를 그대로 세션 이름에 쓰므로 유니코드 문자·숫자를 허용해요.
        val SESSION = Regex("[\\p{L}\\p{N}][\\p{L}\\p{N}._-]{0,119}")
    }
}
