package com.pangdash.launcher

import java.util.Locale
import kotlin.math.roundToInt

/**
 * Parser protokol ELM327 / OBD-II (SAE J1979 Mode 01 & Mode 03 read-only)
 * dan kalkulator estimasi konsumsi BBM (MAF & fallback Speed-Density MAP).
 * Murni Kotlin tanpa dependensi Android agar mudah diuji unit test.
 */
internal object ObdProtocol {

    data class FuelEstimate(
        val litersPerHour: Double,
        val kmPerLiter: Double,
        val method: String // "MAF" | "MAP" | "NONE"
    )

    data class DtcInfo(
        val code: String,
        val title: String,
        val description: String
    )

    /** Hanya izinkan alamat IPv4 LAN privat untuk adapter OBD-II Wi-Fi (mis. 192.168.0.10:35000). */
    fun isAllowedObdWifiHost(host: String, port: Int): Boolean {
        if (port !in 1..65535) return false
        val clean = host.trim()
        val parts = clean.split('.')
        if (parts.size != 4) return false
        val octets = parts.map { it.toIntOrNull() ?: return false }
        if (octets.any { it !in 0..255 }) return false
        val a = octets[0]
        val b = octets[1]
        return a == 10 ||
            (a == 192 && b == 168) ||
            (a == 172 && b in 16..31)
    }

    /** Ekstrak byte hex bersih untuk respons Mode 01 (mis. "41 0C 1A F8" -> [0x1A, 0xF8]). */
    fun extractMode01DataBytes(raw: String, pidHex: String, expectedBytes: Int): IntArray? {
        val cleaned = normalizeResponse(raw) ?: return null
        val target = "41" + pidHex.uppercase(Locale.US)
        val idx = cleaned.indexOf(target)
        if (idx < 0) return null
        val payloadHex = cleaned.substring(idx + target.length)
        if (payloadHex.length < expectedBytes * 2) return null
        val out = IntArray(expectedBytes)
        for (i in 0 until expectedBytes) {
            val byteStr = payloadHex.substring(i * 2, i * 2 + 2)
            out[i] = byteStr.toIntOrNull(16) ?: return null
        }
        return out
    }

    private fun normalizeResponse(raw: String): String? {
        val upper = raw.uppercase(Locale.US)
        if (upper.contains("NO DATA") || upper.contains("UNABLE TO CONNECT") ||
            upper.contains("BUS INIT") && upper.contains("ERROR") ||
            upper.contains("CAN ERROR") || upper.contains("STOPPED") ||
            upper.contains("?")) {
            return null
        }
        // Pilih baris/segmen hex valid, lewati pesan "SEARCHING..." atau header frame CAN "0:" / "1:".
        val sb = StringBuilder()
        for (line in upper.split('\r', '\n')) {
            val trimmed = line.trim().replace(">", "").trim()
            if (trimmed.isEmpty() || trimmed.startsWith("SEARCHING")) continue
            val withoutPrefix = trimmed.replace(Regex("^[0-9A-F]:\\s*"), "")
            val hexOnly = withoutPrefix.replace(Regex("[^0-9A-F]"), "")
            if (hexOnly.length >= 4) sb.append(hexOnly)
        }
        val merged = sb.toString()
        return if (merged.length >= 4) merged else null
    }

    /** PID 010C: Engine RPM = ((A * 256) + B) / 4 */
    fun parseRpm(raw: String): Int? {
        val b = extractMode01DataBytes(raw, "0C", 2) ?: return null
        return (((b[0] * 256) + b[1]) / 4.0).roundToInt().coerceIn(0, 16383)
    }

    /** PID 010D: Vehicle Speed (km/j) = A */
    fun parseSpeedKmh(raw: String): Int? {
        val b = extractMode01DataBytes(raw, "0D", 1) ?: return null
        return b[0].coerceIn(0, 255)
    }

    /** PID 01A6: ECU Odometer (km) = ((A * 2^24) + (B * 2^16) + (C * 2^8) + D) / 10 (SAE J1979) */
    fun parseOdometerKm(raw: String): Double? {
        val b = extractMode01DataBytes(raw, "A6", 4) ?: return null
        val rawTenths = ((b[0].toLong() and 0xFFL) shl 24) or
            ((b[1].toLong() and 0xFFL) shl 16) or
            ((b[2].toLong() and 0xFFL) shl 8) or
            (b[3].toLong() and 0xFFL)
        if (rawTenths <= 0L || rawTenths >= 0xFFFFFFFFL) return null
        val km = rawTenths / 10.0
        return if (km in 1.0..5_000_000.0) (km * 10.0).roundToInt() / 10.0 else null
    }

