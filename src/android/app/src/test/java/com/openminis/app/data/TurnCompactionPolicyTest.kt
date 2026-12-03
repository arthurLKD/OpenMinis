package com.openminis.app.data

import com.openminis.app.ProductionSources
import com.openminis.app.data.model.AgentContentPart
import com.openminis.app.data.model.LLMMessage
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Pure-JVM behavioral and wiring tests for round-based auto-compaction
 * ([TurnCompactionPolicy], [AutoCompactPrefs], [ConfigBuiltins],
 * [AppearanceScreen], and [ChatViewModel]).
 */
class TurnCompactionPolicyTest {

    private fun userText(text: String, dbId: String? = null) = LLMMessage(
        role = LLMMessage.Role.USER,
        content = text,
        contentParts = listOf(AgentContentPart.Text(text)),
        dbMessageId = dbId,
    )

    private fun assistantText(text: String, dbId: String? = null) = LLMMessage(
        role = LLMMessage.Role.ASSISTANT,
        content = text,
        contentParts = listOf(AgentContentPart.Text(text)),
        dbMessageId = dbId,
    )

    private fun assistantToolUse(id: String, name: String = "shell_execute") = LLMMessage(
        role = LLMMessage.Role.ASSISTANT,
        content = "",
        contentParts = listOf(AgentContentPart.ToolUse(id = id, name = name, input = JSONObject())),
    )

    private fun userToolResult(id: String, name: String = "shell_execute", output: String = "ok") = LLMMessage(
        role = LLMMessage.Role.USER,
        content = "",
        contentParts = listOf(AgentContentPart.ToolResult(id = id, name = name, content = output)),
    )

    private fun isRealUserText(msg: LLMMessage): Boolean {
        if (msg.role != LLMMessage.Role.USER) return false
        if (msg.contentParts.any { it is AgentContentPart.ToolResult }) return false
        val text = msg.content.ifBlank {
            msg.contentParts.filterIsInstance<AgentContentPart.Text>().joinToString("\n") { it.text }
        }.trim()
        if (text.isEmpty()) return false
        return !text.startsWith("<system-reminder>") && !text.startsWith("<agent_callback")
    }

    @Test
    fun `countOutboundRounds ignores tool_result user carriers and runtime notes`() {
        val reminderPrefix = "<" + "system-reminder>"
        val callbackPrefix = "<" + "agent_callback"
        val history = listOf(
            userText("hi"),
            assistantToolUse("t1"),
            userToolResult("t1"),
            assistantToolUse("t2"),
            userToolResult("t2"),
            userText("${reminderPrefix}note</system-reminder>"),
            userText("${callbackPrefix}>done</agent_callback>"),
            assistantText("done"),
        )
        val stats = TurnCompactionPolicy.countOutboundRounds(history, ::isRealUserText)
        assertEquals(1, stats.realUserTurns)
        assertEquals(3, stats.assistantTurns)
        assertEquals(3, stats.modelRounds)
    }

    @Test
    fun `shouldCompact respects null or zero threshold and safety gates`() {
        val history = (1..100).flatMap { listOf(userText("q$it"), assistantText("a$it")) }
        assertFalse(TurnCompactionPolicy.shouldCompact(history, null, true, true, ::isRealUserText))
        assertFalse(TurnCompactionPolicy.shouldCompact(history, 0, true, true, ::isRealUserText))
        assertFalse(TurnCompactionPolicy.shouldCompact(history, 95, false, true, ::isRealUserText))
        assertFalse(TurnCompactionPolicy.shouldCompact(history, 95, true, false, ::isRealUserText))
        assertTrue(TurnCompactionPolicy.shouldCompact(history, 95, true, true, ::isRealUserText))
    }

    @Test
    fun `shouldCompact triggers on tool-heavy runs before hitting 100 upstream rounds`() {
        // Only 5 user turns, each with 18 tool iterations + 1 final answer = 95 assistant rounds.
        val history = buildList {
            for (u in 1..5) {
                add(userText("task $u"))
                for (t in 1..18) {
                    val callId = "u${u}_t$t"
                    add(assistantToolUse(callId))
                    add(userToolResult(callId))
                }
                add(assistantText("finished $u"))
            }
        }
        val stats = TurnCompactionPolicy.countOutboundRounds(history, ::isRealUserText)
        assertEquals(5, stats.realUserTurns)
        assertEquals(95, stats.assistantTurns)
        assertTrue(TurnCompactionPolicy.shouldCompact(history, 95, true, true, ::isRealUserText))
        assertFalse(TurnCompactionPolicy.shouldCompact(history, 96, true, true, ::isRealUserText))
    }

