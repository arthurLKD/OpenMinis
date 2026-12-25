package com.openminis.app.ui.chat

import com.openminis.app.ProductionSources
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Local clock under a user bubble and under an assistant reply.
 *
 * The clock is `messages.created_at` (epoch milliseconds), drawn as
 * `yyyy-MM-dd HH:mm:ss` in the device zone. Tests inject Asia/Shanghai;
 * the composable uses [ZoneId.systemDefault].
 */
class ChatMessageTimeTest {

    private val shanghai = ZoneId.of("Asia/Shanghai")

    /** 2026-12-25 18:52:08 in Asia/Shanghai. */
    private val sampleMs = 1_798_195_928_000L

    private fun user(id: String, at: Long, body: String = "hello", attachments: List<String> = emptyList()) =
        ChatMessage(
            id = id,
            role = "user",
            content = body,
            attachmentNames = attachments,
            createdAtMs = at,
        )

    private fun reply(
        id: String,
        at: Long,
        body: String = "answer",
        streaming: Boolean = false,
        error: String? = null,
        withUsage: Boolean = false,
    ) = ChatMessage(
        id = id,
        role = "assistant",
        content = "",
        isStreaming = streaming,
        isAwaitingModelResponse = streaming && body.isEmpty(),
        error = error,
        createdAtMs = at,
        toolBlocks = if (body.isEmpty()) emptyList() else listOf(
            AssistantBlock(id = "$id-t", kind = "text", content = body),
        ),
        tokenUsage = if (withUsage) ChatTokenUsage(1, 1, 0, 0, 1) else null,
        completedAt = if (withUsage) at + 5_000L else null,
    )

    private fun stamps(messages: List<ChatMessage>) =
        buildFlatChatItems(messages).filterIsInstance<FlatChatItem.AssistantTimestamp>()

    @Test
    fun `fixed epoch in Asia-Shanghai formats to the second`() {
        assertEquals("2026-12-25 18:52:08", ChatMessageTime.format(sampleMs, shanghai))
        assertEquals("2026-12-25 18:52:08", ChatMessageTime.formatRaw(sampleMs, shanghai))
        assertEquals(sampleMs, ChatMessageTime.displayEpochMillis(sampleMs))
    }

    @Test
    fun `midnight, month end, year end, and a leap day stay on the right second`() {
        assertEquals("2026-12-25 00:00:00", ChatMessageTime.format(1_798_128_000_000L, shanghai))
        assertEquals("2026-01-31 23:59:59", ChatMessageTime.format(1_769_875_199_000L, shanghai))
        assertEquals("2026-02-01 00:00:00", ChatMessageTime.format(1_769_875_199_000L + 1_000L, shanghai))
        assertEquals("2026-12-31 23:59:59", ChatMessageTime.format(1_798_732_799_000L, shanghai))
        assertEquals("2027-01-01 00:00:00", ChatMessageTime.format(1_798_732_799_000L + 1_000L, shanghai))
        assertEquals("2024-02-29 23:59:59", ChatMessageTime.format(1_709_222_399_000L, shanghai))
        assertEquals("2024-03-01 00:00:00", ChatMessageTime.format(1_709_222_399_000L + 1_000L, shanghai))
    }

    @Test
    fun `seconds and milliseconds of the same instant format the same, junk does not`() {
        // 2023-11-15 06:13:20 Asia/Shanghai. A legacy seconds value must not land in 1970.
        val seconds = 1_700_000_000L
        val millis = 1_700_000_000_000L
        assertEquals(millis, ChatMessageTime.displayEpochMillis(seconds))
        assertEquals(millis, ChatMessageTime.displayEpochMillis(millis))
        assertEquals("2023-11-15 06:13:20", ChatMessageTime.formatRaw(seconds, shanghai))
        assertEquals(ChatMessageTime.formatRaw(millis, shanghai), ChatMessageTime.formatRaw(seconds, shanghai))
        // 2001-09-09 09:46:40 Asia/Shanghai: the oldest second we still show.
        assertEquals("2001-09-09 09:46:40", ChatMessageTime.formatRaw(ChatMessageTime.MIN_SECONDS, shanghai))
        // The threshold itself is already milliseconds (1973), not seconds × 1000.
        assertEquals(ChatMessageTime.SECONDS_THRESHOLD, ChatMessageTime.displayEpochMillis(ChatMessageTime.SECONDS_THRESHOLD))
        assertEquals("1973-03-03 17:46:40", ChatMessageTime.formatRaw(ChatMessageTime.SECONDS_THRESHOLD, shanghai))
        for (raw in listOf(0L, 1L, -1L, Long.MIN_VALUE, ChatMessageTime.MIN_SECONDS - 1)) {
            assertNull("must not draw $raw", ChatMessageTime.formatRaw(raw, shanghai))
            assertNull(ChatMessageTime.displayEpochMillis(raw))
        }
    }

