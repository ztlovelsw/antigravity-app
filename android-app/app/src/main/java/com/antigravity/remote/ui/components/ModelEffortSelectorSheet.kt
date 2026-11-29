package com.antigravity.remote.ui.components

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.antigravity.remote.data.ModelItem
import com.antigravity.remote.ui.theme.*
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

data class EffortMeta(
    val id: String,
    val shortLabel: String,
    val title: String,
    val subtitle: String,
    val level: Int, // 1..5
    val accentStart: Color,
    val accentEnd: Color,
)

private val ALL_EFFORT_METAS = listOf(
    EffortMeta(
        id = "low",
        shortLabel = "LOW",
        title = "极速响应",
        subtitle = "最小化思考开销，适合日常问答、快速修改与轻量任务",
        level = 1,
        accentStart = Color(0xFF00B4D8),
        accentEnd = Color(0xFF1EA362),
    ),
    EffortMeta(
        id = "medium",
        shortLabel = "MED",
        title = "均衡推理",
        subtitle = "速度与推理深度兼顾，适合常规开发与多文件协作",
        level = 2,
        accentStart = Color(0xFF2B7DE9),
        accentEnd = Color(0xFF4285F4),
    ),
    EffortMeta(
        id = "high",
        shortLabel = "HIGH",
        title = "深度思考",
        subtitle = "充分规划与代码校验，适合复杂架构设计与难题排查",
        level = 3,
        accentStart = Color(0xFF5E60CE),
        accentEnd = Color(0xFF7B61FF),
    ),
    EffortMeta(
        id = "xhigh",
        shortLabel = "XHIGH",
        title = "极致推理",
        subtitle = "超高推理预算，深度推演边界条件与系统级重构",
        level = 4,
        accentStart = Color(0xFF9D4EDD),
        accentEnd = Color(0xFFE040FB),
    ),
    EffortMeta(
        id = "max",
        shortLabel = "MAX",
        title = "极限算力",
        subtitle = "释放最大思考深度，用于最棘手的算法与疑难排错",
        level = 5,
        accentStart = Color(0xFFFF6D00),
        accentEnd = Color(0xFFFF2E63),
    ),
)

private data class BaseModelGroup(
    val key: String,
    val displayName: String,
    val family: String,
    val variantsByEffort: Map<String, ModelItem>,
    val fallbackModel: ModelItem,
) {
    val supportedEfforts: List<EffortMeta>
        get() {
            if (variantsByEffort.size >= 2) {
                return ALL_EFFORT_METAS.filter { it.id in variantsByEffort.keys }
            }
            // Standalone models (e.g. Orchestrator) still accept --effort flag
            return ALL_EFFORT_METAS
        }

    fun resolveModel(effort: String): ModelItem {
        return variantsByEffort[effort]
            ?: variantsByEffort["high"]
            ?: variantsByEffort["medium"]
            ?: fallbackModel
    }
}

private fun extractEffortSuffix(model: ModelItem): Pair<String, String?> {
    val idLower = model.id.lowercase()
    val suffixes = listOf("xhigh", "max", "high", "medium", "low")
    for (s in suffixes) {
        if (idLower.endsWith("-$s")) {
            val baseKey = model.id.dropLast(s.length + 1)
            return baseKey to s
        }
    }
    return model.id to null
}

private fun stripEffortFromLabel(label: String): String {
    return label
        .replace(Regex("\\s*\\((Low|Medium|High|XHigh|Extra High|Max)\\)\\s*$", RegexOption.IGNORE_CASE), "")
        .trim()
}

