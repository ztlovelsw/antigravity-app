package com.antigravity.remote.ui.components

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.antigravity.remote.service.ActiveSessionIslandService
import com.antigravity.remote.ui.MainUiState
import com.antigravity.remote.ui.theme.GeminiAmber
import com.antigravity.remote.ui.theme.GeminiBlue
import com.antigravity.remote.ui.theme.GeminiIndigo
import com.antigravity.remote.ui.theme.GeminiTeal
import kotlinx.coroutines.delay
import java.time.Instant
import java.util.Locale
import java.util.UUID

enum class IslandNoticeTone {
    INFO,
    SUCCESS,
    MODEL,
    SYNC,
    WARNING,
    ERROR,
}

data class IslandNotice(
    val id: String = UUID.randomUUID().toString(),
    val title: String,
    val subtitle: String = "",
    val chipText: String = "",
    val tone: IslandNoticeTone = IslandNoticeTone.INFO,
    val durationMs: Long = 2800L,
) {
    fun toSystemAccentColor(): Int = when (tone) {
        IslandNoticeTone.SUCCESS -> ActiveSessionIslandService.COLOR_GREEN
        IslandNoticeTone.MODEL -> ActiveSessionIslandService.COLOR_INDIGO
        IslandNoticeTone.SYNC -> ActiveSessionIslandService.COLOR_TEAL
        IslandNoticeTone.WARNING -> ActiveSessionIslandService.COLOR_AMBER
        IslandNoticeTone.ERROR -> ActiveSessionIslandService.COLOR_RED
        IslandNoticeTone.INFO -> ActiveSessionIslandService.COLOR_BLUE
    }
}

data class ActiveIslandSession(
    val key: String,
    val runId: String?,
    val conversationId: String?,
    val title: String,
    val statusText: String,
    val chipText: String,
    val workspace: String,
    val startedAtMs: Long,
    val progress: Int,
    val isLocal: Boolean,
)

private fun phaseToProgress(phase: String): Int = when (phase) {
    "starting" -> 18
    "thinking" -> 42
    "tool" -> 68
    "responding" -> 86
    else -> 32
}

private fun phaseToChip(phase: String): String = when (phase) {
    "thinking" -> "思考中"
    "tool" -> "执行工具"
    "responding" -> "生成中"
    else -> "运行中"
}

private fun parseIslandTimestampMs(raw: String): Long {
    val trimmed = raw.trim()
    if (trimmed.isBlank()) return 0L
    val normalized = trimmed.replace(' ', 'T')
    return runCatching {
        java.time.OffsetDateTime.parse(normalized).toInstant().toEpochMilli()
    }.getOrElse {
        runCatching { Instant.parse(normalized).toEpochMilli() }.getOrDefault(0L)
    }
}

fun collectActiveIslandSessions(state: MainUiState): List<ActiveIslandSession> {
    val result = mutableListOf<ActiveIslandSession>()
    val seenRunIds = mutableSetOf<String>()
    val seenConvIds = mutableSetOf<String>()

    // 1. Current local active streaming run
    state.activeRunId?.let { runId ->
        seenRunIds.add(runId)
        state.currentConversationId?.let { seenConvIds.add(it) }
        val statusText = when (state.activeRunPhase) {
            "thinking" -> "深度思考中"
            "tool" -> state.activeRunLastTool?.let { "调用 $it" } ?: "执行工具中"
            "responding" -> "正在生成回复"
            else -> "运行中"
        }
        result.add(
            ActiveIslandSession(
                key = "run-$runId",
                runId = runId,
                conversationId = state.currentConversationId,
                title = state.currentConversationTitle.ifBlank { "活跃会话" },
                statusText = statusText,
                chipText = phaseToChip(state.activeRunPhase),
                workspace = shortWorkspaceName(state.selectedWorkspace),
                startedAtMs = state.activeRunStartedAtMs ?: System.currentTimeMillis(),
                progress = phaseToProgress(state.activeRunPhase),
                isLocal = true,
            ),
        )
    }

    // 2. Other active runs reported by PC Bridge
    for (run in state.activeRuns) {
        if (run.runId in seenRunIds) continue
        seenRunIds.add(run.runId)
        run.conversationId?.let { seenConvIds.add(it) }
        val startedMs = parseIslandTimestampMs(run.startedAt)
        val statusText = when (run.phase) {
            "thinking" -> "深度思考中"
            "tool" -> run.lastTool?.let { "调用 $it" } ?: "执行工具中"
            "responding" -> "正在生成回复"
            else -> "电脑端运行中"
        }
        result.add(
            ActiveIslandSession(
                key = "pcrun-${run.runId}",
                runId = run.runId,
                conversationId = run.conversationId,
                title = run.title.ifBlank { "电脑端任务" },
                statusText = statusText,
                chipText = phaseToChip(run.phase),
                workspace = shortWorkspaceName(run.workspace),
                startedAtMs = startedMs,
                progress = phaseToProgress(run.phase),
                isLocal = false,
            ),
        )
    }

    // 3. Any PC conversations currently marked notFullyIdle (excluding explicitly IDLE rows)
    for (conv in state.conversations) {
        if (!conv.notFullyIdle || conv.status.equals("CASCADE_RUN_STATUS_IDLE", ignoreCase = true)) continue
        if (conv.id in seenConvIds) continue
        seenConvIds.add(conv.id)
        result.add(
            ActiveIslandSession(
                key = "conv-${conv.id}",
                runId = null,
                conversationId = conv.id,
                title = conv.displayTitle,
                statusText = "电脑端进行中",
                chipText = "进行中",
                workspace = shortWorkspaceName(conv.workspaces.firstOrNull().orEmpty()),
                startedAtMs = parseIslandTimestampMs(conv.lastModifiedTime),
                progress = 55,
                isLocal = false,
            ),
        )
    }

    return result
}

