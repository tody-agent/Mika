package com.wangzan101.mika.core.model.muse

import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.Role
import com.wangzan101.mika.core.model.ToolSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MuseToolBridgeTest {
    private val tools = listOf(
        ToolSpec(
            name = "shell_exec",
            description = "Run a shell command",
            parametersJsonSchema = """{"type":"object","properties":{"cmd":{"type":"string","description":"Command line"}},"required":["cmd"]}""",
        ),
        ToolSpec(
            name = "tap",
            description = "Tap screen coordinates",
            parametersJsonSchema = """{"type":"object","properties":{"x":{"type":"integer"},"y":{"type":"integer"}},"required":["x","y"]}""",
        ),
    )

    @Test
    fun agentStepPromptUsesThirdPersonPreambleAndToolSignature() {
        val formatted = MuseToolBridge.formatPrompt(
            system = "You control the user's phone.",
            messages = listOf(Message(Role.User, listOf(Part.Text("Check date")), com.wangzan101.mika.core.model.Author.User)),
            tools = tools,
        )
        assertTrue(formatted.text.contains(MuseToolBridge.AGENT_STEP_PREAMBLE))
        assertTrue(formatted.text.contains("[Functions the program can run]"))
        assertTrue(formatted.text.contains("- shell_exec(cmd: string) — Run a shell command"))
        assertTrue(formatted.text.contains("[Next step]"))
        assertTrue(formatted.attachments.isEmpty())
    }

    @Test
    fun extractsFencedJsonXmlBareAndEmbeddedInlineToolCalls() {
        val fenced = """
            ```json
            {"tool_calls": [{"name": "shell_exec", "arguments": {"cmd": "date"}}]}
            ```
        """.trimIndent()
        val p1 = MuseToolBridge.extractToolCalls(fenced, tools)
        assertEquals("", p1.visibleText)
        assertEquals(1, p1.toolCalls.size)
        assertEquals("shell_exec", p1.toolCalls[0].name)
        assertEquals("""{"cmd":"date"}""", p1.toolCalls[0].argsJson)

        val xml = """<tool_call>{"name": "tap", "arguments": {"x": 100, "y": 200}}</tool_call>"""
        val p2 = MuseToolBridge.extractToolCalls(xml, tools)
        assertEquals("", p2.visibleText)
        assertEquals(1, p2.toolCalls.size)
        assertEquals("tap", p2.toolCalls[0].name)

        val bare = """{"tool_calls": [{"name": "shell_exec", "arguments": {"cmd": "ls"}}]}"""
        val p3 = MuseToolBridge.extractToolCalls(bare, tools)
        assertEquals("", p3.visibleText)
        assertEquals(1, p3.toolCalls.size)
        assertEquals("shell_exec", p3.toolCalls[0].name)

        val embedded = """Checking now. {"tool_calls": [{"name": "tap", "arguments": {"x": 5, "y": 9}}]}"""
        val p4 = MuseToolBridge.extractToolCalls(embedded, tools)
        assertEquals("Checking now.", p4.visibleText)
        assertEquals(1, p4.toolCalls.size)
        assertEquals("tap", p4.toolCalls[0].name)
    }

    @Test
    fun ignoresUnknownToolNames() {
        val reply = """```json
{"tool_calls": [{"name": "unknown_tool", "arguments": {}}]}
```"""
        val parsed = MuseToolBridge.extractToolCalls(reply, tools)
        assertTrue(parsed.toolCalls.isEmpty())
    }

    @Test
    fun streamingFilterNeverLeaksToolMarkup() {
        val emitted = ArrayList<String>()
        val filter = MuseStreamingFilter(hasTools = true) { emitted += it }

        val chunks = listOf(
            "```",
            "json\n",
            """{"tool_calls": [{"name": "shell_exec", """,
            """"arguments": {"cmd": "pwd"}}]}""",
            "\n```",
        )
        chunks.forEach(filter::append)
        assertTrue("Expected zero streamed emissions for fenced tool call, got $emitted", emitted.isEmpty())

        val emitted2 = ArrayList<String>()
        val filter2 = MuseStreamingFilter(hasTools = true) { emitted2 += it }
        filter2.append("Let me check ")
        filter2.append("now.\n")
        filter2.append("json\n")
        filter2.append("```json\n{\"tool_calls\":[]}\n```")
        assertTrue(emitted2.isNotEmpty())
        assertTrue(emitted2.all { "tool_calls" !in it && "```" !in it && !it.trimEnd().endsWith("json") })
        assertFalse(emitted2.last().contains("```"))
    }

    @Test
    fun overflowHistoryIsOffloadedToAttachment() {
        val msgs = (1..20).map { i ->
            Message(Role.User, listOf(Part.Text("msg-$i " + "x".repeat(25_000))), com.wangzan101.mika.core.model.Author.User)
        }
        val formatted = MuseToolBridge.formatPrompt("sys", msgs, tools)
        assertTrue(formatted.text.length < 350_000)
        assertTrue(formatted.attachments.any { it.filename == "conversation_history.txt" })
    }
}
