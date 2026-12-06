package com.pangdash.launcher

import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt

/**
 * Protokol murni USB TPMS Android (55 AA framing — kompatibel dengan receiver
 * CH340 / CP2102 / PL2303 / CDC-ACM / HID 433.92 MHz umum seperti Deelife,
 * Jansite, XTRONS, dan kit Android USB TPMS 4 sensor eksternal FL/FR/RL/RR).
 *
 * Seluruh kelas ini bebas dependensi Android agar dapat diuji penuh lewat JUnit.
 */
object TpmsProtocol {

    const val HEADER_0: Int = 0x55
    const val HEADER_1: Int = 0xAA

    enum class TirePos(val key: String, val code: Int, val labelId: String) {
        FL("fl", 0x00, "Depan Kiri (FL)"),
        FR("fr", 0x01, "Depan Kanan (FR)"),
        RL("rl", 0x10, "Belakang Kiri (RL)"),
        RR("rr", 0x11, "Belakang Kanan (RR)");

        companion object {
            fun fromKey(key: String?): TirePos? {
                val norm = key?.trim()?.lowercase() ?: return null
                return values().firstOrNull { it.key == norm }
            }

            /**
             * Memetakan byte posisi sensor standar 55 AA:
             * 0x00 = FL, 0x01 = FR, 0x10 = RL, 0x11 / 0x17 = RR.
             */
            fun fromProtocolByte(b: Int): TirePos? = when (b and 0xFF) {
                0x00 -> FL
                0x01 -> FR
                0x10 -> RL
                0x11, 0x17 -> RR
                else -> null
            }
        }
    }

    enum class PressureScale(val key: String) {
        /** Standar Deelife/Jansite/CH340: raw * 3.44 kPa (~0.4989 PSI). */
        KPA_344("kpa_344"),
        /** Varian kloning langsung PSI (1 byte = 1 PSI). */
        DIRECT_PSI("direct_psi"),
        /** Varian skala 2.5 kPa per unit (~0.3626 PSI). */
        KPA_250("kpa_250");

        companion object {
            fun fromKey(key: String?): PressureScale {
                return values().firstOrNull { it.key.equals(key?.trim(), ignoreCase = true) }
                    ?: KPA_344
            }
        }
    }

    enum class TempScale(val key: String) {
        /** Standar Deelife/Jansite: Celsius = raw - 50. */
        OFFSET_50("offset_50"),
        /** Langsung Celsius (tanpa offset). */
        DIRECT_C("direct_c"),
        /** Varian Fahrenheit -> dikonversi ke Celsius. */
        FAHRENHEIT("fahrenheit");

        companion object {
            fun fromKey(key: String?): TempScale {
                return values().firstOrNull { it.key.equals(key?.trim(), ignoreCase = true) }
                    ?: OFFSET_50
            }
        }
    }

    sealed class Packet {
        data class TireUpdate(
            val position: TirePos,
            val pressureRaw: Int,
            val tempRaw: Int,
            val statusFlags: Int,
            val pressurePsi: Double,
            val pressureBar: Double,
            val pressureKpa: Double,
            val tempC: Int,
            val lowBattery: Boolean,
            val noSignal: Boolean,
            val airLeak: Boolean,
            val highPressureFlag: Boolean,
            val lowPressureFlag: Boolean,
            val rawHex: String
        ) : Packet()

        data class SensorIdReport(
            val position: TirePos,
            val sensorIdHex: String,
            val rawHex: String
        ) : Packet()

        data class PairAck(
            val position: TirePos?,
            val completed: Boolean,
            val rawHex: String
        ) : Packet()

        data class SwapAck(
            val posA: TirePos?,
            val posB: TirePos?,
            val rawHex: String
        ) : Packet()

        data class Heartbeat(
            val command: Int,
            val rawHex: String
        ) : Packet()
    }

    /** Hitung checksum XOR dari byte 0..(len-2). */
    fun computeXorChecksum(bytes: ByteArray, length: Int = bytes.size): Int {
        var acc = 0
        for (i in 0 until length) {
            acc = acc xor (bytes[i].toInt() and 0xFF)
        }
        return acc and 0xFF
    }

    /** Hitung checksum penjumlahan 8-bit untuk varian kloning non-XOR. */
    fun computeSumChecksum(bytes: ByteArray, length: Int = bytes.size): Int {
        var acc = 0
        for (i in 0 until length) {
            acc = (acc + (bytes[i].toInt() and 0xFF)) and 0xFF
        }
        return acc
    }

    fun isValidFrameChecksum(frame: ByteArray): Boolean {
        if (frame.size < 6) return false
        val expected = frame[frame.size - 1].toInt() and 0xFF
        val xorVal = computeXorChecksum(frame, frame.size - 1)
        if (xorVal == expected) return true
        val sumVal = computeSumChecksum(frame, frame.size - 1)
        return sumVal == expected
    }

