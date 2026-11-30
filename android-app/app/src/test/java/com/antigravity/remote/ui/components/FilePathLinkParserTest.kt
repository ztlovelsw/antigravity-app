package com.antigravity.remote.ui.components

import com.antigravity.remote.data.FileEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FilePathLinkParserTest {

    @Test
    fun `parses file URIs with Windows drives, Unix paths, percent encoding, and line ranges`() {
        val winRef = parseFilePathReference("file:///d:/Desktop/antigravity-app/android-app/ChatScreen.kt#L10-L25")
        assertNotNull(winRef)
        assertEquals("d:/Desktop/antigravity-app/android-app/ChatScreen.kt", winRef!!.rawPath)
        assertEquals(10, winRef.startLine)
        assertEquals(25, winRef.endLine)
        assertEquals("L10-L25", winRef.lineLabel)

        val encodedRef = parseFilePathReference("file:///C:/My%20Docs/%E8%AF%B4%E6%98%8E+v1.md#L5")
        assertNotNull(encodedRef)
        assertEquals("C:/My Docs/说明+v1.md", encodedRef!!.rawPath)
        assertEquals(5, encodedRef.startLine)
        assertNull(encodedRef.endLine)

        val unixRef = parseFilePathReference("file:///Users/alice/repo/src/index.ts#L42")
        assertNotNull(unixRef)
        assertEquals("/Users/alice/repo/src/index.ts", unixRef!!.rawPath)
        assertEquals(42, unixRef.startLine)

        val localhostRef = parseFilePathReference("file://localhost/Users/alice/repo/README.md")
        assertNotNull(localhostRef)
        assertEquals("/Users/alice/repo/README.md", localhostRef!!.rawPath)
    }

    @Test
    fun `parses colon line numbers without breaking Windows drive letters`() {
        val ref1 = parseFilePathReference("""D:\Desktop\antigravity-app\pc-bridge\src\workspace.ts:600-615""")
        assertNotNull(ref1)
        assertEquals("D:/Desktop/antigravity-app/pc-bridge/src/workspace.ts", ref1!!.rawPath)
        assertEquals(600, ref1.startLine)
        assertEquals(615, ref1.endLine)

        val ref2 = parseFilePathReference("""D:\Desktop\antigravity-app\README.md""")
        assertNotNull(ref2)
        assertEquals("D:/Desktop/antigravity-app/README.md", ref2!!.rawPath)
        assertNull(ref2.startLine)

        val ref3 = parseFilePathReference("src/index.ts:42:10")
        assertNotNull(ref3)
        assertEquals("src/index.ts", ref3!!.rawPath)
        assertEquals(42, ref3.startLine)
        assertNull(ref3.endLine)
    }

    @Test
    fun `tokenizes markdown file links, web links, mentions, and inline code accurately`() {
        val md = "查看 [`ChatScreen.kt`](file:///d:/repo/ChatScreen.kt#L12-L20)、" +
            "[文档](https://example.com/docs/guide.md)、@[pc-bridge/src/index.ts] 和 `src/workspace.ts:42`。"
        val tokens = tokenizeInlineMarkdown(md, enableFileLinks = true)

        val fileLinks = tokens.filterIsInstance<InlineMdToken.FileLink>()
        assertEquals(3, fileLinks.size)

        assertEquals("ChatScreen.kt", fileLinks[0].label)
        assertTrue(fileLinks[0].monospace)
        assertEquals("d:/repo/ChatScreen.kt", fileLinks[0].reference.rawPath)
        assertEquals(12, fileLinks[0].reference.startLine)
        assertEquals(20, fileLinks[0].reference.endLine)

        assertEquals("@[pc-bridge/src/index.ts]", fileLinks[1].label)
        assertEquals("pc-bridge/src/index.ts", fileLinks[1].reference.rawPath)

        assertEquals("src/workspace.ts:42", fileLinks[2].label)
        assertTrue(fileLinks[2].monospace)
        assertEquals("src/workspace.ts", fileLinks[2].reference.rawPath)
        assertEquals(42, fileLinks[2].reference.startLine)

        val webLinks = tokens.filterIsInstance<InlineMdToken.WebLink>()
        assertEquals(1, webLinks.size)
        assertEquals("文档", webLinks[0].label)
        assertEquals("https://example.com/docs/guide.md", webLinks[0].url)
    }

    @Test
    fun `tokenizes plain-text file paths including Chinese adjacency and trailing punctuation`() {
        val text = "已修改android-app/app/build.gradle.kts和ChatScreen.kt:466，同时更新了 D:\\Desktop\\antigravity-app\\README.md。"
        val tokens = tokenizeInlineMarkdown(text, enableFileLinks = true)
        val fileLinks = tokens.filterIsInstance<InlineMdToken.FileLink>()

        assertEquals(3, fileLinks.size)
        assertEquals("android-app/app/build.gradle.kts", fileLinks[0].reference.rawPath)
        assertEquals("ChatScreen.kt", fileLinks[1].reference.rawPath)
        assertEquals(466, fileLinks[1].reference.startLine)
        assertEquals("D:/Desktop/antigravity-app/README.md", fileLinks[2].reference.rawPath)
    }

    @Test
    fun `parses bold and italic nested file links`() {
        val text = "1. **[MarkdownContent.kt](file:///d:/repo/MarkdownContent.kt#L50)** 和 **src/index.ts**"
        val tokens = tokenizeInlineMarkdown(text, enableFileLinks = true)
        val boldTokens = tokens.filterIsInstance<InlineMdToken.Bold>()
        assertEquals(2, boldTokens.size)

        val firstLink = boldTokens[0].children.filterIsInstance<InlineMdToken.FileLink>().single()
        assertEquals("MarkdownContent.kt", firstLink.label)
        assertEquals("d:/repo/MarkdownContent.kt", firstLink.reference.rawPath)
        assertEquals(50, firstLink.reference.startLine)

        val secondLink = boldTokens[1].children.filterIsInstance<InlineMdToken.FileLink>().single()
        assertEquals("src/index.ts", secondLink.reference.rawPath)
    }

    @Test
    fun `avoids false positives on URLs, shell commands, code idioms, dates, and API paths`() {
        val text = "请运行 `git status` 或 `npm run build`，避免 `console.log` / `process.env` / `res.json` / `state.filePreview`。" +
            "参考 https://github.com/user/repo/blob/main/src/index.ts 或 github.com/user/repo/README.md，" +
            "支持 Node.js、Vue.js、2026/11/29、input/output、text/html、application/json、/api/workspace/file、/plan、100.64.0.3:18765、v1.1.0 和 com.antigravity.remote.MainActivity。"
        val tokens = tokenizeInlineMarkdown(text, enableFileLinks = true)
        val fileLinks = tokens.filterIsInstance<InlineMdToken.FileLink>()
        assertTrue("Expected no false-positive file links, got: $fileLinks", fileLinks.isEmpty())
    }

    @Test
    fun `resolves absolute and relative paths against selected and trusted workspaces`() {
        val selected = """D:\Desktop\antigravity-app"""
        val trusted = listOf("""D:\Desktop""", """D:\Desktop\antigravity-app""", """D:\Desktop\other-repo""")

        // Longest matching trusted workspace wins
        val absInSelected = resolveWorkspaceFileTarget(
            FilePathReference("d:/Desktop/antigravity-app/pc-bridge/src/workspace.ts", startLine = 10, endLine = 20),
            selectedWorkspace = selected,
            trustedWorkspaces = trusted,
        )
        assertNotNull(absInSelected)
        assertFalse(absInSelected!!.isOutsideTrustedWorkspaces)
        assertEquals(selected, absInSelected.workspace)
        assertEquals("pc-bridge/src/workspace.ts", absInSelected.relativePath)
        assertEquals("workspace.ts", absInSelected.fileName)
        assertEquals(10, absInSelected.startLine)
        assertEquals(20, absInSelected.endLine)

        // Absolute path inside another trusted workspace
        val absInOther = resolveWorkspaceFileTarget(
            FilePathReference("D:/Desktop/other-repo/src/app.ts"),
            selectedWorkspace = selected,
            trustedWorkspaces = trusted,
        )
        assertNotNull(absInOther)
        assertFalse(absInOther!!.isOutsideTrustedWorkspaces)
        assertEquals("""D:\Desktop\other-repo""", absInOther.workspace)
        assertEquals("src/app.ts", absInOther.relativePath)

        // Absolute path outside all trusted workspaces
        val absOutside = resolveWorkspaceFileTarget(
            FilePathReference("C:/Users/20151/secret/notes.md"),
            selectedWorkspace = selected,
            trustedWorkspaces = trusted,
        )
        assertNotNull(absOutside)
        assertTrue(absOutside!!.isOutsideTrustedWorkspaces)

        // Repo-root style leading slash on Windows workspace
        val leadingSlash = resolveWorkspaceFileTarget(
            FilePathReference("/pc-bridge/src/index.ts"),
            selectedWorkspace = selected,
            trustedWorkspaces = trusted,
        )
        assertNotNull(leadingSlash)
        assertFalse(leadingSlash!!.isOutsideTrustedWorkspaces)
        assertEquals("pc-bridge/src/index.ts", leadingSlash.relativePath)

        // Relative path with ./
        val rel = resolveWorkspaceFileTarget(
            FilePathReference("./README.md"),
            selectedWorkspace = selected,
            trustedWorkspaces = trusted,
        )
        assertNotNull(rel)
        assertFalse(rel!!.isOutsideTrustedWorkspaces)
        assertEquals("README.md", rel.relativePath)
    }

    @Test
    fun `picks best fallback search match for bare filenames and partial paths`() {
        val entries = listOf(
            FileEntry(name = "ChatScreen.kt", relativePath = "android-app/app/src/main/java/com/antigravity/remote/ui/screens/ChatScreen.kt"),
            FileEntry(name = "workspace.ts", relativePath = "pc-bridge/src/workspace.ts"),
            FileEntry(name = "workspace.ts", relativePath = "pc-bridge/src/nested/workspace.ts"),
            FileEntry(name = "src", relativePath = "pc-bridge/src", isDirectory = true),
        )

        val bareMatch = pickBestWorkspaceSearchMatch(entries, "ChatScreen.kt")
        assertEquals(
            "android-app/app/src/main/java/com/antigravity/remote/ui/screens/ChatScreen.kt",
            bareMatch?.relativePath,
        )

        val partialMatch = pickBestWorkspaceSearchMatch(entries, "src/workspace.ts")
        assertEquals("pc-bridge/src/workspace.ts", partialMatch?.relativePath)

        val nonMatchingDir = pickBestWorkspaceSearchMatch(entries, "other/workspace.ts")
        assertNull(nonMatchingDir)
    }
}