private fun groupBaseModels(models: List<ModelItem>): List<BaseModelGroup> {
    val map = LinkedHashMap<String, MutableList<Pair<String?, ModelItem>>>()
    for (m in models) {
        val (baseKey, effort) = extractEffortSuffix(m)
        map.getOrPut(baseKey) { mutableListOf() }.add(effort to m)
    }
    return map.entries.map { (key, list) ->
        val firstItem = list.first().second
        val variants = LinkedHashMap<String, ModelItem>()
        for ((eff, item) in list) {
            if (eff != null) variants[eff] = item
        }
        val cleanName = if (variants.isNotEmpty()) stripEffortFromLabel(firstItem.label) else firstItem.label
        BaseModelGroup(
            key = key,
            displayName = cleanName.ifBlank { firstItem.label },
            family = firstItem.family,
            variantsByEffort = variants,
            fallbackModel = firstItem,
        )
    }
}

fun effortMetaById(id: String): EffortMeta {
    val clean = id.trim().lowercase()
    return ALL_EFFORT_METAS.firstOrNull { it.id == clean } ?: ALL_EFFORT_METAS[2]
}

fun resolveSupportedEffortsForModel(
    models: List<ModelItem>,
    selectedModelId: String,
): List<EffortMeta> {
    if (models.isEmpty()) return ALL_EFFORT_METAS
    val groups = groupBaseModels(models)
    val matched = groups.firstOrNull { group ->
        group.fallbackModel.id.equals(selectedModelId, ignoreCase = true) ||
            group.variantsByEffort.values.any { it.id.equals(selectedModelId, ignoreCase = true) }
    }
    return matched?.supportedEfforts ?: ALL_EFFORT_METAS
}

