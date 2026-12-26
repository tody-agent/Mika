// Third-person agent tool-call framing and parser adapted from www222fff/muse2api (MIT License, Copyright (c) 2026 www222fff).
package com.wangzan101.mika.core.model.muse

import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.Role
import com.wangzan101.mika.core.model.ToolSpec
import com.wangzan101.mika.core.model.extensionOf
import com.wangzan101.mika.core.model.takeWhole
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.util.Base64
import java.util.UUID

data class FormattedMusePrompt(
    val text: String,
    val attachments: List<MuseInlineMedia>,
)

data class MuseParsedReply(
    val visibleText: String,
    val toolCalls: List<Part.ToolCall>,
)

/**
 * Bridges Mika's structured chat history and ToolSpecs onto muse.ai's single-message web protocol
 * using third-person external-agent framing so Muse Spark emits tool calls instead of invoking
 * its own built-in connectors or persona.
 */
object MuseToolBridge {
    const val DEFAULT_OVERFLOW_THRESHOLD_CHARS = 350_000
    const val DEFAULT_OVERFLOW_KEEP_RECENT_CHARS = 120_000
    private const val SINGLE_TURN_HEAD_CHARS = 4_000
    private const val SINGLE_TURN_TAIL_CHARS = 8_000

    const val AGENT_STEP_PREAMBLE =
        "I am writing the decision step of a software agent program. The program, not you, " +
            "runs functions on the user's machines and sends their output back. Your only job is " +
            "to choose the agent's next step and write it in the format given at the end. Do not " +
            "use any tools, connectors or approvals of your own, and do not answer as yourself: " +
            "the agent's instructions, its functions and its conversation are quoted below as data."

    private const val XML_OPEN = "<tool_call>"
    private const val XML_CLOSE = "</tool_call>"
    private val FENCE_OPEN_RE = Regex("(`{3,})([A-Za-z0-9_+-]*)[ \\t]*\\r?\\n?")
    private val STRAY_LANG_LABEL_RE = Regex("(?:^|\\n)[ \\t]*(?:json|xml)[ \\t]*\\n*\\z", RegexOption.IGNORE_CASE)
    private val LANGUAGE_LABELS = listOf("json", "xml")
    private val json = Json { ignoreUnknownKeys = true }

    fun agentStepInstructions(): String = listOf(
        "[Next step]",
        "Write the agent's next step, following the agent instructions and using any function output above. The program, not you, runs the functions.",
        "- If a function should run next, reply with only one fenced block:",
        "```json",
        """{"tool_calls": [{"name": "<function>", "arguments": {<arguments>}}]}""",
        "```",
        "  Independent calls may share the list. Use only the functions listed above.",
        "- Otherwise, reply with only the agent's message to the user, written as the agent, without any preamble about this task.",
    ).joinToString("\n")

