package com.antigravity.remote.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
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
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.antigravity.remote.data.SkillContentResponse
import com.antigravity.remote.data.SkillItem
import com.antigravity.remote.ui.components.EmptyStateView
import com.antigravity.remote.ui.components.MarkdownContent
import com.antigravity.remote.ui.components.TonalTextField
import com.antigravity.remote.ui.components.expressiveGroupShape
import com.antigravity.remote.ui.theme.AppSurfaces

private enum class SkillSourceFilter {
    ALL,
    USER,
    BUILTIN,
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SkillsScreen(
    skills: List<SkillItem>,
    viewingSkillItem: SkillItem?,
    viewingSkillContent: SkillContentResponse?,
    isLoadingSkillContent: Boolean,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onOpenSkill: (SkillItem) -> Unit,
    onCloseSkill: () -> Unit,
    onInvokeSkillInChat: (String) -> Unit,
) {
    val pageBg = AppSurfaces.pageBackground()
    val clipboard = LocalClipboardManager.current

    var searchQuery by remember { mutableStateOf("") }
    var sourceFilter by remember { mutableStateOf(SkillSourceFilter.ALL) }

    val userCount = remember(skills) { skills.count { it.source != "builtin" } }
    val builtinCount = remember(skills) { skills.count { it.source == "builtin" } }

    val filteredSkills = remember(skills, searchQuery, sourceFilter) {
        val q = searchQuery.trim().lowercase()
        skills.filter { skill ->
            val matchSource = when (sourceFilter) {
                SkillSourceFilter.ALL -> true
                SkillSourceFilter.USER -> skill.source != "builtin"
                SkillSourceFilter.BUILTIN -> skill.source == "builtin"
            }
            val matchQuery = q.isEmpty() ||
                skill.name.lowercase().contains(q) ||
                skill.description.lowercase().contains(q)
            matchSource && matchQuery
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(pageBg),
    ) {
        TopAppBar(
            navigationIcon = {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "返回设置")
                }
            },
            title = {
                Column {
                    Text("Skills 技能库", fontWeight = FontWeight.SemiBold)
                    Text(
                        text = if (skills.isEmpty()) "暂无可用技能" else "用户 $userCount · 内置 $builtinCount（共 ${skills.size} 项）",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            actions = {
                IconButton(onClick = onRefresh) {
                    Icon(Icons.Rounded.Refresh, contentDescription = "刷新技能库")
                }
            },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = pageBg),
        )

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            if (skills.isNotEmpty()) {
                item(key = "skills_controls") {
                    Column(
                        modifier = Modifier.padding(bottom = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        TonalTextField(
                            value = searchQuery,
                            onValueChange = { searchQuery = it },
                            placeholder = { Text("搜索技能名称或用途描述") },
                            leadingIcon = {
                                Icon(
                                    Icons.Rounded.Search,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(19.dp),
                                )
                            },
                            trailingIcon = if (searchQuery.isNotEmpty()) {
                                {
                                    IconButton(onClick = { searchQuery = "" }) {
                                        Icon(Icons.Rounded.Close, contentDescription = "清除搜索", modifier = Modifier.size(18.dp))
                                    }
                                }
                            } else null,
                            containerColor = AppSurfaces.cardContainer(),
                            shape = RoundedCornerShape(18.dp),
                            modifier = Modifier.fillMaxWidth(),
                        )

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(
                                selected = sourceFilter == SkillSourceFilter.ALL,
                                onClick = { sourceFilter = SkillSourceFilter.ALL },
                                label = { Text("全部 (${skills.size})") },
                                shape = CircleShape,
                                border = null,
                                colors = FilterChipDefaults.filterChipColors(
                                    containerColor = AppSurfaces.cardContainer(),
                                    selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                                ),
                            )
                            FilterChip(
                                selected = sourceFilter == SkillSourceFilter.USER,
                                onClick = { sourceFilter = SkillSourceFilter.USER },
                                label = { Text("用户 ($userCount)") },
                                shape = CircleShape,
                                border = null,
                                colors = FilterChipDefaults.filterChipColors(
                                    containerColor = AppSurfaces.cardContainer(),
                                    selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                                ),
                            )
                            FilterChip(
                                selected = sourceFilter == SkillSourceFilter.BUILTIN,
                                onClick = { sourceFilter = SkillSourceFilter.BUILTIN },
                                label = { Text("内置 ($builtinCount)") },
                                shape = CircleShape,
                                border = null,
                                colors = FilterChipDefaults.filterChipColors(
                                    containerColor = AppSurfaces.cardContainer(),
                                    selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                                ),
                            )
                        }
                    }
                }
            }

            if (skills.isEmpty()) {
                item(key = "skills_empty") {
                    EmptyStateView(
                        icon = Icons.Rounded.AutoFixHigh,
                        title = "暂无可用技能",
                        subtitle = "电脑端 Antigravity 技能库中的用户技能与内置技能会自动同步展示在此",
                    )
                }
            } else if (filteredSkills.isEmpty()) {
                item(key = "skills_no_match") {
                    EmptyStateView(
                        icon = Icons.Rounded.SearchOff,
                        title = "没有匹配的技能",
                        subtitle = "尝试更换关键词或切换技能来源筛选",
                    )
                }
            } else {
                itemsIndexed(
                    items = filteredSkills,
                    key = { _, item -> "${item.source}:${item.name}" },
                ) { idx, skill ->
                    SkillCardItem(
                        skill = skill,
                        shape = expressiveGroupShape(idx, filteredSkills.size),
                        onClick = { onOpenSkill(skill) },
                    )
                }
            }

            item(key = "skills_bottom_spacer") {
                Spacer(Modifier.height(24.dp))
            }
        }
    }

    // Skill Detail Sheet
    val activeSkillName = viewingSkillContent?.name ?: viewingSkillItem?.name
    if (activeSkillName != null) {
        var copiedCmd by remember(activeSkillName) { mutableStateOf(false) }
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = onCloseSkill,
            sheetState = sheetState,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 36.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "/$activeSkillName",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.SemiBold,
                        )
                        viewingSkillItem?.let { meta ->
                            Spacer(Modifier.height(3.dp))
                            Surface(
                                shape = CircleShape,
                                color = if (meta.source == "builtin") {
                                    MaterialTheme.colorScheme.secondaryContainer
                                } else {
                                    MaterialTheme.colorScheme.tertiaryContainer
                                },
                            ) {
                                Text(
                                    text = if (meta.source == "builtin") "内置技能" else "用户技能",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (meta.source == "builtin") {
                                        MaterialTheme.colorScheme.onSecondaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.onTertiaryContainer
                                    },
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                )
                            }
                        }
                    }
                    IconButton(
                        onClick = {
                            clipboard.setText(AnnotatedString("/$activeSkillName"))
                            copiedCmd = true
                        },
                    ) {
                        Icon(
                            if (copiedCmd) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
                            contentDescription = "复制指令",
                            modifier = Modifier.size(19.dp),
                        )
                    }
                    FilledTonalButton(
                        onClick = {
                            onCloseSkill()
                            onInvokeSkillInChat("/$activeSkillName ")
                        },
                        shape = CircleShape,
                    ) {
                        Text("在对话中使用")
                    }
                }

                viewingSkillItem?.takeIf { it.description.isNotBlank() || it.path.isNotBlank() }?.let { meta ->
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = AppSurfaces.sheetCardContainer(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            if (meta.description.isNotBlank()) {
                                Text(
                                    text = meta.description,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                            }
                            if (meta.path.isNotBlank()) {
                                Text(
                                    text = meta.path,
                                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }

                if (isLoadingSkillContent && viewingSkillContent == null) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 36.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(28.dp), strokeWidth = 2.6.dp)
                            Text(
                                text = "正在读取 SKILL.md 文档...",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                } else if (viewingSkillContent != null) {
                    MarkdownContent(markdown = viewingSkillContent.content)
                }
            }
        }
    }
}

@Composable
private fun SkillCardItem(
    skill: SkillItem,
    shape: RoundedCornerShape,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        shape = shape,
        color = AppSurfaces.cardContainer(),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 13.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = if (skill.source == "builtin") {
                    MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.72f)
                } else {
                    MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f)
                },
                modifier = Modifier.size(38.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        Icons.Rounded.AutoFixHigh,
                        contentDescription = null,
                        tint = if (skill.source == "builtin") {
                            MaterialTheme.colorScheme.onSecondaryContainer
                        } else {
                            MaterialTheme.colorScheme.onPrimaryContainer
                        },
                        modifier = Modifier.size(19.dp),
                    )
                }
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = "/${skill.name}",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    Surface(
                        shape = CircleShape,
                        color = AppSurfaces.nestedContainer(),
                    ) {
                        Text(
                            text = if (skill.source == "builtin") "内置" else "用户",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 1.dp),
                        )
                    }
                }
                Text(
                    text = skill.description.ifBlank { "点击查看技能详细说明" },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.width(6.dp))
            Icon(
                Icons.Rounded.ChevronRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f),
                modifier = Modifier.size(20.dp),
            )
        }
    }
}
