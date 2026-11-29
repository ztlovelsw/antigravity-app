package com.antigravity.remote.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.antigravity.remote.data.WsConnectionState
import com.antigravity.remote.ui.theme.AppSurfaces
import com.antigravity.remote.ui.theme.GeminiBlue
import com.antigravity.remote.ui.theme.GeminiIndigo
import com.antigravity.remote.ui.theme.GeminiTeal

/**
 * Signature Google Gemini / Antigravity 4-point sparkle logo mark.
 * Smoothly rotates when [animated] is true (e.g. while agent is streaming).
 */
@Composable
fun AntigravitySparkle(
    modifier: Modifier = Modifier,
    size: Dp = 24.dp,
    animated: Boolean = false,
) {
    val transition = rememberInfiniteTransition(label = "sparkle")
    val angle by transition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 3600, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "sparkleAngle",
    )

    Canvas(modifier = modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val cx = w / 2f
        val cy = h / 2f
        val r = minOf(w, h) * 0.46f

        val brush = Brush.linearGradient(
            colors = listOf(GeminiBlue, GeminiIndigo, GeminiTeal),
            start = Offset(0f, 0f),
            end = Offset(w, h),
        )

        val path = Path().apply {
            moveTo(cx, cy - r)
            cubicTo(cx + r * 0.08f, cy - r * 0.16f, cx + r * 0.16f, cy - r * 0.08f, cx + r, cy)
            cubicTo(cx + r * 0.16f, cy + r * 0.08f, cx + r * 0.08f, cy + r * 0.16f, cx, cy + r)
            cubicTo(cx - r * 0.08f, cy + r * 0.16f, cx - r * 0.16f, cy + r * 0.08f, cx - r, cy)
            cubicTo(cx - r * 0.16f, cy - r * 0.08f, cx - r * 0.08f, cy - r * 0.16f, cx, cy - r)
            close()
        }

        if (animated) {
            rotate(degrees = angle, pivot = Offset(cx, cy)) {
                drawPath(path = path, brush = brush)
            }
        } else {
            drawPath(path = path, brush = brush)
        }
    }
}

@Composable
fun ConnectionStatusPill(
    state: WsConnectionState,
    latencyMs: Long?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val (dotColor, bgColor, textColor, label) = when (state) {
        WsConnectionState.CONNECTED -> Quad(
            MaterialTheme.colorScheme.tertiary,
            MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.72f),
            MaterialTheme.colorScheme.onTertiaryContainer,
            if (latencyMs != null) "${latencyMs}ms" else "已连接",
        )
        WsConnectionState.CONNECTING -> Quad(
            GeminiBlue,
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.78f),
            MaterialTheme.colorScheme.onPrimaryContainer,
            "连接中",
        )
        WsConnectionState.ERROR -> Quad(
            MaterialTheme.colorScheme.error,
            MaterialTheme.colorScheme.errorContainer,
            MaterialTheme.colorScheme.onErrorContainer,
            "断开",
        )
        WsConnectionState.DISCONNECTED -> Quad(
            MaterialTheme.colorScheme.outline,
            MaterialTheme.colorScheme.surfaceContainerHigh,
            MaterialTheme.colorScheme.onSurfaceVariant,
            "离线",
        )
    }

    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = bgColor,
        modifier = modifier,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(dotColor),
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = textColor,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
            )
        }
    }
}

private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)

/**
 * Clean section header used above borderless cards and expressive grouped stacks.
 */
@Composable
fun SectionHeader(
    title: String? = null,
    trailing: (@Composable () -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    if (title == null && trailing == null) return
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = 8.dp, end = 4.dp, top = 4.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        if (title != null) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.SemiBold,
            )
        }
        trailing?.invoke()
    }
}

/**
 * Material 3 Expressive segmented card shape: separates adjacent items with a crisp
 * background gap instead of horizontal divider lines.
 */
fun expressiveGroupShape(
    index: Int,
    count: Int,
    outerRadius: Dp = 22.dp,
    innerRadius: Dp = 6.dp,
): RoundedCornerShape = when {
    count <= 1 -> RoundedCornerShape(outerRadius)
    index == 0 -> RoundedCornerShape(
        topStart = outerRadius,
        topEnd = outerRadius,
        bottomStart = innerRadius,
        bottomEnd = innerRadius,
    )
    index == count - 1 -> RoundedCornerShape(
        topStart = innerRadius,
        topEnd = innerRadius,
        bottomStart = outerRadius,
        bottomEnd = outerRadius,
    )
    else -> RoundedCornerShape(innerRadius)
}

/**
 * Clean, borderless Material 3 Expressive card using tonal surface layering instead of lines.
 */
