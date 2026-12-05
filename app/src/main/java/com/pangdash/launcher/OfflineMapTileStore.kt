package com.pangdash.launcher

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.webkit.WebResourceResponse
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.asinh
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.tan

/**
 * Pure JVM tile coordinate & area planning helpers (100% testable with JUnit).
 */
object OfflineMapMath {
    data class TileCoord(val z: Int, val x: Int, val y: Int)

    private const val MAX_MERCATOR_LAT = 85.05112878
    private val OSM_TILE_REGEX = Regex("""^https://tile\.openstreetmap\.org/(\d{1,2})/(\d+)/(\d+)\.png(?:\?.*)?$""", RegexOption.IGNORE_CASE)
    private val GOOGLE_TILE_REGEX = Regex("""^https://mt[0-3]\.google\.com/vt(?:/|\?).*$""", RegexOption.IGNORE_CASE)
    private val QUERY_X_REGEX = Regex("""[?&/]x=(\d+)(?:&|$)""")
    private val QUERY_Y_REGEX = Regex("""[?&/]y=(\d+)(?:&|$)""")
    private val QUERY_Z_REGEX = Regex("""[?&/]z=(\d+)(?:&|$)""")

    fun isValidCoord(z: Int, x: Int, y: Int): Boolean {
        if (z !in 1..19) return false
        val maxIdx = (1 shl z) - 1
        return x in 0..maxIdx && y in 0..maxIdx
    }

    fun parseTileUrl(url: String?): TileCoord? {
        if (url.isNullOrBlank()) return null
        val trimmed = url.trim()
        OSM_TILE_REGEX.matchEntire(trimmed)?.let { m ->
            val z = m.groupValues[1].toIntOrNull() ?: return null
            val x = m.groupValues[2].toIntOrNull() ?: return null
            val y = m.groupValues[3].toIntOrNull() ?: return null
            return if (isValidCoord(z, x, y)) TileCoord(z, x, y) else null
        }
        if (GOOGLE_TILE_REGEX.matches(trimmed)) {
            val z = QUERY_Z_REGEX.find(trimmed)?.groupValues?.get(1)?.toIntOrNull() ?: return null
            val x = QUERY_X_REGEX.find(trimmed)?.groupValues?.get(1)?.toIntOrNull() ?: return null
            val y = QUERY_Y_REGEX.find(trimmed)?.groupValues?.get(1)?.toIntOrNull() ?: return null
            return if (isValidCoord(z, x, y)) TileCoord(z, x, y) else null
        }
        return null
    }

    fun latLngToTile(lat: Double, lng: Double, z: Int): TileCoord {
        val safeZ = z.coerceIn(1, 19)
        val n = (1 shl safeZ).toDouble()
        val clampedLat = lat.coerceIn(-MAX_MERCATOR_LAT, MAX_MERCATOR_LAT)
        val wrappedLng = ((lng + 180.0) % 360.0 + 360.0) % 360.0 - 180.0
        val latRad = clampedLat * PI / 180.0
        val x = floor(((wrappedLng + 180.0) / 360.0) * n).toInt().coerceIn(0, (1 shl safeZ) - 1)
        val y = floor((1.0 - asinh(tan(latRad)) / PI) / 2.0 * n).toInt().coerceIn(0, (1 shl safeZ) - 1)
        return TileCoord(safeZ, x, y)
    }

    fun buildRadiusPlan(
        centerLat: Double,
        centerLng: Double,
        radiusKm: Double,
        minZoom: Int = 11,
        maxZoom: Int = 16,
        maxTiles: Int = 2500
    ): List<TileCoord> {
        if (!centerLat.isFinite() || !centerLng.isFinite() || !radiusKm.isFinite()) return emptyList()
        val safeRadius = radiusKm.coerceIn(1.0, 60.0)
        val loZ = minZoom.coerceIn(1, 17)
        val hiZ = maxZoom.coerceIn(loZ, 17)
        val cosLat = max(0.2, cos(centerLat.coerceIn(-80.0, 80.0) * PI / 180.0))

        val result = ArrayList<TileCoord>()
        for (z in loZ..hiZ) {
            // Pada zoom jalan detail (z=16) untuk radius kota besar (>10 km), fokuskan z16 di inti 8 km
            // agar ukuran cache tetap hemat (~35-50 MB); wilayah luar tetap tajam via z15 + parent upscale.
            val effectiveR = if (z >= 16 && safeRadius > 10.0) 8.0 else safeRadius
            val dLat = effectiveR / 111.32
            val dLng = effectiveR / (111.32 * cosLat)
            val nw = latLngToTile(centerLat + dLat, centerLng - dLng, z)
            val se = latLngToTile(centerLat - dLat, centerLng + dLng, z)
            val xMin = min(nw.x, se.x)
            val xMax = max(nw.x, se.x)
            val yMin = min(nw.y, se.y)
            val yMax = max(nw.y, se.y)
            for (x in xMin..xMax) {
                for (y in yMin..yMax) {
                    if (result.size >= maxTiles) return result
                    result.add(TileCoord(z, x, y))
                }
            }
        }
        return result
    }

