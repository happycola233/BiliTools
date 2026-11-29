package com.happycola233.bilitools.update

import org.junit.Assert.assertEquals
import org.junit.Test

class GitHubRoutePlannerTest {
    @Test
    fun normalizeGitHubUrl_unwrapsKnownMirrorPrefixes() {
        val mirrored =
            "https://gh-proxy.com/https://ghproxy.net/https://github.com/happycola233/BiliTools/releases/download/v1.5/app-release.apk"

        assertEquals(
            "https://github.com/happycola233/BiliTools/releases/download/v1.5/app-release.apk",
            GitHubRoutePlanner.normalizeGitHubUrl(mirrored),
        )
    }

    @Test
    fun releaseApiCandidates_keepVerifiedRoutesOnly() {
        val routes = GitHubRoutePlanner.releaseApiCandidates(
            url = "https://api.github.com/repos/happycola233/BiliTools/releases/latest",
        ).map { it.routeId }

        assertEquals(
            listOf(
                GitHubRoutePlanner.ROUTE_GH_PROXY,
                GitHubRoutePlanner.ROUTE_GITHUB,
            ),
            routes,
        )
    }

    @Test
    fun releaseAssetCandidates_preferOssThenMirrors() {
        val asset = "https://github.com/happycola233/BiliTools/releases/download/v4.0/BiliTools-v4.0-arm64-v8a.apk"

        assertEquals(
            listOf(
                GitHubResolvedRoute(
                    GitHubRoutePlanner.ROUTE_OSS,
                    "https://files.happycola.top/bilitools/BiliTools-v4.0-arm64-v8a.apk",
                ),
                GitHubResolvedRoute(GitHubRoutePlanner.ROUTE_GH_PROXY, "https://gh-proxy.com/$asset"),
                GitHubResolvedRoute(GitHubRoutePlanner.ROUTE_GITHUB, asset),
                GitHubResolvedRoute(GitHubRoutePlanner.ROUTE_GHPROXY_NET, "https://ghproxy.net/$asset"),
            ),
            GitHubRoutePlanner.releaseAssetCandidates(url = "https://gh-proxy.com/$asset"),
        )
    }

    @Test
    fun releaseAssetCandidates_demoteRecentlyFailedRoute() {
        val routes = GitHubRoutePlanner.releaseAssetCandidates(
            url = "https://github.com/happycola233/BiliTools/releases/download/v4.0/BiliTools-v4.0-arm64-v8a.apk",
            failedRouteIds = setOf(GitHubRoutePlanner.ROUTE_OSS),
        ).map { it.routeId }

        assertEquals(
            listOf(
                GitHubRoutePlanner.ROUTE_GH_PROXY,
                GitHubRoutePlanner.ROUTE_GITHUB,
                GitHubRoutePlanner.ROUTE_GHPROXY_NET,
                GitHubRoutePlanner.ROUTE_OSS,
            ),
            routes,
        )
    }

    @Test
    fun releaseAssetCandidates_useOssOnlyForThisRepositoryReleases() {
        val routes = GitHubRoutePlanner.releaseAssetCandidates(
            url = "https://github.com/someone/other/releases/download/v1.0/BiliTools-v1.0-arm64-v8a.apk",
        ).map { it.routeId }

        assertEquals(
            listOf(
                GitHubRoutePlanner.ROUTE_GH_PROXY,
                GitHubRoutePlanner.ROUTE_GITHUB,
                GitHubRoutePlanner.ROUTE_GHPROXY_NET,
            ),
            routes,
        )
    }

    @Test
    fun releaseNotesMediaCandidates_followReleaseApiPreferenceAndKeepDirectFallback() {
        val image = "https://github.com/user-attachments/assets/17f60089-dbb7-4161-b79c-c6f100f96449"

        assertEquals(
            listOf(
                image,
                "https://gh-proxy.com/$image",
                "https://ghproxy.net/$image",
            ),
            GitHubRoutePlanner.releaseNotesMediaCandidates(
                url = image,
                preferredRouteId = GitHubRoutePlanner.ROUTE_GITHUB,
            ),
        )
        assertEquals(
            listOf(
                "https://gh-proxy.com/$image",
                image,
                "https://ghproxy.net/$image",
            ),
            GitHubRoutePlanner.releaseNotesMediaCandidates(url = "https://ghproxy.net/$image"),
        )
    }

    @Test
    fun releaseNotesMediaCandidates_loadOtherHostsDirectly() {
        val image = "https://img.shields.io/badge/BiliTools-v3.1-blue"

        assertEquals(listOf(image), GitHubRoutePlanner.releaseNotesMediaCandidates(url = image))
    }
}
