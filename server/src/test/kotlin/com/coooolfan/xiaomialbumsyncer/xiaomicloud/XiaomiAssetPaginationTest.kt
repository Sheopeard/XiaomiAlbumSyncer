package com.coooolfan.xiaomialbumsyncer.xiaomicloud

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class XiaomiAssetPaginationTest {
    private val objectMapper = jacksonObjectMapper()

    @Test
    fun `recording pagination stops on a short final page`() {
        assertTrue(shouldFetchNextAssetPage(audioAlbum = true, assetCount = 500, pageSize = 500, isLastPage = false))
        assertFalse(shouldFetchNextAssetPage(audioAlbum = true, assetCount = 163, pageSize = 500, isLastPage = false))
        assertTrue(shouldFetchNextAssetPage(audioAlbum = false, assetCount = 200, pageSize = 200, isLastPage = false))
        assertFalse(shouldFetchNextAssetPage(audioAlbum = false, assetCount = 200, pageSize = 200, isLastPage = true))
        assertFalse(shouldFetchNextAssetPage(audioAlbum = false, assetCount = 0, pageSize = 200, isLastPage = false))
    }

    @Test
    fun `mirror gallery verification accepts valid empty terminal responses only when expected empty`() {
        val acceptedPayloads = listOf(
            """{"code":0,"result":"ok","data":{"galleries":[],"isLastPage":true}}""",
            """{"code":0,"result":"ok","data":{"isLastPage":true}}""",
            """{"code":0,"result":"ok","data":{"galleries":null,"isLastPage":true}}""",
            """{"code":0,"result":"ok","data":{"galleries":[]}}""",
            """{"code":0,"result":"ok","data":{}}""",
            """{"code":0,"result":"ok","data":null}""",
            """{"code":0,"result":"ok"}""",
        )
        acceptedPayloads.forEach { payload ->
            val tree = objectMapper.readTree(payload)
            val result = verifyMirrorGalleryPage(
                albumName = "屏幕录制",
                albumRemoteKey = "99",
                pageNum = 0,
                responseTree = tree,
                assetArrayJson = tree.at("/data/galleries"),
                lastPage = tree.at("/data/isLastPage"),
                allowEmptyTerminalPage = true,
            )
            assertTrue(result.assets.isEmpty(), payload)
            assertTrue(result.isLastPage, payload)
        }
    }

    @Test
    fun `mirror gallery verification rejects malformed or contradictory empty responses`() {
        val rejectedPayloads = listOf(
            """{}""",
            """{"code":0,"result":"error","data":{}}""",
            """{"code":0,"result":"ok","data":{"galleries":[],"isLastPage":false}}""",
            """{"code":0,"result":"ok","data":{"isLastPage":false}}""",
            """{"code":0,"result":"ok","data":{"galleries":"bad","isLastPage":true}}""",
        )
        rejectedPayloads.forEach { payload ->
            val tree = objectMapper.readTree(payload)
            assertThrows(IllegalStateException::class.java, {
                verifyMirrorGalleryPage(
                    albumName = "屏幕录制",
                    albumRemoteKey = "99",
                    pageNum = 0,
                    responseTree = tree,
                    assetArrayJson = tree.at("/data/galleries"),
                    lastPage = tree.at("/data/isLastPage"),
                    allowEmptyTerminalPage = true,
                )
            }, payload)
        }

        val nonEmptyTree = objectMapper.readTree("""{"code":0,"result":"ok","data":{"galleries":[{"id":1}],"isLastPage":true}}""")
        val nonEmpty = verifyMirrorGalleryPage(
            albumName = "屏幕录制",
            albumRemoteKey = "99",
            pageNum = 0,
            responseTree = nonEmptyTree,
            assetArrayJson = nonEmptyTree.at("/data/galleries"),
            lastPage = nonEmptyTree.at("/data/isLastPage"),
            allowEmptyTerminalPage = true,
        )
        assertEquals(1, nonEmpty.assets.size)
        assertTrue(nonEmpty.isLastPage)
    }

    @Test
    fun `mirror gallery verification rejects omitted fields when album is non-empty or past page 0`() {
        val payloads = listOf(
            """{"code":0,"result":"ok","data":{}}""",
            """{"code":0,"result":"ok","data":{"isLastPage":true}}""",
            """{"code":0,"result":"ok","data":{"galleries":[]}}""",
        )
        payloads.forEach { payload ->
            val tree = objectMapper.readTree(payload)
            val errNonEmpty = assertThrows(IllegalStateException::class.java) {
                verifyMirrorGalleryPage(
                    albumName = "屏幕截图",
                    albumRemoteKey = "2",
                    pageNum = 0,
                    responseTree = tree,
                    assetArrayJson = tree.at("/data/galleries"),
                    lastPage = tree.at("/data/isLastPage"),
                    allowEmptyTerminalPage = false,
                )
            }
            val msg = errNonEmpty.message.orEmpty()
            assertTrue(msg.contains("album=屏幕截图"), msg)
            assertTrue(msg.contains("remoteKey=2"), msg)
            assertTrue(msg.contains("page=1"), msg)
            assertTrue(msg.contains("galleries="), msg)
            assertTrue(msg.contains("isLastPage="), msg)

            assertThrows(IllegalStateException::class.java) {
                verifyMirrorGalleryPage(
                    albumName = "屏幕录制",
                    albumRemoteKey = "99",
                    pageNum = 1,
                    responseTree = tree,
                    assetArrayJson = tree.at("/data/galleries"),
                    lastPage = tree.at("/data/isLastPage"),
                    allowEmptyTerminalPage = true,
                )
            }
        }
    }
}