    @Test
    fun `a streaming rewrite keeps the clock that was on the bubble`() {
        val live = reply("a1", sampleMs, body = "Hel", streaming = true)
        val first = mergeStreamingOverlay(
            listOf(live),
            mapOf("a1" to StreamingDelta("Hello", live.toolBlocks, isAwaitingModelResponse = false)),
        ).single()
        val second = mergeStreamingOverlay(
            listOf(first),
            mapOf("a1" to StreamingDelta("Hello, world", live.toolBlocks, isAwaitingModelResponse = false)),
        ).single()
        assertEquals("Hello, world", second.content)
        assertEquals(sampleMs, first.createdAtMs)
        assertEquals(sampleMs, second.createdAtMs)
        assertEquals(listOf(sampleMs), stamps(listOf(live)).map { it.createdAtMs })
        assertEquals(listOf(sampleMs), stamps(listOf(second)).map { it.createdAtMs })
        // The stream-end drain copies content only. createdAtMs stays.
        val drained = second.copy(
            content = "Hello, world",
            isStreaming = false,
            toolBlocks = second.toolBlocks,
            isAwaitingModelResponse = false,
        )
        assertEquals(sampleMs, drained.createdAtMs)
        assertEquals("2026-12-25 18:52:08", ChatMessageTime.format(drained.createdAtMs, shanghai))
    }

    @Test
    fun `streaming, finished, failed, and cancelled replies each get their own clock`() {
        val start = sampleMs
        val streaming = reply("a-stream", start, body = "", streaming = true)
        val finished = reply("a-done", start + 60_000L, body = "done", withUsage = true)
        val failed = reply("a-fail", start + 120_000L, body = "", error = "network lost")
        val cancelled = reply("a-stop", start + 180_000L, body = "partial", error = "cancelled")
        val items = buildFlatChatItems(listOf(streaming, finished, failed, cancelled))
        val rows = items.filterIsInstance<FlatChatItem.AssistantTimestamp>()
        assertEquals(listOf("a-stream", "a-done", "a-fail", "a-stop"), rows.map { it.messageId })
        assertEquals(
            listOf(start, start + 60_000L, start + 120_000L, start + 180_000L),
            rows.map { it.createdAtMs },
        )
        val streamIdx = items.indexOfFirst { it is FlatChatItem.AssistantTyping }
        val streamStamp = items.indexOfFirst { it is FlatChatItem.AssistantTimestamp && it.messageId == "a-stream" }
        assertTrue("typing dots stay above the clock", streamIdx in 0 until streamStamp)
        val failErr = items.indexOfFirst { it is FlatChatItem.AssistantError && it.messageId == "a-fail" }
        val failStamp = items.indexOfFirst { it is FlatChatItem.AssistantTimestamp && it.messageId == "a-fail" }
        assertTrue(failErr in 0 until failStamp)
        val doneStamp = items.indexOfFirst { it is FlatChatItem.AssistantTimestamp && it.messageId == "a-done" }
        val doneUsage = items.indexOfFirst { it is FlatChatItem.AssistantUsage && it.messageId == "a-done" }
        assertTrue("the clock sits above the usage row", doneStamp in 0 until doneUsage)
        assertTrue(items.none { it is FlatChatItem.AssistantUsage && it.messageId == "a-stream" })
    }

