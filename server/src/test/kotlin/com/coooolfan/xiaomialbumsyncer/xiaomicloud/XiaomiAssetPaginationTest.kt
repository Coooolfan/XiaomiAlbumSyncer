package com.coooolfan.xiaomialbumsyncer.xiaomicloud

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
    fun `album sync info compares numeric watermarks monotonically`() {
        val remote = AlbumSyncInfo(albumId = 1L, incrementalTag = "27282646527873248", totalImageCount = 10L)

        assertTrue(remote.hasChangesSince(null))
        assertTrue(remote.hasChangesSince("27282490989777121"))
        assertFalse(remote.hasChangesSince("27282646527873248"))
        assertFalse(remote.hasChangesSince("27282646527873249"))

        val staleAlbum = AlbumSyncInfo(albumId = 1000L, incrementalTag = "23017610700334529", totalImageCount = 1L)
        assertFalse(staleAlbum.hasChangesSince("27282646527873249"))

        val nonNumeric = AlbumSyncInfo(albumId = 2L, incrementalTag = "opaque-v2", totalImageCount = 1L)
        assertTrue(nonNumeric.hasChangesSince("opaque-v1"))
        assertFalse(nonNumeric.hasChangesSince("opaque-v2"))
    }
}
