package com.antigravity.remote.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.FormatQuote
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.antigravity.remote.ui.theme.AppSurfaces
import com.antigravity.remote.ui.theme.CodeTextStyle
import kotlinx.coroutines.delay

internal sealed class MdBlock {
    data class Paragraph(val text: String) : MdBlock()
    data class Heading(val level: Int, val text: String) : MdBlock()
    data class CodeBlock(val language: String, val code: String) : MdBlock()
    data class Bullet(val text: String) : MdBlock()
    data class Quote(val text: String) : MdBlock()
}

internal fun parseMarkdownBlocks(raw: String): List<MdBlock> {
    val lines = raw.replace("\r\n", "\n").split("\n")
    val blocks = mutableListOf<MdBlock>()
    var i = 0
    val paraBuf = StringBuilder()

    fun flushPara() {
        val text = paraBuf.toString().trim()
        if (text.isNotEmpty()) {
            blocks.add(MdBlock.Paragraph(text))
        }
        paraBuf.clear()
    }

    while (i < lines.size) {
        val line = lines[i]
        val trimmed = line.trimStart()
        when {
            trimmed.startsWith("```") -> {
                flushPara()
                val lang = trimmed.removePrefix("```").trim()
                val codeBuf = StringBuilder()
                i++
                while (i < lines.size && !lines[i].trimStart().startsWith("```")) {
                    if (codeBuf.isNotEmpty()) codeBuf.append('\n')
                    codeBuf.append(lines[i])
                    i++
                }
                blocks.add(MdBlock.CodeBlock(lang, codeBuf.toString()))
            }
            trimmed.startsWith("### ") -> {
                flushPara()
                blocks.add(MdBlock.Heading(3, trimmed.removePrefix("### ").trim()))
            }
            trimmed.startsWith("## ") -> {
                flushPara()
                blocks.add(MdBlock.Heading(2, trimmed.removePrefix("## ").trim()))
            }
            trimmed.startsWith("# ") -> {
                flushPara()
                blocks.add(MdBlock.Heading(1, trimmed.removePrefix("# ").trim()))
            }
            trimmed.startsWith("> ") -> {
                flushPara()
                blocks.add(MdBlock.Quote(trimmed.removePrefix("> ").trim()))
            }
            trimmed.startsWith("- ") || trimmed.startsWith("* ") -> {
                flushPara()
                blocks.add(MdBlock.Bullet(trimmed.substring(2).trim()))
            }
            trimmed.isEmpty() -> {
                flushPara()
            }
            else -> {
                if (paraBuf.isNotEmpty()) paraBuf.append('\n')
                paraBuf.append(line)
            }
        }
        i++
    }
    flushPara()
    return blocks
}

internal class MarkdownBlockLruCache(private val maxEntries: Int = 128) {
    private val map = object : LinkedHashMap<String, List<MdBlock>>(maxEntries, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<MdBlock>>?): Boolean {
            return size > maxEntries
        }
    }

    @Synchronized
    fun get(key: String): List<MdBlock>? = map[key]

    @Synchronized
    fun put(key: String, value: List<MdBlock>) {
        map[key] = value
    }

    @Synchronized
    fun size(): Int = map.size

    @Synchronized
    fun clear() {
        map.clear()
    }
}

internal val markdownBlockCache = MarkdownBlockLruCache(128)

internal fun getCachedMarkdownBlocks(
    markdown: String,
    isStreaming: Boolean = false,
    cache: MarkdownBlockLruCache = markdownBlockCache,
): List<MdBlock> {
    if (isStreaming || markdown.length > 32_768) {
        // Never pollute or evict the 128-entry LRU cache with transient streaming prefixes
        return cache.get(markdown) ?: parseMarkdownBlocks(markdown)
    }
    cache.get(markdown)?.let { return it }
    val parsed = parseMarkdownBlocks(markdown)
    cache.put(markdown, parsed)
    return parsed
}

