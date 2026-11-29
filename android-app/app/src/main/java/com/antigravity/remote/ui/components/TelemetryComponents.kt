package com.antigravity.remote.ui.components

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.antigravity.remote.data.ContextUsageSummary
import com.antigravity.remote.data.QuotaBucketItem
import com.antigravity.remote.data.QuotaSummary
import com.antigravity.remote.ui.theme.*
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

fun formatCompactTokens(tokens: Int): String {
    return when {
        tokens >= 1_000_000 -> String.format(Locale.US, "%.2fM", tokens / 1_000_000.0)
        tokens >= 1_000 -> String.format(Locale.US, "%.1fK", tokens / 1_000.0)
        else -> tokens.toString()
    }
}

fun formatResetCountdown(resetTimeMs: Long?, nowMs: Long, remainingPercent: Double = 100.0): String {
    if (resetTimeMs == null) {
        return if (remainingPercent >= 99.95) "已满额 · 使用后开始计时" else "等待同步重置时间"
    }
    val diff = resetTimeMs - nowMs
    val fmt = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
    val wall = fmt.format(Date(resetTimeMs))
    if (diff <= 0L) return "已到达重置时间 ($wall)"
    val totalMinutes = diff / 60_000L
    val days = totalMinutes / (60 * 24)
    val hours = (totalMinutes % (60 * 24)) / 60
    val mins = totalMinutes % 60
    val rel = when {
        days > 0 -> "${days}天 ${hours}小时后重置"
        hours > 0 -> "${hours}小时 ${mins}分钟后重置"
        else -> "${mins.coerceAtLeast(1)}分钟后重置"
    }
    return "$rel ($wall)"
}

@Composable
fun ContextUsageIconButton(
    contextUsage: ContextUsageSummary?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val available = contextUsage?.available == true
    val percent = if (available) contextUsage.usedPercent.toFloat().coerceIn(0f, 100f) else 0f
    val ringColor = when {
        !available -> MaterialTheme.colorScheme.onSurfaceVariant
        percent >= 85f -> MaterialTheme.colorScheme.error
        percent >= 65f -> GeminiAmber
        else -> MaterialTheme.colorScheme.primary
    }
    val accessibilityLabel = if (available) {
        "上下文占用 ${percent.toInt()}%"
    } else {
        "暂无上下文统计"
    }

    IconButton(
        onClick = onClick,
        modifier = modifier
            .size(34.dp)
            .semantics { contentDescription = accessibilityLabel },
    ) {
        Box(contentAlignment = Alignment.Center) {
            ContextRing(
                fraction = percent / 100f,
                color = ringColor,
                size = 20.dp,
                strokeWidth = 2.2.dp,
                emptyTrackAlpha = 0.36f,
            )
            if (available && percent >= 1f) {
                Text(
                    text = percent.toInt().coerceAtMost(99).toString(),
                    fontSize = 7.sp,
                    lineHeight = 7.sp,
                    fontWeight = FontWeight.Bold,
                    color = ringColor,
                    maxLines = 1,
                )
            } else {
                Box(
                    modifier = Modifier
                        .size(4.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f)),
                )
            }
        }
    }
}

@Composable
fun ContextUsageChip(
    contextUsage: ContextUsageSummary?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val percent = if (contextUsage?.available == true) contextUsage.usedPercent.toFloat().coerceIn(0f, 100f) else 0f
    val ringColor = when {
        percent >= 85f -> MaterialTheme.colorScheme.error
        percent >= 65f -> GeminiAmber
        else -> MaterialTheme.colorScheme.primary
    }

    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = AppSurfaces.chatCardContainer(),
        modifier = modifier,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
        ) {
            ContextRing(
                fraction = percent / 100f,
                color = ringColor,
                size = 16.dp,
                strokeWidth = 2.4.dp,
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = if (contextUsage?.available == true) {
                    "上下文 ${String.format(Locale.US, "%.0f%%", percent)}"
                } else {
                    "上下文 0%"
                },
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurface,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
            )
        }
    }
}

@Composable
fun ContextRing(
    fraction: Float,
    color: Color,
    size: Dp,
    strokeWidth: Dp,
    emptyTrackAlpha: Float = 0.32f,
) {
    val animated by animateFloatAsState(
        targetValue = fraction.coerceIn(0f, 1f),
        animationSpec = tween(450),
        label = "ctxRing",
    )
    val trackColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = emptyTrackAlpha)
    Canvas(modifier = Modifier.size(size)) {
        val stroke = Stroke(width = strokeWidth.toPx(), cap = StrokeCap.Round)
        drawArc(
            color = trackColor,
            startAngle = -90f,
            sweepAngle = 360f,
            useCenter = false,
            style = stroke,
        )
        if (animated > 0f) {
            drawArc(
                color = color,
                startAngle = -90f,
                sweepAngle = 360f * animated,
                useCenter = false,
                style = stroke,
            )
        }
    }
}

