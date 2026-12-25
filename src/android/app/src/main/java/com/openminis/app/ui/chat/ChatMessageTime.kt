package com.openminis.app.ui.chat

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Local clock under a chat bubble: `yyyy-MM-dd HH:mm:ss` in a chosen zone.
 * Production passes [ZoneId.systemDefault]; tests pass a fixed zone.
 *
 * [MessageEntity.createdAt][com.openminis.app.data.db.MessageEntity.createdAt]
 * is epoch milliseconds. A value below [SECONDS_THRESHOLD] that is still a
 * plausible Unix time is treated as seconds so an older row is not drawn as
 * 1970. Zero, negative, and pre-2001 values draw nothing.
 */
object ChatMessageTime {
    private val FORMATTER: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.US)

    /** Quiet secondary ink, softer than the reply's own text on dark themes. */
    const val TIMESTAMP_INK_ALPHA: Float = 0.68f

    /**
     * Milliseconds since 1973-03-03. Anything smaller is not a millisecond
     * timestamp this app would have written (those are ~1.7e12 today).
     */
    const val SECONDS_THRESHOLD: Long = 100_000_000_000L

    /** 2001-09-09T01:46:40Z. Smaller positive values are epoch junk, not a send time. */
    const val MIN_SECONDS: Long = 1_000_000_000L

    /** Epoch millis to format, or null when [raw] must not be shown. */
    fun displayEpochMillis(raw: Long): Long? {
        if (raw <= 0L) return null
        if (raw >= SECONDS_THRESHOLD) return raw
        if (raw < MIN_SECONDS) return null
        return raw * 1000L
    }

    fun format(epochMillis: Long, zone: ZoneId = ZoneId.systemDefault()): String =
        FORMATTER.format(Instant.ofEpochMilli(epochMillis).atZone(zone))

    /** [format] after [displayEpochMillis], or null when the row should stay blank. */
    fun formatRaw(raw: Long, zone: ZoneId = ZoneId.systemDefault()): String? {
        val millis = displayEpochMillis(raw) ?: return null
        return format(millis, zone)
    }
}

/**
 * One quiet line under a bubble, outside the bubble fill. [alignEnd] follows
 * a user bubble (the parent column is end-aligned); assistant rows are
 * start-aligned in the list and pass false. Not selectable and not clickable,
 * so it does not take the copy menu or the usage-capsule tap.
 */
@Composable
internal fun ChatMessageTimestamp(epochMs: Long, alignEnd: Boolean) {
    val zone = ZoneId.systemDefault()
    val label = remember(epochMs, zone.id) { ChatMessageTime.formatRaw(epochMs, zone) } ?: return
    DisableSelection {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Normal),
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = ChatMessageTime.TIMESTAMP_INK_ALPHA),
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Visible,
            modifier = Modifier.padding(
                top = if (alignEnd) 4.dp else 2.dp,
                end = if (alignEnd) 2.dp else 0.dp,
            ),
        )
    }
}
