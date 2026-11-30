package com.antigravity.remote.ui.components

import com.antigravity.remote.data.FileEntry
import java.io.ByteArrayOutputStream

/**
 * Parsed file path reference extracted from Markdown links, inline code, `@[path]` mentions,
 * or plain text inside assistant replies.
 */
data class FilePathReference(
    val rawPath: String,
    val startLine: Int? = null,
    val endLine: Int? = null,
) {
    val lineLabel: String?
        get() = when {
            startLine == null -> null
            endLine != null && endLine > startLine -> "L$startLine-L$endLine"
            else -> "L$startLine"
        }
}

/**
 * Target resolved against the user's currently selected or trusted PC workspaces.
 */
data class ResolvedFileTarget(
    val workspace: String,
    val relativePath: String,
    val fileName: String,
    val startLine: Int? = null,
    val endLine: Int? = null,
    val isOutsideTrustedWorkspaces: Boolean = false,
    val originalPath: String = relativePath,
)

internal sealed class InlineMdToken {
    data class Text(val text: String) : InlineMdToken()
    data class Bold(val children: List<InlineMdToken>) : InlineMdToken()
    data class Italic(val children: List<InlineMdToken>) : InlineMdToken()
    data class InlineCode(val code: String) : InlineMdToken()
    data class FileLink(
        val label: String,
        val reference: FilePathReference,
        val monospace: Boolean = false,
    ) : InlineMdToken()
    data class WebLink(
        val label: String,
        val url: String,
        val monospace: Boolean = false,
    ) : InlineMdToken()
}

private val KNOWN_FILE_EXTENSIONS = setOf(
    // Source code & scripts
    "kt", "kts", "java", "ts", "tsx", "js", "jsx", "mjs", "cjs", "py", "pyi", "pyx",
    "c", "h", "cc", "cpp", "cxx", "hh", "hpp", "hxx", "cs", "fs", "go", "rs", "swift",
    "m", "mm", "dart", "rb", "php", "scala", "sc", "groovy", "gradle", "lua", "r",
    "pl", "pm", "sh", "bash", "zsh", "fish", "ps1", "psm1", "bat", "cmd", "awk",
    "sql", "graphql", "gql", "proto", "thrift", "avsc", "css", "scss", "sass", "less",
    "styl", "vue", "svelte", "astro", "elm", "ex", "exs", "erl", "hrl", "clj", "cljs",
    "hs", "ml", "mli", "nim", "zig", "v", "sol", "move", "wgsl", "glsl", "hlsl",
    // Markup, config & data
    "md", "markdown", "mdx", "mkd", "rst", "adoc", "tex", "html", "htm", "xhtml",
    "xml", "xsd", "xsl", "xslt", "plist", "svg", "json", "jsonl", "ndjson", "jsonc",
    "json5", "geojson", "har", "ipynb", "yaml", "yml", "toml", "ini", "cfg", "conf",
    "properties", "env", "dotenv", "editorconfig", "csv", "tsv", "diff", "patch",
    "cmake", "mk", "tf", "tfvars", "hcl", "nix", "lock", "pro", "proguard", "rules",
    // Text & logs
    "txt", "log", "out", "err", "srt", "vtt", "lrc", "pem", "crt", "cer", "key", "pub",
    "ics", "vcf",
    // Images, media & documents
    "png", "jpg", "jpeg", "jpe", "webp", "gif", "bmp", "ico", "heic", "heif", "avif",
    "tif", "tiff", "pdf", "docx", "xlsx", "pptx", "doc", "xls", "ppt", "odt", "ods",
    "odp", "epub", "rtf", "mp3", "wav", "ogg", "oga", "opus", "m4a", "aac", "flac",
    "amr", "wma", "mid", "midi", "weba", "mp4", "m4v", "webm", "mkv", "mov", "avi",
    "3gp", "3g2", "wmv", "flv",
    // Archives & databases
    "zip", "jar", "apk", "aab", "aar", "war", "ear", "whl", "tar", "gz", "tgz",
    "bz2", "xz", "7z", "rar", "zst", "db", "sqlite", "sqlite3", "db3",
)