    fun toHex(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): String {
        val sb = StringBuilder(length * 3)
        for (i in offset until (offset + length).coerceAtMost(bytes.size)) {
            if (sb.isNotEmpty()) sb.append(' ')
            val v = bytes[i].toInt() and 0xFF
            sb.append(HEX_CHARS[v ushr 4]).append(HEX_CHARS[v and 0x0F])
        }
        return sb.toString()
    }

    private const val HEX_CHARS = "0123456789ABCDEF"

    fun decodePressureKpa(raw: Int, scale: PressureScale): Double {
        val u = raw and 0xFF
        return when (scale) {
            PressureScale.KPA_344 -> u * 3.44
            PressureScale.DIRECT_PSI -> u * 6.89476
            PressureScale.KPA_250 -> u * 2.5
        }
    }

    fun decodePressurePsi(raw: Int, scale: PressureScale): Double {
        val u = raw and 0xFF
        val psi = when (scale) {
            PressureScale.KPA_344 -> (u * 3.44) / 6.89476
            PressureScale.DIRECT_PSI -> u.toDouble()
            PressureScale.KPA_250 -> (u * 2.5) / 6.89476
        }
        return (psi * 10.0).roundToInt() / 10.0
    }

    fun decodePressureBar(raw: Int, scale: PressureScale): Double {
        val bar = decodePressureKpa(raw, scale) / 100.0
        return (bar * 100.0).roundToInt() / 100.0
    }

    fun decodeTempC(raw: Int, scale: TempScale): Int {
        val u = raw and 0xFF
        return when (scale) {
            TempScale.OFFSET_50 -> u - 50
            TempScale.DIRECT_C -> u
            TempScale.FAHRENHEIT -> (((u - 32.0) * 5.0) / 9.0).roundToInt()
        }
    }

    /**
     * Bangun frame perintah keluar dengan header 55 AA, byte panjang, payload, dan checksum XOR.
     */
    fun buildCommandFrame(vararg payloadAfterLen: Int): ByteArray {
        val totalLen = 3 + payloadAfterLen.size + 1
        val out = ByteArray(totalLen)
        out[0] = HEADER_0.toByte()
        out[1] = HEADER_1.toByte()
        out[2] = (totalLen and 0xFF).toByte()
        for (i in payloadAfterLen.indices) {
            out[3 + i] = (payloadAfterLen[i] and 0xFF).toByte()
        }
        out[totalLen - 1] = computeXorChecksum(out, totalLen - 1).toByte()
        return out
    }

    /** Minta status semua 4 ban & ID sensor tersimpan di receiver. */
    fun buildQueryAllCommand(): ByteArray = buildCommandFrame(0x07, 0x00)

    /** Heartbeat agar receiver terus mengirim pembaruan berkala. */
    fun buildHeartbeatCommand(): ByteArray = buildCommandFrame(0x11, 0x00)

    /** Masuk mode pairing untuk posisi ban tertentu (FL/FR/RL/RR). */
    fun buildPairSensorCommand(pos: TirePos): ByteArray = buildCommandFrame(0x01, pos.code)

    /** Keluar dari mode pairing sensor. */
    fun buildStopPairCommand(): ByteArray = buildCommandFrame(0x06, 0x00)

    /** Tukar posisi 2 ban di memori receiver saat rotasi ban. */
    fun buildSwapTiresCommand(posA: TirePos, posB: TirePos): ByteArray =
        buildCommandFrame(0x03, posA.code, posB.code)

