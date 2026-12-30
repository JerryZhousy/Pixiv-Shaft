package ceui.lisa.update

import android.app.Application
import ceui.lisa.activities.Shaft
import ceui.lisa.http.GithubProxy
import ceui.lisa.utils.Settings
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 35], application = Application::class)
class AppUpdateCheckerTest {

    private val sampleAtomXml = """
        <?xml version="1.0" encoding="UTF-8"?>
        <feed xmlns="http://www.w3.org/2005/Atom">
          <id>tag:github.com,2008:https://github.com/CeuiLiSA/Pixiv-Shaft/releases</id>
          <entry>
            <id>tag:github.com,2008:Repository/178835117/v99.0.1</id>
            <updated>2026-10-08T07:07:59Z</updated>
            <link rel="alternate" type="text/html" href="https://github.com/CeuiLiSA/Pixiv-Shaft/releases/tag/v99.0.1"/>
            <title>v99.0.1</title>
            <content type="html">&lt;p&gt;v99.0.1 更新&lt;/p&gt;</content>
            <author><name>bot</name></author>
          </entry>
        </feed>
    """.trimIndent()

    private class FakeGitHubApi(
        var atomResponse: String = "",
        var atomError: Exception? = null,
        var apiRelease: GitHubRelease = GitHubRelease(
            tagName = "v99.0.0",
            name = "v99.0.0",
            body = "api note",
            publishedAt = "2026-10-08T00:00:00Z",
            htmlUrl = "https://example.invalid/v99.0.0",
            assets = emptyList()
        )
    ) : GitHubApi {
        var atomCallCount = 0
        var apiLatestCallCount = 0
        var apiReleasesCallCount = 0
        var apiByTagCallCount = 0
        var byTagError: Exception? = null

        override suspend fun getReleasesAtom(owner: String, repo: String): ResponseBody {
            atomCallCount++
            atomError?.let { throw it }
            return atomResponse.toResponseBody("application/atom+xml".toMediaTypeOrNull())
        }

        override suspend fun getLatestRelease(owner: String, repo: String): GitHubRelease {
            apiLatestCallCount++
            return apiRelease
        }

        override suspend fun getReleaseByTag(
            owner: String,
            repo: String,
            tag: String
        ): GitHubRelease {
            apiByTagCallCount++
            byTagError?.let { throw it }
            return GitHubRelease(
                tagName = tag,
                name = tag,
                body = "api full note",
                publishedAt = "2026-10-08T07:00:00Z",
                htmlUrl = "https://example.invalid/$tag",
                assets = listOf(
                    GitHubAsset(
                        name = "PixShaft_${tag.removePrefix("v")}_classic.apk",
                        size = 12345L,
                        downloadUrl = "https://example.invalid/$tag.apk",
                        contentType = "application/vnd.android.package-archive"
                    )
                )
            )
        }

        override suspend fun getReleases(
            owner: String,
            repo: String,
            perPage: Int,
            page: Int
        ): List<GitHubRelease> {
            apiReleasesCallCount++
            return listOf(apiRelease)
        }
    }

    @Test
    fun `when github proxy is enabled, always downgrade and skip rss atom`() = runBlocking {
        val fakeApi = FakeGitHubApi(atomResponse = sampleAtomXml)
        AppUpdateChecker.apiOverride = fakeApi

        val originalSettings = Shaft.sSettings
        try {
            // 配置并开启 GitHub 加速代理
            Shaft.sSettings = Settings().apply { githubProxy = "https://gh-proxy.com" }
            assertTrue(GithubProxy.isEnabled())

            // 1. 检查更新：始终降级走 API 端点，Atom 绝不调用
            val result = AppUpdateChecker.checkForUpdate()
            assertEquals(0, fakeApi.atomCallCount)
            assertEquals(1, fakeApi.apiLatestCallCount)
            assertTrue(result is AppUpdateChecker.UpdateResult.UpdateAvailable)
            assertEquals("v99.0.0", (result as AppUpdateChecker.UpdateResult.UpdateAvailable).release.tagName)

            // 2. 获取版本历史：始终降级走 API 端点，Atom 绝不调用
            val releases = AppUpdateChecker.fetchAllReleases()
            assertEquals(0, fakeApi.atomCallCount)
            assertEquals(1, fakeApi.apiReleasesCallCount)
            assertEquals(1, releases.size)
            assertEquals("v99.0.0", releases[0].tagName)
        } finally {
            Shaft.sSettings = originalSettings
            AppUpdateChecker.apiOverride = null
        }
    }

