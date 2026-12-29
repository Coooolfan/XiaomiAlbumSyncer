package com.coooolfan.xiaomialbumsyncer.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class MountPathServiceTest {
    private val service = MountPathService()

    @Test
    fun fallsBackToDefaultWhenNoTrimEnv() {
        assertEquals("/app/download", service.resolveDefaultDownloadPath(emptyMap()))
    }

    @Test
    fun usesFirstAccessiblePath() {
        val env = mapOf("TRIM_DATA_ACCESSIBLE_PATHS" to "/vol1/photos")
        assertEquals("/vol1/photos", service.resolveDefaultDownloadPath(env))
    }

    @Test
    fun usesFirstAccessiblePathWhenMultiple() {
        val env = mapOf("TRIM_DATA_ACCESSIBLE_PATHS" to "/vol1/photos:/vol2/photos")
        assertEquals("/vol1/photos", service.resolveDefaultDownloadPath(env))
    }

    @Test
    fun skipsEmptySegmentsAndTrimsWhitespace() {
        val env = mapOf("TRIM_DATA_ACCESSIBLE_PATHS" to " :  /vol1/photos  ::/vol2")
        assertEquals("/vol1/photos", service.resolveDefaultDownloadPath(env))
    }

    @Test
    fun trimsTrailingSlash() {
        val env = mapOf("TRIM_DATA_ACCESSIBLE_PATHS" to "/vol1/photos/")
        assertEquals("/vol1/photos", service.resolveDefaultDownloadPath(env))
    }

    @Test
    fun keepsRootPath() {
        val env = mapOf("TRIM_DATA_ACCESSIBLE_PATHS" to "/")
        assertEquals("/", service.resolveDefaultDownloadPath(env))
    }

    @Test
    fun prefersDataSuffixInSharePaths() {
        val env = mapOf("TRIM_DATA_SHARE_PATHS" to "/vol1/xas:/vol1/xas/data")
        assertEquals("/vol1/xas/data", service.resolveDefaultDownloadPath(env))
    }

    @Test
    fun prefersFirstDataSuffixInSharePaths() {
        val env = mapOf("TRIM_DATA_SHARE_PATHS" to "/vol1/data:/vol2/data")
        assertEquals("/vol1/data", service.resolveDefaultDownloadPath(env))
    }

    @Test
    fun usesFirstSharePathWhenNoDataSuffix() {
        val env = mapOf("TRIM_DATA_SHARE_PATHS" to "/vol1/xas:/vol2/xas")
        assertEquals("/vol1/xas", service.resolveDefaultDownloadPath(env))
    }

    @Test
    fun accessiblePathsTakePrecedenceOverSharePaths() {
        val env = mapOf(
            "TRIM_DATA_ACCESSIBLE_PATHS" to "/vol1/photos",
            "TRIM_DATA_SHARE_PATHS" to "/vol1/xas/data"
        )
        assertEquals("/vol1/photos", service.resolveDefaultDownloadPath(env))
    }

    @Test
    fun fallsBackToSharePathsWhenAccessibleEmpty() {
        val env = mapOf(
            "TRIM_DATA_ACCESSIBLE_PATHS" to "  :: ",
            "TRIM_DATA_SHARE_PATHS" to "/vol1/xas/data"
        )
        assertEquals("/vol1/xas/data", service.resolveDefaultDownloadPath(env))
    }

    @Test
    fun liveSharedFoldersTakePrecedenceOverEnvPaths() {
        val env = mapOf(
            "TRIM_DATA_ACCESSIBLE_PATHS" to "/vol1/old",
            "TRIM_DATA_SHARE_PATHS" to "/vol1/xas/data"
        )
        assertEquals(
            "/vol2/live-photos",
            service.resolveDefaultDownloadPath(env, liveSharedFolders = listOf("/vol2/live-photos/"))
        )
    }
}