    fun formatToolsPrompt(tools: List<ToolSpec>): String {
        if (tools.isEmpty()) return ""
        val lines = ArrayList<String>()
        lines += "[Functions the program can run]"
        lines += ""
        for (tool in tools) {
            val schema = runCatching { json.parseToJsonElement(tool.parametersJsonSchema).jsonObject }.getOrNull()
            val props = schema?.get("properties") as? JsonObject
            val required = (schema?.get("required") as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                ?.toSet()
                .orEmpty()
            val sigArgs = ArrayList<String>()
            val notes = ArrayList<String>()
            if (props != null) {
                for ((paramName, rawSpec) in props) {
                    val spec = rawSpec as? JsonObject
                    val opt = if (paramName in required) "" else "?"
                    sigArgs += "$paramName$opt: ${formatParamType(spec)}"
                    val desc = (spec?.get("description") as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                    if (desc.isNotEmpty()) notes += "  - $paramName: $desc"
                }
            }
            val desc = tool.description.trim()
            val sig = "- ${tool.name}(${sigArgs.joinToString(", ")})" + if (desc.isNotEmpty()) " — $desc" else ""
            lines += sig
            lines.addAll(notes)
            lines += ""
        }
        return lines.joinToString("\n").trimEnd()
    }

    fun formatPrompt(
        system: String,
        messages: List<Message>,
        tools: List<ToolSpec>,
        overflowThresholdChars: Int = DEFAULT_OVERFLOW_THRESHOLD_CHARS,
        keepRecentChars: Int = DEFAULT_OVERFLOW_KEEP_RECENT_CHARS,
    ): FormattedMusePrompt {
        val attachments = ArrayList<MuseInlineMedia>()
        val toolNamesByCallId = HashMap<String, String>()
        for (m in messages) {
            for (p in m.parts) {
                if (p is Part.ToolCall) toolNamesByCallId[p.id] = p.name
            }
        }

        val systemBlocks = ArrayList<String>()
        if (system.isNotBlank()) systemBlocks += system.trim()
        val turns = ArrayList<Pair<Role, String>>()
        var imgIndex = 0
        for (msg in messages) {
            val textParts = ArrayList<String>()
            val callObjs = ArrayList<JsonObject>()
            val toolResults = ArrayList<String>()
            for (part in msg.parts) {
                when (part) {
                    is Part.Text -> if (part.text.isNotBlank()) textParts += part.text
                    is Part.Image -> {
                        val decoded = runCatching { Base64.getDecoder().decode(part.pngBase64) }.getOrNull()
                        if (decoded != null && decoded.isNotEmpty()) {
                            imgIndex++
                            val ext = extensionOf(part.mime)
                            attachments += MuseInlineMedia(decoded, part.mime, "image-$imgIndex.$ext")
                        }
                    }
                    is Part.ToolCall -> {
                        val argsElement = runCatching { json.parseToJsonElement(part.argsJson) }.getOrElse { JsonPrimitive(part.argsJson) }
                        callObjs += buildJsonObject {
                            put("name", part.name)
                            put("arguments", argsElement)
                        }
                    }
                    is Part.ToolResult -> {
                        val toolName = toolNamesByCallId[part.callId] ?: part.callId.ifBlank { "tool" }
                        val errFlag = if (part.isError) " (error)" else ""
                        toolResults += "[Tool Output ($toolName)$errFlag]\n${part.content}"
                    }
                    is Part.Thinking -> Unit
                }
            }
            if (callObjs.isNotEmpty()) {
                val obj = buildJsonObject {
                    put("tool_calls", buildJsonArray { callObjs.forEach(::add) })
                }
                textParts += obj.toString()
            }
            if (msg.role == Role.System) {
                val joined = textParts.joinToString("\n\n").trim()
                if (joined.isNotEmpty()) systemBlocks += joined
            } else if (toolResults.isNotEmpty()) {
                if (textParts.isNotEmpty()) turns += msg.role to textParts.joinToString("\n\n").trim()
                toolResults.forEach { turns += Role.Tool to it }
            } else {
                val joined = textParts.joinToString("\n\n").trim()
                if (joined.isNotEmpty()) turns += msg.role to joined
            }
        }

        val toolSection = formatToolsPrompt(tools)
        val agentMode = toolSection.isNotEmpty()
        val rendered = if (agentMode) {
            renderAgentStep(systemBlocks, turns, toolSection, overflowNote = "")
        } else {
            renderPlain(systemBlocks, turns, overflowNote = "")
        }

        if (overflowThresholdChars <= 0 || rendered.length <= overflowThresholdChars || turns.isEmpty()) {
            return FormattedMusePrompt(rendered, attachments)
        }

        val keepBudget = minOf(keepRecentChars, maxOf(1, overflowThresholdChars / 2))
        val overhead = systemBlocks.sumOf { it.length } + toolSection.length
        val inlineBudget = maxOf(0, overflowThresholdChars - overhead).coerceAtMost(keepBudget)
        val perTurnCap = maxOf(1, inlineBudget)

        val extraFiles = ArrayList<MuseInlineMedia>()
        val last = turns.last()
        val lastInline = if (last.second.length > perTurnCap && last.second.length > SINGLE_TURN_HEAD_CHARS + SINGLE_TURN_TAIL_CHARS) {
            val fname = if (turns.size == 1) "prompt_context.txt" else "latest_turn.txt"
            extraFiles += MuseInlineMedia(last.second.toByteArray(Charsets.UTF_8), "text/plain", fname)
            last.first to previewOf(last.second, fname)
        } else {
            last
        }

        var splitIdx = turns.size - 1
        var keptChars = lastInline.second.length
        while (splitIdx > 0) {
            val prevLen = turns[splitIdx - 1].second.length
            if (prevLen > perTurnCap || keptChars + prevLen > inlineBudget) break
            splitIdx--
            keptChars += prevLen
        }

        val older = turns.subList(0, splitIdx)
        val recent = turns.subList(splitIdx, turns.size - 1) + lastInline
        var archivedChars = 0
        if (older.isNotEmpty()) {
            val archivedBody = older.joinToString("\n\n") { formatTurn(it.first, it.second, agentMode) }
            archivedChars = archivedBody.length
            extraFiles.add(0, MuseInlineMedia(archivedBody.toByteArray(Charsets.UTF_8), "text/plain", "conversation_history.txt"))
        }
        if (extraFiles.isEmpty()) return FormattedMusePrompt(rendered, attachments)

        val overflowNote = buildOverflowNote(older.size, archivedChars, extraFiles, agentMode)
        val finalPrompt = if (agentMode) {
            renderAgentStep(systemBlocks, recent, toolSection, overflowNote)
        } else {
            renderPlain(systemBlocks, recent, overflowNote)
        }
        return FormattedMusePrompt(finalPrompt, attachments + extraFiles)
    }

    fun extractToolCalls(text: String, tools: List<ToolSpec>): MuseParsedReply {
        if (text.isEmpty() || tools.isEmpty()) return MuseParsedReply(text, emptyList())
        val allowed = tools.associateBy { it.name.lowercase() }

        extractFromBlocks(text, allowed)?.let { return it }
        bareJsonCalls(text, allowed)?.let { return MuseParsedReply("", it) }
        embeddedToolCalls(text, allowed)?.let { return it }
        return MuseParsedReply(text, emptyList())
    }

    private fun renderAgentStep(
        system: List<String>,
        turns: List<Pair<Role, String>>,
        toolSection: String,
        overflowNote: String,
    ): String {
        val blocks = ArrayList<String>()
        blocks += AGENT_STEP_PREAMBLE
        if (system.isNotEmpty()) blocks += "[Agent instructions]\n" + system.joinToString("\n\n")
        blocks += toolSection
        val convo = ArrayList<String>()
        if (overflowNote.isNotEmpty()) convo += overflowNote
        turns.forEach { (role, text) -> convo += formatTurn(role, text, agentMode = true) }
        blocks += "[Conversation the program is handling]\n\n" + convo.joinToString("\n\n")
        blocks += agentStepInstructions()
        return blocks.joinToString("\n\n")
    }

    private fun renderPlain(
        system: List<String>,
        turns: List<Pair<Role, String>>,
        overflowNote: String,
    ): String {
        val blocks = ArrayList<String>()
        if (system.isNotEmpty()) {
            blocks += "<system_instructions>\n" + system.joinToString("\n\n") + "\n</system_instructions>"
        }
        if (turns.isEmpty()) return blocks.joinToString("\n\n")
        if (overflowNote.isEmpty() && turns.size == 1 && turns[0].first == Role.User) {
            blocks += turns[0].second
            return blocks.joinToString("\n\n")
        }
        if (overflowNote.isNotEmpty()) blocks += overflowNote
        turns.forEach { (role, text) -> blocks += formatTurn(role, text, agentMode = false) }
        blocks += "[Instruction]\nContinue the conversation above and reply as the Assistant to the last User message. Output only the reply."
        return blocks.joinToString("\n\n")
    }

    private fun formatTurn(role: Role, text: String, agentMode: Boolean): String = when {
        agentMode && role == Role.Tool -> text
        agentMode && role == Role.Assistant -> "[Agent]\n$text"
        agentMode -> "[User]\n$text"
        role == Role.Assistant -> "[Assistant]\n$text"
        role == Role.Tool -> text
        else -> "[User]\n$text"
    }

    private fun previewOf(text: String, filename: String): String {
        val head = text.takeWhole(SINGLE_TURN_HEAD_CHARS)
        val tail = text.takeLast(SINGLE_TURN_TAIL_CHARS)
        val omitted = maxOf(0, text.length - head.length - tail.length)
        return "[Content offloaded to attached file `$filename` (${text.length} chars). Inspect `$filename` for the full text.]\n\n" +
            "--- START PREVIEW ---\n$head\n" +
            "--- ... ($omitted chars omitted; see $filename) ... ---\n" +
            "$tail\n--- END PREVIEW ---"
    }

    private fun buildOverflowNote(olderCount: Int, archivedChars: Int, files: List<MuseInlineMedia>, agentMode: Boolean): String {
        if (olderCount > 0) {
            val kb = archivedChars / 1024
            return if (agentMode) {
                "[Earlier Conversation Attached: conversation_history.txt ($olderCount earlier turns, ~${kb} KB)]\n" +
                    "Older conversation history was attached as `conversation_history.txt`. Inspect it if needed, while still outputting ONLY the fenced ```json tool-call block for any action (or a direct final answer)."
            } else {
                "[Earlier Conversation Attached: conversation_history.txt ($olderCount earlier turns, ~${kb} KB)]\n" +
                    "Older conversation turns are in `conversation_history.txt`. Inspect it whenever needed."
            }
        }
        val names = files.joinToString(", ") { "`${it.filename}`" }
        return if (agentMode) {
            "[Full Context Attached: $names]\nInspect $names before choosing the next external-agent step (fenced ```json tool-call block or final plain-text answer)."
        } else {
            "[Full Context Attached: $names]\nInspect $names for the full text."
        }
    }

    private fun formatParamType(spec: JsonObject?): String {
        if (spec == null) return "any"
        val enumArr = spec["enum"] as? JsonArray
        if (enumArr != null && enumArr.isNotEmpty()) return enumArr.joinToString("|") { it.toString() }
        for ((key, joiner) in listOf("anyOf" to "|", "oneOf" to "|", "allOf" to "&")) {
            val variants = spec[key] as? JsonArray
            if (variants != null && variants.isNotEmpty()) {
                return variants.joinToString(joiner) { formatParamType(it as? JsonObject) }
            }
        }
        val rawType = spec["type"]
        val ptype = when (rawType) {
            is JsonArray -> return rawType.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.joinToString("|").ifEmpty { "any" }
            is JsonPrimitive -> rawType.contentOrNull ?: "any"
            else -> "any"
        }
        if (ptype == "array") {
            val items = spec["items"] as? JsonObject
            if (items != null) return "array<${formatParamType(items)}>"
        }
        if (ptype == "object") {
            val subProps = spec["properties"] as? JsonObject
            if (subProps != null) {
                val subReq = (spec["required"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }?.toSet().orEmpty()
                val inner = subProps.entries.joinToString(", ") { (k, v) ->
                    "$k${if (k in subReq) "" else "?"}: ${formatParamType(v as? JsonObject)}"
                }
                return "object{$inner}"
            }
        }
        return ptype
    }

    private data class Span(val start: Int, val end: Int, val isFence: Boolean)

    private fun extractFromBlocks(text: String, allowed: Map<String, ToolSpec>): MuseParsedReply? {
        val located = (jsonCodeBlocks(text).map { Span(it.first, it.second, true) } +
            xmlBlocks(text).map { Span(it.first, it.second, false) })
            .sortedWith(compareBy<Span> { it.start }.thenByDescending { it.end - it.start })
        if (located.isEmpty()) return null

        val nonOverlapping = ArrayList<Span>()
        for (span in located) {
            if (nonOverlapping.isNotEmpty() && span.start < nonOverlapping.last().end) continue
            nonOverlapping += span
        }

        val calls = ArrayList<Part.ToolCall>()
        val remaining = StringBuilder()
        var prev = 0
        for (span in nonOverlapping) {
            val content = if (span.isFence) fenceContent(text, span.start, span.end) else xmlContent(text, span.start, span.end)
            val payload = runCatching { json.parseToJsonElement(content) }.getOrNull()
            val parsed = if (payload != null) callsFromPayload(payload, allowed) else emptyList()
            if (parsed.isNotEmpty()) {
                calls.addAll(parsed)
                var prefix = text.substring(prev, span.start)
                if (span.isFence) prefix = STRAY_LANG_LABEL_RE.replace(prefix, "")
                remaining.append(prefix)
                prev = span.end
            } else if (!span.isFence) {
                remaining.append(text, prev, span.start)
                prev = span.end
            } else {
                remaining.append(text, prev, span.end)
                prev = span.end
            }
        }
        remaining.append(text, prev, text.length)
        if (calls.isEmpty()) return null
        return MuseParsedReply(remaining.toString().trim(), calls)
    }

    private fun bareJsonCalls(text: String, allowed: Map<String, ToolSpec>): List<Part.ToolCall>? {
        val stripped = text.trim()
        if (!(stripped.startsWith("{") && stripped.endsWith("}")) && !(stripped.startsWith("[") && stripped.endsWith("]"))) {
            return null
        }
        val payload = runCatching { json.parseToJsonElement(stripped) }.getOrNull() ?: return null
        return callsFromPayload(payload, allowed).takeIf { it.isNotEmpty() }
    }

    private fun embeddedToolCalls(text: String, allowed: Map<String, ToolSpec>): MuseParsedReply? {
        if ("\"tool_calls\"" !in text) return null
        val start = text.indexOf('{')
        val end = text.lastIndexOf('}')
        if (start < 0 || end < start) return null
        val payload = runCatching { json.parseToJsonElement(text.substring(start, end + 1)) }.getOrNull() as? JsonObject ?: return null
        if (!payload.containsKey("tool_calls")) return null
        val calls = callsFromPayload(payload, allowed)
        if (calls.isEmpty()) return null
        return MuseParsedReply(leftoverText(text.substring(0, start), text.substring(end + 1)), calls)
    }

    private fun callsFromPayload(payload: JsonElement, allowed: Map<String, ToolSpec>): List<Part.ToolCall> = when (payload) {
        is JsonObject -> {
            val arr = payload["tool_calls"] as? JsonArray
            when {
                arr != null -> arr.mapNotNull { entry -> buildCall(entry as? JsonObject, allowed) }
                payload.containsKey("name") -> listOfNotNull(buildCall(payload, allowed))
                else -> emptyList()
            }
        }
        is JsonArray -> payload.mapNotNull { entry -> buildCall(entry as? JsonObject, allowed) }
        else -> emptyList()
    }

    private fun buildCall(obj: JsonObject?, allowed: Map<String, ToolSpec>): Part.ToolCall? {
        if (obj == null) return null
        val rawName = (obj["name"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        if (rawName.isEmpty()) return null
        val matched = allowed[rawName.lowercase()] ?: return null
        val rawArgs = obj["arguments"]
        val argsJson = when (rawArgs) {
            null -> "{}"
            is JsonPrimitive -> if (rawArgs.isString) rawArgs.content.ifBlank { "{}" } else rawArgs.toString()
            else -> rawArgs.toString()
        }
        val callId = "call_${UUID.randomUUID().toString().replace("-", "").takeWhole(16)}"
        return Part.ToolCall(callId, matched.name, argsJson)
    }

    private fun xmlBlocks(text: String): List<Pair<Int, Int>> {
        val spans = ArrayList<Pair<Int, Int>>()
        var pos = 0
        while (true) {
            val start = text.indexOf(XML_OPEN, pos)
            if (start < 0) break
            val end = text.indexOf(XML_CLOSE, start + XML_OPEN.length)
            if (end < 0) break
            spans += start to (end + XML_CLOSE.length)
            pos = end + XML_CLOSE.length
        }
        return spans
    }

    private fun jsonCodeBlocks(text: String): List<Pair<Int, Int>> {
        val spans = ArrayList<Pair<Int, Int>>()
        var pos = 0
        while (true) {
            val match = FENCE_OPEN_RE.find(text, pos) ?: break
            val fence = match.groupValues[1]
            val bodyStart = match.range.last + 1
            var closePos = bodyStart
            var end = -1
            while (true) {
                val idx = text.indexOf(fence, closePos)
                if (idx < 0) break
                val after = idx + fence.length
                val prevBacktick = idx > 0 && text[idx - 1] == '`'
                val nextBacktick = after < text.length && text[after] == '`'
                if (!prevBacktick && !nextBacktick) {
                    end = idx
                    break
                }
                closePos = idx + 1
            }
            if (end < 0) break
            val trimmedBody = text.substring(bodyStart, end).trimStart()
            if (trimmedBody.startsWith("{") || trimmedBody.startsWith("[")) {
                spans += match.range.first to (end + fence.length)
            }
            pos = end + fence.length
        }
        return spans
    }

    private fun xmlContent(text: String, start: Int, end: Int): String =
        text.substring(start + XML_OPEN.length, end - XML_CLOSE.length).trim()

    private fun fenceContent(text: String, start: Int, end: Int): String {
        val match = FENCE_OPEN_RE.matchAt(text, start) ?: return ""
        val fence = match.groupValues[1]
        return text.substring(match.range.last + 1, end - fence.length).trim()
    }

    private fun leftoverText(beforeRaw: String, afterRaw: String): String {
        var before = beforeRaw.trimEnd().trimEnd('`').trimEnd()
        for (label in LANGUAGE_LABELS) {
            val cut = before.length - label.length
            if (cut >= 0 && before.endsWith(label, ignoreCase = true) && (cut == 0 || before[cut - 1] in " \t\n`")) {
                before = before.substring(0, cut).trimEnd().trimEnd('`').trimEnd()
            }
        }
        val after = afterRaw.trimStart().trimStart('`').trim()
        return listOf(before, after).filter { it.isNotEmpty() }.joinToString("\n")
    }
}

/**
 * Buffers streaming deltas when tools are enabled so fenced JSON / XML / inline tool-call payloads
 * never leak into [onText], which per StreamingChatModel receives accumulated visible text so far.
 */
class MuseStreamingFilter(
    private val hasTools: Boolean,
    private val onText: (String) -> Unit,
) {
    private val accumulated = StringBuilder()
    private var lastEmitted: String = ""

    fun append(delta: String) {
        if (delta.isEmpty()) return
        accumulated.append(delta)
        val safe = if (!hasTools) accumulated.toString() else safeVisiblePrefix(accumulated.toString())
        if (safe.length > lastEmitted.length) {
            lastEmitted = safe
            onText(safe)
        }
    }

    fun rawText(): String = accumulated.toString()

    private fun safeVisiblePrefix(text: String): String {
        val leading = text.trimStart()
        if (leading.isEmpty()) return ""
        if (
            leading.startsWith("`") ||
            leading.startsWith("{") ||
            leading.startsWith("[") ||
            leading.startsWith("<") ||
            "json".startsWith(leading.lowercase()) ||
            "xml".startsWith(leading.lowercase())
        ) {
            return ""
        }
        var cut = text.length
        for (marker in STOP_MARKERS) {
            val idx = text.indexOf(marker)
            if (idx in 0 until cut) cut = idx
        }
        if (cut < text.length) {
            // Avoid flashing a trailing standalone "json" / "xml" header right before a code fence.
            val candidate = text.substring(0, cut).trimEnd('\r', '\n', ' ', '\t')
            val nl = candidate.lastIndexOf('\n')
            val tail = if (nl >= 0) candidate.substring(nl + 1).trim().lowercase() else candidate.trim().lowercase()
            if (tail == "json" || tail == "xml") {
                return if (nl >= 0) candidate.substring(0, nl).trimEnd() else ""
            }
            return text.substring(0, cut)
        }
        // Hold back a potentially partial "<tool_call" or trailing "json" label on the last line.
        val lt = text.lastIndexOf('<')
        if (lt >= 0 && "<tool_call>".startsWith(text.substring(lt).lowercase())) {
            return text.substring(0, lt)
        }
        val trimmedEnd = text.trimEnd('\r', '\n', ' ', '\t')
        val nl = trimmedEnd.lastIndexOf('\n')
        if (nl >= 0) {
            val tail = trimmedEnd.substring(nl + 1).trim().lowercase()
            if (tail.isNotEmpty() && ("json".startsWith(tail) || "xml".startsWith(tail))) {
                return trimmedEnd.substring(0, nl)
            }
        }
        return text
    }

    companion object {
        private val STOP_MARKERS = listOf("`", "<tool_call", "{\"tool_calls\"", "{\"name\"")
    }
}