    @Test
    fun `user text and attachment bubbles carry the message time, and it is not a second row`() {
        val textAt = sampleMs
        val fileAt = sampleMs + 3_000L
        val items = buildFlatChatItems(
            listOf(
                user("u-text", textAt, body = "what time is it?"),
                user("u-file", fileAt, body = "", attachments = listOf("photo.jpg", "notes.pdf")),
            ),
        )
        val bubbles = items.filterIsInstance<FlatChatItem.UserBubble>()
        assertEquals(listOf("u-text", "u-file"), bubbles.map { it.message.id })
        assertEquals(listOf(textAt, fileAt), bubbles.map { it.message.createdAtMs })
        assertEquals(listOf("photo.jpg", "notes.pdf"), bubbles[1].message.attachmentNames)
        assertTrue("the user clock is drawn by the bubble, not a flat row", items.none { it is FlatChatItem.AssistantTimestamp })
    }

    @Test
    fun `a missing clock and a system notice draw nothing, and the reply gap ignores the clock row`() {
        val quiet = reply("a0", 0L, body = "no clock")
        assertTrue(stamps(listOf(quiet)).isEmpty())
        val notice = ChatMessage(
            id = "sys",
            role = "system",
            content = "3 messages compacted",
            createdAtMs = sampleMs,
            toolBlocks = listOf(AssistantBlock(id = "info", kind = "info", content = "3 messages compacted")),
        )
        assertTrue(stamps(listOf(notice)).isEmpty())

        val reply = reply("a", sampleMs, body = "hello", withUsage = true)
        val items = buildFlatChatItems(listOf(user("u1", sampleMs - 10_000L), reply, user("u2", sampleMs + 10_000L)))
        assertTrue(items.any { it is FlatChatItem.AssistantTimestamp })
        val u2 = items.filterIsInstance<FlatChatItem.UserBubble>().first { it.message.id == "u2" }
        assertEquals(12.5f, u2.replyBlankDp)
        // The clock is its own row under the reply. Tuck still measures the
        // text, and the following user bubble is what ends the full list.
        val replyItems = buildFlatChatItems(listOf(user("u1", sampleMs - 10_000L), reply))
        val text = replyItems.last { it is FlatChatItem.AssistantMarkdownBlock || it is FlatChatItem.AssistantText }
        assertEquals(text, PreviewTuckRule.tailItem(replyItems) { false })
        assertTrue(replyItems.last() is FlatChatItem.AssistantUsage)
        val stamp = items.filterIsInstance<FlatChatItem.AssistantTimestamp>().single()
        assertEquals("a", stamp.growOwnerMessageId())
        assertEquals("time:a", stamp.key)
    }

