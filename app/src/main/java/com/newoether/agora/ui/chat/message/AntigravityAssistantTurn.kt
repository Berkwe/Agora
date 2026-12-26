package com.newoether.agora.ui.chat.message

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.SubdirectoryArrowRight
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.newoether.agora.R
import com.newoether.agora.model.ChatMessage
import com.newoether.agora.model.MessageSegment
import com.newoether.agora.model.MessageSource
import com.newoether.agora.model.ToolExecutionStates

/** Enables Antigravity Mode's calm, collapsed-trace presentation inside the chat timeline. */
internal val LocalAntigravityMode = compositionLocalOf { false }

internal data class AntigravityTurnSummary(
    val toolCount: Int,
    val hasThoughts: Boolean,
    val activeToolName: String?,
    val isActivelyThinking: Boolean,
) {
    val hasActivity: Boolean get() = toolCount > 0 || hasThoughts
}

internal fun summarizeAntigravityTurn(
    segments: List<MessageSegment>,
    legacyThoughts: String?,
): AntigravityTurnSummary {
    val toolSegments = segments.filter { it.type == "tool" }
    val hasThoughts = !legacyThoughts.isNullOrBlank() ||
        segments.any { it.type == "thought" && !it.content.isNullOrBlank() }
    val runningTool = toolSegments.lastOrNull {
        it.toolState == ToolExecutionStates.RUNNING || it.toolState == ToolExecutionStates.CALLING
    }
    val lastNonEmpty = segments.lastOrNull {
        it.type == "tool" || !it.content.isNullOrBlank()
    }
    val isThinkingNow = runningTool == null && lastNonEmpty?.type == "thought"
    return AntigravityTurnSummary(
        toolCount = toolSegments.size,
        hasThoughts = hasThoughts,
        activeToolName = runningTool?.toolName?.takeIf(String::isNotBlank),
        isActivelyThinking = isThinkingNow,
    )
}

internal fun isAntigravityFoldableAgentMessage(message: ChatMessage): Boolean {
    val kind = message.source?.kind
    if (kind == MessageSource.Kind.ORCHESTRATION || kind == MessageSource.Kind.SUBAGENT) return true
    return parseOrchestrationEnvelope(message.text) != null
}

/**
 * Antigravity-style single-line collapsed activity pill shown above the model's final answer.
 * Keeps thinking and tool calls out of the main flow by default while staying 1 tap away.
 */
@Composable
internal fun AntigravityActivityPill(
    summary: AntigravityTurnSummary,
    isStreaming: Boolean,
    generationActive: Boolean,
    onInspectTrace: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (!summary.hasActivity) return
    val active = isStreaming && generationActive
    val label = buildString {
        if (active) {
            when {
                summary.activeToolName != null -> append(summary.activeToolName)
                summary.isActivelyThinking -> append(stringResource(R.string.antigravity_thinking))
                else -> append(stringResource(R.string.antigravity_working))
            }
            if (summary.toolCount > 0) {
                append(" · ")
                append(stringResource(R.string.antigravity_activity_summary, summary.toolCount))
            }
        } else {
            val parts = buildList {
                if (summary.toolCount > 0) {
                    add(stringResource(R.string.antigravity_activity_summary, summary.toolCount))
                }
                if (summary.hasThoughts) {
                    add(stringResource(R.string.antigravity_thought_included))
                }
            }
            append(parts.joinToString(" · "))
        }
    }

    Surface(
        shape = RoundedCornerShape(999.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.78f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)),
        modifier = modifier
            .padding(bottom = 8.dp)
            .clip(RoundedCornerShape(999.dp))
            .clickable(onClick = onInspectTrace)
            .testTag("antigravity-activity-pill"),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 11.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(modifier = Modifier.size(14.dp), contentAlignment = Alignment.Center) {
                if (active) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(12.dp),
                        strokeWidth = 1.6.dp,
                        color = MaterialTheme.colorScheme.primary,
                    )
                } else {
                    Icon(
                        imageVector = if (summary.toolCount > 0) Icons.Rounded.CheckCircle else Icons.Rounded.AutoAwesome,
                        contentDescription = null,
                        modifier = Modifier.size(13.dp),
                        tint = if (summary.toolCount > 0) Color(0xFF2E7D32) else MaterialTheme.colorScheme.primary,
                    )
                }
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Icon(
                imageVector = Icons.Rounded.ChevronRight,
                contentDescription = stringResource(R.string.antigravity_inspect_trace),
                modifier = Modifier.size(14.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
            )
        }
    }
}

/**
 * Whisper-quiet collapsible event chip replacing noisy right-aligned user bubbles for internal
 * inter-agent mail (`[ORCH_MAIL]`), subagent completions, and MCP resource events in Antigravity Mode.
 */
@Composable
internal fun AntigravityFoldedAgentEvent(
    message: ChatMessage,
    modifier: Modifier = Modifier,
) {
    val parsed = remember(message.text) { parseOrchestrationEnvelope(message.text) }
    var expanded by rememberSaveable(message.id) { mutableStateOf(false) }
    val summaryText = parsed?.summary
        ?: message.text.lineSequence().firstOrNull(String::isNotBlank)?.trim().orEmpty()
            .ifBlank { stringResource(R.string.antigravity_agent_update) }
    val badgeText = parsed?.badge ?: stringResource(R.string.antigravity_agent_update)

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = AssistantMessageHorizontalInset, vertical = 2.dp)
            .testTag("antigravity-folded-agent-event"),
    ) {
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow.copy(alpha = 0.7f),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.28f)),
            modifier = Modifier
                .clip(RoundedCornerShape(12.dp))
                .clickable { expanded = !expanded },
        ) {
            Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.SubdirectoryArrowRight,
                        contentDescription = null,
                        modifier = Modifier.size(13.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f),
                    )
                    Text(
                        text = badgeText,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        text = summaryText,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    Icon(
                        imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                        contentDescription = null,
                        modifier = Modifier.size(14.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                    )
                }
                AnimatedVisibility(
                    visible = expanded,
                    enter = fadeIn() + expandVertically(),
                    exit = fadeOut() + shrinkVertically(),
                ) {
                    Text(
                        text = parsed?.body?.ifBlank { message.text } ?: message.text,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                }
            }
        }
    }
}
