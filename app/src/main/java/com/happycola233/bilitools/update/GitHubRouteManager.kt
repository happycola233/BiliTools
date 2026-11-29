package com.happycola233.bilitools.update

import android.content.Context
import java.net.URI

enum class GitHubRoutePurpose(
    val prefsKey: String,
    /**
     * 是否优先沿用上次成功的线路。发行版信息很小，沿用能少走失败重试；
     * 安装包则始终按优先级从自有存储开始，避免它偶尔失败一次后长期被较慢的镜像顶替。
     */
    val prefersLastSuccessfulRoute: Boolean,
) {
    ReleaseApi("release_api", prefersLastSuccessfulRoute = true),
    ReleaseAsset("release_asset", prefersLastSuccessfulRoute = false),
}

data class GitHubResolvedRoute(
    val routeId: String,
    val url: String,
)

/** 线路访问 GitHub 资源的方式。 */
private sealed interface GitHubRouteAccess {
    /** 把 GitHub 原始地址映射为该线路上的地址；该线路无法提供时返回 null。 */
    fun resolve(gitHubUrl: String): String?

    data object Direct : GitHubRouteAccess {
        override fun resolve(gitHubUrl: String): String = gitHubUrl
    }

    /** 镜像代理：在任意 GitHub 地址前拼接前缀即可访问。 */
    data class Mirror(val prefix: String) : GitHubRouteAccess {
        override fun resolve(gitHubUrl: String): String = prefix + gitHubUrl
    }

    /**
     * 自有存储（阿里云 OSS）：只托管本仓库发行版的安装包，各版本按原文件名平铺存放，
     * 与官网的下载地址一致。文件由发布流程同步，可能晚于 GitHub 上架，缺失时由调用方换下一条线路。
     */
    data object ReleaseAssetStorage : GitHubRouteAccess {
        private const val RELEASE_DOWNLOAD_URL_PREFIX =
            "https://github.com/happycola233/BiliTools/releases/download/"
        private const val STORAGE_BASE_URL = "https://files.happycola.top/bilitools/"

        override fun resolve(gitHubUrl: String): String? {
            if (!gitHubUrl.startsWith(RELEASE_DOWNLOAD_URL_PREFIX)) return null
            // GitHub 返回的下载地址已对文件名做过百分号编码，可直接沿用。
            return STORAGE_BASE_URL + gitHubUrl.substringAfterLast('/')
        }
    }
}

private data class GitHubRouteDefinition(
    val id: String,
    val access: GitHubRouteAccess,
    val releaseApiPriority: Int? = null,
    val releaseAssetPriority: Int? = null,
) {
    fun priorityFor(purpose: GitHubRoutePurpose): Int? = when (purpose) {
        GitHubRoutePurpose.ReleaseApi -> releaseApiPriority
        GitHubRoutePurpose.ReleaseAsset -> releaseAssetPriority
    }
}

internal object GitHubRoutePlanner {
    internal const val ROUTE_OSS = "oss"
    internal const val ROUTE_GITHUB = "github"
    internal const val ROUTE_GH_PROXY = "gh-proxy.com"
    internal const val ROUTE_GHPROXY_NET = "ghproxy.net"

    private val routes = listOf(
        GitHubRouteDefinition(
            id = ROUTE_OSS,
            access = GitHubRouteAccess.ReleaseAssetStorage,
            releaseAssetPriority = 0,
        ),
        GitHubRouteDefinition(
            id = ROUTE_GH_PROXY,
            access = GitHubRouteAccess.Mirror("https://gh-proxy.com/"),
            releaseApiPriority = 0,
            releaseAssetPriority = 1,
        ),
        GitHubRouteDefinition(
            id = ROUTE_GITHUB,
            access = GitHubRouteAccess.Direct,
            releaseApiPriority = 1,
            releaseAssetPriority = 2,
        ),
        // 实测速度远低于其他线路，只作为下载安装包的最后兜底。
        GitHubRouteDefinition(
            id = ROUTE_GHPROXY_NET,
            access = GitHubRouteAccess.Mirror("https://ghproxy.net/"),
            releaseAssetPriority = 3,
        ),
    )

    private val mirrorPrefixes = routes.mapNotNull { (it.access as? GitHubRouteAccess.Mirror)?.prefix }

    val routeIds: Set<String> = routes.mapTo(linkedSetOf()) { it.id }

    fun normalizeGitHubUrl(url: String): String {
        var normalized = url.trim()
        while (true) {
            val unwrapped = mirrorPrefixes.firstNotNullOfOrNull { prefix ->
                if (!normalized.startsWith(prefix, ignoreCase = true)) {
                    return@firstNotNullOfOrNull null
                }
                normalized.substring(prefix.length).trim()
                    .takeIf {
                        it.startsWith("https://", ignoreCase = true) ||
                            it.startsWith("http://", ignoreCase = true)
                    }
            } ?: break
            normalized = unwrapped
        }
        return normalized
    }

    fun releaseApiCandidates(
        url: String,
        preferredRouteId: String? = null,
        failedRouteIds: Set<String> = emptySet(),
    ): List<GitHubResolvedRoute> {
        return buildCandidates(
            purpose = GitHubRoutePurpose.ReleaseApi,
            url = url,
            preferredRouteId = preferredRouteId,
            failedRouteIds = failedRouteIds,
        )
    }

