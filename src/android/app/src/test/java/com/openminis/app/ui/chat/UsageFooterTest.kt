package com.openminis.app.ui.chat

import com.openminis.app.ProductionSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [T-chat-usage-footer] The usage line under the last finished assistant
 * reply: per-turn speed, the model name, and which reply shows without a tap.
 *
 * The ViewModel cannot be constructed here (Context, DB, provider), so the
 * load-path and live-path wiring is pinned against source the same way
 * [UsageCapsuleLiveStampTest] pins the usage stamp. The rules themselves are
 * pure and tested directly.
 */
class UsageFooterTest {

    private fun usage(
        input: Int = 1_200,
        output: Int = 340,
        cacheWrite: Int = 0,
        cacheRead: Int = 0,
        context: Int = 12_300,
        streamMs: Long = 0L,
    ) = ChatTokenUsage(input, output, cacheWrite, cacheRead, context, streamMs)

    private fun reply(
        id: String,
        streaming: Boolean = false,
        withUsage: Boolean = true,
        displayName: String? = null,
        modelId: String? = null,
        streamMs: Long = 0L,
    ) = ChatMessage(
        id = id,
        role = "assistant",
        content = "",
        isStreaming = streaming,
        toolBlocks = listOf(AssistantBlock(id = "$id-t", kind = "text", content = "ok")),
        tokenUsage = if (withUsage) usage(streamMs = streamMs) else null,
        completedAt = if (withUsage) 1_700_000_000_000L else null,
        modelDisplayName = displayName,
        modelId = modelId,
    )

    private fun user(id: String) = ChatMessage(id = id, role = "user", content = "hi")

    // ── speed ──────────────────────────────────────────────────────────────

    @Test
    fun `tps is output tokens over this turn's own streamed seconds`() {
        // 900 tokens in 30s = 30 tok/s. The sheet's session average is a
        // different sum; this one never leaves the message.
        val rate = usage(output = 900, streamMs = 30_000).outputTokensPerSecond
        assertEquals(30.0, rate!!, 0.001)
        assertEquals("30.0 tok/s", formatUsageTps(rate))
    }

    @Test
    fun `tps is null when the turn recorded no duration`() {
        assertNull(usage(output = 900, streamMs = 0).outputTokensPerSecond)
        assertNull(usage(output = 900, streamMs = -1).outputTokensPerSecond)
        assertNull(formatUsageTps(null))
    }

    @Test
    fun `tps is null when the turn produced no output, so the line never says 0_0`() {
        assertNull(usage(output = 0, streamMs = 10_000).outputTokensPerSecond)
        // 1 token across 100s is 0.01, which %.1f renders as 0.0.
        val tiny = usage(output = 1, streamMs = 100_000).outputTokensPerSecond
        assertEquals(0.01, tiny!!, 0.0001)
        assertNull(formatUsageTps(tiny))
    }

    @Test
    fun `parse reads streamMs and leaves it at 0 when the key is absent`() {
        val parsed = ChatTokenUsage.parse(
            """{"inputTokens":10,"outputTokens":20,"cacheCreationTokens":3,"cacheReadTokens":4,"latestContextTokens":100,"streamMs":2500}""",
        )!!
        assertEquals(10, parsed.inputTokens)
        assertEquals(20, parsed.outputTokens)
        assertEquals(3, parsed.cacheCreationTokens)
        assertEquals(4, parsed.cacheReadTokens)
        assertEquals(100, parsed.latestContextTokens)
        assertEquals(2500L, parsed.streamMs)
        assertEquals(8.0, parsed.outputTokensPerSecond!!, 0.001)

        val legacy = ChatTokenUsage.parse(
            """{"inputTokens":10,"outputTokens":20,"cacheCreationTokens":0,"cacheReadTokens":0,"latestContextTokens":30}""",
        )!!
        assertEquals(0L, legacy.streamMs)
        assertNull(legacy.outputTokensPerSecond)
        // A 5-arg constructor (every existing call site) is the same value.
        assertEquals(ChatTokenUsage(10, 20, 0, 0, 30), legacy)
    }

    @Test
    fun `parse drops a blank, a malformed, and an all-zero row`() {
        assertNull(ChatTokenUsage.parse(null))
        assertNull(ChatTokenUsage.parse("  "))
        assertNull(ChatTokenUsage.parse("not json"))
        // Duration alone is not a capsule: the counts are what the line shows.
        assertNull(ChatTokenUsage.parse("""{"inputTokens":0,"outputTokens":0,"streamMs":5000}"""))
    }

    // ── what the line says ─────────────────────────────────────────────────