private val KNOWN_EXACT_FILENAMES = setOf(
    "dockerfile", "makefile", "gnumakefile", "gradlew", "gradlew.bat", "mvnw", "mvnw.cmd",
    "readme", "license", "licence", "changelog", "notice", "authors", "contributing",
    "procfile", "gemfile", "rakefile", "podfile", "vagrantfile", "jenkinsfile", "justfile",
    "cmakelists.txt", "package.json", "tsconfig.json", "settings.json", "manifest.json",
    "composer.json", "cargo.toml", "pyproject.toml", "go.mod", "go.sum", "build.gradle",
    "build.gradle.kts", "settings.gradle", "settings.gradle.kts", "androidmanifest.xml",
    ".gitignore", ".gitattributes", ".gitmodules", ".dockerignore", ".editorconfig",
    ".env", ".env.local", ".env.example", ".env.development", ".env.production",
    ".eslintrc", ".prettierrc", ".npmrc", ".nvmrc", ".babelrc", ".browserslistrc",
)

/**
 * Common framework names or code expressions that look like `word.ext` when written
 * without a directory separator (e.g. `Node.js`, `console.log`, `res.json`, `process.env`).
 */
private val NON_FILE_CODE_IDENTIFIERS = setOf(
    "console.log", "process.env", "import.meta", "window.env", "global.env",
    "res.json", "req.json", "response.json", "request.json", "body.json", "data.json",
    "node.js", "next.js", "nuxt.js", "vue.js", "react.js", "express.js", "three.js",
    "chart.js", "d3.js", "electron.js", "svelte.js", "solid.js", "angular.js",
    "alpine.js", "preact.js", "deno.js", "bun.js", "ember.js", "backbone.js",
    "meteor.js", "nest.js", "fastify.js", "koa.js", "hono.js", "vite.js", "rollup.js",
    "webpack.js", "babel.js", "axios.js", "lodash.js", "moment.js", "day.js", "rx.js",
    "pdf.js", "highlight.js", "prism.js", "marked.js", "mermaid.js", "leaflet.js",
    "tone.js", "pixi.js", "babylon.js", "phaser.js", "matter.js", "anime.js", "gsap.js",
    "reveal.js", "paper.js", "fabric.js", "konva.js", "p5.js", "socket.io",
)

private val WEB_HOST_TLDS = setOf(
    "com", "org", "net", "io", "dev", "ai", "cn", "edu", "gov", "co", "app", "me",
    "xyz", "gg", "tv", "uk", "jp", "de", "fr", "info", "biz", "cloud", "site", "top",
)

private val UNIX_SYSTEM_ROOT_PREFIXES = listOf(
    "/users/", "/home/", "/var/", "/etc/", "/opt/", "/tmp/", "/mnt/", "/root/",
    "/volumes/", "/system/", "/library/", "/applications/", "/usr/", "/private/",
)

private val HASH_LINE_REGEX = Regex("""#L?(\d+)(?:-L?(\d+))?$""", RegexOption.IGNORE_CASE)
private val COLON_LINE_REGEX = Regex(""":(\d+)(?:-(\d+)|:(\d+)(?:-\d+(?::\d+)?)?)?$""")
private val WINDOWS_DRIVE_REGEX = Regex("""^[A-Za-z]:[/\\]""")

// Combined plain-text scanner:
// 1. Web URLs (matched first and skipped so URL segments never trigger file path matches)
// 2. Raw file:// URIs
// 3. Windows absolute paths (e.g. D:\Desktop\repo\file.kt:42)
// 4. Relative or Unix paths containing at least one / or \ (e.g. src/index.ts, ./README.md, /Users/a/b.kt#L10)
// 5. Bare filenames with known extensions or exact filenames (e.g. ChatScreen.kt:42, README.md, Dockerfile)
private val PLAIN_TEXT_SCAN_REGEX = Regex(
    """(?:https?|wss?|ftp)://[^\s<>()\[\]{}"']+""" +
        """|file://[^\s<>()\[\]{}"']+""" +
        """|[A-Za-z]:[\\/][A-Za-z0-9_.@+\-~\\/]+(?:(?:#L?\d+(?:-L?\d+)?)|(?::\d+(?:-\d+)?(?::\d+)?))?""" +
        """|(?:\.\.?[\\/]|\/)?(?:[A-Za-z0-9_.@+\-~]+[\\/])+[A-Za-z0-9_.@+\-~]+(?:(?:#L?\d+(?:-L?\d+)?)|(?::\d+(?:-\d+)?(?::\d+)?))?""" +
        """|[A-Za-z0-9_.\-]+\.[A-Za-z0-9]{1,10}(?:(?:#L?\d+(?:-L?\d+)?)|(?::\d+(?:-\d+)?(?::\d+)?))?""",
)

