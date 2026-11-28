package com.antigravity.remote.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import com.antigravity.remote.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

object AppMetadata {
    const val APP_NAME = "Antigravity Remote"
    const val REPO_OWNER = "ztlovelsw"
    const val REPO_NAME = "antigravity-app"
    const val AUTHOR_NAME = "ztlovelsw"
    const val AUTHOR_URL = "https://github.com/ztlovelsw"
    const val REPO_URL = "https://github.com/ztlovelsw/antigravity-app"
    const val RELEASES_URL = "https://github.com/ztlovelsw/antigravity-app/releases"
    const val LATEST_RELEASE_API = "https://api.github.com/repos/ztlovelsw/antigravity-app/releases/latest"
    const val RELEASES_LIST_API = "https://api.github.com/repos/ztlovelsw/antigravity-app/releases?per_page=10"
}

@Serializable
private data class GitHubReleaseAssetDto(
    val name: String = "",
    val size: Long = 0L,
    @SerialName("browser_download_url")
    val browserDownloadUrl: String = "",
    @SerialName("content_type")
    val contentType: String = "",
)

@Serializable
private data class GitHubReleaseDto(
    @SerialName("tag_name")
    val tagName: String = "",
    val name: String = "",
    val body: String = "",
    @SerialName("html_url")
    val htmlUrl: String = "",
    @SerialName("published_at")
    val publishedAt: String = "",
    val prerelease: Boolean = false,
    val draft: Boolean = false,
    val assets: List<GitHubReleaseAssetDto> = emptyList(),
)

data class AppReleaseInfo(
    val tagName: String,
    val versionName: String,
    val title: String,
    val releaseNotes: String,
    val htmlUrl: String,
    val publishedAt: String,
    val isPrerelease: Boolean,
    val apkAssetName: String?,
    val apkDownloadUrl: String?,
    val apkSizeBytes: Long,
    val sha256AssetUrl: String?,
)

enum class AppUpdateStatus {
    IDLE,
    CHECKING,
    UP_TO_DATE,
    UPDATE_AVAILABLE,
    DOWNLOADING,
    READY_TO_INSTALL,
    NEEDS_INSTALL_PERMISSION,
    ERROR,
}