private fun formatElapsedMmSs(startedAtMs: Long, nowMs: Long): String {
    val secs = ((nowMs - startedAtMs) / 1000L).coerceAtLeast(0L)
    val m = secs / 60L
    val s = secs % 60L
    return String.format(Locale.US, "%02d:%02d", m, s)
}

private data class NoticeVisual(
    val icon: ImageVector,
    val primaryColor: Color,
    val secondaryColor: Color,
    val chipBg: Color,
)

private fun visualForTone(tone: IslandNoticeTone): NoticeVisual = when (tone) {
    IslandNoticeTone.MODEL -> NoticeVisual(
        icon = Icons.Rounded.AutoAwesome,
        primaryColor = Color(0xFF7B8BFF),
        secondaryColor = Color(0xFF38BDF8),
        chipBg = Color(0xFF5E60CE).copy(alpha = 0.28f),
    )
    IslandNoticeTone.SUCCESS -> NoticeVisual(
        icon = Icons.Rounded.CheckCircle,
        primaryColor = Color(0xFF6DD58C),
        secondaryColor = Color(0xFF2DD4BF),
        chipBg = Color(0xFF1EA362).copy(alpha = 0.28f),
    )
    IslandNoticeTone.SYNC -> NoticeVisual(
        icon = Icons.Rounded.Sync,
        primaryColor = Color(0xFF67E8F9),
        secondaryColor = GeminiBlue,
        chipBg = Color(0xFF00ACC1).copy(alpha = 0.28f),
    )
    IslandNoticeTone.WARNING -> NoticeVisual(
        icon = Icons.Rounded.WarningAmber,
        primaryColor = Color(0xFFFBBF24),
        secondaryColor = GeminiAmber,
        chipBg = Color(0xFFEF6C00).copy(alpha = 0.28f),
    )
    IslandNoticeTone.ERROR -> NoticeVisual(
        icon = Icons.Rounded.ErrorOutline,
        primaryColor = Color(0xFFF87171),
        secondaryColor = Color(0xFFFB7185),
        chipBg = Color(0xFFD93025).copy(alpha = 0.28f),
    )
    IslandNoticeTone.INFO -> NoticeVisual(
        icon = Icons.Rounded.NotificationsActive,
        primaryColor = Color(0xFF93C5FD),
        secondaryColor = GeminiIndigo,
        chipBg = GeminiBlue.copy(alpha = 0.28f),
    )
}

/**
 * Unified Dynamic Island (灵动岛) floating capsule near the status bar.
 *
 * Smoothly morphs between:
 * 1. Transient feedback notices (model switches, sync completions, settings updates, errors — replacing Snackbars)
 * 2. Active session live tracker (compact pill & expandable multi-session control card)
 */