internal fun decodePercentUtf8(input: String): String {
    if (!input.contains('%')) return input
    val out = ByteArrayOutputStream(input.length)
    var i = 0
    val len = input.length
    while (i < len) {
        val c = input[i]
        if (c == '%' && i + 2 < len) {
            val hi = Character.digit(input[i + 1], 16)
            val lo = Character.digit(input[i + 2], 16)
            if (hi >= 0 && lo >= 0) {
                out.write((hi shl 4) or lo)
                i += 3
                continue
            }
        }
        val bytes = c.toString().toByteArray(Charsets.UTF_8)
        out.write(bytes)
        i++
    }
    return out.toString(Charsets.UTF_8.name())
}

/**
 * Parses a raw target string (from a Markdown link, `@[path]`, inline code, or plain text)
 * into a [FilePathReference] if it represents a valid local/workspace file path.
 *
 * @param requireFileHint when true, rejects ambiguous bare strings without a known extension or filename.
 * @param allowBareFilename when true, permits single filenames without directory separators (e.g. `ChatScreen.kt`).
 */
fun parseFilePathReference(
    rawTarget: String,
    requireFileHint: Boolean = true,
    allowBareFilename: Boolean = true,
): FilePathReference? {
    var trimmed = rawTarget.trim()
    if (trimmed.isEmpty()) return null
    if (trimmed.startsWith("<") && trimmed.endsWith(">") && trimmed.length > 2) {
        trimmed = trimmed.substring(1, trimmed.length - 1).trim()
    }
    if (trimmed.length >= 2 &&
        ((trimmed.startsWith('"') && trimmed.endsWith('"')) || (trimmed.startsWith('\'') && trimmed.endsWith('\'')))
    ) {
        trimmed = trimmed.substring(1, trimmed.length - 1).trim()
    }
    if (trimmed.isEmpty() || trimmed.any { it == '\n' || it == '\r' || it == '\t' }) return null

    val lower = trimmed.lowercase()
    if (lower.startsWith("http://") ||
        lower.startsWith("https://") ||
        lower.startsWith("mailto:") ||
        lower.startsWith("tel:") ||
        lower.startsWith("ws://") ||
        lower.startsWith("wss://") ||
        lower.startsWith("ftp://") ||
        lower.startsWith("javascript:") ||
        lower.startsWith("data:") ||
        lower.startsWith("conversation://") ||
        trimmed.startsWith("#")
    ) {
        return null
    }

    var isFileUri = false
    var working = trimmed
    if (lower.startsWith("file://")) {
        isFileUri = true
        working = working.substring(7)
        if (working.startsWith("localhost/", ignoreCase = true)) {
            working = working.substring("localhost".length)
        }
    }

    // Extract optional #L10-L20 or #10-20 suffix before decoding path
    var startLine: Int? = null
    var endLine: Int? = null
    val hashMatch = HASH_LINE_REGEX.find(working)
    if (hashMatch != null) {
        val parsedStart = hashMatch.groupValues[1].toIntOrNull()
        val parsedEnd = hashMatch.groupValues[2].toIntOrNull()
        if (parsedStart != null && parsedStart in 1..10_000_000) {
            startLine = parsedStart
            endLine = parsedEnd?.takeIf { it in parsedStart..10_000_000 }
            working = working.substring(0, hashMatch.range.first)
        }
    } else if (isFileUri && working.contains('#')) {
        // Strip non-line URI fragment from file:// URLs
        working = working.substringBefore('#')
    }

    if (isFileUri) {
        working = working.substringBefore('?')
        working = decodePercentUtf8(working)
        // file:///d:/foo -> d:/foo
        if (working.length >= 3 && working[0] == '/' && working[1].isLetter() && working[2] == ':') {
            working = working.substring(1)
        }
    }

    // Extract optional :42, :42-60, or :42:10 suffix (protecting Windows drive letter D:)
    if (startLine == null) {
        val colonMatch = COLON_LINE_REGEX.find(working)
        if (colonMatch != null && colonMatch.range.first > 1) {
            val candidateBase = working.substring(0, colonMatch.range.first)
            if (candidateBase.isNotBlank() && !candidateBase.endsWith("/") && !candidateBase.endsWith("\\")) {
                val parsedStart = colonMatch.groupValues[1].toIntOrNull()
                val parsedEnd = colonMatch.groupValues[2].toIntOrNull()
                if (parsedStart != null && parsedStart in 1..10_000_000) {
                    startLine = parsedStart
                    endLine = parsedEnd?.takeIf { it in parsedStart..10_000_000 }
                    working = candidateBase
                }
            }
        }
    }

    working = working.trim()
    if (working.isEmpty() || working == "." || working == ".." || working == "/" || working == "\\") {
        return null
    }
    // Reject obvious directory paths (trailing slash)
    if (working.endsWith("/") || working.endsWith("\\")) return null

    // Reject shell/code syntax characters when heuristic checking is active
    if (requireFileHint && !isFileUri) {
        if (working.startsWith("-")) return null
        val forbidden = charArrayOf('|', ';', '&', '>', '<', '=', '(', ')', '{', '}', '[', ']', '$', '!', '?', '*', ',')
        if (working.any { it in forbidden }) return null
        // Spaces in non-file:// candidates are only allowed inside Windows drive paths (e.g. C:\Program Files\...)
        if (working.contains(' ') && !WINDOWS_DRIVE_REGEX.containsMatchIn(working)) return null
    }

    val normalized = working.replace('\\', '/')
    val hasSeparator = normalized.contains('/')
    val fileName = normalized.substringAfterLast('/')
    if (fileName.isBlank() || fileName == "." || fileName == "..") return null

    if (requireFileHint && !isFileUri) {
        if (hasSeparator) {
            // Reject domain-like paths such as github.com/owner/repo/README.md
            val firstSegment = normalized.removePrefix("./").removePrefix("../").removePrefix("/").substringBefore('/')
            val firstLower = firstSegment.lowercase()
            if (firstLower == "localhost" || firstLower.startsWith("www.")) return null
            if (firstLower.contains('.') && firstLower.substringAfterLast('.') in WEB_HOST_TLDS) return null
        } else {
            if (!allowBareFilename) return null
            if (fileName.lowercase() in NON_FILE_CODE_IDENTIFIERS) return null
        }

        if (!looksLikeFileName(fileName, hasLineHint = startLine != null)) {
            return null
        }
    }

    return FilePathReference(
        rawPath = normalized,
        startLine = startLine,
        endLine = endLine,
    )
}

