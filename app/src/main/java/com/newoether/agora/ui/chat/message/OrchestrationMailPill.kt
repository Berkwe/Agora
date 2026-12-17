package com.newoether.agora.ui.chat.message

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Forum
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

internal data class ParsedOrchestrationEnvelope(
    val badge: String,
    val summary: String,
    val body: String,
    val priority: String? = null,
    val compactInline: Boolean = false,
)

private val ORCH_MAIL_HEADER = Regex("""^\[ORCH_MAIL\s+([^\]]+)\]\s*(.*)$""", RegexOption.DOT_MATCHES_ALL)
private val ORCH_EVENT_HEADER = Regex("""^\[ORCH_EVENT\s+([^\]]+)\]\s*(.*)$""", RegexOption.DOT_MATCHES_ALL)
private val MCP_EVENT_HEADER = Regex("""^\[MCP Resource Event\]\s*(.*)$""", RegexOption.DOT_MATCHES_ALL)
private val KV_TOKEN = Regex("""(\w+)=([^\s\]]+)""")

internal fun parseOrchestrationEnvelope(raw: String): ParsedOrchestrationEnvelope? {
    val trimmed = raw.trim()
    val mailMatch = ORCH_MAIL_HEADER.matchEntire(trimmed)
    if (mailMatch != null) {
        val attrs = KV_TOKEN.findAll(mailMatch.groupValues[1])
            .associate { it.groupValues[1] to it.groupValues[2] }
        val kind = attrs["kind"]?.uppercase() ?: "MAIL"
        val priority = attrs["priority"]?.uppercase()?.takeUnless { it == "NORMAL" }
        val body = mailMatch.groupValues[2].trim()
        val firstLine = body.lineSequence().firstOrNull(String::isNotBlank)?.trim().orEmpty()
        return ParsedOrchestrationEnvelope(
            badge = kind,
            summary = firstLine.ifBlank { "Agent channel message" },
            body = body,
            priority = priority,
        )
    }
    val eventMatch = ORCH_EVENT_HEADER.matchEntire(trimmed)
    if (eventMatch != null) {
        val attrs = KV_TOKEN.findAll(eventMatch.groupValues[1])
            .associate { it.groupValues[1] to it.groupValues[2] }
        val type = attrs["type"]?.uppercase() ?: "EVENT"
        val body = eventMatch.groupValues[2].trim()
        val firstLine = body.lineSequence().firstOrNull(String::isNotBlank)?.trim().orEmpty()
        return ParsedOrchestrationEnvelope(
            badge = type,
            summary = firstLine.ifBlank { "Agent event wake" },
            body = body,
        )
    }
    val mcpMatch = MCP_EVENT_HEADER.matchEntire(trimmed)
    if (mcpMatch != null) {
        val body = mcpMatch.groupValues[1].trim()
        val lines = body.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val server = lines.firstOrNull { it.startsWith("Server:", ignoreCase = true) }
            ?.substringAfter(":")?.trim().orEmpty()
        val uri = lines.firstOrNull { it.startsWith("Resource URI:", ignoreCase = true) }
            ?.substringAfter(":")?.trim().orEmpty()
        val stateIdx = lines.indexOfFirst { it.startsWith("Current state:", ignoreCase = true) }
        val statePreview = if (stateIdx >= 0) {
            val inline = lines[stateIdx].substringAfter(":").trim()
            inline.ifBlank { lines.getOrNull(stateIdx + 1).orEmpty() }
        } else {
            ""
        }
        val summary = buildList {
            if (uri.isNotBlank()) add(uri) else if (server.isNotBlank()) add(server)
            if (statePreview.isNotBlank()) add(statePreview)
        }.joinToString(" · ").ifBlank { "Resource updated" }
        return ParsedOrchestrationEnvelope(
            badge = "MCP",
            summary = summary,
            body = body,
            compactInline = true,
        )
    }
    return null
}

/**
 * Compact, low-noise inter-agent channel & MCP resource notification card rendered inside the
 * chat timeline. Strips raw envelope headers from the collapsed view while keeping the full
 * payload readable on tap and preserving the verbatim message for the model API.
 */
@Composable
internal fun OrchestrationMailSummary(
    rawText: String,
    textColor: Color,
    messageKey: String,
) {
    val parsed = remember(rawText) {
        parseOrchestrationEnvelope(rawText) ?: ParsedOrchestrationEnvelope(
            badge = "CHANNEL",
            summary = rawText.lineSequence().firstOrNull(String::isNotBlank)?.trim().orEmpty()
                .ifBlank { "Agent channel" },
            body = rawText.trim(),
        )
    }
    var expanded by rememberSaveable(messageKey) { mutableStateOf(false) }

    Column(
        modifier = Modifier.clickable { expanded = !expanded },
        verticalArrangement = Arrangement.spacedBy(if (parsed.compactInline && !expanded) 0.dp else 6.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                imageVector = if (parsed.compactInline) Icons.Rounded.NotificationsActive else Icons.Rounded.Forum,
                contentDescription = null,
                tint = textColor.copy(alpha = 0.85f),
                modifier = Modifier.size(13.dp),
            )
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = textColor.copy(alpha = 0.14f),
            ) {
                Text(
                    text = parsed.badge,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = textColor,
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
                )
            }
            if (!parsed.priority.isNullOrBlank()) {
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.85f),
                ) {
                    Text(
                        text = parsed.priority,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
                    )
                }
            }
            if (parsed.compactInline) {
                Text(
                    text = parsed.summary,
                    style = MaterialTheme.typography.bodySmall,
                    color = textColor.copy(alpha = 0.92f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
            }
            Icon(
                imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                contentDescription = null,
                tint = textColor.copy(alpha = 0.7f),
                modifier = Modifier.size(15.dp),
            )
        }
        if (!parsed.compactInline) {
            Text(
                text = parsed.summary,
                style = MaterialTheme.typography.bodyMedium,
                color = textColor,
                maxLines = if (expanded) Int.MAX_VALUE else 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        AnimatedVisibility(visible = expanded && parsed.body.isNotBlank() && (parsed.compactInline || parsed.body != parsed.summary)) {
            Text(
                text = parsed.body,
                style = MaterialTheme.typography.bodySmall,
                color = textColor.copy(alpha = 0.85f),
            )
        }
    }
}
