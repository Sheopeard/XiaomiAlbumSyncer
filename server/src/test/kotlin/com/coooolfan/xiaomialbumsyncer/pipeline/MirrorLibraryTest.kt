package com.coooolfan.xiaomialbumsyncer.pipeline

import com.coooolfan.xiaomialbumsyncer.model.*
import com.coooolfan.xiaomialbumsyncer.service.MirrorAlbumSnapshot
import com.coooolfan.xiaomialbumsyncer.service.MirrorInventory
import com.coooolfan.xiaomialbumsyncer.xiaomicloud.AlbumSyncInfo
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.time.Instant

class MirrorLibraryTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `reconcile scopes quarantine by selected album and asset remoteKey`() {
        val taskId = 7L
        val library = MirrorLibrary(tempDir.toString(), taskId)
        val config = buildConfig(tempDir.toString())

        val selectedAlbum = buildAlbum(id = 10L, remoteKey = "2", name = "Screenshots")
        val unselectedAlbum = buildAlbum(id = 20L, remoteKey = "3", name = "Other")

        val keptAsset = buildAsset(id = 101L, remoteKey = "1001", fileName = "kept.jpg", album = selectedAlbum)
        val deletedAsset = buildAsset(id = 102L, remoteKey = "1002", fileName = "deleted.jpg", album = selectedAlbum)
        val unselectedAssetSameKey = buildAsset(id = 201L, remoteKey = "1002", fileName = "other.jpg", album = unselectedAlbum)

        val keptPath = library.downloadPath(keptAsset)
        val deletedPath = library.downloadPath(deletedAsset)
        val unselectedPath = library.downloadPath(unselectedAssetSameKey)
        listOf(keptPath, deletedPath, unselectedPath).forEach {
            Files.createDirectories(it.parent)
            Files.writeString(it, it.fileName.toString())
        }

        val history = listOf(
            historyDetail(keptAsset, keptPath),
            historyDetail(deletedAsset, deletedPath),
            historyDetail(unselectedAssetSameKey, unselectedPath),
        )
        val inventory = MirrorInventory(
            assetIds = setOf(keptAsset.id),
            albumRemoteKeys = mapOf(selectedAlbum.id to setOf("1001")),
            albums = listOf(selectedAlbum),
            albumSnapshot = mapOf(2L to MirrorAlbumSnapshot(AlbumSyncInfo(2L, "tag-1", 2L), mediaCount = 1L)),
        )

        val previewReport = library.reconcile(inventory, history, config, preview = true)
        assertEquals(listOf(Path.of("10/102_deleted.jpg")), previewReport.quarantine)
        assertTrue(previewReport.restore.isEmpty())
        assertTrue(previewReport.purge.isEmpty())
        assertTrue(previewReport.conflicts.isEmpty())
        assertEquals(listOf(MirrorActionKind.PREVIEW_QUARANTINE), previewReport.actions.map { it.kind })
        assertTrue(Files.isRegularFile(deletedPath))
        assertTrue(Files.isRegularFile(unselectedPath))

        val mirrorReport = library.reconcile(inventory, history, config, preview = false)
        assertEquals(listOf(Path.of("10/102_deleted.jpg")), mirrorReport.quarantine)
        assertEquals(listOf(MirrorActionKind.QUARANTINE), mirrorReport.actions.map { it.kind })
        assertFalse(Files.exists(deletedPath))
        assertTrue(Files.isRegularFile(keptPath))
        assertTrue(Files.isRegularFile(unselectedPath))
        val quarantinedPath = tempDir.resolve("xas-mirror-$taskId/.quarantine/10/102_deleted.jpg")
        assertTrue(Files.isRegularFile(quarantinedPath))