@Composable
fun GoogleSectionCard(
    modifier: Modifier = Modifier,
    title: String? = null,
    trailing: (@Composable () -> Unit)? = null,
    containerColor: Color = AppSurfaces.cardContainer(),
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(modifier = modifier.fillMaxWidth()) {
        SectionHeader(title = title, trailing = trailing)
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = containerColor,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                content = content,
            )
        }
    }
}

/**
 * Borderless tonal segmented pill selector replacing bordered M3 SegmentedButtons.
 * Uses pure surface contrast and smooth color transitions with zero dividing lines.
 */
@Composable
fun TonalSegmentedControl(
    options: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    enabledFlags: List<Boolean>? = null,
    trackColor: Color = AppSurfaces.nestedContainer(),
    selectedColor: Color = MaterialTheme.colorScheme.primaryContainer,
    selectedTextColor: Color = MaterialTheme.colorScheme.onPrimaryContainer,
) {
    Surface(
        shape = CircleShape,
        color = trackColor,
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val useCompactText = options.size >= 3 && options.any { it.length >= 8 }
            options.forEachIndexed { index, label ->
                val selected = index == selectedIndex
                val enabled = enabledFlags?.getOrNull(index) ?: true
                val bgColor by animateColorAsState(
                    targetValue = if (selected) selectedColor else Color.Transparent,
                    animationSpec = tween(200),
                    label = "segBg$index",
                )
                val fgColor by animateColorAsState(
                    targetValue = when {
                        !enabled -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
                        selected -> selectedTextColor
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    animationSpec = tween(200),
                    label = "segFg$index",
                )

                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(CircleShape)
                        .background(bgColor)
                        .clickable(enabled = enabled) { onSelect(index) }
                        .padding(horizontal = if (useCompactText) 6.dp else 10.dp, vertical = 9.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = label,
                        style = if (useCompactText) MaterialTheme.typography.labelMedium else MaterialTheme.typography.labelLarge,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                        color = fgColor,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/**
 * Borderless filled text field with soft tonal background and zero outline strokes.
 */
@Composable
fun TonalTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    label: (@Composable () -> Unit)? = null,
    placeholder: (@Composable () -> Unit)? = null,
    leadingIcon: (@Composable () -> Unit)? = null,
    trailingIcon: (@Composable () -> Unit)? = null,
    singleLine: Boolean = true,
    shape: Shape = RoundedCornerShape(18.dp),
    containerColor: Color = AppSurfaces.nestedContainer(),
    textStyle: TextStyle = MaterialTheme.typography.bodyMedium,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
) {
    TextField(
        value = value,
        onValueChange = onValueChange,
        label = label,
        placeholder = placeholder,
        leadingIcon = leadingIcon,
        trailingIcon = trailingIcon,
        singleLine = singleLine,
        shape = shape,
        textStyle = textStyle,
        visualTransformation = visualTransformation,
        keyboardOptions = keyboardOptions,
        keyboardActions = keyboardActions,
        colors = TextFieldDefaults.colors(
            focusedContainerColor = containerColor,
            unfocusedContainerColor = containerColor,
            disabledContainerColor = containerColor.copy(alpha = 0.6f),
            focusedIndicatorColor = Color.Transparent,
            unfocusedIndicatorColor = Color.Transparent,
            disabledIndicatorColor = Color.Transparent,
            errorIndicatorColor = Color.Transparent,
        ),
        modifier = modifier,
    )
}

@Composable
fun EmptyStateView(
    icon: ImageVector,
    title: String,
    subtitle: String,
    modifier: Modifier = Modifier,
    action: (@Composable () -> Unit)? = null,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 32.dp, vertical = 48.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Surface(
            shape = RoundedCornerShape(22.dp),
            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f),
            modifier = Modifier.size(64.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(30.dp),
                )
            }
        }
        Spacer(Modifier.height(16.dp))
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = subtitle,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
        if (action != null) {
            Spacer(Modifier.height(18.dp))
            action()
        }
    }
}

fun shortWorkspaceName(path: String): String {
    if (path.isBlank()) return "默认工作区"
    val normalized = path.trimEnd('\\', '/')
    val idx = maxOf(normalized.lastIndexOf('\\'), normalized.lastIndexOf('/'))
    return if (idx >= 0 && idx < normalized.length - 1) normalized.substring(idx + 1) else normalized
}

fun formatRelativeTime(isoString: String): String {
    if (isoString.isBlank()) return ""
    return runCatching {
        val clean = isoString.replace(' ', 'T').substringBefore('+').substringBefore('Z')
        if (clean.length >= 16) clean.substring(5, 16).replace('T', ' ') else isoString
    }.getOrDefault(isoString)
}