    /** Integrasi trapesium jarak tempuh dari sensor kecepatan roda/ECU (PID 010D). */
    fun integrateTrapezoidalDistanceKm(prevSpeedKmh: Int, currSpeedKmh: Int, dtMs: Long): Double {
        if (dtMs !in 1L..5000L) return 0.0
        val s1 = prevSpeedKmh.coerceIn(0, 255).toDouble()
        val s2 = currSpeedKmh.coerceIn(0, 255).toDouble()
        val avgSpeed = (s1 + s2) * 0.5
        if (avgSpeed <= 0.0) return 0.0
        return (avgSpeed / 3600.0) * (dtMs / 1000.0)
    }

    /** PID 0105: Coolant Temperature (°C) = A - 40 */
    fun parseCoolantC(raw: String): Int? {
        val b = extractMode01DataBytes(raw, "05", 1) ?: return null
        return (b[0] - 40).coerceIn(-40, 215)
    }

    /** PID 0111: Throttle Position (%) = (A * 100) / 255 */
    fun parseThrottlePct(raw: String): Int? {
        val b = extractMode01DataBytes(raw, "11", 1) ?: return null
        return ((b[0] * 100.0) / 255.0).roundToInt().coerceIn(0, 100)
    }

    /** PID 0104: Calculated Engine Load (%) = (A * 100) / 255 */
    fun parseEngineLoadPct(raw: String): Int? {
        val b = extractMode01DataBytes(raw, "04", 1) ?: return null
        return ((b[0] * 100.0) / 255.0).roundToInt().coerceIn(0, 100)
    }

    /** PID 010F: Intake Air Temperature (°C) = A - 40 */
    fun parseIntakeTempC(raw: String): Int? {
        val b = extractMode01DataBytes(raw, "0F", 1) ?: return null
        return (b[0] - 40).coerceIn(-40, 215)
    }

    /** PID 0110: Mass Air Flow (g/s) = ((A * 256) + B) / 100 */
    fun parseMafGramsPerSec(raw: String): Double? {
        val b = extractMode01DataBytes(raw, "10", 2) ?: return null
        return ((b[0] * 256) + b[1]) / 100.0
    }

    /** PID 010B: Intake Manifold Absolute Pressure (kPa) = A */
    fun parseMapKpa(raw: String): Int? {
        val b = extractMode01DataBytes(raw, "0B", 1) ?: return null
        return b[0].coerceIn(0, 255)
    }

    /** PID 0106: Short Term Fuel Trim Bank 1 (%) = (A - 128) * 100 / 128 */
    fun parseStftPct(raw: String): Double? {
        val b = extractMode01DataBytes(raw, "06", 1) ?: return null
        val pct = ((b[0] - 128) * 100.0) / 128.0
        return (pct * 10.0).roundToInt() / 10.0
    }

    /** Perintah ATRV: Tegangan Aki (mis. "14.1V" -> 14.1) */
    fun parseBatteryVoltage(raw: String): Double? {
        val match = Regex("(\\d{1,2}\\.\\d{1,2})\\s*V?", RegexOption.IGNORE_CASE).find(raw) ?: return null
        val v = match.groupValues[1].toDoubleOrNull() ?: return null
        return if (v in 6.0..20.0) (v * 10.0).roundToInt() / 10.0 else null
    }