private fun looksLikeFileName(fileName: String, hasLineHint: Boolean): Boolean {
    val lower = fileName.lowercase()
    if (lower in KNOWN_EXACT_FILENAMES) return true

    // Multi-part archive extensions
    if (lower.endsWith(".tar.gz") || lower.endsWith(".tar.bz2") || lower.endsWith(".tar.xz")) {
        return lower.length > 7
    }

    val dotIdx = lower.lastIndexOf('.')
    if (dotIdx <= 0 || dotIdx == lower.lastIndex) return false
    val stem = lower.substring(0, dotIdx)
    val ext = lower.substring(dotIdx + 1)

    // Reject purely numeric stems like "1.0" or "v1.2" or IP-like tokens
    if (stem.all { it.isDigit() || it == '.' }) return false
    if (ext in KNOWN_FILE_EXTENSIONS) return true

    // If an explicit line number was attached (e.g. foo.custom:42), accept alphabetic extensions
    if (hasLineHint && ext.length in 1..6 && ext.all { it.isLetter() }) return true
    return false
}

/**
 * Tokenizes an inline Markdown string (paragraph/heading/bullet/quote) into structured tokens,
 * parsing `[label](target)` links, `@[path]` mentions, inline code file paths, and plain-text file paths.
 */
internal fun tokenizeInlineMarkdown(
    text: String,
    enableFileLinks: Boolean = true,
    depth: Int = 0,
): List<InlineMdToken> {
    if (text.isEmpty()) return emptyList()
    val tokens = mutableListOf<InlineMdToken>()
    val plainBuf = StringBuilder()

    fun flushPlain() {
        if (plainBuf.isEmpty()) return
        val chunk = plainBuf.toString()
        plainBuf.clear()
        if (enableFileLinks) {
            tokens.addAll(tokenizePlainTextPaths(chunk))
        } else {
            tokens.add(InlineMdToken.Text(chunk))
        }
    }

    var i = 0
    val n = text.length
    while (i < n) {
        when {
            // 1. Bold **...**
            depth < 3 && text.startsWith("**", i) -> {
                val end = text.indexOf("**", i + 2)
                if (end > i + 2) {
                    flushPlain()
                    val inner = text.substring(i + 2, end)
                    tokens.add(
                        InlineMdToken.Bold(
                            tokenizeInlineMarkdown(inner, enableFileLinks = enableFileLinks, depth = depth + 1),
                        ),
                    )
                    i = end + 2
                } else {
                    plainBuf.append("**")
                    i += 2
                }
            }

            // 2. Inline code `...`
            text[i] == '`' -> {
                val end = text.indexOf('`', i + 1)
                if (end > i + 1) {
                    flushPlain()
                    val code = text.substring(i + 1, end)
                    val fileRef = if (enableFileLinks) {
                        parseFilePathReference(code, requireFileHint = true, allowBareFilename = true)
                    } else {
                        null
                    }
                    if (fileRef != null) {
                        tokens.add(
                            InlineMdToken.FileLink(
                                label = code.trim(),
                                reference = fileRef,
                                monospace = true,
                            ),
                        )
                    } else {
                        tokens.add(InlineMdToken.InlineCode(code))
                    }
                    i = end + 1
                } else {
                    plainBuf.append('`')
                    i++
                }
            }

            // 3. Antigravity @[path] mention
            enableFileLinks && text[i] == '@' && i + 1 < n && text[i + 1] == '[' -> {
                val closeBracket = text.indexOf(']', i + 2)
                val followedByParen = closeBracket in (i + 2) until (n - 1) && text[closeBracket + 1] == '('
                if (closeBracket > i + 2 && !followedByParen) {
                    val inner = text.substring(i + 2, closeBracket)
                    val ref = parseFilePathReference(inner, requireFileHint = false, allowBareFilename = true)
                    if (ref != null) {
                        flushPlain()
                        tokens.add(
                            InlineMdToken.FileLink(
                                label = "@[${inner.trim()}]",
                                reference = ref,
                                monospace = true,
                            ),
                        )
                        i = closeBracket + 1
                        continue
                    }
                }
                plainBuf.append('@')
                i++
            }

            // 4. Markdown links [label](target) and images ![alt](target)
            (text[i] == '[' || (text[i] == '!' && i + 1 < n && text[i + 1] == '[')) -> {
                val isImage = text[i] == '!'
                val bracketStart = if (isImage) i + 1 else i
                val parsedLink = parseMarkdownLinkAt(text, bracketStart)
                if (parsedLink != null) {
                    val (rawLabel, rawTarget, nextIndex) = parsedLink
                    val trimmedLabel = rawLabel.trim()
                    val isCodeLabel = trimmedLabel.length >= 2 && trimmedLabel.startsWith('`') && trimmedLabel.endsWith('`')
                    val cleanLabel = if (isCodeLabel) {
                        trimmedLabel.substring(1, trimmedLabel.length - 1).trim()
                    } else {
                        trimmedLabel
                    }
                    val trimmedTarget = rawTarget.trim().removeSurrounding("<", ">").trim()
                    val targetLower = trimmedTarget.lowercase()
                    when {
                        targetLower.startsWith("http://") || targetLower.startsWith("https://") || targetLower.startsWith("mailto:") -> {
                            flushPlain()
                            tokens.add(
                                InlineMdToken.WebLink(
                                    label = cleanLabel.ifBlank { trimmedTarget },
                                    url = trimmedTarget,
                                    monospace = isCodeLabel,
                                ),
                            )
                            i = nextIndex
                        }
                        enableFileLinks -> {
                            val ref = parseFilePathReference(
                                rawTarget = trimmedTarget,
                                requireFileHint = false,
                                allowBareFilename = true,
                            )
                            if (ref != null) {
                                flushPlain()
                                val displayLabel = cleanLabel.ifBlank {
                                    val base = ref.rawPath.substringAfterLast('/')
                                    val lineSuffix = ref.lineLabel?.let { ":$it" }.orEmpty()
                                    "$base$lineSuffix"
                                }
                                tokens.add(
                                    InlineMdToken.FileLink(
                                        label = displayLabel,
                                        reference = ref,
                                        monospace = isCodeLabel,
                                    ),
                                )
                                i = nextIndex
                            } else {
                                plainBuf.append(text[i])
                                i++
                            }
                        }
                        else -> {
                            plainBuf.append(text[i])
                            i++
                        }
                    }
                } else {
                    plainBuf.append(text[i])
                    i++
                }
            }

            // 5. Italic *...*
            depth < 3 && text[i] == '*' && i + 1 < n && text[i + 1] != ' ' && text[i + 1] != '*' -> {
                val end = text.indexOf('*', i + 1)
                if (end > i + 1) {
                    flushPlain()
                    val inner = text.substring(i + 1, end)
                    tokens.add(
                        InlineMdToken.Italic(
                            tokenizeInlineMarkdown(inner, enableFileLinks = enableFileLinks, depth = depth + 1),
                        ),
                    )
                    i = end + 1
                } else {
                    plainBuf.append('*')
                    i++
                }
            }

            else -> {
                plainBuf.append(text[i])
                i++
            }
        }
    }

    flushPlain()
    return tokens
}

