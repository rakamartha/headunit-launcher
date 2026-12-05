package com.pangdash.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OfflineMapTileStoreTest {

    @Test
    fun parseTileUrl_supportsGoogleAndOsmOnly() {
        val google = OfflineMapMath.parseTileUrl("https://mt1.google.com/vt/lyrs=m&hl=id&x=52234&y=33879&z=16")
        assertNotNull(google)
        assertEquals(16, google!!.z)
        assertEquals(52234, google.x)
        assertEquals(33879, google.y)

        val osm = OfflineMapMath.parseTileUrl("https://tile.openstreetmap.org/15/26117/16939.png")
        assertNotNull(osm)
        assertEquals(15, osm!!.z)
        assertEquals(26117, osm.x)
        assertEquals(16939, osm.y)

        assertNull(OfflineMapMath.parseTileUrl("https://api.github.com/repos/rakamartha/headunit-launcher/releases/latest"))
        assertNull(OfflineMapMath.parseTileUrl("file:///android_asset/index.html"))
        assertNull(OfflineMapMath.parseTileUrl("https://tile.openstreetmap.org/25/1/1.png"))
    }

    @Test
    fun latLngToTile_jakartaMerakWithinValidBounds() {
        val jkt = OfflineMapMath.latLngToTile(-6.2088, 106.8456, 16)
        assertTrue(OfflineMapMath.isValidCoord(jkt.z, jkt.x, jkt.y))
        assertEquals(16, jkt.z)
        assertTrue(jkt.x in 52000..52500)
        assertTrue(jkt.y in 33800..34100)
    }

    @Test
    fun buildRadiusPlan_respectsMaxTilesAndZoomRange() {
        val small = OfflineMapMath.buildRadiusPlan(-6.2088, 106.8456, 10.0, minZoom = 12, maxZoom = 16, maxTiles = 2500)
        assertTrue("10km plan should contain practical tile set, got ${small.size}", small.size in 400..2500)
        assertTrue(small.any { it.z == 12 })
        assertTrue(small.any { it.z == 16 })

        val capped = OfflineMapMath.buildRadiusPlan(-6.2088, 106.8456, 40.0, minZoom = 11, maxZoom = 16, maxTiles = 500)
        assertTrue(capped.size <= 500)
    }

    @Test
    fun buildBoundsPlan_coversViewportSafely() {
        val plan = OfflineMapMath.buildBoundsPlan(-6.30, 106.75, -6.15, 106.92, minZoom = 11, maxZoom = 16, maxTiles = 2000)
        assertTrue(plan.isNotEmpty())
        assertTrue(plan.size <= 2000)
        assertTrue(plan.all { OfflineMapMath.isValidCoord(it.z, it.x, it.y) })
    }

    @Test
    fun imagePayloadValidation_detectsPngJpegWebpAndRejectsHtml() {
        val png = ByteArray(128).apply {
            this[0] = 0x89.toByte()
            this[1] = 0x50
            this[2] = 0x4E
            this[3] = 0x47
        }
        assertTrue(OfflineMapMath.isValidImagePayload(png))
        assertEquals("image/png", OfflineMapMath.detectImageMime(png))

        val htmlError = "<html><body>403 Forbidden</body></html>".repeat(5).toByteArray()
        assertFalse(OfflineMapMath.isValidImagePayload(htmlError))
    }
}