    fun releaseAssetCandidates(
        url: String,
        failedRouteIds: Set<String> = emptySet(),
    ): List<GitHubResolvedRoute> {
        return buildCandidates(
            purpose = GitHubRoutePurpose.ReleaseAsset,
            url = url,
            preferredRouteId = null,
            failedRouteIds = failedRouteIds,
        )
    }

    /**
     * 发布说明中图片的候选地址。GitHub 托管的图片沿用发布信息接口的线路偏好（刚取到说明的线路最可能可用），
     * 其余线路依次兜底；镜像并不支持所有 GitHub 地址（例如 `user-attachments`），由调用方在失败时换下一个。
     * 自有存储只托管安装包，不参与；其他站点的图片只能直接访问。
     */
    fun releaseNotesMediaCandidates(
        url: String,
        preferredRouteId: String? = null,
        failedRouteIds: Set<String> = emptySet(),
    ): List<String> {
        val normalizedUrl = normalizeGitHubUrl(url)
        if (!isGitHubHostedUrl(normalizedUrl)) return listOf(normalizedUrl)
        return routes
            .filter { it.access !is GitHubRouteAccess.ReleaseAssetStorage }
            .sortedWith(
                compareBy<GitHubRouteDefinition> { if (it.id in failedRouteIds) 1 else 0 }
                    .thenBy { if (it.id == preferredRouteId) 0 else 1 }
                    .thenBy { it.releaseApiPriority ?: Int.MAX_VALUE },
            )
            .mapNotNull { it.access.resolve(normalizedUrl) }
    }

    private fun isGitHubHostedUrl(url: String): Boolean {
        val host = runCatching { URI(url).host }.getOrNull()?.lowercase() ?: return false
        return host == "github.com" || host.endsWith(".githubusercontent.com")
    }

    private fun buildCandidates(
        purpose: GitHubRoutePurpose,
        url: String,
        preferredRouteId: String?,
        failedRouteIds: Set<String>,
    ): List<GitHubResolvedRoute> {
        val normalizedUrl = normalizeGitHubUrl(url)
        return routes
            .filter { it.priorityFor(purpose) != null }
            .sortedWith(
                compareBy<GitHubRouteDefinition> { if (it.id in failedRouteIds) 1 else 0 }
                    .thenBy { if (it.id == preferredRouteId) 0 else 1 }
                    .thenBy { it.priorityFor(purpose) },
            )
            .mapNotNull { route ->
                route.access.resolve(normalizedUrl)?.let { resolvedUrl ->
                    GitHubResolvedRoute(routeId = route.id, url = resolvedUrl)
                }
            }
    }
}

class GitHubRouteManager(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun normalizeGitHubUrl(url: String): String = GitHubRoutePlanner.normalizeGitHubUrl(url)

    fun releaseApiCandidates(url: String): List<GitHubResolvedRoute> {
        return GitHubRoutePlanner.releaseApiCandidates(
            url = url,
            preferredRouteId = preferredRouteId(GitHubRoutePurpose.ReleaseApi),
            failedRouteIds = failedRouteIds(GitHubRoutePurpose.ReleaseApi),
        )
    }

    fun releaseAssetCandidates(url: String): List<GitHubResolvedRoute> {
        return GitHubRoutePlanner.releaseAssetCandidates(
            url = url,
            failedRouteIds = failedRouteIds(GitHubRoutePurpose.ReleaseAsset),
        )
    }

    fun releaseNotesMediaCandidates(url: String): List<String> {
        return GitHubRoutePlanner.releaseNotesMediaCandidates(
            url = url,
            preferredRouteId = preferredRouteId(GitHubRoutePurpose.ReleaseApi),
            failedRouteIds = failedRouteIds(GitHubRoutePurpose.ReleaseApi),
        )
    }

    fun markSuccess(purpose: GitHubRoutePurpose, routeId: String) {
        prefs.edit().apply {
            remove(failureKey(purpose, routeId))
            if (purpose.prefersLastSuccessfulRoute) {
                putString(preferredKey(purpose), routeId)
            }
        }.apply()
    }

    fun markFailure(purpose: GitHubRoutePurpose, routeId: String) {
        prefs.edit()
            .putLong(failureKey(purpose, routeId), System.currentTimeMillis())
            .apply()
    }

    private fun preferredRouteId(purpose: GitHubRoutePurpose): String? {
        return prefs.getString(preferredKey(purpose), null)
            ?.takeIf { it in GitHubRoutePlanner.routeIds }
    }

    private fun failedRouteIds(purpose: GitHubRoutePurpose): Set<String> {
        val now = System.currentTimeMillis()
        return GitHubRoutePlanner.routeIds.filterTo(linkedSetOf()) { routeId ->
            val failedAt = prefs.getLong(failureKey(purpose, routeId), 0L)
            failedAt > 0L && now - failedAt < FAILURE_COOLDOWN_MS
        }
    }

    private fun preferredKey(purpose: GitHubRoutePurpose): String {
        return "${purpose.prefsKey}_preferred"
    }

    private fun failureKey(purpose: GitHubRoutePurpose, routeId: String): String {
        return "${purpose.prefsKey}_failed_$routeId"
    }

    companion object {
        private const val PREFS_NAME = "github_route_cache"
        private const val FAILURE_COOLDOWN_MS = 6L * 60L * 60L * 1000L
    }
}
