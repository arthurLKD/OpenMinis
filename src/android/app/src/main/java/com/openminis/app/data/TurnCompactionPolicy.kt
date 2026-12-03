package com.openminis.app.data

import com.openminis.app.data.model.AgentContentPart
import com.openminis.app.data.model.LLMMessage

/**
 * Pure-logic helpers for round-based auto-compaction.
 *
 * Designed to prevent long conversations (and tool-heavy agent runs) from
 * crossing upstream provider hard round limits (e.g. 100 rounds) while leaving
 * token-based [ContextPolicy] checks intact as a fallback safety net.
 *
 * Counts are always measured on the **outbound** history (what is actually sent
 * to the upstream model after compaction markers and warm-up trimming), rather
 * than raw `agentHistory` length.
 */
object TurnCompactionPolicy {

    data class OutboundRoundStats(
        val realUserTurns: Int,
        val assistantTurns: Int,
    ) {
        /**
         * Conservative upper bound of rounds visible to an upstream proxy:
         * counts whichever is higher between real user prompts and assistant
         * turns (including tool-call iterations).
         */
        val modelRounds: Int
            get() = maxOf(realUserTurns, assistantTurns)
    }

    fun countOutboundRounds(
        outbound: List<LLMMessage>,
        isRealUserText: (LLMMessage) -> Boolean,
    ): OutboundRoundStats {
        var realUsers = 0
        var assistants = 0
        for (msg in outbound) {
            if (msg.role == LLMMessage.Role.ASSISTANT) {
                assistants++
            } else if (isRealUserText(msg)) {
                realUsers++
            }
        }
        return OutboundRoundStats(realUserTurns = realUsers, assistantTurns = assistants)
    }

    fun shouldCompact(
        outbound: List<LLMMessage>,
        threshold: Int?,
        manualCompactAllowed: Boolean,
        canCompactNewHistory: Boolean,
        isRealUserText: (LLMMessage) -> Boolean,
    ): Boolean {
        if (threshold == null || threshold <= 0) return false
        if (!manualCompactAllowed || !canCompactNewHistory) return false
        return countOutboundRounds(outbound, isRealUserText).modelRounds >= threshold
    }

    /**
     * Keep post-compaction outbound rounds strictly below [maxOutboundRounds].
     *
     * Normally [warmUp] holds at most `COMPACT_KEEP_RECENT_USER_TURNS` (3)
     * user turns, which is already far below typical round limits (e.g. 95).
     * However, if those warm-up turns contained a long chain of tool calls (or
     * if the user set a very small round threshold), keeping them verbatim
     * would leave the compacted request still at or above [maxOutboundRounds].
     *
     * Drops oldest turn blocks from [warmUp] at user-turn boundaries (never
     * splitting a tool_use / tool_result pair). If a single remaining warm-up
     * turn still exceeds the budget on its own (e.g. an in-loop compaction mid
     * 95-tool-call turn), falls back to keeping only the pinned user prompt
     * without its old tool chain (or empty if even that hits the limit).
     */
    fun trimWarmUpForRoundLimit(
        warmUp: List<LLMMessage>,
        postAnchor: List<LLMMessage>,
        maxOutboundRounds: Int?,
        isRealUserText: (LLMMessage) -> Boolean,
    ): List<LLMMessage> {
        if (maxOutboundRounds == null || maxOutboundRounds <= 0 || warmUp.isEmpty()) {
            return warmUp
        }
        if (countOutboundRounds(warmUp + postAnchor, isRealUserText).modelRounds < maxOutboundRounds) {
            return warmUp
        }

        var kept = warmUp
        while (kept.isNotEmpty() &&
            countOutboundRounds(kept + postAnchor, isRealUserText).modelRounds >= maxOutboundRounds
        ) {
            val nextTurnIdx = (1 until kept.size).firstOrNull { idx ->
                val m = kept[idx]
                m.role == LLMMessage.Role.USER && m.contentParts.none { it is AgentContentPart.ToolResult }
            }
            if (nextTurnIdx != null) {
                kept = kept.subList(nextTurnIdx, kept.size)
            } else {
                // Only one user turn block left in warmUp, and it still pushes
                // outbound >= maxOutboundRounds (e.g. many assistant tool rounds).
                val postHasRealUser = postAnchor.any(isRealUserText)
                val pinnedRequest = if (!postHasRealUser) kept.firstOrNull(isRealUserText) else null
                kept = if (pinnedRequest != null &&
                    countOutboundRounds(listOf(pinnedRequest) + postAnchor, isRealUserText).modelRounds < maxOutboundRounds
                ) {
                    listOf(pinnedRequest)
                } else {
                    emptyList()
                }
                break
            }
        }
        return kept
    }
}