private data class ParsedMdLink(
    val label: String,
    val target: String,
    val endExclusive: Int,
)

private fun parseMarkdownLinkAt(text: String, bracketStart: Int): ParsedMdLink? {
    val n = text.length
    if (bracketStart >= n || text[bracketStart] != '[') return null

    // Find matching ']' allowing nested brackets (bounded to prevent excessive scanning)
    var bracketDepth = 0
    var closeBracket = -1
    val maxBracketScan = minOf(n, bracketStart + 300)
    var i = bracketStart
    while (i < maxBracketScan) {
        val ch = text[i]
        if (ch == '\n') return null
        if (ch == '[') bracketDepth++
        else if (ch == ']') {
            bracketDepth--
            if (bracketDepth == 0) {
                closeBracket = i
                break
            }
        }
        i++
    }
    if (closeBracket <= bracketStart + 1 || closeBracket + 1 >= n || text[closeBracket + 1] != '(') {
        return null
    }

    // Find matching ')' allowing balanced parentheses inside paths
    var parenDepth = 0
    var closeParen = -1
    val maxParenScan = minOf(n, closeBracket + 1 + 600)
    var j = closeBracket + 1
    while (j < maxParenScan) {
        val ch = text[j]
        if (ch == '\n') return null
        if (ch == '(') parenDepth++
        else if (ch == ')') {
            parenDepth--
            if (parenDepth == 0) {
                closeParen = j
                break
            }
        }
        j++
    }
    if (closeParen <= closeBracket + 2) return null

    val label = text.substring(bracketStart + 1, closeBracket)
    val target = text.substring(closeBracket + 2, closeParen)
    if (target.isBlank()) return null
    return ParsedMdLink(label = label, target = target, endExclusive = closeParen + 1)
}

