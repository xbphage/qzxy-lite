package com.qzxy.lite

import com.qzxy.lite.update.ApkAssetCandidate
import com.qzxy.lite.update.UpdateDecision
import com.qzxy.lite.update.UpdateManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateManagerTest {

    @Test
    fun `buildCandidateUrls prioritizes gh-proxy before fallback mirror and direct github`() {
        val raw = "https://github.com/xbphage/qzxy-lite/releases/download/v1.0.3/app.apk"
        assertEquals(
            listOf(
                "https://gh-proxy.com/$raw",
                "https://ghproxy.net/$raw",
                raw,
            ),
            UpdateManager.buildCandidateUrls(raw),
        )
    }

    @Test
    fun `buildCandidateUrls strips existing proxy prefix to avoid double-proxying`() {
        val rawApi = "https://api.github.com/repos/xbphage/qzxy-lite/releases/latest"
        assertEquals(
            listOf(
                "https://gh-proxy.com/$rawApi",
                "https://ghproxy.net/$rawApi",
                rawApi,
            ),
            UpdateManager.buildCandidateUrls("https://gh-proxy.com/$rawApi"),
        )
    }

    @Test
    fun `matchingSignerDigests rejects unsigned and mismatched certs while allowing matching certs`() {
        val installed = setOf("aabbccdd")
        assertTrue(UpdateManager.matchingSignerDigests(setOf("aabbccdd"), installed))
        assertFalse(UpdateManager.matchingSignerDigests(emptySet(), installed))
        assertFalse(UpdateManager.matchingSignerDigests(setOf("11223344"), installed))
        assertTrue(UpdateManager.isNewer("v1.0.3", "1.0.2"))
        assertFalse(UpdateManager.isNewer("v1.0.3", "1.0.3"))
    }

    @Test
    fun `selectPreferredApkAsset prefers signed apk over unsigned asset`() {
        val unsignedFirst = listOf(
            ApkAssetCandidate("qzxy-lite-v1.0.6-unsigned.apk", "https://example.com/u.apk", 100L),
            ApkAssetCandidate("qzxy-lite-v1.0.6.apk", "https://example.com/s.apk", 120L),
        )
        assertEquals("https://example.com/s.apk", UpdateDecision.selectPreferredApkAsset(unsignedFirst)?.downloadUrl)

        val onlyUnsigned = listOf(
            ApkAssetCandidate("qzxy-lite-v1.0.6-unsigned.apk", "https://example.com/u.apk", 100L),
        )
        assertEquals("https://example.com/u.apk", UpdateDecision.selectPreferredApkAsset(onlyUnsigned)?.downloadUrl)
    }

    @Test
    fun `UpdateDecision allows discovering higher release even after caching an older update`() {
        // 缓存了 1.0.5 且尚未点击稍后：启动先展示缓存包，同时若远端出现 1.0.6 也允许继续下载升级
        assertTrue(UpdateDecision.shouldShowCachedReady("v1.0.5", dismissedVersion = null, notifyWhenLatest = false))
        assertTrue(
            UpdateDecision.shouldDownloadRemote(
                remoteVersion = "v1.0.6",
                currentVersion = "1.0.4",
                cachedVersion = "v1.0.5",
                dismissedVersion = "v1.0.5",
                notifyWhenLatest = false,
            ),
        )
        // 若远端仍为 1.0.5（未出更高版），不重复下载
        assertFalse(
            UpdateDecision.shouldDownloadRemote(
                remoteVersion = "v1.0.5",
                currentVersion = "1.0.4",
                cachedVersion = "v1.0.5",
                dismissedVersion = null,
                notifyWhenLatest = false,
            ),
        )
        // 同会话点击“稍后”忽略 1.0.5 时，自动检查不再弹 1.0.5，手动点击检查仍提示
        assertFalse(UpdateDecision.shouldShowCachedReady("v1.0.5", dismissedVersion = "v1.0.5", notifyWhenLatest = false))
        assertTrue(UpdateDecision.shouldShowCachedReady("v1.0.5", dismissedVersion = "v1.0.5", notifyWhenLatest = true))
    }

    @Test
    fun `isForceUpdate triggers on minor or major version bump and ignores patch-only bump`() {
        assertTrue(UpdateManager.isForceUpdate("v1.1.0", "1.0.7"))
        assertTrue(UpdateManager.isForceUpdate("v1.3.0", "1.2.13"))
        assertTrue(UpdateManager.isForceUpdate("v2.0.0", "1.2.13"))
        assertTrue(UpdateManager.isForceUpdate("v1.1.0", "1.0.7-diag"))

        assertFalse(UpdateManager.isForceUpdate("v1.2.14", "1.2.13"))
        assertFalse(UpdateManager.isForceUpdate("v1.0.8", "1.0.7"))
        assertFalse(UpdateManager.isForceUpdate("v1.2.0", "1.2.0"))
        assertFalse(UpdateManager.isForceUpdate("v1.1.9", "1.2.0"))
    }

    @Test
    fun `force update bypasses disabled auto-update and dismiss state while patch update respects them`() {
        // 关闭自动更新时：仅第三位递增的常规版本不自动下载也不自动弹窗
        assertFalse(
            UpdateDecision.shouldDownloadRemote(
                remoteVersion = "v1.0.8",
                currentVersion = "1.0.7",
                cachedVersion = null,
                dismissedVersion = null,
                notifyWhenLatest = false,
                autoUpdateEnabled = false,
            ),
        )
        assertFalse(
            UpdateDecision.shouldShowCachedReady(
                cachedVersion = "v1.0.8",
                dismissedVersion = null,
                notifyWhenLatest = false,
                currentVersion = "1.0.7",
                autoUpdateEnabled = false,
            ),
        )

        // 关闭自动更新时：第二或第一版本号升级仍强制下载与强制弹窗
        assertTrue(
            UpdateDecision.shouldDownloadRemote(
                remoteVersion = "v1.1.0",
                currentVersion = "1.0.7",
                cachedVersion = null,
                dismissedVersion = "v1.1.0",
                notifyWhenLatest = false,
                autoUpdateEnabled = false,
            ),
        )
        assertTrue(
            UpdateDecision.shouldPresentPreparedUpdate(
                preparedVersion = "v1.1.0",
                currentVersion = "1.0.7",
                notifyWhenLatest = false,
                autoUpdateEnabled = false,
            ),
        )
        assertTrue(
            UpdateDecision.shouldShowCachedReady(
                cachedVersion = "v2.0.0",
                dismissedVersion = "v2.0.0",
                notifyWhenLatest = false,
                currentVersion = "1.2.13",
                autoUpdateEnabled = false,
            ),
        )
        // 手动检查始终允许下载并提示常规更新
        assertTrue(
            UpdateDecision.shouldDownloadRemote(
                remoteVersion = "v1.0.8",
                currentVersion = "1.0.7",
                cachedVersion = null,
                dismissedVersion = null,
                notifyWhenLatest = true,
                autoUpdateEnabled = false,
            ),
        )
    }

    @Test
    fun `extractClientNotes and displayReleaseTitle support custom GitHub release copy`() {
        val rawWithMarker = """
            <!-- client-notes -->
            1. 新增校园水控离线优化
            2. 修复已知崩溃
            <!-- /client-notes -->
            ## What's Changed
            * commit abc by @dev
        """.trimIndent()
        assertEquals(
            "1. 新增校园水控离线优化\n2. 修复已知崩溃",
            UpdateDecision.extractClientNotes(rawWithMarker),
        )
        assertEquals("直接编辑的发布说明", UpdateDecision.extractClientNotes("  直接编辑的发布说明  \n"))

        assertEquals(null, UpdateDecision.displayReleaseTitle("v1.1.0", "v1.1.0"))
        assertEquals(null, UpdateDecision.displayReleaseTitle("1.1.0", "v1.1.0"))
        assertEquals("重大架构升级", UpdateDecision.displayReleaseTitle("  重大架构升级  ", "v1.1.0"))
    }
}