    @Test
    fun `model label prefers the display name, then the id, and omits a blank`() {
        assertEquals("DeepSeek V4 Pro", usageModelLabel("DeepSeek V4 Pro", "deepseek-v4-pro"))
        assertEquals("deepseek-v4-pro", usageModelLabel(null, "deepseek-v4-pro"))
        assertEquals("deepseek-v4-pro", usageModelLabel("  ", "deepseek-v4-pro"))
        assertEquals("DeepSeek V4 Pro", usageModelLabel("  DeepSeek V4 Pro  ", null))
        assertNull(usageModelLabel(null, null))
        assertNull(usageModelLabel("", "  "))
    }

    @Test
    fun `segments name the counts, hide empty cache, and append the window`() {
        val bare = usageCapsuleSegments(usage(cacheRead = 0, cacheWrite = 0, streamMs = 0))
        assertEquals(listOf("ctx:12.3k", "in:1.2k", "out:340"), bare)

        val full = usageCapsuleSegments(
            usage(cacheRead = 8_000, cacheWrite = 1_200, streamMs = 8_000, output = 336),
            contextWindow = 128_000,
        )
        assertEquals(
            listOf("ctx:12.3k/128k", "in:1.2k", "out:336", "cache:8k", "+cache:1.2k", "42.0 tok/s"),
            full,
        )
    }

    @Test
    fun `a zero context count and a missing window leave ctx off or bare`() {
        assertNull(formatContextUsage(0, 128_000))
        assertEquals("ctx:12.3k", formatContextUsage(12_300, null))
        assertEquals("ctx:12.3k", formatContextUsage(12_300, 0))
        assertEquals("ctx:12.3k/128k", formatContextUsage(12_300, 128_000))
        assertEquals("ctx:1.5M/1M", formatContextUsage(1_500_000, 1_000_000))
    }

    @Test
    fun `the flat row carries the model label and still hides a streaming reply`() {
        val named = reply("a", displayName = "DeepSeek V4 Pro", modelId = "deepseek-v4-pro")
        val row = buildFlatChatItems(listOf(user("u"), named))
            .filterIsInstance<FlatChatItem.AssistantUsage>().single()
        assertEquals("a", row.messageId)
        assertEquals("DeepSeek V4 Pro", row.modelLabel)

        val idOnly = reply("b", displayName = " ", modelId = "deepseek-v4-pro")
        assertEquals(
            "deepseek-v4-pro",
            buildFlatChatItems(listOf(idOnly)).filterIsInstance<FlatChatItem.AssistantUsage>().single().modelLabel,
        )
        val unnamed = reply("c")
        assertNull(
            buildFlatChatItems(listOf(unnamed)).filterIsInstance<FlatChatItem.AssistantUsage>().single().modelLabel,
        )

        assertTrue(
            "a streaming reply still emits no usage row",
            buildFlatChatItems(listOf(reply("s", streaming = true))).none { it is FlatChatItem.AssistantUsage },
        )
    }

    // ── who is shown without a tap ─────────────────────────────────────────

    @Test
    fun `only the last finished assistant reply with usage is the default`() {
        val msgs = listOf(
            user("u1"),
            reply("a1"),
            user("u2"),
            reply("a2"),
            user("u3"),
        )
        assertEquals("a2", lastCompletedAssistantUsageId(msgs))
        assertTrue(isLastCompletedAssistant(msgs, "a2"))
        assertTrue(isLastCompletedAssistant(msgs, "a2#2"))
        assertFalse(isLastCompletedAssistant(msgs, "a1"))
        assertFalse(usageCapsuleShown("a1", "a2", emptySet()))
        assertTrue(usageCapsuleShown("a1", "a2", setOf("a1")))
        assertTrue(usageCapsuleShown("a2", "a2", emptySet()))
        assertTrue(usageCapsuleShown("a2#3", "a2", emptySet()))
    }

    @Test
    fun `a streaming tail waits, and a reply with no usage is skipped`() {
        val streaming = listOf(reply("a1"), reply("a2", streaming = true, withUsage = true))
        assertEquals("a1", lastCompletedAssistantUsageId(streaming))
        assertFalse(isLastCompletedAssistant(streaming, "a2"))
        assertTrue(usageCapsuleShown("a1", lastCompletedAssistantUsageId(streaming), emptySet()))
        assertFalse(usageCapsuleShown("a2", lastCompletedAssistantUsageId(streaming), emptySet()))

        val finished = listOf(reply("a1"), reply("a2", streaming = false))
        assertEquals("a2", lastCompletedAssistantUsageId(finished))
        assertFalse(usageCapsuleShown("a1", "a2", emptySet()))

        val noUsage = listOf(reply("a1"), reply("a2", withUsage = false))
        assertEquals("a1", lastCompletedAssistantUsageId(noUsage))
        assertNull(lastCompletedAssistantUsageId(listOf(user("u"))))
        assertNull(lastCompletedAssistantUsageId(emptyList()))
    }