private fun tokenizePlainTextPaths(text: String): List<InlineMdToken> {
    if (text.isEmpty()) return emptyList()
    val result = mutableListOf<InlineMdToken>()
    var cursor = 0

    for (match in PLAIN_TEXT_SCAN_REGEX.findAll(text)) {
        if (match.range.first < cursor) continue
        val rawMatch = match.value
        val matchStart = match.range.first

        // Skip web URLs completely without turning their path segments into file links
        val lower = rawMatch.lowercase()
        if (lower.startsWith("http://") ||
            lower.startsWith("https://") ||
            lower.startsWith("ws://") ||
            lower.startsWith("wss://") ||
            lower.startsWith("ftp://")
        ) {
            continue
        }

        // Trim trailing sentence punctuation (e.g. "ChatScreen.kt." or "src/index.ts,")
        val trimmedValue = trimTrailingPathPunctuation(rawMatch)
        if (trimmedValue.isEmpty()) continue
        val effectiveEnd = matchStart + trimmedValue.length

        // Check left boundary: do not split in the middle of an identifier, email, or URL
        if (matchStart > 0) {
            val prev = text[matchStart - 1]
            if (isAsciiIdentChar(prev) || prev == '@' || prev == '.' || prev == '\\') {
                continue
            }
            if (prev == '/' && !trimmedValue.startsWith("/")) {
                continue
            }
            if (prev == ':' && matchStart >= 2 && text.substring(maxOf(0, matchStart - 3), matchStart).endsWith("://")) {
                continue
            }
        }

        // Check right boundary: do not match prefix of a longer ASCII identifier or path
        if (effectiveEnd < text.length) {
            val next = text[effectiveEnd]
            if (isAsciiIdentChar(next) || next == '/' || next == '\\') {
                continue
            }
        }

        val ref = parseFilePathReference(
            rawTarget = trimmedValue,
            requireFileHint = true,
            allowBareFilename = true,
        ) ?: continue

        if (matchStart > cursor) {
            result.add(InlineMdToken.Text(text.substring(cursor, matchStart)))
        }
        result.add(
            InlineMdToken.FileLink(
                label = trimmedValue,
                reference = ref,
                monospace = false,
            ),
        )
        cursor = effectiveEnd
    }

    if (cursor < text.length) {
        result.add(InlineMdToken.Text(text.substring(cursor)))
    }
    return result
}