@Composable
fun MarkdownContent(
    markdown: String,
    modifier: Modifier = Modifier,
    isStreaming: Boolean = false,
    onFilePathClick: ((FilePathReference) -> Unit)? = null,
) {
    var renderedMarkdown by remember { mutableStateOf(markdown) }
    var lastStreamParseAtMs by remember { mutableLongStateOf(0L) }

    if (!isStreaming) {
        renderedMarkdown = markdown
    } else {
        LaunchedEffect(markdown, isStreaming) {
            val now = System.currentTimeMillis()
            val elapsed = now - lastStreamParseAtMs
            if (elapsed < 90L && renderedMarkdown.isNotEmpty()) {
                delay(90L - elapsed)
            }
            renderedMarkdown = markdown
            lastStreamParseAtMs = System.currentTimeMillis()
        }
    }

    val blocks = remember(renderedMarkdown, isStreaming) {
        getCachedMarkdownBlocks(renderedMarkdown, isStreaming = isStreaming)
    }
    val codeBg = MaterialTheme.colorScheme.surfaceContainerHigh
    val codeFg = MaterialTheme.colorScheme.primary
    val linkBg = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.42f)
    val linkPressedBg = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.82f)
    val latestOnFilePathClick by rememberUpdatedState(onFilePathClick)
    val enableFileLinks = onFilePathClick != null
    val dispatchFileClick: ((FilePathReference) -> Unit)? = remember(enableFileLinks) {
        if (enableFileLinks) {
            { ref -> latestOnFilePathClick?.invoke(ref) }
        } else {
            null
        }
    }

    SelectionContainer {
        Column(
            modifier = modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            blocks.forEach { block ->
                when (block) {
                    is MdBlock.Heading -> {
                        val style = when (block.level) {
                            1 -> MaterialTheme.typography.titleLarge
                            2 -> MaterialTheme.typography.titleMedium
                            else -> MaterialTheme.typography.titleSmall
                        }
                        val styled = remember(block.text, codeBg, codeFg, linkBg, linkPressedBg, dispatchFileClick) {
                            parseInlineStyles(block.text, codeBg, codeFg, linkBg, linkPressedBg, dispatchFileClick)
                        }
                        Text(
                            text = styled,
                            style = style,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                    is MdBlock.Paragraph -> {
                        val styled = remember(block.text, codeBg, codeFg, linkBg, linkPressedBg, dispatchFileClick) {
                            parseInlineStyles(block.text, codeBg, codeFg, linkBg, linkPressedBg, dispatchFileClick)
                        }
                        Text(
                            text = styled,
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                    is MdBlock.Bullet -> {
                        val styled = remember(block.text, codeBg, codeFg, linkBg, linkPressedBg, dispatchFileClick) {
                            parseInlineStyles(block.text, codeBg, codeFg, linkBg, linkPressedBg, dispatchFileClick)
                        }
                        Row(modifier = Modifier.fillMaxWidth().padding(start = 4.dp)) {
                            Text(
                                text = "•",
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.primary,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.width(16.dp),
                            )
                            Text(
                                text = styled,
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                    is MdBlock.Quote -> {
                        val styled = remember(block.text, codeBg, codeFg, linkBg, linkPressedBg, dispatchFileClick) {
                            parseInlineStyles(block.text, codeBg, codeFg, linkBg, linkPressedBg, dispatchFileClick)
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(AppSurfaces.chatCardContainer())
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.Top,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.FormatQuote,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.75f),
                                modifier = Modifier
                                    .padding(top = 1.dp)
                                    .size(18.dp),
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = styled,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                    is MdBlock.CodeBlock -> {
                        CodeBlockCard(language = block.language, code = block.code)
                    }
                }
            }
        }
    }
}

@Composable
private fun CodeBlockCard(language: String, code: String) {
    val clipboard = LocalClipboardManager.current
    var copied by remember { mutableStateOf(false) }

    LaunchedEffect(copied) {
        if (copied) {
            delay(1800)
            copied = false
        }
    }

    Surface(
        shape = RoundedCornerShape(18.dp),
        color = AppSurfaces.chatCardContainer(),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.7f))
                    .padding(horizontal = 14.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = language.ifBlank { "code" }.lowercase(),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontFamily = FontFamily.Monospace,
                )
                IconButton(
                    onClick = {
                        clipboard.setText(AnnotatedString(code))
                        copied = true
                    },
                    modifier = Modifier.size(28.dp),
                ) {
                    Icon(
                        imageVector = if (copied) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
                        contentDescription = "Copy code",
                        tint = if (copied) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(12.dp),
            ) {
                Text(
                    text = code,
                    style = CodeTextStyle,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        }
    }
}

private fun parseInlineStyles(
    text: String,
    codeBg: Color,
    codeFg: Color,
    linkBg: Color,
    linkPressedBg: Color,
    onFilePathClick: ((FilePathReference) -> Unit)?,
): AnnotatedString = buildAnnotatedString {
    val tokens = tokenizeInlineMarkdown(text, enableFileLinks = onFilePathClick != null)
    appendInlineTokens(
        tokens = tokens,
        codeBg = codeBg,
        codeFg = codeFg,
        linkBg = linkBg,
        linkPressedBg = linkPressedBg,
        onFilePathClick = onFilePathClick,
    )
}

private fun AnnotatedString.Builder.appendInlineTokens(
    tokens: List<InlineMdToken>,
    codeBg: Color,
    codeFg: Color,
    linkBg: Color,
    linkPressedBg: Color,
    onFilePathClick: ((FilePathReference) -> Unit)?,
) {
    tokens.forEach { token ->
        when (token) {
            is InlineMdToken.Text -> append(token.text)
            is InlineMdToken.Bold -> {
                withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) {
                    appendInlineTokens(token.children, codeBg, codeFg, linkBg, linkPressedBg, onFilePathClick)
                }
            }
            is InlineMdToken.Italic -> {
                withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                    appendInlineTokens(token.children, codeBg, codeFg, linkBg, linkPressedBg, onFilePathClick)
                }
            }
            is InlineMdToken.InlineCode -> {
                withStyle(
                    SpanStyle(
                        fontFamily = FontFamily.Monospace,
                        fontSize = 13.5.sp,
                        background = codeBg,
                        color = codeFg,
                    ),
                ) {
                    append(" ${token.code} ")
                }
            }
            is InlineMdToken.WebLink -> {
                val baseStyle = SpanStyle(
                    color = codeFg,
                    fontWeight = FontWeight.Medium,
                    textDecoration = TextDecoration.Underline,
                    fontFamily = if (token.monospace) FontFamily.Monospace else null,
                    fontSize = if (token.monospace) 13.5.sp else androidx.compose.ui.unit.TextUnit.Unspecified,
                    background = if (token.monospace) linkBg else Color.Unspecified,
                )
                val pressedStyle = baseStyle.copy(background = linkPressedBg)
                withLink(
                    LinkAnnotation.Url(
                        url = token.url,
                        styles = TextLinkStyles(style = baseStyle, pressedStyle = pressedStyle),
                    ),
                ) {
                    append(if (token.monospace) " ${token.label} " else token.label)
                }
            }
            is InlineMdToken.FileLink -> {
                if (onFilePathClick != null) {
                    val baseStyle = SpanStyle(
                        color = codeFg,
                        fontWeight = FontWeight.Medium,
                        textDecoration = TextDecoration.Underline,
                        fontFamily = if (token.monospace) FontFamily.Monospace else null,
                        fontSize = if (token.monospace) 13.5.sp else androidx.compose.ui.unit.TextUnit.Unspecified,
                        background = if (token.monospace) linkBg else Color.Unspecified,
                    )
                    val pressedStyle = baseStyle.copy(background = linkPressedBg)
                    withLink(
                        LinkAnnotation.Clickable(
                            tag = "file_path",
                            styles = TextLinkStyles(style = baseStyle, pressedStyle = pressedStyle),
                            linkInteractionListener = { onFilePathClick(token.reference) },
                        ),
                    ) {
                        append(if (token.monospace) " ${token.label} " else token.label)
                    }
                } else {
                    append(token.label)
                }
            }
        }
    }
}
