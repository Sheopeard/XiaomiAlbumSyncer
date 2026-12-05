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
import java.time.Duration
import java.time.Instant

internal class MirrorLibrary(targetPath: String, taskId: Long) {
    private val base = Path.of(targetPath.trim()).normalize()
    private val root = base.resolve("xas-mirror-$taskId")
    private val photos = root.resolve("photos")
    private val quarantine = root.resolve(".quarantine")
    private val quarantineIndex = root.resolve(".quarantine-index.txt")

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
        now: Instant = Instant.now(),
    ): MirrorReport {
        val paths = history.groupBy { Path.of(it.filePath).normalize() }
        val archivedFiles = mutableListOf<Path>()
        val restoredFiles = mutableListOf<Path>()
        val purgedFiles = mutableListOf<Path>()
        val conflicts = mutableListOf<Path>()
        val actions = mutableListOf<MirrorAction>()
        val index = loadQuarantineIndex()
        var indexDirty = false
        val cleanDays = config.quarantineAutoCleanDays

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
            val key = indexKey(relative)
            if (present && quarantined) {
                conflicts.add(relative)
                actions.add(
                    MirrorAction(
                        kind = MirrorActionKind.CONFLICT,
                        asset = record.asset,
                        relativePath = relative,
                        filePath = path,
                        message = "${MirrorActionKind.CONFLICT.prefix} 目标与隔离区同时存在文件: $relative",
                    )
                )
            } else if (present && record.asset.remoteKey !in albumKeys) {
                if (!preview) {
                    move(path, archived)
                    index[key] = now
                    indexDirty = true
                }
                archivedFiles.add(relative)
                val kind = if (preview) MirrorActionKind.PREVIEW_QUARANTINE else MirrorActionKind.QUARANTINE
                val verb = if (preview) "拟移入隔离区（云端相册已移除）" else "已移入隔离区（云端相册已移除）"
                actions.add(
                    MirrorAction(
                        kind = kind,
                        asset = record.asset,
                        relativePath = relative,
                        filePath = if (preview) path else archived,
                        message = "${kind.prefix} $verb: $relative",
                    )
                )
            } else if (quarantined && record.asset.id in inventory.assetIds) {
                if (!preview) {
                    move(archived, path)
                    if (index.remove(key) != null) indexDirty = true
                }
                restoredFiles.add(relative)
                val kind = if (preview) MirrorActionKind.PREVIEW_RESTORE else MirrorActionKind.RESTORE
                val verb = if (preview) "拟从隔离区恢复（云端已恢复）" else "已从隔离区恢复（云端已恢复）"
                actions.add(
                    MirrorAction(
                        kind = kind,
                        asset = record.asset,
                        relativePath = relative,
                        filePath = path,
                        message = "${kind.prefix} $verb: $relative",
                    )
                )
            } else if (quarantined && !present && record.asset.remoteKey !in albumKeys && record.asset.id !in inventory.assetIds) {
                val since = index[key]
                if (since == null) {
                    if (!preview) {
                        index[key] = now
                        indexDirty = true
                    }
                } else if (cleanDays != null && !now.isBefore(since.plus(Duration.ofDays(cleanDays.toLong())))) {
                    if (!preview) {
                        Files.delete(archived)
                        index.remove(key)
                        indexDirty = true
                    }
                    purgedFiles.add(relative)
                    val kind = if (preview) MirrorActionKind.PREVIEW_PURGE else MirrorActionKind.PURGE
                    val verb = if (preview) "拟清理过期隔离文件（已满 $cleanDays 天）" else "已清理过期隔离文件（已满 $cleanDays 天）"
                    actions.add(
                        MirrorAction(
                            kind = kind,
                            asset = record.asset,
                            relativePath = relative,
                            filePath = archived,
                            message = "${kind.prefix} $verb: $relative",
                        )
                    )
                }
            }
        }

        if (!preview) {
            val staleKeys = index.keys.filter { !Files.exists(quarantine.resolve(it), NOFOLLOW_LINKS) }
            if (staleKeys.isNotEmpty()) {
                staleKeys.forEach { index.remove(it) }
                indexDirty = true
            }
            if (indexDirty) {
                saveQuarantineIndex(index)
            }
        }

        val report = MirrorReport(archivedFiles, restoredFiles, purgedFiles, conflicts, actions)
        ensureDirectories(root)
        val temp = Files.createTempFile(root, ".mirror-status-", ".tmp")
        Files.writeString(temp, buildString {
            appendLine("time=$now")
            appendLine("mode=${if (preview) "preview" else "mirror"}")
            report.quarantine.forEach { appendLine("quarantine $it") }
            report.restore.forEach { appendLine("restore $it") }
            report.purge.forEach { appendLine("purge $it") }
            report.conflicts.forEach { appendLine("conflict $it") }
        })
        Files.move(temp, root.resolve("mirror-status.txt"), REPLACE_EXISTING)
        return report
    }

    private fun indexKey(relative: Path): String = relative.toString().replace('\\', '/')

    private fun loadQuarantineIndex(): MutableMap<String, Instant> {
        if (!Files.exists(quarantineIndex, NOFOLLOW_LINKS)) return mutableMapOf()
        check(Files.isRegularFile(quarantineIndex, NOFOLLOW_LINKS)) { "隔离索引路径不是普通文件 $quarantineIndex" }
        val result = mutableMapOf<String, Instant>()
        for (line in Files.readAllLines(quarantineIndex)) {
            if (line.isBlank()) continue
            val parts = line.split('\t', limit = 2)
            if (parts.size != 2) continue
            runCatching { Instant.parse(parts[0]) }.getOrNull()?.let { result[parts[1]] = it }
        }
        return result
    }

    private fun saveQuarantineIndex(index: Map<String, Instant>) {
        ensureDirectories(root)
        val temp = Files.createTempFile(root, ".quarantine-index-", ".tmp")
        Files.writeString(temp, buildString {
            index.toSortedMap().forEach { (key, instant) ->
                appendLine("$instant\t$key")
            }
        })
        Files.move(temp, quarantineIndex, REPLACE_EXISTING)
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

internal enum class MirrorActionKind(val prefix: String) {
    QUARANTINE("[MIRROR:QUARANTINE]"),
    PURGE("[MIRROR:PURGE]"),
    RESTORE("[MIRROR:RESTORE]"),
    PREVIEW_QUARANTINE("[MIRROR:PREVIEW_QUARANTINE]"),
    PREVIEW_PURGE("[MIRROR:PREVIEW_PURGE]"),
    PREVIEW_RESTORE("[MIRROR:PREVIEW_RESTORE]"),
    CONFLICT("[MIRROR:CONFLICT]"),
}

internal data class MirrorAction(
    val kind: MirrorActionKind,
    val asset: Asset,
    val relativePath: Path,
    val filePath: Path,
    val message: String,
)

internal data class MirrorReport(
    val quarantine: List<Path>,
    val restore: List<Path>,
    val purge: List<Path>,
    val conflicts: List<Path>,
    val actions: List<MirrorAction>,
)
