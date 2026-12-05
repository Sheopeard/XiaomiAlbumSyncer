package com.coooolfan.xiaomialbumsyncer.pipeline

import com.coooolfan.xiaomialbumsyncer.model.Asset
import com.coooolfan.xiaomialbumsyncer.model.AssetType
import com.coooolfan.xiaomialbumsyncer.model.CrontabConfig
import com.coooolfan.xiaomialbumsyncer.model.CrontabHistoryDetail
import com.coooolfan.xiaomialbumsyncer.service.MirrorInventory
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.time.Instant

internal class MirrorLibrary(targetPath: String, taskId: Long) {
    private val base = Path.of(targetPath.trim()).normalize()
    private val root = base.resolve("xas-mirror-$taskId")
    private val photos = root.resolve("photos")
    private val quarantine = root.resolve(".quarantine")

    init {
        require(base.isAbsolute && base.parent != null && !targetPath.contains("\${")) {
            "镜像任务需要一个普通的绝对目录路径"
        }
    }

    fun downloadPath(asset: Asset): Path {
        val name = asset.fileName.replace(Regex("""[\\/:*?"<>|\p{Cntrl}]"""), "_").trimEnd(' ', '.')
        val lengthSafeName = if (name.toByteArray().size > 180) {
            val extension = name.substringAfterLast('.', "").filter { it.isLetterOrDigit() }.take(12)
            if (extension.isEmpty()) "media" else "media.$extension"
        } else name.ifBlank { "media" }
        return photos.resolve(asset.album.id.toString()).resolve("${asset.id}_$lengthSafeName")
    }

    fun needsDownload(path: Path, recorded: Boolean): Boolean {
        ensureDirectories(path.parent)
        val archived = quarantine.resolve(photos.relativize(path))
        checkDirectories(archived.parent)
        val existing = regularFile(path)
        return !regularFile(archived) && (!existing || !recorded)
    }

    fun reconcile(
        inventory: MirrorInventory,
        history: List<CrontabHistoryDetail>,
        config: CrontabConfig,
        preview: Boolean,
    ): MirrorReport {
        val paths = history.groupBy { Path.of(it.filePath).normalize() }
        val archivedFiles = mutableListOf<Path>()
        val restoredFiles = mutableListOf<Path>()
        val conflicts = mutableListOf<Path>()

        for ((path, records) in paths.toSortedMap()) {
            if (!path.startsWith(photos) || !path.isAbsolute) continue
            val relative = photos.relativize(path)
            if (relative.nameCount != 2) continue
            val record = records.first()
            if (relative.getName(0).toString() != record.asset.album.id.toString() ||
                !relative.fileName.toString().startsWith("${record.asset.id}_")
            ) continue
            if (records.any { it.asset.id != record.asset.id } || !includes(config, record.asset.type)) continue
            val albumKeys = inventory.albumRemoteKeys[record.asset.album.id] ?: continue

            val archived = quarantine.resolve(relative)
            checkDirectories(path.parent)
            checkDirectories(archived.parent)
            val present = regularFile(path)
            val quarantined = regularFile(archived)
            if (present && quarantined) {
                conflicts.add(relative)
            } else if (present && record.asset.remoteKey !in albumKeys) {
                if (!preview) move(path, archived)
                archivedFiles.add(relative)
            } else if (quarantined && record.asset.id in inventory.assetIds) {
                if (!preview) move(archived, path)
                restoredFiles.add(relative)
            }
        }

        val report = MirrorReport(archivedFiles, restoredFiles, conflicts)
        ensureDirectories(root)
        val temp = Files.createTempFile(root, ".mirror-status-", ".tmp")
        Files.writeString(temp, buildString {
            appendLine("time=${Instant.now()}")
            appendLine("mode=${if (preview) "preview" else "mirror"}")
            report.quarantine.forEach { appendLine("quarantine $it") }
            report.restore.forEach { appendLine("restore $it") }
            report.conflicts.forEach { appendLine("conflict $it") }
        })
        Files.move(temp, root.resolve("mirror-status.txt"), REPLACE_EXISTING)
        return report
    }

    private fun includes(config: CrontabConfig, type: AssetType) = when (type) {
        AssetType.IMAGE -> config.downloadImages
        AssetType.VIDEO -> config.downloadVideos
        AssetType.AUDIO -> false
    }

    private fun move(source: Path, destination: Path) {
        ensureDirectories(destination.parent)
        Files.move(source, destination)
    }

    private fun regularFile(path: Path): Boolean {
        if (!Files.exists(path, NOFOLLOW_LINKS)) return false
        check(Files.isRegularFile(path, NOFOLLOW_LINKS)) { "镜像路径不是普通文件 $path" }
        return true
    }

    private fun checkDirectories(path: Path) {
        var current = path.root
        for (segment in path) {
            current = current.resolve(segment)
            if (!Files.exists(current, NOFOLLOW_LINKS)) return
            check(Files.isDirectory(current, NOFOLLOW_LINKS)) { "镜像路径包含无效目录 $current" }
        }
    }

    private fun ensureDirectories(path: Path) {
        checkDirectories(path)
        Files.createDirectories(path)
        checkDirectories(path)
    }
}

internal data class MirrorReport(val quarantine: List<Path>, val restore: List<Path>, val conflicts: List<Path>)