    /**
     * Mode 03 (respons diawali 43): dekode kode DTC standar SAE J2012.
     * Menangani format legacy ISO9141/KWP (43 01 33 00 00...) dan CAN ISO15765 (43 <count> <b1> <b2>...).
     */
    fun parseDtcs(raw: String): List<String> {
        val upper = raw.uppercase(Locale.US)
        if (upper.contains("NO DATA")) return emptyList()
        val lines = upper.split('\r', '\n')
            .map { it.trim().replace(">", "").trim() }
            .filter { it.isNotEmpty() && !it.startsWith("SEARCHING") }
        if (lines.isEmpty()) return emptyList()

        // Gabungkan multi-frame ISO-TP (0: 43 ... / 1: ...) atau baris standar "43 ..."
        val hasIsoTp = lines.any { Regex("^[0-9A-F]:").containsMatchIn(it) }
        val hexPayload = if (hasIsoTp) {
            val sb = StringBuilder()
            for (line in lines) {
                val stripped = line.replace(Regex("^[0-9A-F]:\\s*"), "")
                    .replace(Regex("[^0-9A-F]"), "")
                // Lewati baris panjang frame 3 digit (mis. "00A")
                if (stripped.length <= 3) continue
                sb.append(stripped)
            }
            sb.toString()
        } else {
            val sb = StringBuilder()
            for (line in lines) {
                val hex = line.replace(Regex("[^0-9A-F]"), "")
                val idx = hex.indexOf("43")
                if (idx >= 0) sb.append(hex.substring(idx))
            }
            sb.toString()
        }

        val start = hexPayload.indexOf("43")
        if (start < 0) return emptyList()
        var cursor = start + 2

        // Pada CAN ISO 15765-4, byte setelah 43 adalah jumlah DTC (ganjil jumlah byte tersisa -> ada count byte).
        val remainingHex = hexPayload.substring(cursor)
        val remainingBytes = remainingHex.length / 2
        val dataHex = if (remainingBytes >= 1 && (remainingBytes % 2 == 1 || hasIsoTp)) {
            val countByte = remainingHex.substring(0, 2).toIntOrNull(16) ?: 0
            if (countByte == 0) return emptyList()
            val neededHexLen = (countByte * 4).coerceAtMost(remainingHex.length - 2)
            remainingHex.substring(2, 2 + neededHexLen)
        } else {
            remainingHex
        }

        val codes = LinkedHashSet<String>()
        var i = 0
        while (i + 4 <= dataHex.length) {
            val chunk = dataHex.substring(i, i + 4)
            i += 4
            if (chunk == "0000") continue
            val b1 = chunk.substring(0, 2).toIntOrNull(16) ?: continue
            val b2 = chunk.substring(2, 4).toIntOrNull(16) ?: continue
            val prefix = when ((b1 shr 6) and 0x03) {
                0 -> 'P'
                1 -> 'C'
                2 -> 'B'
                else -> 'U'
            }
            val d1 = (b1 shr 4) and 0x03
            val d2 = b1 and 0x0F
            val d3 = (b2 shr 4) and 0x0F
            val d4 = b2 and 0x0F
            val code = String.format(Locale.US, "%c%d%X%X%X", prefix, d1, d2, d3, d4)
            codes.add(code)
        }
        return codes.toList()
    }