    @Test
    fun `trimWarmUpForRoundLimit is a no-op when total rounds stay under limit`() {
        val warmUp = (1..3).flatMap { listOf(userText("u$it"), assistantText("a$it")) }
        val postAnchor = listOf(userText("next"))
        val trimmed = TurnCompactionPolicy.trimWarmUpForRoundLimit(warmUp, postAnchor, 95, ::isRealUserText)
        assertEquals(warmUp, trimmed)
    }

    @Test
    fun `trimWarmUpForRoundLimit drops oldest whole turn blocks without splitting tool pairs`() {
        // 3 warm-up turns, each with 1 tool pair (2 assistant turns each => 6 assistant total).
        val warmUp = buildList {
            for (u in 1..3) {
                add(userText("u$u"))
                add(assistantToolUse("call_$u"))
                add(userToolResult("call_$u"))
                add(assistantText("a$u"))
            }
        }
        val postAnchor = listOf(userText("u4"))
        // With maxOutboundRounds = 5, keeping all 3 warm-up turns yields 6 assistant rounds >= 5.
        // Dropping turn 1 leaves turns 2..3 (4 assistant rounds) + postAnchor (0 assistant, 3 user) < 5.
        val trimmed = TurnCompactionPolicy.trimWarmUpForRoundLimit(warmUp, postAnchor, 5, ::isRealUserText)
        val first = trimmed.first()
        assertEquals("u2", first.content)
        assertEquals(4, TurnCompactionPolicy.countOutboundRounds(trimmed + postAnchor, ::isRealUserText).modelRounds)
    }

    @Test
    fun `trimWarmUpForRoundLimit pins only user prompt when single warm-up turn exceeds limit`() {
        // Single user turn with 10 assistant tool rounds, threshold = 5.
        val warmUp = buildList {
            add(userText("huge task"))
            for (t in 1..10) {
                add(assistantToolUse("c$t"))
                add(userToolResult("c$t"))
            }
        }
        val trimmed = TurnCompactionPolicy.trimWarmUpForRoundLimit(warmUp, emptyList(), 5, ::isRealUserText)
        assertEquals(1, trimmed.size)
        assertEquals("huge task", trimmed.single().content)
        assertEquals(1, TurnCompactionPolicy.countOutboundRounds(trimmed, ::isRealUserText).modelRounds)
    }

    @Test
    fun `production wiring connects prefs, UI, minis-config, and ChatViewModel`() {
        val mainRoot = ProductionSources.mainRoot()!!
        val prefs = File(mainRoot, "data/AutoCompactPrefs.kt").readText()
        assertTrue(prefs.contains("const val DEFAULT_TURN_THRESHOLD = 95"))
        assertTrue(prefs.contains("cachedTurnCompactEnabled"))
        assertTrue(prefs.contains("cachedTurnThreshold"))

        val vm = File(mainRoot, "ui/chat/ChatViewModel.kt").readText()
        assertTrue(vm.contains("TurnCompactionPolicy.countOutboundRounds"))
        assertTrue(vm.contains("TurnCompactionPolicy.trimWarmUpForRoundLimit"))
        assertTrue(vm.contains("shouldAutoCompactByRoundLimit"))
        assertTrue(vm.contains("tryInLoopRoundCompact"))
        assertTrue(vm.contains("maxOutboundRounds = { com.openminis.app.data.AutoCompactPrefs.effectiveTurnThreshold() }"))

        val builtins = File(mainRoot, "config/ConfigBuiltins.kt").readText()
        assertTrue(builtins.contains("path = \"chat.autoCompactByTurns\""))
        assertTrue(builtins.contains("path = \"chat.autoCompactTurnThreshold\""))
        assertTrue(builtins.contains("AutoCompactPrefs.isTurnCompactEnabled"))
        assertTrue(builtins.contains("AutoCompactPrefs.setTurnThreshold"))

        val appearance = File(mainRoot, "ui/settings/AppearanceScreen.kt").readText()
        assertTrue(appearance.contains("AutoCompactPrefs.isTurnCompactEnabled"))
        assertTrue(appearance.contains("AutoCompactPrefs.setTurnThreshold"))
    }
}