    @Test
    fun `revealedUsageIds still shows an older reply and hides one the user has not opened`() {
        val last = "a2"
        assertFalse(usageCapsuleShown("a1", last, emptySet()))
        assertTrue(usageCapsuleShown("a1", last, setOf("a1")))
        assertFalse(usageCapsuleShown("a1", last, setOf("a1") - "a1"))
        // The default reply stays up whether or not the set contains it.
        assertTrue(usageCapsuleShown("a2", last, emptySet()))
        assertTrue(usageCapsuleShown("a2", last, setOf("a2")))
    }

    // ── wiring the ViewModel cannot construct ──────────────────────────────

    @Test
    fun `toChatMessages copies the entity model columns onto the assistant bubble`() {
        val load = ProductionSources.read("ui/chat/ChatViewModel.kt")
            .substringAfter("private fun List<MessageEntity>.toChatMessages()")
            .substringBefore("private data class ToolResultData")
        assertTrue(load.contains("modelDisplayName = if (entity.role == \"assistant\") entity.modelDisplayName?.takeIf { it.isNotBlank() } else null"))
        assertTrue(load.contains("modelId = if (entity.role == \"assistant\") entity.modelId?.takeIf { it.isNotBlank() } else null"))
        // Merged turns report the last turn's model, same rule as tokenUsage.
        assertTrue(load.contains("modelDisplayName = msg.modelDisplayName ?: prev.modelDisplayName"))
        assertTrue(load.contains("modelId = msg.modelId ?: prev.modelId"))
    }

    @Test
    fun `a new streaming bubble and the persist stamp both carry the model`() {
        val vm = ProductionSources.read("ui/chat/ChatViewModel.kt")
        assertTrue(vm.contains("private fun ChatMessage.stampedWithCurrentModel()"))
        assertTrue(vm.contains("val snap = currentModelSnapshot() ?: return this"))
        assertEquals(
            "the three assistant placeholders (send, queued inject, in-loop compact)",
            3,
            // The declaration is `fun ChatMessage.stampedWithCurrentModel()`;
            // the call sites are `).stampedWithCurrentModel()`.
            Regex("\\)\\.stampedWithCurrentModel\\(\\)").findAll(vm).count(),
        )
        val persist = vm.substringAfter("private suspend fun persistAssistantTurn(")
            .substringBefore("@Deprecated")
        assertTrue(persist.contains("m.copy(tokenUsage = stampedUsage ?: m.tokenUsage, completedAt = entity.createdAt)"))
        assertTrue(persist.contains("modelDisplayName = persistedName ?: withClock.modelDisplayName"))
        assertTrue(persist.contains("modelId = persistedId ?: withClock.modelId"))
        assertFalse(
            "a turn with no usage must not wipe an earlier stamp",
            persist.contains("m.copy(tokenUsage = stampedUsage,"),
        )
    }

    @Test
    fun `toggleUsageCapsule is unchanged and both screens share the last-reply rule`() {
        val vm = ProductionSources.read("ui/chat/ChatViewModel.kt")
        val toggle = vm.substringAfter("fun toggleUsageCapsule(").substringBefore("internal val _thinkingLevel")
        assertTrue(toggle.contains("if (messageId in cur) cur - messageId else cur + messageId"))

        val classic = ProductionSources.read("ui/chat/ChatAssistantMessageUI.kt")
            .substringAfter("internal fun AssistantMessageView(")
            .substringBefore("internal fun BoundsTrackedBlock(")
        assertTrue(classic.contains("visible = !message.isStreaming && (revealed || defaultVisible)"))
        // Closing paren included: ChatMessageTimeTest matches this exact call.
        // The name and the window are locals around it, so the classic renderer
        // still fills the same chips as the flat path.
        assertTrue(classic.contains("UsageCapsule(message.tokenUsage, message.completedAt)"))
        assertTrue(classic.contains("LocalUsageCapsuleModelLabel provides usageModelLabel(message.modelDisplayName, message.modelId)"))
        assertTrue(classic.contains("LocalUsageCapsuleContextWindow provides contextWindow"))

        for (path in listOf("ui/chat/ChatScreen.kt", "ui/chat/HelperUi.kt")) {
            val src = ProductionSources.read(path)
            assertTrue(path, src.contains("usageCapsuleShown("))
            assertTrue(path, src.contains("lastCompletedAssistantUsageId("))
            assertTrue(path, src.contains("modelLabel = item.modelLabel"))
            // Historical replies are not forced open: shown is the helper, not
            // "every usage row".
            assertFalse(path, src.contains("val shown = true"))
        }
    }
}
