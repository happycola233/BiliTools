package com.happycola233.bilitools.data

import com.happycola233.bilitools.R
import com.happycola233.bilitools.core.StringProvider
import android.content.Context
import android.os.Build
import com.happycola233.bilitools.core.AppLog as Log
import com.happycola233.bilitools.core.NetworkDiagnosticInterceptor
import com.squareup.moshi.Json
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import com.happycola233.bilitools.update.GitHubRouteManager
import com.happycola233.bilitools.update.GitHubRoutePurpose
import com.happycola233.bilitools.update.UpdateApkAssetSelector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.time.Instant
import kotlin.math.max

data class ReleaseInfo(
    val tagName: String,
    val versionName: String,
    val title: String?,
    val bodyMarkdown: String,
    /**
     * GitHub 发布页的原始地址。发布页是给浏览器看的网页，始终直接打开：下载镜像只代理文件，
     * 不能用来浏览网页（gh-proxy.com 会直接拒绝网页请求）。
     */
    val htmlUrl: String,
    val publishedAt: Instant?,
    val apkAsset: ReleaseAssetInfo?,
)

data class ReleaseAssetInfo(
    val name: String,
    val downloadUrl: String,
    val sizeBytes: Long,
    /** GitHub 为资产计算的 SHA-256（小写十六进制），用于核对各线路下载的文件；早期上传的资产没有。 */
    val sha256: String?,
)

sealed interface UpdateCheckResult {
    data class UpdateAvailable(
        val currentVersion: String,
        val release: ReleaseInfo,
    ) : UpdateCheckResult

    data class UpToDate(
        val currentVersion: String,
        val latestVersion: String,
    ) : UpdateCheckResult

    data class Failed(
        val currentVersion: String,
        val errorMessage: String,
    ) : UpdateCheckResult
}