fun resolveModelVariantForEffort(
    models: List<ModelItem>,
    selectedModelId: String,
    effort: String,
): ModelItem? {
    if (models.isEmpty()) return null
    val groups = groupBaseModels(models)
    val matched = groups.firstOrNull { group ->
        group.fallbackModel.id.equals(selectedModelId, ignoreCase = true) ||
            group.variantsByEffort.values.any { it.id.equals(selectedModelId, ignoreCase = true) }
    } ?: return null
    return matched.resolveModel(effort.trim().lowercase())
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ModelAndEffortPickerSheet(
    models: List<ModelItem>,
    selectedModelId: String,
    selectedEffort: String,
    onApply: (ModelItem, String) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val baseGroups = remember(models) { groupBaseModels(models) }

    val initialBase = remember(baseGroups, selectedModelId) {
        baseGroups.firstOrNull { group ->
            group.fallbackModel.id == selectedModelId || group.variantsByEffort.values.any { it.id == selectedModelId }
        } ?: baseGroups.firstOrNull()
    }

    var step by remember { mutableIntStateOf(0) } // 0 = select model, 1 = select reasoning effort
    var chosenBase by remember(initialBase) { mutableStateOf(initialBase) }
    var chosenEffort by remember(selectedEffort) { mutableStateOf(selectedEffort.lowercase()) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
        ) {
            // Two-step breadcrumb indicator
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                StepIndicatorPill(
                    stepNum = "1",
                    label = "选择模型",
                    active = step == 0,
                    completed = step == 1,
                    onClick = { step = 0 },
                )
                Icon(
                    Icons.Rounded.ChevronRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(16.dp),
                )
                StepIndicatorPill(
                    stepNum = "2",
                    label = "思考强度",
                    active = step == 1,
                    completed = false,
                    onClick = { if (chosenBase != null) step = 1 },
                )
                Spacer(Modifier.weight(1f))
                if (step == 0 && chosenBase != null) {
                    TextButton(onClick = { step = 1 }) {
                        Text("直接调强度")
                    }
                }
            }

            Spacer(Modifier.height(12.dp))

            AnimatedContent(
                targetState = step,
                transitionSpec = {
                    if (targetState > initialState) {
                        (slideInHorizontally { it / 2 } + fadeIn()) togetherWith
                            (slideOutHorizontally { -it / 2 } + fadeOut())
                    } else {
                        (slideInHorizontally { -it / 2 } + fadeIn()) togetherWith
                            (slideOutHorizontally { it / 2 } + fadeOut())
                    }
                },
                label = "modelEffortStep",
            ) { currentStep ->
                if (currentStep == 0) {
                    ModelSelectionStep(
                        baseGroups = baseGroups,
                        selectedBaseKey = chosenBase?.key,
                        onSelectBase = { group ->
                            chosenBase = group
                            val supportedIds = group.supportedEfforts.map { it.id }
                            if (chosenEffort !in supportedIds) {
                                chosenEffort = when {
                                    "high" in supportedIds -> "high"
                                    "medium" in supportedIds -> "medium"
                                    else -> supportedIds.firstOrNull() ?: "high"
                                }
                            }
                            step = 1
                        },
                    )
                } else {
                    val activeBase = chosenBase ?: baseGroups.firstOrNull()
                    if (activeBase != null) {
                        CodexEffortSliderStep(
                            baseModel = activeBase,
                            selectedEffort = chosenEffort,
                            onEffortChange = { chosenEffort = it },
                            onBackToModels = { step = 0 },
                            onConfirm = {
                                val resolved = activeBase.resolveModel(chosenEffort)
                                onApply(resolved, chosenEffort)
                                onDismiss()
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun StepIndicatorPill(
    stepNum: String,
    label: String,
    active: Boolean,
    completed: Boolean,
    onClick: () -> Unit,
) {
    val bg = when {
        active -> MaterialTheme.colorScheme.primaryContainer
        completed -> MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.7f)
        else -> MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val fg = when {
        active -> MaterialTheme.colorScheme.onPrimaryContainer
        completed -> MaterialTheme.colorScheme.onTertiaryContainer
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = bg,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(18.dp)
                    .clip(CircleShape)
                    .background(fg.copy(alpha = 0.16f)),
                contentAlignment = Alignment.Center,
            ) {
                if (completed) {
                    Icon(Icons.Rounded.Check, contentDescription = null, tint = fg, modifier = Modifier.size(12.dp))
                } else {
                    Text(stepNum, style = MaterialTheme.typography.labelSmall, color = fg, fontWeight = FontWeight.Bold)
                }
            }
            Spacer(Modifier.width(6.dp))
            Text(label, style = MaterialTheme.typography.labelMedium, color = fg, fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
private fun ModelSelectionStep(
    baseGroups: List<BaseModelGroup>,
    selectedBaseKey: String?,
    onSelectBase: (BaseModelGroup) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 460.dp)
            .verticalScroll(rememberScrollState()),
    ) {
        Text(
            text = "第一步：选择模型",
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(Modifier.height(2.dp))
        Text(
            text = "点击模型后进入思考强度滑动窗口",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(10.dp))

        val byFamily = baseGroups.groupBy { it.family }
        byFamily.forEach { (family, groups) ->
            Text(
                text = family,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(top = 12.dp, bottom = 6.dp, start = 4.dp),
            )
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                groups.forEachIndexed { idx, group ->
                    val isSelected = group.key == selectedBaseKey
                    val effortRange = if (group.variantsByEffort.size >= 2) {
                        val list = group.supportedEfforts
                        "${list.first().shortLabel} ~ ${list.last().shortLabel}"
                    } else {
                        "全档可调"
                    }

                    Surface(
                        onClick = { onSelectBase(group) },
                        shape = expressiveGroupShape(idx, groups.size, outerRadius = 20.dp, innerRadius = 6.dp),
                        color = if (isSelected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f)
                        else AppSurfaces.sheetCardContainer(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 13.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            AntigravitySparkle(size = 18.dp, animated = isSelected)
                            Spacer(Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = group.displayName,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = "${group.key}  ($effortRange)",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            if (isSelected) {
                                Icon(
                                    Icons.Rounded.CheckCircle,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(20.dp),
                                )
                                Spacer(Modifier.width(4.dp))
                            }
                            Icon(
                                Icons.Rounded.ChevronRight,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CodexEffortSliderStep(
    baseModel: BaseModelGroup,
    selectedEffort: String,
    onEffortChange: (String) -> Unit,
    onBackToModels: () -> Unit,
    onConfirm: () -> Unit,
) {
    val haptic = LocalHapticFeedback.current
    val tiers = remember(baseModel) { baseModel.supportedEfforts }
    val selectedIndex = remember(tiers, selectedEffort) {
        tiers.indexOfFirst { it.id == selectedEffort }.coerceAtLeast(0)
    }
    val currentMeta = tiers[selectedIndex]
    val resolvedModel = remember(baseModel, currentMeta) { baseModel.resolveModel(currentMeta.id) }

    val animStartColor by animateColorAsState(
        targetValue = currentMeta.accentStart,
        animationSpec = tween(320),
        label = "effortStartColor",
    )
    val animEndColor by animateColorAsState(
        targetValue = currentMeta.accentEnd,
        animationSpec = tween(320),
        label = "effortEndColor",
    )

    val pulseTransition = rememberInfiniteTransition(label = "effortPulse")
    val pulseAlpha by pulseTransition.animateFloat(
        initialValue = 0.55f,
        targetValue = 1.0f,
        animationSpec = infiniteRepeatable(
            animation = tween(1400, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "pulseAlpha",
    )

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        // Header with back button
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FilledTonalIconButton(
                onClick = onBackToModels,
                modifier = Modifier.size(36.dp),
            ) {
                Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "返回选择模型", modifier = Modifier.size(18.dp))
            }
            Spacer(Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = baseModel.displayName,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "滑动下方窗口调节思考强度",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
            ) {
                Text(
                    text = baseModel.family,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                )
            }
        }

        // Dynamic Hero Telemetry Card (theme-adaptive Material 3 / aurora aesthetic)
        val isDark = AppSurfaces.isDark()
        val heroBgColors = if (isDark) {
            listOf(Color(0xFF12141A), Color(0xFF1A1E2A))
        } else {
            listOf(
                MaterialTheme.colorScheme.surfaceContainerLow,
                MaterialTheme.colorScheme.surfaceContainer,
            )
        }
        val heroTitleColor = if (isDark) Color.White else MaterialTheme.colorScheme.onSurface
        val heroSubtitleColor = if (isDark) Color(0xFFBDC3D0) else MaterialTheme.colorScheme.onSurfaceVariant
        val heroPillBg = if (isDark) Color.White.copy(alpha = 0.06f) else MaterialTheme.colorScheme.surfaceContainerHigh
        val heroCodeColor = if (isDark) Color(0xFF9AA3B5) else MaterialTheme.colorScheme.onSurfaceVariant
        val inactiveBarBrush = if (isDark) {
            Brush.verticalGradient(listOf(Color.White.copy(alpha = 0.16f), Color.White.copy(alpha = 0.10f)))
        } else {
            Brush.verticalGradient(
                listOf(
                    MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f),
                    MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
                ),
            )
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(24.dp))
                .background(Brush.linearGradient(colors = heroBgColors))
                .border(
                    width = 1.25.dp,
                    brush = Brush.linearGradient(
                        colors = listOf(
                            animStartColor.copy(alpha = (if (isDark) 0.85f else 0.55f) * pulseAlpha),
                            animEndColor.copy(alpha = (if (isDark) 0.85f else 0.55f) * pulseAlpha),
                        ),
                    ),
                    shape = RoundedCornerShape(24.dp),
                )
                .padding(18.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // Animated 5-bar reasoning intensity spectrum
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.Bottom,
                        modifier = Modifier.height(28.dp),
                    ) {
                        for (bar in 1..5) {
                            val active = bar <= currentMeta.level
                            val targetH = if (active) (10 + bar * 3.6f).dp else 7.dp
                            val animH by animateDpAsState(
                                targetValue = targetH,
                                animationSpec = spring(
                                    dampingRatio = Spring.DampingRatioMediumBouncy,
                                    stiffness = Spring.StiffnessMedium,
                                ),
                                label = "barH$bar",
                            )
                            Box(
                                modifier = Modifier
                                    .width(6.dp)
                                    .height(animH)
                                    .clip(CircleShape)
                                    .background(
                                        if (active) Brush.verticalGradient(listOf(animEndColor, animStartColor))
                                        else inactiveBarBrush,
                                    ),
                            )
                        }
                    }

                    Spacer(Modifier.width(14.dp))

                    Column(modifier = Modifier.weight(1f)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = currentMeta.title,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                color = heroTitleColor,
                            )
                            Surface(
                                shape = CircleShape,
                                color = animStartColor.copy(alpha = if (isDark) 0.24f else 0.14f),
                            ) {
                                Text(
                                    text = currentMeta.shortLabel,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.ExtraBold,
                                    color = if (isDark) animEndColor else animStartColor,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                )
                            }
                        }
                        Spacer(Modifier.height(3.dp))
                        Text(
                            text = currentMeta.subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = heroSubtitleColor,
                        )
                    }
                }

                // Target model preview pill
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = heroPillBg,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            Icons.Rounded.Psychology,
                            contentDescription = null,
                            tint = if (isDark) animEndColor else animStartColor,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = resolvedModel.label,
                            style = MaterialTheme.typography.labelMedium,
                            color = heroTitleColor,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = "effort=${currentMeta.id}",
                            style = CodeTextStyle,
                            color = heroCodeColor,
                        )
                    }
                }
            }
        }

        // Codex-style Interactive Sliding Window Effort Selector
        CodexSlidingWindowTrack(
            tiers = tiers,
            selectedIndex = selectedIndex,
            accentStart = animStartColor,
            accentEnd = animEndColor,
            onSelectIndex = { newIdx ->
                if (newIdx != selectedIndex) {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onEffortChange(tiers[newIdx].id)
                }
            },
        )

        // Confirm CTA button
        Button(
            onClick = {
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                onConfirm()
            },
            shape = CircleShape,
            colors = ButtonDefaults.buttonColors(
                containerColor = animStartColor,
                contentColor = Color.White,
            ),
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp),
        ) {
            Icon(Icons.Rounded.AutoAwesome, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(
                text = "应用 ${baseModel.displayName} (${currentMeta.shortLabel})",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * Codex-inspired draggable & tappable glowing sliding window selector.
 * Supports smooth 1:1 horizontal drag across effort slots with spring snapping & haptic ticks.
 */
@Composable
private fun CodexSlidingWindowTrack(
    tiers: List<EffortMeta>,
    selectedIndex: Int,
    accentStart: Color,
    accentEnd: Color,
    onSelectIndex: (Int) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val count = tiers.size.coerceAtLeast(1)
    val trackHeight = 62.dp
    val trackPad = 5.dp

    val windowFraction = remember { Animatable(selectedIndex.toFloat()) }
    var isDragging by remember { mutableStateOf(false) }

    LaunchedEffect(selectedIndex, isDragging) {
        if (!isDragging) {
            windowFraction.animateTo(
                targetValue = selectedIndex.toFloat(),
                animationSpec = spring(
                    dampingRatio = 0.72f,
                    stiffness = 380f,
                ),
            )
        }
    }

    val isDark = AppSurfaces.isDark()
    val trackBgColor = if (isDark) Color(0xFF14161D) else MaterialTheme.colorScheme.surfaceContainerHigh
    val unselectedTitleColor = if (isDark) Color.White else MaterialTheme.colorScheme.onSurface
    val unselectedSubColor = if (isDark) Color.White else MaterialTheme.colorScheme.onSurfaceVariant

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .height(trackHeight)
                .clip(RoundedCornerShape(22.dp))
                .background(trackBgColor)
                .padding(trackPad),
        ) {
            val innerWidthPx = with(density) { maxWidth.toPx() }
            val slotWidthDp = maxWidth / count
            val slotWidthPx = innerWidthPx / count
            val maxIndex = (count - 1).coerceAtLeast(0)

            val currentOffsetDp = with(density) {
                (windowFraction.value.coerceIn(0f, maxIndex.toFloat()) * slotWidthPx).toDp()
            }

            // Luminous sliding window capsule
            Box(
                modifier = Modifier
                    .offset(x = currentOffsetDp)
                    .width(slotWidthDp)
                    .fillMaxHeight()
                    .shadow(
                        elevation = 12.dp,
                        shape = RoundedCornerShape(17.dp),
                        ambientColor = accentStart,
                        spotColor = accentEnd,
                    )
                    .clip(RoundedCornerShape(17.dp))
                    .background(
                        Brush.horizontalGradient(
                            colors = listOf(accentStart, accentEnd),
                        ),
                    ),
            )

            // Interactive labels & drag surface
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(count, slotWidthPx) {
                        detectHorizontalDragGestures(
                            onDragStart = { offset ->
                                isDragging = true
                                val target = ((offset.x / slotWidthPx) - 0.5f).coerceIn(0f, maxIndex.toFloat())
                                scope.launch { windowFraction.snapTo(target) }
                                val snapped = target.roundToInt().coerceIn(0, maxIndex)
                                onSelectIndex(snapped)
                            },
                            onHorizontalDrag = { change, dragAmount ->
                                change.consume()
                                val nextVal = (windowFraction.value + dragAmount / slotWidthPx)
                                    .coerceIn(0f, maxIndex.toFloat())
                                scope.launch { windowFraction.snapTo(nextVal) }
                                val snapped = nextVal.roundToInt().coerceIn(0, maxIndex)
                                onSelectIndex(snapped)
                            },
                            onDragEnd = {
                                isDragging = false
                                val snapped = windowFraction.value.roundToInt().coerceIn(0, maxIndex)
                                onSelectIndex(snapped)
                                scope.launch {
                                    windowFraction.animateTo(
                                        targetValue = snapped.toFloat(),
                                        animationSpec = spring(dampingRatio = 0.72f, stiffness = 380f),
                                    )
                                }
                            },
                            onDragCancel = {
                                isDragging = false
                                val snapped = windowFraction.value.roundToInt().coerceIn(0, maxIndex)
                                scope.launch {
                                    windowFraction.animateTo(
                                        targetValue = snapped.toFloat(),
                                        animationSpec = spring(dampingRatio = 0.72f, stiffness = 380f),
                                    )
                                }
                            },
                        )
                    },
            ) {
                tiers.forEachIndexed { idx, meta ->
                    val isSelected = idx == selectedIndex
                    val textAlpha by animateFloatAsState(
                        targetValue = if (isSelected) 1f else 0.58f,
                        animationSpec = tween(200),
                        label = "slotAlpha$idx",
                    )
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(17.dp))
                            .clickable { onSelectIndex(idx) },
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(
                                text = meta.shortLabel,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = if (isSelected) FontWeight.ExtraBold else FontWeight.Medium,
                                color = if (isSelected) Color.White else unselectedTitleColor.copy(alpha = if (isDark) textAlpha else 0.78f),
                            )
                            Text(
                                text = when (meta.id) {
                                    "low" -> "极速"
                                    "medium" -> "均衡"
                                    "high" -> "深度"
                                    "xhigh" -> "极致"
                                    else -> "极限"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = if (isSelected) Color.White.copy(alpha = 0.92f) else unselectedSubColor.copy(alpha = if (isDark) 0.45f else 0.72f),
                            )
                        }
                    }
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "← 更快响应",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = "左右拖动滑动窗口或点击切换",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
            )
            Text(
                text = "更深推理 →",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