    fun buildBoundsPlan(
        south: Double,
        west: Double,
        north: Double,
        east: Double,
        minZoom: Int = 11,
        maxZoom: Int = 16,
        maxTiles: Int = 2500
    ): List<TileCoord> {
        if (!south.isFinite() || !west.isFinite() || !north.isFinite() || !east.isFinite()) return emptyList()
        val s = min(south, north).coerceIn(-MAX_MERCATOR_LAT, MAX_MERCATOR_LAT)
        val n = max(south, north).coerceIn(-MAX_MERCATOR_LAT, MAX_MERCATOR_LAT)
        val w = min(west, east).coerceIn(-180.0, 180.0)
        val e = max(west, east).coerceIn(-180.0, 180.0)
        val loZ = minZoom.coerceIn(1, 17)
        val hiZ = maxZoom.coerceIn(loZ, 17)

        val result = ArrayList<TileCoord>()
        for (z in loZ..hiZ) {
            val nw = latLngToTile(n, w, z)
            val se = latLngToTile(s, e, z)
            val xMin = min(nw.x, se.x)
            val xMax = max(nw.x, se.x)
            val yMin = min(nw.y, se.y)
            val yMax = max(nw.y, se.y)
            val levelCount = (xMax - xMin + 1).toLong() * (yMax - yMin + 1).toLong()
            // Jangan melompat ke zoom tinggi jika area layar terlalu luas hingga melebihi batas kuota.
            if (z > loZ && result.size + levelCount > maxTiles) {
                break
            }
            for (x in xMin..xMax) {
                for (y in yMin..yMax) {
                    if (result.size >= maxTiles) return result
                    result.add(TileCoord(z, x, y))
                }
            }
        }
        return result
    }

    fun isValidImagePayload(bytes: ByteArray): Boolean {
        if (bytes.size < 100 || bytes.size > 524_288) return false
        val isPng = bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() && bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte()
        val isJpg = bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte()
        val isWebp = bytes.size >= 12 &&
            bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() && bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() && bytes[9] == 'E'.code.toByte() && bytes[10] == 'B'.code.toByte() && bytes[11] == 'P'.code.toByte()
        return isPng || isJpg || isWebp
    }

    fun detectImageMime(bytes: ByteArray): String {
        if (bytes.size >= 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte()) {
            return "image/jpeg"
        }
        if (bytes.size >= 12 && bytes[0] == 'R'.code.toByte() && bytes[8] == 'W'.code.toByte()) {
            return "image/webp"
        }
        return "image/png"
    }
}

/**
 * Penyimpanan permanen ubin peta offline di filesDir/offline_map_tiles.
 * - Otomatis menyimpan setiap ubin peta yang dimuat saat online (auto-cache permanen).
 * - Menyediakan pengunduh area offline (radius 10 km / 25 km / area tampilan peta).
 * - Otomatis memotong & memperbesar ubin induk (z-1..z-4) saat offline di zoom tinggi (z17-z19).
 */
