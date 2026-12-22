package com.coooolfan.xiaomialbumsyncer.xiaomicloud

import com.coooolfan.xiaomialbumsyncer.model.Album
import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class XiaomiAssetPaginationTest {
    @Test
    fun `recording pagination stops on a short final page`() {
        assertTrue(shouldFetchNextAssetPage(audioAlbum = true, assetCount = 500, pageSize = 500, isLastPage = false))
        assertFalse(shouldFetchNextAssetPage(audioAlbum = true, assetCount = 163, pageSize = 500, isLastPage = false))
        assertTrue(shouldFetchNextAssetPage(audioAlbum = false, assetCount = 200, pageSize = 200, isLastPage = false))
        assertFalse(shouldFetchNextAssetPage(audioAlbum = false, assetCount = 200, pageSize = 200, isLastPage = true))
        assertFalse(shouldFetchNextAssetPage(audioAlbum = false, assetCount = 0, pageSize = 200, isLastPage = false))
    }

    @Test
    fun `global allitems parser handles numeric and string groupIds and skips deleted assets`() {
        val mapper = ObjectMapper()
        val data = mapper.readTree(
            """
            {
              "syncTag": "27297707879076065",
              "lastPage": true,
              "content": [
                {
                  "id": 1001,
                  "groupId": 1,
                  "tag": "27297707879076060",
                  "status": "custom",
                  "type": "image",
                  "fileName": "cam.jpg",
                  "dateTaken": 1714651200000,
                  "sha1": "aaa",
                  "mimeType": "image/jpeg",
                  "size": 100
                },
                {
                  "id": 1002,
                  "groupId": "14011692857755040",
                  "tag": "27297707879076062",
                  "status": "custom",
                  "type": "image",
                  "fileName": "wx.jpg",
                  "dateTaken": 1714651201000,
                  "sha1": "bbb",
                  "mimeType": "image/jpeg",
                  "size": 200
                },
                {
                  "id": 1003,
                  "groupId": "14011692857755040",
                  "tag": "27297707879076064",
                  "status": "deleted",
                  "type": "image",
                  "fileName": "wx-del.jpg",
                  "dateTaken": 1714651202000,
                  "sha1": "ccc",
                  "mimeType": "image/jpeg",
                  "size": 300
                },
                {
                  "id": 1004,
                  "groupId": 2,
                  "tag": "27297707879076063",
                  "status": "custom",
                  "type": "image",
                  "fileName": "unselected.jpg",
                  "dateTaken": 1714651203000,
                  "sha1": "ddd",
                  "mimeType": "image/jpeg",
                  "size": 400
                }
              ]
            }
            """.trimIndent()
        )
        val cameraAlbum = Album { id = 10L; remoteKey = "1"; name = "相机"; accountId = 1L; shadow = false }
        val wechatAlbum = Album { id = 20L; remoteKey = "14011692857755040"; name = "微信"; accountId = 1L; shadow = false }

        val page = parseGlobalAllItemsData(
            data,
            mapOf("1" to cameraAlbum, "14011692857755040" to wechatAlbum),
        )

        assertEquals("27297707879076065", page.syncTag)
        assertTrue(page.lastPage)
        assertEquals(
            mapOf(
                "1" to 27297707879076060L,
                "14011692857755040" to 27297707879076064L,
                "2" to 27297707879076063L,
            ),
            page.latestTagByGroupId,
        )
        assertEquals(listOf("1001", "1002"), page.assets.map { it.remoteKey })
        assertEquals(listOf(10L, 20L), page.assets.map { it.album.id })
    }
}