    @Test
    fun `the bubble composables and the load path use the message clock`() {
        val time = ProductionSources.read("ui/chat/ChatMessageTime.kt")
        assertTrue(time.contains("val zone = ZoneId.systemDefault()"))
        assertTrue(time.contains("DateTimeFormatter.ofPattern(\"yyyy-MM-dd HH:mm:ss\", Locale.US)"))
        assertTrue(time.contains("color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = ChatMessageTime.TIMESTAMP_INK_ALPHA)"))
        assertTrue(ChatMessageTime.TIMESTAMP_INK_ALPHA in 0.5f..0.8f)
        assertTrue(time.contains("style = MaterialTheme.typography.labelSmall"))
        assertTrue(time.contains("maxLines = 1"))
        assertTrue(time.contains("softWrap = false"))
        assertTrue(time.contains("DisableSelection"))
        assertFalse(time.contains("sentTime"))
        val composable = time.substringAfter("internal fun ChatMessageTimestamp")
        assertFalse(composable.contains("clickable"))
        assertTrue(composable.contains("DisableSelection"))

        val userUi = ProductionSources.read("ui/chat/ChatUserMessageUI.kt")
            .substringAfter("internal fun UserMessageBubble(")
            .substringBefore("internal fun openUserProfileSettings")
        val userStamp = userUi.indexOf("ChatMessageTimestamp(epochMs = message.createdAtMs, alignEnd = true)")
        assertTrue(userStamp > 0)
        assertTrue(userUi.indexOf("Column(horizontalAlignment = Alignment.End)") in 0 until userStamp)
        assertTrue(userUi.indexOf("UserAttachmentList(") in 0 until userStamp)
        assertTrue(userUi.indexOf("detectTapGestures(") in 0 until userStamp)
        assertTrue(userUi.indexOf("Outside the bubble fill and outside the long-press target") in 0 until userStamp)
        assertTrue(userUi.contains(".padding(top = if (precededByUser) 9.dp else 2.dp),"))

        val legacy = ProductionSources.read("ui/chat/ChatAssistantMessageUI.kt")
            .substringAfter("internal fun AssistantMessageView(")
            .substringBefore("internal fun BoundsTrackedBlock(")
        val err = legacy.indexOf("InlineErrorBanner(")
        val stamp = legacy.indexOf("ChatMessageTimestamp(epochMs = message.createdAtMs, alignEnd = false)")
        val capsule = legacy.indexOf("UsageCapsule(message.tokenUsage, message.completedAt)")
        assertTrue(err in 0 until stamp && stamp < capsule)

        for (path in listOf("ui/chat/ChatScreen.kt", "ui/chat/HelperUi.kt")) {
            val src = ProductionSources.read(path)
            assertTrue(path, src.contains("UserMessageBubble("))
            assertTrue(path, src.contains("is FlatChatItem.AssistantTimestamp -> ChatMessageTimestamp("))
            assertTrue(path, src.contains("epochMs = item.createdAtMs"))
            assertTrue(path, src.contains("alignEnd = false"))
        }

        val flat = ProductionSources.read("ui/chat/ChatFlatItems.kt")
        val merge = flat.substringAfter("internal fun mergeStreamingOverlay(")
            .substringBefore("internal fun streamingOverlaySubset")
        assertTrue(merge.contains("m.copy("))
        assertFalse(merge.contains("createdAtMs"))
        assertTrue(flat.contains("it !is FlatChatItem.AssistantUsage && it !is FlatChatItem.AssistantTimestamp"))

        val vm = ProductionSources.read("ui/chat/ChatViewModel.kt")
        assertTrue(vm.contains("createdAtMs = if (entity.role == \"user\" || entity.role == \"assistant\") entity.createdAt else 0L"))
        assertTrue(vm.contains("createdAtMs = if (prev.createdAtMs > 0L) prev.createdAtMs else msg.createdAtMs"))
        assertTrue(vm.contains("createdAtMs = persistedUser.createdAt"))
        assertTrue(vm.contains("createdAtMs = userEntity.createdAt"))
        assertTrue(vm.contains("createdAtMs = drainedRow.createdAt"))
        assertTrue(vm.contains("createdAtMs = steerRow?.createdAt ?: System.currentTimeMillis()"))
        // [T-chat-message-timestamp] A bubble created before its row exists
        // must NOT be handed a local `now`: that clock would then disagree
        // with `messages.created_at` after a reload. The reply bubble takes
        // its clock from the row itself (persistAssistantTurn) — exactly the
        // value toChatMessages() reads back — and a queued prompt bubble gets
        // it when it is drained (drainedRow.createdAt).
        assertEquals(0, Regex("createdAtMs = System\\.currentTimeMillis\\(\\)").findAll(vm).count())
        val streamWrites = vm.substringAfter("private fun updateAssistantMessage(")
            .substringBefore("private fun buildTurnParts(")
        assertFalse(streamWrites.contains("createdAtMs"))
        val persist = vm.substringAfter("private suspend fun persistAssistantTurn(")
            .substringBefore("@Deprecated")
        assertTrue(persist.contains("m.copy(tokenUsage = stampedUsage ?: m.tokenUsage, completedAt = entity.createdAt)"))
        assertTrue("the reply bubble's clock is the row's own time",
            persist.contains("stamped.copy(createdAtMs = entity.createdAt)"))
        assertTrue("a later tool turn must not move an existing clock",
            persist.contains("if (stamped.createdAtMs > 0L) stamped"))
    }
}