    /**
     * Parse satu frame valid yang sudah diawali 55 AA dan lolos checksum.
     */
    fun parseFrame(
        frame: ByteArray,
        pressureScale: PressureScale = PressureScale.KPA_344,
        tempScale: TempScale = TempScale.OFFSET_50
    ): Packet? {
        if (frame.size < 6) return null
        if ((frame[0].toInt() and 0xFF) != HEADER_0 || (frame[1].toInt() and 0xFF) != HEADER_1) {
            return null
        }
        val declaredLen = frame[2].toInt() and 0xFF
        if (declaredLen != frame.size) return null
        if (!isValidFrameChecksum(frame)) return null

        val hex = toHex(frame)
        return when (declaredLen) {
            8 -> {
                val posByte = frame[3].toInt() and 0xFF
                val pos = TirePos.fromProtocolByte(posByte) ?: return Packet.Heartbeat(posByte, hex)
                val pRaw = frame[4].toInt() and 0xFF
                val tRaw = frame[5].toInt() and 0xFF
                val flags = frame[6].toInt() and 0xFF
                val psi = decodePressurePsi(pRaw, pressureScale)
                val bar = decodePressureBar(pRaw, pressureScale)
                val kpa = (decodePressureKpa(pRaw, pressureScale) * 10.0).roundToInt() / 10.0
                val tempC = decodeTempC(tRaw, tempScale)
                Packet.TireUpdate(
                    position = pos,
                    pressureRaw = pRaw,
                    tempRaw = tRaw,
                    statusFlags = flags,
                    pressurePsi = psi,
                    pressureBar = bar,
                    pressureKpa = kpa,
                    tempC = tempC,
                    lowBattery = (flags and 0x08) != 0,
                    noSignal = (flags and 0x10) != 0,
                    airLeak = (flags and 0x20) != 0,
                    highPressureFlag = (flags and 0x40) != 0,
                    lowPressureFlag = (flags and 0x80) != 0,
                    rawHex = hex
                )
            }
            9 -> {
                val pos = TirePos.fromProtocolByte(frame[3].toInt() and 0xFF)
                    ?: return Packet.Heartbeat(frame[3].toInt() and 0xFF, hex)
                val idHex = buildString(8) {
                    for (i in 4..7) {
                        val b = frame[i].toInt() and 0xFF
                        append(HEX_CHARS[b ushr 4]).append(HEX_CHARS[b and 0x0F])
                    }
                }
                Packet.SensorIdReport(pos, idHex, hex)
            }
            7 -> {
                val cmd = frame[3].toInt() and 0xFF
                if (cmd == 0x03 || cmd == 0x30) {
                    Packet.SwapAck(
                        TirePos.fromProtocolByte(frame[4].toInt() and 0xFF),
                        TirePos.fromProtocolByte(frame[5].toInt() and 0xFF),
                        hex
                    )
                } else {
                    Packet.Heartbeat(cmd, hex)
                }
            }
            6 -> {
                val cmd = frame[3].toInt() and 0xFF
                val arg = frame[4].toInt() and 0xFF
                when (cmd) {
                    0x18 -> Packet.PairAck(TirePos.fromProtocolByte(arg), completed = true, rawHex = hex)
                    0x01 -> Packet.PairAck(TirePos.fromProtocolByte(arg), completed = false, rawHex = hex)
                    else -> Packet.Heartbeat(cmd, hex)
                }
            }
            else -> Packet.Heartbeat(frame[3].toInt() and 0xFF, hex)
        }
    }

    /**
     * Parser streaming stateful yang tahan potongan USB packet (fragmentasi / noise).
     */
    class StreamParser(
        @Volatile var pressureScale: PressureScale = PressureScale.KPA_344,
        @Volatile var tempScale: TempScale = TempScale.OFFSET_50
    ) {
        private val buffer = ByteArrayOutputStream(128)
        private val maxBufferBytes = 512

        fun reset() {
            buffer.reset()
        }

        fun feed(chunk: ByteArray, length: Int = chunk.size): List<Packet> {
            if (length <= 0) return emptyList()
            val safeLen = length.coerceAtMost(chunk.size)
            buffer.write(chunk, 0, safeLen)

            var data = buffer.toByteArray()
            if (data.size > maxBufferBytes) {
                data = data.copyOfRange(data.size - maxBufferBytes, data.size)
            }

            val packets = mutableListOf<Packet>()
            var idx = 0
            while (idx + 2 <= data.size) {
                val b0 = data[idx].toInt() and 0xFF
                val b1 = data[idx + 1].toInt() and 0xFF
                if (b0 != HEADER_0 || b1 != HEADER_1) {
                    idx++
                    continue
                }
                if (idx + 3 > data.size) {
                    // Header lengkap di akhir chunk, tunggu byte panjang berikutnya.
                    break
                }
                val declaredLen = data[idx + 2].toInt() and 0xFF
                if (declaredLen < 6 || declaredLen > 20) {
                    // Panjang tidak masuk akal -> geser 1 byte untuk resync.
                    idx++
                    continue
                }
                if (idx + declaredLen > data.size) {
                    // Frame belum lengkap di chunk ini, simpan sisa untuk chunk berikutnya.
                    break
                }
                val candidate = data.copyOfRange(idx, idx + declaredLen)
                val parsed = parseFrame(candidate, pressureScale, tempScale)
                if (parsed != null) {
                    packets.add(parsed)
                    idx += declaredLen
                } else {
                    // Checksum gagal -> kemungkinan false 55 AA di tengah noise, geser 1 byte.
                    idx++
                }
            }

            buffer.reset()
            if (idx < data.size) {
                buffer.write(data, idx, data.size - idx)
            }
            return packets
        }
    }

    /**
     * Hitung parameter register baud rate CH340/CH341 (0x1312 & 0x0F2C)
     * sesuai rumus driver Linux ch341.c / usb-serial-for-android.
     */
    fun computeCh340BaudRegisters(baudRate: Int): Pair<Int, Int> {
        val safeBaud = baudRate.coerceIn(1200, 115200)
        var factor = 1532620800L / safeBaud.toLong()
        var divisor = 3
        while (factor > 0xFFF0L && divisor > 0) {
            factor = factor shr 3
            divisor--
        }
        factor = 0x10000L - factor
        val val1312 = ((factor and 0xFF00L) or divisor.toLong() or 0x80L).toInt()
        val val0f2c = (factor and 0xFFL).toInt()
        return val1312 to val0f2c
    }
}
