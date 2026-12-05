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
        assertTrue(previewReport.conflicts.isEmpty())
        assertTrue(Files.isRegularFile(deletedPath))
        assertTrue(Files.isRegularFile(unselectedPath))

        val mirrorReport = library.reconcile(inventory, history, config, preview = false)
        assertEquals(listOf(Path.of("10/102_deleted.jpg")), mirrorReport.quarantine)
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
        assertTrue(Files.isRegularFile(deletedPath))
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
        assertEquals(listOf(Path.of("11/103_dup.jpg")), report.conflicts)
        assertTrue(Files.isRegularFile(livePath))
        assertTrue(Files.isRegularFile(quarantinedPath))
    }

    private fun buildConfig(targetPath: String) = CrontabConfig(
        expression = "0 0 * * * ?",
        timeZone = "UTC",
        targetPath = targetPath,
        downloadImages = true,
        downloadVideos = true,
        rewriteExifTime = false,
        rewriteExifTimeZone = null,
        downloadAudios = false,
        notify = false,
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