@Composable
fun DynamicIslandOverlay(
    enabled: Boolean,
    sessions: List<ActiveIslandSession>,
    notice: IslandNotice?,
    onDismissNotice: () -> Unit,
    onOpenSession: (String?) -> Unit,
    onAbortRun: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    var expanded by remember { mutableStateOf(false) }
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }

    val showSessions = enabled && sessions.isNotEmpty()
    val visible = notice != null || showSessions

    LaunchedEffect(showSessions, notice?.id) {
        if (!showSessions || notice != null) {
            expanded = false
        }
        if (showSessions) {
            while (true) {
                nowMs = System.currentTimeMillis()
                delay(1000L)
            }
        }
    }

    val pulse = rememberInfiniteTransition(label = "islandPulse")
    val glowAlpha by pulse.animateFloat(
        initialValue = 0.45f,
        targetValue = 0.95f,
        animationSpec = infiniteRepeatable(
            animation = tween(1500, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "islandGlow",
    )

    val borderColors = remember(notice?.tone, glowAlpha) {
        if (notice != null) {
            val v = visualForTone(notice.tone)
            listOf(
                v.primaryColor.copy(alpha = 0.92f),
                v.secondaryColor.copy(alpha = 0.92f),
            )
        } else {
            listOf(
                GeminiBlue.copy(alpha = glowAlpha),
                GeminiIndigo.copy(alpha = glowAlpha),
                GeminiTeal.copy(alpha = glowAlpha),
            )
        }
    }

    AnimatedVisibility(
        visible = visible,
        enter = slideInVertically { -it } + scaleIn(initialScale = 0.86f) + fadeIn(tween(200)),
        exit = slideOutVertically { -it } + scaleOut(targetScale = 0.86f) + fadeOut(tween(180)),
        modifier = modifier
            .statusBarsPadding()
            .padding(top = 6.dp, start = 16.dp, end = 16.dp),
    ) {
        val isExpandedSessions = notice == null && expanded && showSessions
        val islandShape = RoundedCornerShape(if (isExpandedSessions) 28.dp else 999.dp)

        Surface(
            shape = islandShape,
            color = Color(0xFF0E1016),
            contentColor = Color.White,
            modifier = Modifier
                .shadow(
                    elevation = if (isExpandedSessions) 18.dp else 12.dp,
                    shape = islandShape,
                    ambientColor = borderColors.first().copy(alpha = 0.42f),
                    spotColor = borderColors.last().copy(alpha = 0.48f),
                )
                .border(
                    width = 1.15.dp,
                    brush = Brush.horizontalGradient(colors = borderColors),
                    shape = islandShape,
                )
                .animateContentSize(
                    animationSpec = spring(
                        dampingRatio = Spring.DampingRatioLowBouncy,
                        stiffness = Spring.StiffnessMediumLow,
                    ),
                )
                .then(
                    if (isExpandedSessions) Modifier.fillMaxWidth()
                    else Modifier.widthIn(min = 200.dp, max = 336.dp),
                ),
        ) {
            AnimatedContent(
                targetState = notice?.id ?: if (isExpandedSessions) "expanded" else "compact",
                transitionSpec = {
                    (fadeIn(tween(180)) + scaleIn(initialScale = 0.95f, animationSpec = tween(180))) togetherWith
                        fadeOut(tween(130))
                },
                label = "islandMode",
            ) { targetMode ->
                if (targetMode != "expanded" && targetMode != "compact" && notice != null) {
                    NoticeIslandContent(
                        notice = notice,
                        onDismiss = onDismissNotice,
                    )
                } else if (showSessions) {
                    val primary = sessions.firstOrNull()
                    if (primary != null) {
                        if (targetMode != "expanded") {
                            CompactSessionIslandContent(
                                primary = primary,
                                totalCount = sessions.size,
                                nowMs = nowMs,
                                onExpand = { expanded = true },
                            )
                        } else {
                            ExpandedSessionIslandContent(
                                sessions = sessions,
                                nowMs = nowMs,
                                onCollapse = { expanded = false },
                                onOpenSession = { cid ->
                                    expanded = false
                                    onOpenSession(cid)
                                },
                                onAbortRun = onAbortRun,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun NoticeIslandContent(
    notice: IslandNotice,
    onDismiss: () -> Unit,
) {
    val visual = remember(notice.tone) { visualForTone(notice.tone) }
    val progress = remember(notice.id) { Animatable(1f) }

    LaunchedEffect(notice.id) {
        progress.snapTo(1f)
        progress.animateTo(
            targetValue = 0f,
            animationSpec = tween(durationMillis = notice.durationMs.toInt(), easing = LinearEasing),
        )
    }

    Column(
        modifier = Modifier
            .clickable(onClick = onDismiss)
            .padding(horizontal = 14.dp, vertical = 9.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .clip(CircleShape)
                    .background(visual.chipBg),
                contentAlignment = Alignment.Center,
            ) {
                if (notice.tone == IslandNoticeTone.MODEL) {
                    AntigravitySparkle(size = 16.dp, animated = true)
                } else {
                    Icon(
                        imageVector = visual.icon,
                        contentDescription = null,
                        tint = visual.primaryColor,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }

            Column(modifier = Modifier.weight(1f, fill = false)) {
                Text(
                    text = notice.title,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (notice.subtitle.isNotBlank()) {
                    Text(
                        text = notice.subtitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = visual.primaryColor.copy(alpha = 0.92f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            if (notice.chipText.isNotBlank()) {
                Surface(
                    shape = CircleShape,
                    color = visual.chipBg,
                ) {
                    Text(
                        text = notice.chipText,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = visual.primaryColor,
                        maxLines = 1,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                }
            }
        }

        Spacer(Modifier.height(6.dp))

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(2.dp)
                .clip(CircleShape)
                .background(Color.White.copy(alpha = 0.10f)),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(progress.value.coerceIn(0f, 1f))
                    .fillMaxHeight()
                    .clip(CircleShape)
                    .background(
                        Brush.horizontalGradient(
                            colors = listOf(visual.primaryColor, visual.secondaryColor),
                        ),
                    ),
            )
        }
    }
}

@Composable
private fun CompactSessionIslandContent(
    primary: ActiveIslandSession,
    totalCount: Int,
    nowMs: Long,
    onExpand: () -> Unit,
) {
    Row(
        modifier = Modifier
            .clickable(onClick = onExpand)
            .padding(horizontal = 14.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        AntigravitySparkle(size = 18.dp, animated = true)
        Column(modifier = Modifier.weight(1f, fill = false)) {
            Text(
                text = primary.title,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = Color.White,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = primary.statusText,
                style = MaterialTheme.typography.labelSmall,
                color = Color(0xFFA8C7FA),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (primary.runId != null && primary.startedAtMs > 0L) {
            Text(
                text = formatElapsedMmSs(primary.startedAtMs, nowMs),
                style = MaterialTheme.typography.labelSmall,
                color = Color(0xFF8BE2A8),
                fontWeight = FontWeight.Bold,
            )
        }
        if (totalCount > 1) {
            Box(
                modifier = Modifier
                    .size(20.dp)
                    .clip(CircleShape)
                    .background(GeminiIndigo),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = totalCount.toString(),
                    style = MaterialTheme.typography.labelSmall,
                    color = Color.White,
                    fontWeight = FontWeight.Bold,
                )
            }
        }
    }
}

@Composable
private fun ExpandedSessionIslandContent(
    sessions: List<ActiveIslandSession>,
    nowMs: Long,
    onCollapse: () -> Unit,
    onOpenSession: (String?) -> Unit,
    onAbortRun: (String) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AntigravitySparkle(size = 20.dp, animated = true)
            Spacer(Modifier.width(8.dp))
            Text(
                text = "活跃会话 (${sessions.size})",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                color = Color.White,
                modifier = Modifier.weight(1f),
            )
            IconButton(
                onClick = onCollapse,
                modifier = Modifier.size(30.dp),
            ) {
                Icon(
                    Icons.Rounded.ExpandLess,
                    contentDescription = "收起灵动岛",
                    tint = Color(0xFFBDC3D0),
                    modifier = Modifier.size(20.dp),
                )
            }
        }

        sessions.forEach { sess ->
            Surface(
                onClick = { onOpenSession(sess.conversationId) },
                shape = RoundedCornerShape(18.dp),
                color = Color.White.copy(alpha = 0.08f),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(if (sess.isLocal) Color(0xFF6DD58C) else Color(0xFF7FCFFF)),
                    )
                    Spacer(Modifier.width(10.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = sess.title,
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = Color.White,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = "${sess.statusText}  ${sess.workspace}",
                            style = MaterialTheme.typography.labelSmall,
                            color = Color(0xFFB4BCD0),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (sess.runId != null) {
                        if (sess.startedAtMs > 0L) {
                            Text(
                                text = formatElapsedMmSs(sess.startedAtMs, nowMs),
                                style = MaterialTheme.typography.labelSmall,
                                color = Color(0xFF8BE2A8),
                                fontWeight = FontWeight.Bold,
                            )
                            Spacer(Modifier.width(6.dp))
                        }
                        IconButton(
                            onClick = { onAbortRun(sess.runId) },
                            modifier = Modifier.size(30.dp),
                        ) {
                            Icon(
                                Icons.Rounded.StopCircle,
                                contentDescription = "停止任务",
                                tint = Color(0xFFF28B82),
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    } else {
                        Icon(
                            Icons.Rounded.ChevronRight,
                            contentDescription = "打开会话",
                            tint = Color(0xFFB4BCD0),
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
        }
    }
}