class OfflineMapTileStore(
    context: Context,
    private val onProgress: (String) -> Unit
) {
    private val tileRoot = File(context.applicationContext.filesDir, "offline_map_tiles")
    private val downloadExecutor = Executors.newSingleThreadExecutor()
    private val workerPool = Executors.newFixedThreadPool(3)
    private val isDownloading = AtomicBoolean(false)
    private val cancelRequested = AtomicBoolean(false)
    private val currentDone = AtomicInteger(0)
    private val currentTotal = AtomicInteger(0)
    @Volatile
    private var lastPruneCheckAt = 0L

    companion object {
        private const val MAX_CACHE_BYTES = 300L * 1024L * 1024L // 300 MB (aman untuk headunit 64 GB)
        private const val CONNECT_TIMEOUT_MS = 4500
        private const val READ_TIMEOUT_MS = 6000
        private const val TILE_USER_AGENT = "Mozilla/5.0 (Linux; Android 13; PangDash/1.5) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Mobile Safari/537.36"
    }

    init {
        try {
            if (!tileRoot.exists()) tileRoot.mkdirs()
        } catch (_: Throwable) {}
    }

    private fun tileFile(coord: OfflineMapMath.TileCoord): File {
        return File(File(File(tileRoot, coord.z.toString()), coord.x.toString()), "${coord.y}.png")
    }

    private fun buildResponseHeaders(): Map<String, String> = mapOf(
        "Access-Control-Allow-Origin" to "*",
        "Cache-Control" to "public, max-age=31536000"
    )

    fun interceptTileRequest(url: String?): WebResourceResponse? {
        val coord = OfflineMapMath.parseTileUrl(url) ?: return null
        val cached = tileFile(coord)
        if (cached.exists() && cached.length() > 100L) {
            try {
                cached.setLastModified(System.currentTimeMillis())
                val bytes = cached.readBytes()
                if (OfflineMapMath.isValidImagePayload(bytes)) {
                    return WebResourceResponse(
                        OfflineMapMath.detectImageMime(bytes),
                        null,
                        200,
                        "OK",
                        buildResponseHeaders(),
                        ByteArrayInputStream(bytes)
                    )
                }
            } catch (_: Throwable) {}
        }

        // Belum ada di disk: coba ambil dari jaringan lalu simpan permanen di disk.
        val fetched = fetchTileBytes(coord, url)
        if (fetched != null) {
            saveTileAtomically(coord, fetched)
            maybePruneCacheAsync()
            return WebResourceResponse(
                OfflineMapMath.detectImageMime(fetched),
                null,
                200,
                "OK",
                buildResponseHeaders(),
                ByteArrayInputStream(fetched)
            )
        }

        // Sedang offline dan ubin pas zoom ini belum ada: perbesar ubin induk (z-1..z-4)
        // agar peta tetap terlihat mulus walau pengguna zoom in (z17-z19) tanpa internet!
        val upscaled = buildUpscaledParentTile(coord)
        if (upscaled != null) {
            return WebResourceResponse(
                "image/png",
                null,
                200,
                "OK",
                buildResponseHeaders(),
                ByteArrayInputStream(upscaled)
            )
        }
        return null
    }

    private fun buildUpscaledParentTile(coord: OfflineMapMath.TileCoord): ByteArray? {
        for (delta in 1..4) {
            val pz = coord.z - delta
            if (pz < 1) break
            val px = coord.x shr delta
            val py = coord.y shr delta
            val parentFile = tileFile(OfflineMapMath.TileCoord(pz, px, py))
            if (!parentFile.exists() || parentFile.length() <= 100L) continue
            var parentBmp: Bitmap? = null
            var cropped: Bitmap? = null
            var scaled: Bitmap? = null
            try {
                parentBmp = BitmapFactory.decodeFile(parentFile.absolutePath) ?: continue
                val pw = parentBmp.width
                val ph = parentBmp.height
                val divisions = 1 shl delta
                val subW = pw / divisions
                val subH = ph / divisions
                if (subW < 8 || subH < 8) continue
                val offsetX = (coord.x - (px shl delta)) * subW
                val offsetY = (coord.y - (py shl delta)) * subH
                if (offsetX + subW > pw || offsetY + subH > ph) continue
                cropped = Bitmap.createBitmap(parentBmp, offsetX, offsetY, subW, subH)
                scaled = Bitmap.createScaledBitmap(cropped, 256, 256, true)
                val out = ByteArrayOutputStream(16_384)
                scaled.compress(Bitmap.CompressFormat.PNG, 90, out)
                return out.toByteArray()
            } catch (_: Throwable) {
                // Coba level induk berikutnya
            } finally {
                try { if (scaled != null && scaled !== cropped) scaled.recycle() } catch (_: Throwable) {}
                try { if (cropped != null && cropped !== parentBmp) cropped.recycle() } catch (_: Throwable) {}
                try { parentBmp?.recycle() } catch (_: Throwable) {}
            }
        }
        return null
    }

    private fun fetchTileBytes(coord: OfflineMapMath.TileCoord, preferredUrl: String? = null): ByteArray? {
        val serverIdx = (coord.x + coord.y) and 3
        val googleUrl = "https://mt$serverIdx.google.com/vt/lyrs=m&hl=id&x=${coord.x}&y=${coord.y}&z=${coord.z}"
        val osmUrl = "https://tile.openstreetmap.org/${coord.z}/${coord.x}/${coord.y}.png"
        val candidates = LinkedHashSet<String>()
        if (!preferredUrl.isNullOrBlank()) candidates.add(preferredUrl)
        candidates.add(googleUrl)
        candidates.add(osmUrl)

        for (candidate in candidates) {
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(candidate).openConnection() as HttpURLConnection).apply {
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = READ_TIMEOUT_MS
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", TILE_USER_AGENT)
                    setRequestProperty("Accept", "image/png,image/webp,image/*,*/*;q=0.8")
                }
                if (conn.responseCode == HttpURLConnection.HTTP_OK) {
                    val bytes = conn.inputStream.use { it.readBytes() }
                    if (OfflineMapMath.isValidImagePayload(bytes)) {
                        return bytes
                    }
                }
            } catch (_: Throwable) {
                // Coba server cadangan berikutnya
            } finally {
                try { conn?.disconnect() } catch (_: Throwable) {}
            }
        }
        return null
    }

    private fun saveTileAtomically(coord: OfflineMapMath.TileCoord, bytes: ByteArray) {
        try {
            val dest = tileFile(coord)
            dest.parentFile?.mkdirs()
            val tmp = File(dest.parentFile, "${coord.y}.tmp.${Thread.currentThread().id}")
            FileOutputStream(tmp).use { it.write(bytes) }
            if (!tmp.renameTo(dest)) {
                try { dest.delete() } catch (_: Throwable) {}
                if (!tmp.renameTo(dest)) {
                    try { tmp.delete() } catch (_: Throwable) {}
                }
            }
        } catch (_: Throwable) {}
    }

    fun startRadiusDownload(lat: Double, lng: Double, radiusKm: Double) {
        val minZ = if (radiusKm >= 20.0) 11 else 12
        val plan = OfflineMapMath.buildRadiusPlan(lat, lng, radiusKm, minZoom = minZ, maxZoom = 16, maxTiles = 2500)
        val label = String.format(Locale.US, "Radius %.0f km", radiusKm.coerceIn(1.0, 60.0))
        startDownloadPlan(plan, label)
    }

    fun startBoundsDownload(south: Double, west: Double, north: Double, east: Double) {
        val plan = OfflineMapMath.buildBoundsPlan(south, west, north, east, minZoom = 11, maxZoom = 16, maxTiles = 2500)
        startDownloadPlan(plan, "Area Layar")
    }

    private fun startDownloadPlan(plan: List<OfflineMapMath.TileCoord>, label: String) {
        if (plan.isEmpty()) {
            emitProgress("ERROR", 0, 0, 0, 0, 0, "Koordinat peta tidak valid")
            return
        }
        if (!isDownloading.compareAndSet(false, true)) {
            emitProgress("DOWNLOADING", currentDone.get(), currentTotal.get(), 0, 0, 0, "Unduhan peta masih berjalan...")
            return
        }
        cancelRequested.set(false)
        currentDone.set(0)
        currentTotal.set(plan.size)

        downloadExecutor.execute {
            val total = plan.size
            val done = AtomicInteger(0)
            val downloaded = AtomicInteger(0)
            val skipped = AtomicInteger(0)
            val failed = AtomicInteger(0)
            var lastEmitAt = 0L

            emitProgress("DOWNLOADING", 0, total, 0, 0, 0, "Menyiapkan $label ($total ubin)...")

            try {
                val futures = plan.map { coord ->
                    workerPool.submit {
                        if (cancelRequested.get()) return@submit
                        val existing = tileFile(coord)
                        if (existing.exists() && existing.length() > 100L) {
                            skipped.incrementAndGet()
                        } else {
                            val bytes = fetchTileBytes(coord, null)
                            if (bytes != null) {
                                saveTileAtomically(coord, bytes)
                                downloaded.incrementAndGet()
                            } else {
                                failed.incrementAndGet()
                            }
                            try { Thread.sleep(18L) } catch (_: InterruptedException) {}
                        }
                        val d = done.incrementAndGet()
                        currentDone.set(d)
                        val now = System.currentTimeMillis()
                        if (d == total || now - lastEmitAt >= 260L) {
                            synchronized(this@OfflineMapTileStore) {
                                if (d == total || System.currentTimeMillis() - lastEmitAt >= 260L) {
                                    lastEmitAt = System.currentTimeMillis()
                                    emitProgress(
                                        "DOWNLOADING",
                                        d,
                                        total,
                                        downloaded.get(),
                                        skipped.get(),
                                        failed.get(),
                                        "Mengunduh $label: $d / $total ubin"
                                    )
                                }
                            }
                        }
                    }
                }
                for (f in futures) {
                    try { f.get() } catch (_: Throwable) {}
                }
                maybePruneCacheSync()
                val wasCanceled = cancelRequested.get()
                val finalState = when {
                    wasCanceled -> "CANCELED"
                    downloaded.get() == 0 && skipped.get() == 0 && failed.get() > 0 -> "ERROR"
                    else -> "DONE"
                }
                val finalMsg = when (finalState) {
                    "CANCELED" -> "Unduhan dibatalkan (${downloaded.get()} ubin baru disimpan)"
                    "ERROR" -> "Gagal mengunduh peta — periksa koneksi internet"
                    else -> "Peta offline siap (${downloaded.get()} baru, ${skipped.get()} sudah ada)"
                }
                emitProgress(finalState, done.get(), total, downloaded.get(), skipped.get(), failed.get(), finalMsg)
            } catch (t: Throwable) {
                emitProgress("ERROR", done.get(), total, downloaded.get(), skipped.get(), failed.get(), "Gagal: ${t.message ?: "kesalahan jaringan"}")
            } finally {
                isDownloading.set(false)
            }
        }
    }

    fun cancelDownload() {
        cancelRequested.set(true)
    }

    fun clearCache(): String {
        cancelRequested.set(true)
        try {
            deleteRecursively(tileRoot)
            tileRoot.mkdirs()
        } catch (_: Throwable) {}
        return getStatsJson()
    }

    private fun deleteRecursively(file: File) {
        if (file.isDirectory) {
            file.listFiles()?.forEach { deleteRecursively(it) }
        }
        try { file.delete() } catch (_: Throwable) {}
    }

    private fun computeDiskStats(): Pair<Int, Long> {
        var count = 0
        var bytes = 0L
        fun walk(dir: File) {
            val list = dir.listFiles() ?: return
            for (f in list) {
                if (f.isDirectory) {
                    walk(f)
                } else if (f.name.endsWith(".png")) {
                    count++
                    bytes += f.length()
                }
            }
        }
        try { walk(tileRoot) } catch (_: Throwable) {}
        return Pair(count, bytes)
    }

    fun getStatsJson(): String {
        val (count, bytes) = computeDiskStats()
        return JSONObject().apply {
            put("cachedTiles", count)
            put("cachedBytes", bytes)
            put("downloading", isDownloading.get())
            put("done", currentDone.get())
            put("total", currentTotal.get())
        }.toString()
    }

    private fun emitProgress(
        state: String,
        done: Int,
        total: Int,
        downloaded: Int,
        skipped: Int,
        failed: Int,
        message: String
    ) {
        val pct = if (total > 0) ((done * 100) / total).coerceIn(0, 100) else 0
        val (cachedCount, cachedBytes) = if (state != "DOWNLOADING") computeDiskStats() else Pair(-1, -1L)
        val payload = JSONObject().apply {
            put("state", state)
            put("done", done)
            put("total", total)
            put("downloaded", downloaded)
            put("skipped", skipped)
            put("failed", failed)
            put("pct", pct)
            put("message", message)
            if (cachedCount >= 0) {
                put("cachedTiles", cachedCount)
                put("cachedBytes", cachedBytes)
            }
        }.toString()
        try { onProgress(payload) } catch (_: Throwable) {}
    }

    private fun maybePruneCacheAsync() {
        val now = System.currentTimeMillis()
        if (now - lastPruneCheckAt < 5 * 60 * 1000L) return
        lastPruneCheckAt = now
        downloadExecutor.execute {
            if (!isDownloading.get()) maybePruneCacheSync()
        }
    }

    private fun maybePruneCacheSync() {
        try {
            val allFiles = ArrayList<File>()
            var totalBytes = 0L
            fun collect(dir: File) {
                val list = dir.listFiles() ?: return
                for (f in list) {
                    if (f.isDirectory) collect(f)
                    else if (f.name.endsWith(".png")) {
                        allFiles.add(f)
                        totalBytes += f.length()
                    }
                }
            }
            collect(tileRoot)
            if (totalBytes <= MAX_CACHE_BYTES) return
            allFiles.sortBy { it.lastModified() }
            val targetBytes = (MAX_CACHE_BYTES * 85L) / 100L
            for (f in allFiles) {
                if (totalBytes <= targetBytes) break
                val len = f.length()
                if (f.delete()) totalBytes -= len
            }
        } catch (_: Throwable) {}
    }

    fun shutdown() {
        cancelRequested.set(true)
        try { downloadExecutor.shutdownNow() } catch (_: Throwable) {}
        try { workerPool.shutdownNow() } catch (_: Throwable) {}
    }
}