        val restoreInventory = MirrorInventory(
            assetIds = setOf(keptAsset.id, deletedAsset.id),
            albumRemoteKeys = mapOf(selectedAlbum.id to setOf("1001", "1002")),
            albums = listOf(selectedAlbum),
            albumSnapshot = mapOf(2L to MirrorAlbumSnapshot(AlbumSyncInfo(2L, "tag-2", 2L), mediaCount = 2L)),
        )
        val restoreReport = library.reconcile(restoreInventory, history, config, preview = false)
        assertTrue(restoreReport.quarantine.isEmpty())
        assertEquals(listOf(Path.of("10/102_deleted.jpg")), restoreReport.restore)
        assertEquals(listOf(MirrorActionKind.RESTORE), restoreReport.actions.map { it.kind })
        assertTrue(Files.isRegularFile(deletedPath))
        assertFalse(Files.exists(quarantinedPath))
    }

    @Test
    fun `reconcile retains quarantined file until retention days elapse and purges after 30 days`() {
        val taskId = 9L
        val library = MirrorLibrary(tempDir.toString(), taskId)
        val album = buildAlbum(id = 12L, remoteKey = "2", name = "Screenshots")
        val asset = buildAsset(id = 104L, remoteKey = "1004", fileName = "old.jpg", album = album)
        val livePath = library.downloadPath(asset)
        Files.createDirectories(livePath.parent)
        Files.writeString(livePath, "content")

        val history = listOf(historyDetail(asset, livePath))
        val emptyInventory = MirrorInventory(
            assetIds = emptySet(),
            albumRemoteKeys = mapOf(album.id to emptySet()),
            albums = listOf(album),
            albumSnapshot = mapOf(2L to MirrorAlbumSnapshot(AlbumSyncInfo(2L, "tag-4", 0L), mediaCount = 0L)),
        )

        val t0 = Instant.parse("2026-11-01T00:00:00Z")
        val defaultConfig = buildConfig(tempDir.toString(), quarantineAutoCleanDays = null)
        library.reconcile(emptyInventory, history, defaultConfig, preview = false, now = t0)
        val quarantinedPath = tempDir.resolve("xas-mirror-$taskId/.quarantine/12/104_old.jpg")
        assertTrue(Files.isRegularFile(quarantinedPath))

        // 未开启自动清理时，超过 30 天仍保留
        val retainedReport = library.reconcile(
            emptyInventory,
            history,
            defaultConfig,
            preview = false,
            now = t0.plus(Duration.ofDays(40)),
        )
        assertTrue(retainedReport.purge.isEmpty())
        assertTrue(Files.isRegularFile(quarantinedPath))

        // 开启 30 天自动清理：29 天仍保留，30 天在 preview 下仅预告，正式模式删除
        val cleanConfig = buildConfig(tempDir.toString(), quarantineAutoCleanDays = 30)
        val day29 = library.reconcile(
            emptyInventory,
            history,
            cleanConfig,
            preview = false,
            now = t0.plus(Duration.ofDays(29)),
        )
        assertTrue(day29.purge.isEmpty())
        assertTrue(Files.isRegularFile(quarantinedPath))

        val day30Preview = library.reconcile(
            emptyInventory,
            history,
            cleanConfig,
            preview = true,
            now = t0.plus(Duration.ofDays(30)),
        )
        assertEquals(listOf(Path.of("12/104_old.jpg")), day30Preview.purge)
        assertEquals(listOf(MirrorActionKind.PREVIEW_PURGE), day30Preview.actions.map { it.kind })
        assertTrue(Files.isRegularFile(quarantinedPath))

        val day30Mirror = library.reconcile(
            emptyInventory,
            history,
            cleanConfig,
            preview = false,
            now = t0.plus(Duration.ofDays(30)),
        )
        assertEquals(listOf(Path.of("12/104_old.jpg")), day30Mirror.purge)
        assertEquals(listOf(MirrorActionKind.PURGE), day30Mirror.actions.map { it.kind })
        assertFalse(Files.exists(quarantinedPath))
        val indexContent = Files.readString(tempDir.resolve("xas-mirror-$taskId/.quarantine-index.txt"))
        assertFalse(indexContent.contains("12/104_old.jpg"))
    }

    @Test
    fun `reconcile backfills timestamp for pre-existing quarantined file without immediate purge`() {
        val taskId = 10L
        val library = MirrorLibrary(tempDir.toString(), taskId)
        val album = buildAlbum(id = 13L, remoteKey = "2", name = "Screenshots")
        val asset = buildAsset(id = 105L, remoteKey = "1005", fileName = "legacy.jpg", album = album)
        val livePath = library.downloadPath(asset)
        val quarantinedPath = tempDir.resolve("xas-mirror-$taskId/.quarantine/13/105_legacy.jpg")
        Files.createDirectories(quarantinedPath.parent)
        Files.writeString(quarantinedPath, "legacy")
        // 即使文件 mtime 是两年前（如开启了重写文件时间），首次观测也不得立即删除
        Files.setLastModifiedTime(quarantinedPath, FileTime.from(Instant.parse("2023-01-01T00:00:00Z")))

        val history = listOf(historyDetail(asset, livePath))
        val emptyInventory = MirrorInventory(
            assetIds = emptySet(),
            albumRemoteKeys = mapOf(album.id to emptySet()),
            albums = listOf(album),
            albumSnapshot = mapOf(2L to MirrorAlbumSnapshot(AlbumSyncInfo(2L, "tag-5", 0L), mediaCount = 0L)),
        )
        val cleanConfig = buildConfig(tempDir.toString(), quarantineAutoCleanDays = 30)
        val firstSeen = Instant.parse("2026-12-05T12:00:00Z")

        val firstRun = library.reconcile(emptyInventory, history, cleanConfig, preview = false, now = firstSeen)
        assertTrue(firstRun.purge.isEmpty())
        assertTrue(Files.isRegularFile(quarantinedPath))

        val day29 = library.reconcile(
            emptyInventory,
            history,
            cleanConfig,
            preview = false,
            now = firstSeen.plus(Duration.ofDays(29)),
        )
        assertTrue(day29.purge.isEmpty())
        assertTrue(Files.isRegularFile(quarantinedPath))

        val day30 = library.reconcile(
            emptyInventory,
            history,
            cleanConfig,
            preview = false,
            now = firstSeen.plus(Duration.ofDays(30)),
        )
        assertEquals(listOf(Path.of("13/105_legacy.jpg")), day30.purge)
        assertFalse(Files.exists(quarantinedPath))
    }

    @Test
    fun `reconcile records conflict when both live and quarantined copies exist`() {
        val taskId = 8L
        val library = MirrorLibrary(tempDir.toString(), taskId)
        val config = buildConfig(tempDir.toString())
        val album = buildAlbum(id = 11L, remoteKey = "2", name = "Screenshots")
        val asset = buildAsset(id = 103L, remoteKey = "1003", fileName = "dup.jpg", album = album)

        val livePath = library.downloadPath(asset)
        val quarantinedPath = tempDir.resolve("xas-mirror-$taskId/.quarantine/11/103_dup.jpg")
        Files.createDirectories(livePath.parent)
        Files.createDirectories(quarantinedPath.parent)
        Files.writeString(livePath, "live")
        Files.writeString(quarantinedPath, "quarantined")

        val inventory = MirrorInventory(
            assetIds = emptySet(),
            albumRemoteKeys = mapOf(album.id to emptySet()),
            albums = listOf(album),
            albumSnapshot = mapOf(2L to MirrorAlbumSnapshot(AlbumSyncInfo(2L, "tag-3", 0L), mediaCount = 0L)),
        )
        val report = library.reconcile(inventory, listOf(historyDetail(asset, livePath)), config, preview = false)

        assertTrue(report.quarantine.isEmpty())
        assertTrue(report.restore.isEmpty())
        assertTrue(report.purge.isEmpty())
        assertEquals(listOf(Path.of("11/103_dup.jpg")), report.conflicts)
        assertEquals(listOf(MirrorActionKind.CONFLICT), report.actions.map { it.kind })
        assertTrue(Files.isRegularFile(livePath))
        assertTrue(Files.isRegularFile(quarantinedPath))
    }

    private fun buildConfig(targetPath: String, quarantineAutoCleanDays: Int? = null) = CrontabConfig(
        expression = "0 0 * * * ?",
        timeZone = "UTC",
        targetPath = targetPath,
        downloadImages = true,
        downloadVideos = true,
        rewriteExifTime = false,
        rewriteExifTimeZone = null,
        downloadAudios = false,
        notify = false,
        quarantineAutoCleanDays = quarantineAutoCleanDays,
    )

    private fun buildAlbum(id: Long, remoteKey: String, name: String) = Album {
        this.id = id
        this.remoteKey = remoteKey
        this.name = name
        assetCount = 0L
        lastUpdateTime = Instant.EPOCH
    }

    private fun buildAsset(id: Long, remoteKey: String, fileName: String, album: Album) = Asset {
        this.id = id
        this.remoteKey = remoteKey
        this.fileName = fileName
        type = AssetType.IMAGE
        dateTaken = Instant.parse("2025-01-01T00:00:00Z")
        this.album = album
        checksum = "abc"
        mimeType = "image/jpeg"
        title = fileName
        size = 10L
    }

    private fun historyDetail(asset: Asset, filePath: Path) = CrontabHistoryDetail {
        id = asset.id
        this.asset = asset
        this.filePath = filePath.toString()
        downloadCompleted = true
        sha1Verified = true
        exifFilled = true
        fsTimeUpdated = true
        downloadTime = Instant.EPOCH
    }
}
