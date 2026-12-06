package com.qzxy.lite.update

/** GitHub Release APK 资产候选描述（纯数据，便于 JVM 单元测试）。 */
data class ApkAssetCandidate(
    val name: String,
    val downloadUrl: String,
    val size: Long,
)

/** 纯 Kotlin 更新资产挑选与弹窗/下载决策逻辑（供 [UpdateManager] 与 `MainActivity` 共用）。 */
object UpdateDecision {

    /**
     * 优先挑选已签名 APK（文件名不含 `unsigned`），若只存在无签名包再降级返回。
     */
    fun selectPreferredApkAsset(assets: List<ApkAssetCandidate>): ApkAssetCandidate? {
        val apks = assets.filter {
            it.name.endsWith(".apk", ignoreCase = true) && it.downloadUrl.isNotBlank()
        }
        return apks.firstOrNull { !it.name.contains("unsigned", ignoreCase = true) }
            ?: apks.firstOrNull()
    }

    private val CLIENT_NOTES_REGEX = Regex(
        """<!--\s*client-notes\s*-->(.*?)<!--\s*/client-notes\s*-->""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )

    /**
     * 提取展示给客户端的更新说明：
     * - 若 GitHub Release 正文包含 `<!-- client-notes -->...<!-- /client-notes -->`，仅提取其中内容；
     * - 否则原样展示整个 Release 正文（去掉首尾多余空白）。
     */
    fun extractClientNotes(rawNotes: String): String {
        val match = CLIENT_NOTES_REGEX.find(rawNotes)
        return (match?.groupValues?.getOrNull(1) ?: rawNotes).trim()
    }

    /** 若 Release 标题经过自定义（非空且不与版本号等价），返回用于弹窗展示的标题行。 */
    fun displayReleaseTitle(rawTitle: String, version: String): String? {
        val trimmed = rawTitle.trim()
        if (trimmed.isBlank()) return null
        val normTitle = trimmed.removePrefix("v").removePrefix("V")
        val normVersion = version.trim().removePrefix("v").removePrefix("V")
        return if (normTitle.equals(normVersion, ignoreCase = true)) null else trimmed
    }

    /** 是否应立即复用本地已校验完成的 [cachedVersion] 弹窗提示。 */
    fun shouldShowCachedReady(
        cachedVersion: String,
        dismissedVersion: String?,
        notifyWhenLatest: Boolean,
        currentVersion: String = "",
        autoUpdateEnabled: Boolean = true,
    ): Boolean {
        val forced = currentVersion.isNotBlank() && UpdateManager.isForceUpdate(cachedVersion, currentVersion)
        if (forced) return true
        if (notifyWhenLatest) return true
        return autoUpdateEnabled && dismissedVersion != cachedVersion
    }

    /** 远端发现版本 [remoteVersion] 后，是否需要执行静默下载与提示更新。 */
    fun shouldDownloadRemote(
        remoteVersion: String,
        currentVersion: String,
        cachedVersion: String?,
        dismissedVersion: String?,
        notifyWhenLatest: Boolean,
        autoUpdateEnabled: Boolean = true,
    ): Boolean {
        if (!UpdateManager.isNewer(remoteVersion, currentVersion)) return false
        if (cachedVersion != null && !UpdateManager.isNewer(remoteVersion, cachedVersion)) return false
        if (UpdateManager.isForceUpdate(remoteVersion, currentVersion)) return true
        if (notifyWhenLatest) return true
        return autoUpdateEnabled && dismissedVersion != remoteVersion
    }

    /** 静默下载完成后，是否应弹窗提示安装。 */
    fun shouldPresentPreparedUpdate(
        preparedVersion: String,
        currentVersion: String,
        notifyWhenLatest: Boolean,
        autoUpdateEnabled: Boolean,
    ): Boolean = notifyWhenLatest ||
        autoUpdateEnabled ||
        UpdateManager.isForceUpdate(preparedVersion, currentVersion)
}