    fun describeDtc(code: String): DtcInfo {
        val c = code.uppercase(Locale.US)
        val known = mapOf(
            "P0100" to Pair("Sirkuit Sensor MAF Bermasalah", "Periksa soket dan kebersihan sensor Mass Air Flow (MAF) di saluran udara."),
            "P0101" to Pair("Rentang / Kinerja Sensor MAF", "Pembacaan aliran udara tidak sesuai. Cek filter udara, kebocoran selang intake, atau sensor MAF."),
            "P0105" to Pair("Sirkuit Sensor MAP / Tekanan Intake", "Periksa kabel dan sensor MAP di intake manifold."),
            "P0110" to Pair("Sensor Suhu Udara Masuk (IAT)", "Cek soket sensor suhu udara masuk di dekat box filter udara."),
            "P0115" to Pair("Sirkuit Sensor Suhu Radiator (ECT)", "Periksa soket sensor suhu air radiator dan kabelnya."),
            "P0118" to Pair("Suhu Coolant Tinggi / Sinyal ECT", "Suhu air radiator tinggi atau sensor ECT putus. Periksa level air radiator & kipas."),
            "P0120" to Pair("Sensor Posisi Throttle (TPS)", "Periksa sensor throttle body atau kabel pedal gas."),
            "P0130" to Pair("Sensor Oksigen O2 (Bank 1 Sensor 1)", "Cek sensor O2 di knalpot dan soket kabelnya."),
            "P0171" to Pair("Campuran BBM Terlalu Kurus (Bank 1)", "Udara berlebih / suplai BBM kurang. Cek kebocoran vakum, sensor MAF, atau tekanan pompa BBM."),
            "P0172" to Pair("Campuran BBM Terlalu Kaya (Bank 1)", "BBM terlalu banyak. Cek filter udara kotor, injektor, atau sensor O2."),
            "P0300" to Pair("Misfire Acak Terdeteksi", "Pembakaran tidak sempurna di beberapa silinder. Cek busi, koil pengapian, dan kualitas BBM."),
            "P0301" to Pair("Misfire Silinder 1", "Periksa busi, koil, atau injektor pada silinder 1."),
            "P0302" to Pair("Misfire Silinder 2", "Periksa busi, koil, atau injektor pada silinder 2."),
            "P0303" to Pair("Misfire Silinder 3", "Periksa busi, koil, atau injektor pada silinder 3."),
            "P0304" to Pair("Misfire Silinder 4", "Periksa busi, koil, atau injektor pada silinder 4."),
            "P0420" to Pair("Efisiensi Catalytic Converter Rendah", "Kinerja katalis knalpot menurun atau sensor O2 belakang perlu diperiksa."),
            "P0500" to Pair("Sensor Kecepatan Kendaraan (VSS)", "Sinyal kecepatan ke ECU terganggu. Periksa sensor kecepatan roda/transmisi."),
            "P0562" to Pair("Tegangan Sistem / Aki Terlalu Rendah", "Tegangan aki di bawah batas normal. Periksa kesehatan aki dan pengisian alternator."),
            "P0563" to Pair("Tegangan Sistem / Aki Terlalu Tinggi", "Regulator alternator berpotensi overcharge. Segera periksa kelistrikan.")
        )
        val hit = known[c]
        if (hit != null) return DtcInfo(c, hit.first, hit.second)
        val category = when {
            c.startsWith("P0") || c.startsWith("P2") -> "Sistem Mesin / Transmisi (Standar OBD-II)"
            c.startsWith("P1") || c.startsWith("P3") -> "Sistem Mesin / Transmisi (Khusus Pabrikan)"
            c.startsWith("C") -> "Sistem Sasis / ABS / Rem"
            c.startsWith("B") -> "Sistem Bodi / Kelistrikan Kabin"
            c.startsWith("U") -> "Komunikasi Jaringan CAN / Modul ECU"
            else -> "Kode Diagnostik ECU"
        }
        return DtcInfo(c, category, "Periksakan kode $c di bengkel resmi atau scanner diagnostik untuk penanganan lanjutan.")
    }

    /**
     * Hitung estimasi konsumsi BBM (L/jam & km/L).
     * Prioritas 1: MAF (g/s). Prioritas 2: Speed-Density (MAP + IAT + RPM + cc mesin).
     */
    fun estimateFuelRate(
        speedKmh: Int,
        rpm: Int?,
        mafGramsPerSec: Double?,
        mapKpa: Int?,
        intakeTempC: Int?,
        engineLoadPct: Int?,
        isDiesel: Boolean,
        engineDisplacementCc: Int
    ): FuelEstimate {
        val afr = if (isDiesel) {
            // Diesel beroperasi lean; AFR turun saat beban tinggi (~16), naik saat beban ringan (~26).
            val load = (engineLoadPct ?: 35).coerceIn(10, 100)
            (28.0 - (load * 0.12)).coerceIn(15.0, 28.0)
        } else {
            14.7
        }
        val densityGramsPerLiter = if (isDiesel) 835.0 else 745.0

        val effectiveMaf: Double
        val method: String
        if (mafGramsPerSec != null && mafGramsPerSec > 0.1) {
            effectiveMaf = mafGramsPerSec
            method = "MAF"
        } else if (rpm != null && rpm > 200 && mapKpa != null && mapKpa > 5) {
            val iatKelvin = (intakeTempC ?: 35) + 273.15
            val displacementLiters = engineDisplacementCc.coerceIn(600, 6500) / 1000.0
            val ve = 0.85
            val imap = (rpm.toDouble() * mapKpa.toDouble()) / (iatKelvin * 2.0)
            effectiveMaf = (imap / 60.0) * ve * displacementLiters * (28.97 / 8.314)
            method = "MAP"
        } else {
            return FuelEstimate(0.0, 0.0, "NONE")
        }

        val litersPerHour = ((effectiveMaf * 3600.0) / (afr * densityGramsPerLiter)).coerceIn(0.0, 80.0)
        val kmPerLiter = if (speedKmh >= 3 && litersPerHour > 0.05) {
            (speedKmh / litersPerHour).coerceIn(0.5, 99.9)
        } else {
            0.0
        }
        return FuelEstimate(
            litersPerHour = (litersPerHour * 100.0).roundToInt() / 100.0,
            kmPerLiter = (kmPerLiter * 10.0).roundToInt() / 10.0,
            method = method
        )
    }
}