private fun isAsciiIdentChar(c: Char): Boolean =
    (c in 'a'..'z') || (c in 'A'..'Z') || (c in '0'..'9') || c == '_'

private fun trimTrailingPathPunctuation(candidate: String): String {
    var end = candidate.length
    while (end > 0) {
        val last = candidate[end - 1]
        if (last in charArrayOf('.', ',', ';', ':', '!', '?', ')', ']', '}', '\'', '"')) {
            end--
        } else {
            break
        }
    }
    return candidate.substring(0, end)
}

/**
 * Resolves a [FilePathReference] against the selected workspace and trusted workspace list.
 * Supports:
 * - Relative paths (`android-app/app/.../ChatScreen.kt`, `./README.md`, `ChatScreen.kt`)
 * - Absolute Windows paths (`D:\Desktop\antigravity-app\pc-bridge\src\index.ts`)
 * - Absolute Unix paths (`/Users/dev/project/src/index.ts`)
 * - Repo-root-style leading slash paths (`/pc-bridge/src/index.ts`) on Windows workspaces
 * - Paths inside any other trusted workspace (prefers longest matching prefix)
 */
fun resolveWorkspaceFileTarget(
    reference: FilePathReference,
    selectedWorkspace: String,
    trustedWorkspaces: List<String> = emptyList(),
): ResolvedFileTarget? {
    val cleanRaw = reference.rawPath.trim().replace('\\', '/').trimEnd('/')
    if (cleanRaw.isBlank()) return null

    val isWindowsAbs = WINDOWS_DRIVE_REGEX.containsMatchIn(cleanRaw)
    val isUnixAbs = cleanRaw.startsWith("/")

    val allWorkspaces = buildList {
        if (selectedWorkspace.isNotBlank()) add(selectedWorkspace)
        trustedWorkspaces.forEach { ws ->
            if (ws.isNotBlank() && none { it.equals(ws, ignoreCase = true) }) {
                add(ws)
            }
        }
    }

    if (isWindowsAbs || isUnixAbs) {
        // Prefer the longest matching trusted workspace prefix
        val matched = allWorkspaces
            .map { ws -> ws to ws.trim().replace('\\', '/').trimEnd('/') }
            .filter { (_, normWs) -> normWs.isNotEmpty() }
            .sortedByDescending { (_, normWs) -> normWs.length }
            .firstNotNullOfOrNull { (origWs, normWs) ->
                val caseInsensitive = isWindowsAbs || WINDOWS_DRIVE_REGEX.containsMatchIn(normWs)
                val prefixWithSlash = "$normWs/"
                if (cleanRaw.startsWith(prefixWithSlash, ignoreCase = caseInsensitive)) {
                    val rel = cleanRaw.substring(prefixWithSlash.length).trimStart('/')
                    if (rel.isNotBlank()) origWs to rel else null
                } else {
                    null
                }
            }

        if (matched != null) {
            val (ws, rel) = matched
            return ResolvedFileTarget(
                workspace = ws,
                relativePath = rel,
                fileName = rel.substringAfterLast('/'),
                startLine = reference.startLine,
                endLine = reference.endLine,
                isOutsideTrustedWorkspaces = false,
                originalPath = cleanRaw,
            )
        }

        // Treat non-system Unix leading-slash paths (e.g. "/pc-bridge/src/index.ts") on Windows
        // workspaces as workspace-relative paths.
        val lowerClean = cleanRaw.lowercase()
        val looksLikeUnixSystemAbs = UNIX_SYSTEM_ROOT_PREFIXES.any { lowerClean.startsWith(it) }
        if (isUnixAbs && !looksLikeUnixSystemAbs && selectedWorkspace.isNotBlank()) {
            val rel = cleanRaw.trimStart('/')
            if (rel.isNotBlank()) {
                return ResolvedFileTarget(
                    workspace = selectedWorkspace,
                    relativePath = rel,
                    fileName = rel.substringAfterLast('/'),
                    startLine = reference.startLine,
                    endLine = reference.endLine,
                    isOutsideTrustedWorkspaces = false,
                    originalPath = cleanRaw,
                )
            }
        }

        // Absolute path outside all trusted workspaces
        val fallbackName = cleanRaw.substringAfterLast('/').ifBlank { cleanRaw }
        return ResolvedFileTarget(
            workspace = selectedWorkspace,
            relativePath = cleanRaw,
            fileName = fallbackName,
            startLine = reference.startLine,
            endLine = reference.endLine,
            isOutsideTrustedWorkspaces = true,
            originalPath = cleanRaw,
        )
    }

    // Relative path
    var rel = cleanRaw
    while (rel.startsWith("./")) {
        rel = rel.removePrefix("./")
    }
    if (rel.isBlank()) return null

    return ResolvedFileTarget(
        workspace = selectedWorkspace,
        relativePath = rel,
        fileName = rel.substringAfterLast('/'),
        startLine = reference.startLine,
        endLine = reference.endLine,
        isOutsideTrustedWorkspaces = false,
        originalPath = cleanRaw,
    )
}