data class AppUpdateState(
    val status: AppUpdateStatus = AppUpdateStatus.IDLE,
    val currentVersion: String = BuildConfig.VERSION_NAME,
    val currentVersionCode: Int = BuildConfig.VERSION_CODE,
    val latestRelease: AppReleaseInfo? = null,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val downloadedApkPath: String? = null,
    val errorMessage: String? = null,
    val lastCheckedAtMs: Long? = null,
) {
    val hasUpdate: Boolean
        get() = status == AppUpdateStatus.UPDATE_AVAILABLE ||
            status == AppUpdateStatus.DOWNLOADING ||
            status == AppUpdateStatus.READY_TO_INSTALL ||
            status == AppUpdateStatus.NEEDS_INSTALL_PERMISSION

    val downloadProgress: Float
        get() = if (totalBytes > 0L) (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
}

enum class ApkInstallLaunchResult {
    LAUNCHED,
    NEEDS_PERMISSION,
    FILE_MISSING,
    FAILED,
}

object AppUpdater {
    private const val UPDATE_CACHE_DIR = "app_updates"
    private const val USER_AGENT = "AntigravityRemote/${BuildConfig.VERSION_NAME}"

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val apiClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(25, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private val downloadClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .callTimeout(0, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    suspend fun checkLatestRelease(): Result<AppReleaseInfo?> = withContext(Dispatchers.IO) {
        runCatching {
            val latest = fetchSingleRelease(AppMetadata.LATEST_RELEASE_API)
            val chosen = latest ?: fetchFirstPublishedRelease(AppMetadata.RELEASES_LIST_API)
            chosen?.toReleaseInfo()
        }
    }

    private fun fetchSingleRelease(url: String): GitHubReleaseDto? {
        val req = Request.Builder()
            .url(url)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", USER_AGENT)
            .build()
        apiClient.newCall(req).execute().use { resp ->
            if (resp.code == 404) return null
            if (!resp.isSuccessful) {
                throw IOException(formatGitHubHttpError(resp.code))
            }
            val body = resp.body?.string().orEmpty()
            if (body.isBlank()) return null
            return json.decodeFromString<GitHubReleaseDto>(body).takeIf { !it.draft }
        }
    }

    private fun fetchFirstPublishedRelease(url: String): GitHubReleaseDto? {
        val req = Request.Builder()
            .url(url)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", USER_AGENT)
            .build()
        apiClient.newCall(req).execute().use { resp ->
            if (resp.code == 404) return null
            if (!resp.isSuccessful) {
                throw IOException(formatGitHubHttpError(resp.code))
            }
            val body = resp.body?.string().orEmpty()
            if (body.isBlank()) return null
            val list = json.decodeFromString<List<GitHubReleaseDto>>(body)
                .filter { !it.draft }
            return list.firstOrNull { !it.prerelease } ?: list.firstOrNull()
        }
    }

    private fun formatGitHubHttpError(code: Int): String = when (code) {
        403 -> "GitHub API 请求频率受限 (HTTP 403)，请稍后重试"
        500, 502, 503, 504 -> "GitHub 服务暂时不可用 (HTTP $code)"
        else -> "检查更新失败 (HTTP $code)"
    }

    private fun GitHubReleaseDto.toReleaseInfo(): AppReleaseInfo {
        val apkAsset = selectBestApkAsset(assets)
        val shaAsset = assets.firstOrNull {
            it.name.equals("SHA256SUMS.txt", ignoreCase = true) && it.browserDownloadUrl.isNotBlank()
        }
        val cleanVersion = tagName.trim().removePrefix("v").removePrefix("V").ifBlank { name.trim() }
        return AppReleaseInfo(
            tagName = tagName.ifBlank { "v$cleanVersion" },
            versionName = cleanVersion,
            title = name.ifBlank { "Antigravity Remote ${tagName.ifBlank { cleanVersion }}" },
            releaseNotes = body.trim(),
            htmlUrl = htmlUrl.ifBlank { AppMetadata.RELEASES_URL },
            publishedAt = publishedAt,
            isPrerelease = prerelease,
            apkAssetName = apkAsset?.name,
            apkDownloadUrl = apkAsset?.browserDownloadUrl,
            apkSizeBytes = apkAsset?.size ?: 0L,
            sha256AssetUrl = shaAsset?.browserDownloadUrl,
        )
    }

    private fun selectBestApkAsset(assets: List<GitHubReleaseAssetDto>): GitHubReleaseAssetDto? {
        val installableApks = assets.filter { asset ->
            asset.name.endsWith(".apk", ignoreCase = true) &&
                !asset.name.contains("unsigned", ignoreCase = true) &&
                asset.browserDownloadUrl.startsWith("https://", ignoreCase = true)
        }
        if (installableApks.isEmpty()) return null
        return installableApks.firstOrNull { it.name.contains("release", ignoreCase = true) }
            ?: installableApks.firstOrNull { !it.name.contains("debug", ignoreCase = true) }
            ?: installableApks.first()
    }

    fun isNewerVersion(remoteVersion: String, currentVersion: String = BuildConfig.VERSION_NAME): Boolean {
        val remote = parseSemVer(remoteVersion)
        val current = parseSemVer(currentVersion)
        val maxLen = maxOf(remote.numbers.size, current.numbers.size)
        for (i in 0 until maxLen) {
            val r = remote.numbers.getOrElse(i) { 0 }
            val c = current.numbers.getOrElse(i) { 0 }
            if (r != c) return r > c
        }
        return when {
            remote.prerelease == null && current.prerelease != null -> true
            remote.prerelease != null && current.prerelease == null -> false
            remote.prerelease != null && current.prerelease != null ->
                remote.prerelease.compareTo(current.prerelease, ignoreCase = true) > 0
            else -> false
        }
    }

    private data class ParsedSemVer(
        val numbers: List<Int>,
        val prerelease: String?,
    )

    private fun parseSemVer(raw: String): ParsedSemVer {
        val cleaned = raw.trim()
            .removePrefix("v")
            .removePrefix("V")
            .substringBefore('+')
        val mainPart = cleaned.substringBefore('-')
        val prePart = if (cleaned.contains('-')) cleaned.substringAfter('-').ifBlank { null } else null
        val nums = mainPart.split('.').map { seg ->
            seg.takeWhile { it.isDigit() }.toIntOrNull() ?: 0
        }.ifEmpty { listOf(0) }
        return ParsedSemVer(nums, prePart)
    }

    suspend fun downloadReleaseApk(
        context: Context,
        release: AppReleaseInfo,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit,
    ): Result<File> = withContext(Dispatchers.IO) {
        val url = release.apkDownloadUrl
            ?: return@withContext Result.failure(IOException("该版本暂未提供可直接安装的签名 APK"))
        if (!url.startsWith("https://", ignoreCase = true)) {
            return@withContext Result.failure(IOException("仅允许通过 HTTPS 下载更新包"))
        }

        val updatesDir = File(context.cacheDir, UPDATE_CACHE_DIR).apply { mkdirs() }
        // Clean previous cached update APKs
        updatesDir.listFiles()?.forEach { old ->
            runCatching { old.delete() }
        }

        val safeName = LocalFileStorage.sanitizeFileName(
            release.apkAssetName?.ifBlank { null } ?: "antigravity-remote-${release.tagName}.apk",
        )
        val tempFile = File(updatesDir, "$safeName.part")
        val targetFile = File(updatesDir, safeName)

        try {
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", USER_AGENT)
                .build()
            val call = downloadClient.newCall(request)
            call.execute().use { response ->
                if (!response.isSuccessful) {
                    return@withContext Result.failure(IOException("下载更新包失败 (HTTP ${response.code})"))
                }
                val body = response.body
                    ?: return@withContext Result.failure(IOException("服务器返回空安装包"))
                val total = body.contentLength().takeIf { it > 0L } ?: release.apkSizeBytes
                var downloaded = 0L
                var lastReportMs = 0L
                val sha256 = MessageDigest.getInstance("SHA-256")

                body.byteStream().use { input ->
                    FileOutputStream(tempFile).use { output ->
                        val buffer = ByteArray(16 * 1024)
                        while (true) {
                            coroutineContext.ensureActive()
                            val read = input.read(buffer)
                            if (read == -1) break
                            output.write(buffer, 0, read)
                            sha256.update(buffer, 0, read)
                            downloaded += read
                            val now = System.currentTimeMillis()
                            if (now - lastReportMs >= 120L || (total > 0L && downloaded >= total)) {
                                lastReportMs = now
                                onProgress(downloaded, total.coerceAtLeast(downloaded))
                            }
                        }
                        output.flush()
                    }
                }

                // Best-effort SHA-256 verification against SHA256SUMS.txt if provided by release
                val expectedHash = fetchExpectedSha256(release.sha256AssetUrl, release.apkAssetName)
                if (expectedHash != null) {
                    val actualHash = sha256.digest().joinToString("") { "%02x".format(it) }
                    if (!actualHash.equals(expectedHash, ignoreCase = true)) {
                        runCatching { tempFile.delete() }
                        return@withContext Result.failure(IOException("安装包 SHA-256 校验未通过，请重试或前往 GitHub 手动下载"))
                    }
                }

                if (targetFile.exists()) targetFile.delete()
                if (!tempFile.renameTo(targetFile)) {
                    tempFile.copyTo(targetFile, overwrite = true)
                    tempFile.delete()
                }
                onProgress(downloaded, total.coerceAtLeast(downloaded))
                Result.success(targetFile)
            }
        } catch (ce: CancellationException) {
            runCatching { tempFile.delete() }
            throw ce
        } catch (t: Throwable) {
            runCatching { tempFile.delete() }
            Result.failure(t)
        }
    }

    private fun fetchExpectedSha256(shaUrl: String?, assetName: String?): String? {
        if (shaUrl.isNullOrBlank() || assetName.isNullOrBlank()) return null
        return runCatching {
            val req = Request.Builder()
                .url(shaUrl)
                .header("User-Agent", USER_AGENT)
                .build()
            apiClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching null
                val text = resp.body?.string().orEmpty()
                text.lineSequence()
                    .map { it.trim() }
                    .firstOrNull { line ->
                        line.endsWith(assetName, ignoreCase = true) ||
                            line.contains(" $assetName", ignoreCase = true) ||
                            line.contains("*$assetName", ignoreCase = true)
                    }
                    ?.substringBefore(' ')
                    ?.trim()
                    ?.takeIf { it.length == 64 && it.all { ch -> ch.isDigit() || ch in 'a'..'f' || ch in 'A'..'F' } }
            }
        }.getOrNull()
    }

    fun canRequestPackageInstalls(context: Context): Boolean =
        runCatching { context.packageManager.canRequestPackageInstalls() }.getOrDefault(false)

    fun openInstallPermissionSettings(context: Context): Boolean = runCatching {
        val intent = Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${context.packageName}"),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        true
    }.getOrDefault(false)

    fun launchApkInstaller(context: Context, apkPath: String): ApkInstallLaunchResult {
        val file = File(apkPath)
        if (!file.exists() || file.length() <= 0L) {
            return ApkInstallLaunchResult.FILE_MISSING
        }
        if (!canRequestPackageInstalls(context)) {
            return ApkInstallLaunchResult.NEEDS_PERMISSION
        }
        return try {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            ApkInstallLaunchResult.LAUNCHED
        } catch (_: Throwable) {
            ApkInstallLaunchResult.FAILED
        }
    }

    fun openExternalUrl(context: Context, url: String): Boolean = runCatching {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        true
    }.getOrDefault(false)
}