@Composable
fun SpinningRefreshIcon(
    isRefreshing: Boolean,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    tint: Color = LocalContentColor.current,
) {
    val angle = if (isRefreshing) {
        val transition = rememberInfiniteTransition(label = "refreshSpin")
        val anim by transition.animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 750, easing = LinearEasing),
                repeatMode = RepeatMode.Restart,
            ),
            label = "refreshAngle",
        )
        anim
    } else {
        0f
    }

    Icon(
        imageVector = Icons.Rounded.Refresh,
        contentDescription = contentDescription,
        tint = tint,
        modifier = modifier.rotate(angle),
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ContextUsageDetailSheet(
    contextUsage: ContextUsageSummary?,
    isRefreshing: Boolean = false,
    onRefresh: () -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "上下文窗口占用",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                    if (!contextUsage?.modelName.isNullOrBlank()) {
                        Text(
                            text = contextUsage?.modelName.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                IconButton(onClick = onRefresh, enabled = !isRefreshing) {
                    SpinningRefreshIcon(
                        isRefreshing = isRefreshing,
                        contentDescription = "刷新上下文占用",
                    )
                }
            }

            if (contextUsage == null || !contextUsage.available) {
                EmptyStateView(
                    icon = Icons.Rounded.DataUsage,
                    title = "暂无上下文统计",
                    subtitle = "发送消息或打开已有对话后，这里将实时展示当前会话的上下文窗口占用与组成",
                )
            } else {
                val pct = contextUsage.usedPercent.toFloat().coerceIn(0f, 100f)
                val ringColor = when {
                    pct >= 85f -> MaterialTheme.colorScheme.error
                    pct >= 65f -> GeminiAmber
                    else -> MaterialTheme.colorScheme.primary
                }

                // Hero gauge card
                Surface(
                    shape = RoundedCornerShape(24.dp),
                    color = AppSurfaces.sheetCardContainer(),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(18.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            ContextRing(
                                fraction = pct / 100f,
                                color = ringColor,
                                size = 72.dp,
                                strokeWidth = 7.dp,
                            )
                            Text(
                                text = "${String.format(Locale.US, "%.1f", pct)}%",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.Bold,
                                color = ringColor,
                            )
                        }
                        Spacer(Modifier.width(16.dp))
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                text = "${formatCompactTokens(contextUsage.usedTokens)} / ${formatCompactTokens(contextUsage.maxTokens)} tokens",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                            )
                            Text(
                                text = "剩余可用空间 ${formatCompactTokens(contextUsage.freeTokens)} tokens",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (contextUsage.compactions > 0) {
                                Surface(
                                    shape = CircleShape,
                                    color = MaterialTheme.colorScheme.secondaryContainer,
                                ) {
                                    Text(
                                        text = "已自动压缩上下文 ${contextUsage.compactions} 次",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                    )
                                }
                            }
                        }
                    }
                }

                // Stacked proportional bar
                val palette = listOf(GeminiBlue, GeminiIndigo, GeminiTeal, GeminiAmber, Color(0xFF00ACC1), Color(0xFF8E24AA))
                val activeCats = contextUsage.categories.filter { it.key != "free" && it.tokens > 0 }
                if (activeCats.isNotEmpty() && contextUsage.maxTokens > 0) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = "上下文组成分布",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(12.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                        ) {
                            activeCats.forEachIndexed { idx, cat ->
                                val weight = (cat.tokens.toFloat() / contextUsage.maxTokens.toFloat()).coerceAtLeast(0.006f)
                                Box(
                                    modifier = Modifier
                                        .weight(weight)
                                        .fillMaxHeight()
                                        .background(palette[idx % palette.size]),
                                )
                            }
                            val freeWeight = (contextUsage.freeTokens.toFloat() / contextUsage.maxTokens.toFloat()).coerceAtLeast(0f)
                            if (freeWeight > 0.005f) {
                                Spacer(Modifier.weight(freeWeight))
                            }
                        }

                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            contextUsage.categories.forEachIndexed { idx, cat ->
                                val dotColor = if (cat.key == "free") {
                                    MaterialTheme.colorScheme.outlineVariant
                                } else {
                                    palette[idx % palette.size]
                                }
                                Surface(
                                    shape = expressiveGroupShape(idx, contextUsage.categories.size, outerRadius = 20.dp, innerRadius = 6.dp),
                                    color = AppSurfaces.sheetCardContainer(),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 14.dp, vertical = 11.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(9.dp)
                                                .clip(CircleShape)
                                                .background(dotColor),
                                        )
                                        Spacer(Modifier.width(10.dp))
                                        Text(
                                            text = cat.label,
                                            style = MaterialTheme.typography.bodyMedium,
                                            modifier = Modifier.weight(1f),
                                        )
                                        Text(
                                            text = formatCompactTokens(cat.tokens),
                                            style = MaterialTheme.typography.labelLarge,
                                            fontWeight = FontWeight.SemiBold,
                                            textAlign = TextAlign.End,
                                            modifier = Modifier.widthIn(min = 48.dp),
                                        )
                                        cat.percent?.let { p ->
                                            Spacer(Modifier.width(8.dp))
                                            Text(
                                                text = "${String.format(Locale.US, "%.1f", p)}%",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                textAlign = TextAlign.End,
                                                modifier = Modifier.widthIn(min = 44.dp),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // Token metrics grid
                GoogleSectionCard(
                    title = "最近一次请求 Token 统计",
                    containerColor = AppSurfaces.sheetCardContainer(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        TokenMetricCell("新增输入", formatCompactTokens(contextUsage.inputTokens))
                        TokenMetricCell("缓存命中", formatCompactTokens(contextUsage.cacheReadTokens))
                        TokenMetricCell("模型输出", formatCompactTokens(contextUsage.outputTokens))
                        TokenMetricCell("思考消耗", formatCompactTokens(contextUsage.thinkingTokens))
                    }
                }
            }
        }
    }
}

@Composable
private fun TokenMetricCell(label: String, value: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = value,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(Modifier.height(2.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

fun selectPrimaryQuotaBucket(quota: QuotaSummary?, selectedModel: String = ""): QuotaBucketItem? {
    val list = quota?.buckets.orEmpty()
    if (list.isEmpty()) return null

    val lowerModel = selectedModel.lowercase()
    val targetPool = when {
        lowerModel.contains("claude") || lowerModel.contains("gpt") -> "claude"
        lowerModel.contains("argon") -> if (list.any { it.pool == "argon" }) "argon" else "gemini"
        lowerModel.isNotBlank() -> "gemini"
        else -> null
    }

    val poolBuckets = if (targetPool != null) {
        list.filter { it.pool == targetPool }.ifEmpty { list }
    } else {
        list
    }
    val candidates = poolBuckets.filter { it.status != "reset" }.ifEmpty { poolBuckets }
    return candidates.minWithOrNull(
        compareBy<QuotaBucketItem> { it.remainingPercent }
            .thenBy { if (it.windowType == "5h") 0 else 1 },
    )
}

@Composable
fun QuotaIconButton(
    quota: QuotaSummary?,
    selectedModel: String = "",
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val primaryBucket = remember(quota, selectedModel) {
        selectPrimaryQuotaBucket(quota, selectedModel)
    }

    val pct = primaryBucket?.remainingPercent?.toFloat()
    val tint = when {
        pct == null -> MaterialTheme.colorScheme.onSurfaceVariant
        pct <= 15f -> MaterialTheme.colorScheme.error
        pct <= 40f -> GeminiAmber
        else -> MaterialTheme.colorScheme.tertiary
    }

    IconButton(
        onClick = onClick,
        modifier = modifier.size(34.dp),
    ) {
        Icon(
            Icons.Rounded.Bolt,
            contentDescription = if (pct != null) "${primaryBucket?.label ?: "剩余额度"} ${String.format(Locale.US, "%.0f%%", pct)}" else "剩余额度",
            tint = tint,
            modifier = Modifier.size(19.dp),
        )
    }
}

@Composable
fun QuotaBadgeChip(
    quota: QuotaSummary?,
    selectedModel: String = "",
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val primaryBucket = remember(quota, selectedModel) {
        selectPrimaryQuotaBucket(quota, selectedModel)
    }

    val pct = primaryBucket?.remainingPercent?.toFloat()
    val tint = when {
        pct == null -> MaterialTheme.colorScheme.onSurfaceVariant
        pct <= 15f -> MaterialTheme.colorScheme.error
        pct <= 40f -> GeminiAmber
        else -> MaterialTheme.colorScheme.tertiary
    }

    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = AppSurfaces.chatCardContainer(),
        modifier = modifier,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
        ) {
            Icon(
                Icons.Rounded.Bolt,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(15.dp),
            )
            Spacer(Modifier.width(4.dp))
            Text(
                text = if (pct != null) "额度 ${String.format(Locale.US, "%.0f%%", pct)}" else "额度",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurface,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
            )
        }
    }
}

@Composable
fun QuotaSectionCard(
    quota: QuotaSummary?,
    isRefreshing: Boolean = false,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier,
    containerColor: Color = AppSurfaces.cardContainer(),
    bucketContainerColor: Color = AppSurfaces.nestedContainer(),
) {
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(quota?.fetchedAtMs, quota?.updatedAtMs) {
        nowMs = System.currentTimeMillis()
    }
    LaunchedEffect(Unit) {
        while (true) {
            delay(30_000L)
            nowMs = System.currentTimeMillis()
        }
    }

    GoogleSectionCard(
        modifier = modifier,
        title = "剩余额度与重置时间",
        containerColor = containerColor,
        trailing = {
            TextButton(
                onClick = onRefresh,
                enabled = !isRefreshing,
            ) {
                SpinningRefreshIcon(
                    isRefreshing = isRefreshing,
                    contentDescription = "刷新额度",
                    modifier = Modifier.size(16.dp),
                )
                Spacer(Modifier.width(4.dp))
                Text(if (isRefreshing) "获取中" else "刷新")
            }
        },
    ) {
        if (quota == null || !quota.available || quota.buckets.isEmpty()) {
            val emptyMessage = if (!quota?.error.isNullOrBlank()) {
                "实时获取额度失败：${quota?.error}\n请确认电脑端 agy CLI 已登录并可正常联网"
            } else {
                "暂未读取到额度数据，请点击右上角刷新从电脑端 agy CLI 获取最新额度"
            }
            Text(
                text = emptyMessage,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(16.dp),
            )
        } else {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (quota.accountEmail.isNotBlank() || quota.updatedAtMs != null || quota.fetchedAtMs != null) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (quota.accountEmail.isNotBlank()) {
                            Icon(
                                Icons.Rounded.AccountCircle,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(18.dp),
                            )
                            Text(
                                text = quota.accountEmail,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                        } else {
                            Spacer(Modifier.weight(1f))
                        }
                        val sampleMs = quota.updatedAtMs ?: quota.fetchedAtMs
                        sampleMs?.let { tsMs ->
                            val isFallback = quota.source == "powertools-fallback"
                            val syncText = remember(tsMs, isFallback, quota.isStale) {
                                val pattern = if (isFallback) "MM-dd HH:mm" else "HH:mm:ss"
                                val formatted = SimpleDateFormat(pattern, Locale.getDefault()).format(Date(tsMs))
                                when {
                                    isFallback -> "离线快照 $formatted"
                                    quota.isStale -> "缓存 $formatted"
                                    else -> "实时 $formatted"
                                }
                            }
                            Text(
                                text = syncText,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (isFallback || quota.isStale) GeminiAmber else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
                            )
                        }
                    }
                }

                if (quota.error.isNotBlank()) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = "本次实时刷新失败，当前显示缓存数据：${quota.error}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                        )
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    quota.buckets.forEach { bucket ->
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = bucketContainerColor,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            QuotaBucketRow(
                                bucket = bucket,
                                nowMs = nowMs,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun QuotaBucketRow(
    bucket: QuotaBucketItem,
    nowMs: Long,
    modifier: Modifier = Modifier,
) {
    val pct = bucket.remainingPercent.toFloat().coerceIn(0f, 100f)
    val animatedProgress by animateFloatAsState(
        targetValue = (pct / 100f).coerceIn(0f, 1f),
        animationSpec = tween(450),
        label = "quotaBar_${bucket.id}",
    )
    val barColor = when {
        pct <= 15f -> MaterialTheme.colorScheme.error
        pct <= 40f -> GeminiAmber
        else -> MaterialTheme.colorScheme.tertiary
    }

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = bucket.label,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            Surface(
                shape = CircleShape,
                color = barColor.copy(alpha = 0.14f),
            ) {
                Text(
                    text = "${String.format(Locale.US, "%.1f", pct)}%",
                    style = MaterialTheme.typography.labelMedium,
                    color = barColor,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp),
                )
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(8.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.surfaceContainerHigh),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(animatedProgress)
                    .fillMaxHeight()
                    .clip(CircleShape)
                    .background(barColor),
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                Icons.Rounded.Schedule,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(14.dp),
            )
            Spacer(Modifier.width(5.dp))
            Text(
                text = formatResetCountdown(bucket.resetTimeMs, nowMs, bucket.remainingPercent),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            if (bucket.status == "reset") {
                Text(
                    text = "已重置",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.tertiary,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun QuotaDetailSheet(
    quota: QuotaSummary?,
    isRefreshing: Boolean = false,
    onRefresh: () -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(bottom = 32.dp),
        ) {
            QuotaSectionCard(
                quota = quota,
                isRefreshing = isRefreshing,
                onRefresh = onRefresh,
                containerColor = AppSurfaces.sheetCardContainer(),
                bucketContainerColor = AppSurfaces.nestedContainer(),
            )
        }
    }
}