/**
 * Selects the best workspace file entry from search results when a direct path lookup fails
 * (for example, clicking a bare filename like `ChatScreen.kt` or partial path `src/workspace.ts`).
 */
fun pickBestWorkspaceSearchMatch(
    entries: List<FileEntry>,
    requestedPath: String,
): FileEntry? {
    val cleanReq = requestedPath.trim().replace('\\', '/').trimStart('/').removePrefix("./")
    if (cleanReq.isBlank()) return null
    val files = entries.filter { !it.isDirectory }
    if (files.isEmpty()) return null

    // 1. Exact relative path match
    files.firstOrNull { it.relativePath.replace('\\', '/').equals(cleanReq, ignoreCase = true) }?.let { return it }

    // 2. Exact suffix path match (e.g. "src/workspace.ts" -> "pc-bridge/src/workspace.ts")
    val suffix = "/$cleanReq"
    val suffixMatches = files.filter { it.relativePath.replace('\\', '/').endsWith(suffix, ignoreCase = true) }
    if (suffixMatches.isNotEmpty()) {
        return suffixMatches.minWithOrNull(
            compareBy<FileEntry> { !it.relativePath.replace('\\', '/').endsWith(suffix, ignoreCase = false) }
                .thenBy { it.relativePath.length },
        )
    }

    // 3. Bare filename match (only when requestedPath had no directory component)
    if (!cleanReq.contains('/')) {
        val nameMatches = files.filter { it.name.equals(cleanReq, ignoreCase = true) }
        if (nameMatches.isNotEmpty()) {
            return nameMatches.minWithOrNull(
                compareBy<FileEntry> { it.name != cleanReq }
                    .thenBy { it.relativePath.length },
            )
        }
    }

    return null
}