class UpdateRepository(
    context: Context,
    private val gitHubRouteManager: GitHubRouteManager,
) {
    private val appContext = context.applicationContext
    private val strings = StringProvider(context)

    private val client by lazy {
        OkHttpClient.Builder()
            .addInterceptor(
                NetworkDiagnosticInterceptor(
                    tag = TAG,
                ),
            )
            .build()
    }
    private val moshi by lazy {
        Moshi.Builder()
            .add(KotlinJsonAdapterFactory())
            .build()
    }
    private val latestAdapter by lazy { moshi.adapter(GitHubReleaseResponse::class.java) }

    private val _latestResult = MutableStateFlow<UpdateCheckResult?>(null)

    /** 本次进程内最近一次检查的结果；启动时的自动检查也会写入，关于页据此直接展示更新状态。 */
    val latestResult: StateFlow<UpdateCheckResult?> = _latestResult.asStateFlow()

    fun currentVersionName(): String {
        @Suppress("DEPRECATION")
        val versionName = runCatching {
            appContext.packageManager
                .getPackageInfo(appContext.packageName, 0)
                .versionName
        }.getOrNull()
        return versionName?.takeIf { it.isNotBlank() } ?: "0"
    }

    suspend fun checkForUpdate(): UpdateCheckResult = withContext(Dispatchers.IO) {
        val currentVersion = normalizeVersion(currentVersionName())
        runCatching {
            val latest = fetchLatestRelease()
            if (compareVersions(currentVersion, latest.versionName) < 0) {
                UpdateCheckResult.UpdateAvailable(currentVersion, latest)
            } else {
                UpdateCheckResult.UpToDate(currentVersion, latest.versionName)
            }
        }.getOrElse { error ->
            UpdateCheckResult.Failed(
                currentVersion = currentVersion,
                errorMessage = error.message ?: strings.get(R.string.download_reason_unknown),
            )
        }.also { _latestResult.value = it }
    }

    private fun fetchLatestRelease(): ReleaseInfo {
        val routes = gitHubRouteManager.releaseApiCandidates(LATEST_RELEASE_API)
        var lastError: Throwable? = null

        for (route in routes) {
            val request = Request.Builder()
                .url(route.url)
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .header("User-Agent", "BiliTools-Android")
                .get()
                .build()

            try {
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        throw IOException("HTTP ${response.code}")
                    }
                    val payload = response.body.string()
                    val parsed = latestAdapter.fromJson(payload)
                        ?: throw IOException(strings.get(R.string.update_error_empty_response))

                    val tagName = parsed.tagName?.trim().orEmpty()
                    val htmlUrl = gitHubRouteManager.normalizeGitHubUrl(
                        parsed.htmlUrl?.trim().orEmpty(),
                    )
                    if (tagName.isBlank() || htmlUrl.isBlank()) {
                        throw IOException(strings.get(R.string.update_error_invalid_response))
                    }
                    val releaseAssets = parsed.assets
                        .orEmpty()
                        .mapNotNull { asset ->
                            val assetName = asset.name?.trim().orEmpty()
                            val downloadUrl = asset.browserDownloadUrl?.trim().orEmpty()
                            if (assetName.isBlank() || downloadUrl.isBlank()) {
                                return@mapNotNull null
                            }
                            ReleaseAssetInfo(
                                name = assetName,
                                downloadUrl = gitHubRouteManager.normalizeGitHubUrl(downloadUrl),
                                sizeBytes = asset.size ?: -1L,
                                sha256 = parseSha256Digest(asset.digest),
                            )
                        }
                    val releaseVersionName = normalizeVersion(tagName)

                    val release = ReleaseInfo(
                        tagName = tagName,
                        versionName = releaseVersionName,
                        title = parsed.name?.trim()?.takeIf { it.isNotBlank() },
                        bodyMarkdown = parsed.body.orEmpty(),
                        htmlUrl = htmlUrl,
                        // 发布时间只用于展示，格式异常时不影响更新流程。
                        publishedAt = parsed.publishedAt?.let { runCatching { Instant.parse(it) }.getOrNull() },
                        apkAsset = UpdateApkAssetSelector.selectBestAsset(
                            releaseVersionName = releaseVersionName,
                            assets = releaseAssets,
                            supportedAbis = Build.SUPPORTED_ABIS.toList(),
                        ),
                    )
                    gitHubRouteManager.markSuccess(GitHubRoutePurpose.ReleaseApi, route.routeId)
                    Log.i(
                        TAG,
                        "[update] selected release asset=${release.apkAsset?.name ?: "none"}",
                    )
                    Log.i(TAG, "[update] selected release API route=${route.routeId}")
                    return release
                }
            } catch (error: Throwable) {
                if (error is CancellationException) throw error
                lastError = error
                gitHubRouteManager.markFailure(GitHubRoutePurpose.ReleaseApi, route.routeId)
                Log.w(
                    TAG,
                    "[update] release API route failed, route=${route.routeId}, error=${error.message}",
                )
            }
        }

        throw IOException(strings.get(R.string.update_error_no_route), lastError)
    }

    private fun compareVersions(current: String, latest: String): Int {
        val currentParts = parseVersionParts(current)
        val latestParts = parseVersionParts(latest)
        if (currentParts != null && latestParts != null) {
            val maxSize = max(currentParts.size, latestParts.size)
            for (index in 0 until maxSize) {
                val left = currentParts.getOrElse(index) { 0 }
                val right = latestParts.getOrElse(index) { 0 }
                if (left != right) {
                    return left.compareTo(right)
                }
            }
            return 0
        }
        return current.compareTo(latest)
    }

    private fun parseVersionParts(version: String): List<Int>? {
        val normalized = normalizeVersion(version)
        if (normalized.isBlank()) return null
        val rawParts = normalized.split('.')
        if (rawParts.isEmpty()) return null
        val parsed = mutableListOf<Int>()
        for (part in rawParts) {
            val number = part.trim().takeWhile { it.isDigit() }
            val value = number.toIntOrNull() ?: return null
            parsed += value
        }
        return parsed
    }

    private fun normalizeVersion(value: String): String {
        return value.trim()
            .removePrefix("v")
            .removePrefix("V")
            .trim()
    }

    companion object {
        private const val TAG = "UpdateRepository"
        private const val LATEST_RELEASE_API =
            "https://api.github.com/repos/happycola233/BiliTools/releases/latest"
        private const val SHA256_DIGEST_PREFIX = "sha256:"
        private val SHA256_HEX_REGEX = Regex("^[0-9a-f]{64}$")

        /** GitHub 资产的 `digest` 形如 `sha256:<十六进制>`；缺失或格式不符时不做哈希校验。 */
        internal fun parseSha256Digest(digest: String?): String? {
            val normalized = digest?.trim()?.lowercase() ?: return null
            if (!normalized.startsWith(SHA256_DIGEST_PREFIX)) return null
            return normalized.removePrefix(SHA256_DIGEST_PREFIX)
                .takeIf(SHA256_HEX_REGEX::matches)
        }
    }
}

private data class GitHubReleaseResponse(
    @Json(name = "tag_name") val tagName: String?,
    @Json(name = "name") val name: String?,
    @Json(name = "body") val body: String?,
    @Json(name = "html_url") val htmlUrl: String?,
    @Json(name = "published_at") val publishedAt: String?,
    @Json(name = "assets") val assets: List<GitHubReleaseAssetResponse>?,
)

private data class GitHubReleaseAssetResponse(
    @Json(name = "name") val name: String?,
    @Json(name = "browser_download_url") val browserDownloadUrl: String?,
    @Json(name = "size") val size: Long?,
    @Json(name = "digest") val digest: String?,
)