    @Test
    fun `when github proxy is not enabled, prioritize rss atom and fallback to api on failure`() = runBlocking {
        val fakeApi = FakeGitHubApi(atomResponse = sampleAtomXml)
        AppUpdateChecker.apiOverride = fakeApi

        val originalSettings = Shaft.sSettings
        try {
            // 未开启加速代理
            Shaft.sSettings = Settings().apply { githubProxy = "" }
            assertFalse(GithubProxy.isEnabled())

            // 1. 优先通过 RSS Atom 检查更新；发现新版后按 tag 取完整 release（带真实 APK 体积）
            val result = AppUpdateChecker.checkForUpdate()
            assertEquals(1, fakeApi.atomCallCount)
            assertEquals(0, fakeApi.apiLatestCallCount)
            assertEquals(1, fakeApi.apiByTagCallCount)
            assertTrue(result is AppUpdateChecker.UpdateResult.UpdateAvailable)
            val fullRelease = (result as AppUpdateChecker.UpdateResult.UpdateAvailable).release
            assertEquals("v99.0.1", fullRelease.tagName)
            assertEquals(12345L, AppUpdateChecker.findApkAsset(fullRelease)?.size)

            // 2. 按 tag 取完整 release 失败时，退回订阅合成的 release
            fakeApi.byTagError = IOException("rate limited")
            fakeApi.atomCallCount = 0
            val feedOnly = AppUpdateChecker.checkForUpdate()
            assertEquals(1, fakeApi.atomCallCount)
            assertEquals(0, fakeApi.apiLatestCallCount)
            assertTrue(feedOnly is AppUpdateChecker.UpdateResult.UpdateAvailable)
            assertEquals("v99.0.1", (feedOnly as AppUpdateChecker.UpdateResult.UpdateAvailable).release.tagName)
            fakeApi.byTagError = null

            // 3. 版本历史不走 Atom（订阅只有最近 10 条），始终走 API
            val releases = AppUpdateChecker.fetchAllReleases()
            assertEquals(1, fakeApi.atomCallCount)
            assertEquals(1, fakeApi.apiReleasesCallCount)
            assertEquals("v99.0.0", releases[0].tagName)

            // 4. Atom 接口异常时自动降级到 REST API
            fakeApi.atomError = IOException("Connect reset")
            fakeApi.atomCallCount = 0
            val fallbackUpdate = AppUpdateChecker.checkForUpdate()
            assertEquals(1, fakeApi.atomCallCount)
            assertEquals(1, fakeApi.apiLatestCallCount)
            assertTrue(fallbackUpdate is AppUpdateChecker.UpdateResult.UpdateAvailable)
            assertEquals("v99.0.0", (fallbackUpdate as AppUpdateChecker.UpdateResult.UpdateAvailable).release.tagName)

        } finally {
            Shaft.sSettings = originalSettings
            AppUpdateChecker.apiOverride = null
        }
    }

    @Test
    fun `selectLatestRelease skips draft prerelease and non-version tags`() {
        val draft = GitHubRelease(
            tagName = "v9.9.9-graygoo.10",
            name = "Shaft 9.9.9.graygoo+10",
            body = "",
            publishedAt = null,
            htmlUrl = null,
            assets = emptyList(),
            draft = true,
        )
        val pre = draft.copy(tagName = "v9.9.9-graygoo.9", draft = false, prerelease = true)
        val assetOnly = draft.copy(tagName = "sticker-assets", draft = false, prerelease = false)
        val valid = draft.copy(tagName = "v9.9.9-graygoo.8", draft = false, prerelease = false)

        val selected = AppUpdateChecker.selectLatestRelease(listOf(draft, pre, assetOnly, valid))
        assertEquals("v9.9.9-graygoo.8", selected?.tagName)
    }

    @Test
    fun `fork build number and commit hash comparisons match release semantics`() {
        val release = GitHubRelease(
            tagName = "v4.9.17-graygoo.101",
            name = "Shaft 4.9.17.graygoo+101",
            body = "",
            publishedAt = null,
            htmlUrl = null,
            assets = emptyList(),
            targetCommitish = "abcdef1234567890abcdef1234567890abcdef12",
        )

        // 更高构建号 -> 有更新
        assertFalse(
            AppUpdateChecker.isReleaseUpToDate(
                release,
                currentVersion = "4.9.17",
                currentBuildNumber = 100,
                currentCommitHash = "1234567890abcdef1234567890abcdef12345678",
            )
        )
        // 本地构建号更高 -> 已是最新
        assertTrue(
            AppUpdateChecker.isReleaseUpToDate(
                release,
                currentVersion = "4.9.17",
                currentBuildNumber = 102,
                currentCommitHash = "1234567890abcdef1234567890abcdef12345678",
            )
        )
        // 构建号相同但 commit 不同 -> 有更新
        assertFalse(
            AppUpdateChecker.isReleaseUpToDate(
                release,
                currentVersion = "4.9.17",
                currentBuildNumber = 101,
                currentCommitHash = "1111111111111111111111111111111111111111",
            )
        )
        // 构建号与 commit 都相同 -> 已是最新
        assertTrue(
            AppUpdateChecker.isReleaseUpToDate(
                release,
                currentVersion = "4.9.17",
                currentBuildNumber = 101,
                currentCommitHash = "abcdef1234567890abcdef1234567890abcdef12",
            )
        )
        // 上游基础版本更高 -> 视为有更新
        assertFalse(
            AppUpdateChecker.isReleaseUpToDate(
                release.copy(tagName = "v4.9.18-graygoo.1"),
                currentVersion = "4.9.17",
                currentBuildNumber = 999,
                currentCommitHash = "abcdef1234567890abcdef1234567890abcdef12",
            )
        )
        // 本地基础版本更高 -> 已是最新
        assertTrue(
            AppUpdateChecker.isReleaseUpToDate(
                release,
                currentVersion = "4.9.18",
                currentBuildNumber = 0,
                currentCommitHash = "",
            )
        )
        // 清理已下载 APK：仅在本地严格更新时返回 true
        assertTrue(AppUpdateChecker.isInstalledNewerThan("4.9.17-graygoo.101", "4.9.17", 102))
        assertFalse(AppUpdateChecker.isInstalledNewerThan("4.9.17-graygoo.101", "4.9.17", 101))
        assertFalse(AppUpdateChecker.isInstalledNewerThan("4.9.17-graygoo.101", "4.9.17", 100))
        assertTrue(AppUpdateChecker.isInstalledNewerThan("4.9.17-graygoo.101", "4.9.18", 0))
    }
}
