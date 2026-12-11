package com.pangdash.launcher

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pengelola koneksi OBD-II ELM327 (Bluetooth Classic SPP & Wi-Fi TCP LAN).
 * Seluruh I/O berjalan di thread latar tunggal; hanya membaca (read-only Mode 01/03).
 */
internal class ObdManager(
    private val context: Context,
    private val onStatus: (state: String, message: String, deviceName: String) -> Unit,
    private val onTelemetry: (json: String) -> Unit,
    private val onDtcResult: (json: String) -> Unit
) {
    companion object {
        private const val TAG = "PangDashOBD"
        private val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    }

    private val running = AtomicBoolean(false)
    private val dtcScanRequested = AtomicBoolean(false)
    private val sessionSeq = AtomicInteger(0)

    @Volatile private var workerThread: Thread? = null
    @Volatile private var activeBtSocket: BluetoothSocket? = null
    @Volatile private var activeTcpSocket: Socket? = null
    @Volatile private var latestConnectedPayloadJson: String? = null

    @Volatile var isDiesel: Boolean = false
    @Volatile var engineDisplacementCc: Int = 1500

    fun hasBluetoothConnectPermission(): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
    }

    private fun bluetoothAdapter(): BluetoothAdapter? {
        return try {
            val bm = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            bm?.adapter
        } catch (_: Throwable) {
            null
        }
    }

    @SuppressLint("MissingPermission")
    fun listPairedBluetoothDevicesJson(): String {
        if (!hasBluetoothConnectPermission()) return "[]"
        val adapter = bluetoothAdapter() ?: return "[]"
        return try {
            val bonded = adapter.bondedDevices ?: emptySet()
            val obdKeywords = listOf("obd", "elm", "vgate", "v-link", "vlink", "konnwei", "carista", "b-link", "viecar", "scan")
            val sorted = bonded.sortedByDescending { dev ->
                val name = (dev.name ?: "").lowercase()
                if (obdKeywords.any { name.contains(it) }) 1 else 0
            }
            val arr = JSONArray()
            for (dev in sorted) {
                val obj = JSONObject()
                obj.put("name", dev.name ?: dev.address ?: "Perangkat Bluetooth")
                obj.put("address", dev.address ?: "")
                val nameLower = (dev.name ?: "").lowercase()
                obj.put("likelyObd", obdKeywords.any { nameLower.contains(it) })
                arr.put(obj)
            }
            arr.toString()
        } catch (e: Throwable) {
            Log.w(TAG, "Gagal membaca daftar Bluetooth", e)
            "[]"
        }
    }

    fun connectBluetooth(address: String) {
        val mac = address.trim().uppercase()
        if (!mac.matches(Regex("^([0-9A-F]{2}:){5}[0-9A-F]{2}$"))) {
            onStatus("ERROR", "Alamat MAC Bluetooth tidak valid.", "")
            return
        }
        if (!hasBluetoothConnectPermission()) {
            onStatus("ERROR", "Izin Bluetooth belum diberikan.", "")
            return
        }
        val adapter = bluetoothAdapter()
        if (adapter == null || !adapter.isEnabled) {
            onStatus("ERROR", "Bluetooth headunit belum aktif.", "")
            return
        }
        stopCurrentSession(notify = false)
        val seq = sessionSeq.incrementAndGet()
        running.set(true)
        onStatus("CONNECTING", "Menghubungkan Bluetooth ke $mac...", mac)

        val thread = Thread({
            runBluetoothLoop(seq, adapter, mac)
        }, "PangDash-OBD-BT")
        workerThread = thread
        thread.start()
    }

    fun connectWifi(host: String, port: Int) {
        val cleanHost = host.trim()
        if (!ObdProtocol.isAllowedObdWifiHost(cleanHost, port)) {
            onStatus("ERROR", "Alamat Wi-Fi OBD harus IP LAN privat (mis. 192.168.0.10:35000).", "")
            return
        }
        stopCurrentSession(notify = false)
        val seq = sessionSeq.incrementAndGet()
        running.set(true)
        val label = "$cleanHost:$port"
        onStatus("CONNECTING", "Menghubungkan Wi-Fi ke $label...", label)

        val thread = Thread({
            runWifiLoop(seq, cleanHost, port, label)
        }, "PangDash-OBD-WiFi")
        workerThread = thread
        thread.start()
    }

    fun requestDtcScan() {
        if (!running.get()) {
            onDtcResult(JSONObject().put("error", "OBD-II belum terhubung.").toString())
            return
        }
        dtcScanRequested.set(true)
    }

    fun disconnect() {
        stopCurrentSession(notify = true)
    }

    /** Kirim snapshot akumulasi jarak OBD terbaru segera saat WebView kembali tampil (mis. dari Kamera/Maps). */
    fun onHostResume() {
        val snapshot = latestConnectedPayloadJson
        if (running.get() && !snapshot.isNullOrBlank()) {
            onTelemetry(snapshot)
        }
    }

    private fun stopCurrentSession(notify: Boolean) {
        sessionSeq.incrementAndGet()
        running.set(false)
        dtcScanRequested.set(false)
        latestConnectedPayloadJson = null
        closeActiveSockets()
        workerThread?.interrupt()
        workerThread = null
        if (notify) {
            onStatus("DISCONNECTED", "OBD-II diputus.", "")
        }
    }

    private fun closeActiveSockets() {
        try { activeBtSocket?.close() } catch (_: Throwable) {}
        activeBtSocket = null
        try { activeTcpSocket?.close() } catch (_: Throwable) {}
        activeTcpSocket = null
    }

    @SuppressLint("MissingPermission")
    private fun runBluetoothLoop(seq: Int, adapter: BluetoothAdapter, mac: String) {
        var backoffMs = 5000L
        while (running.get() && sessionSeq.get() == seq) {
            try {
                val device: BluetoothDevice = adapter.getRemoteDevice(mac)
                val deviceName = try { device.name ?: mac } catch (_: Throwable) { mac }
                onStatus("CONNECTING", "Menghubungkan ke $deviceName...", deviceName)
                val socket = openRfcommSocket(device)
                activeBtSocket = socket
                backoffMs = 5000L
                runElmSession(seq, socket.inputStream, socket.outputStream, "BT • $deviceName")
            } catch (e: Throwable) {
                if (!running.get() || sessionSeq.get() != seq) break
                Log.w(TAG, "Koneksi BT OBD terputus: ${e.message}")
                onStatus("RECONNECTING", "Koneksi OBD terputus, mencoba ulang...", mac)
            } finally {
                closeActiveSockets()
            }
            if (!sleepInterruptibly(backoffMs)) break
            backoffMs = (backoffMs + 5000L).coerceAtMost(15000L)
        }
    }

    @SuppressLint("MissingPermission")
    private fun openRfcommSocket(device: BluetoothDevice): BluetoothSocket {
        // Banyak dongle ELM327 kloning membutuhkan insecure RFCOMM.
        var secure: BluetoothSocket? = null
        try {
            secure = device.createRfcommSocketToServiceRecord(SPP_UUID)
            secure.connect()
            return secure
        } catch (_: Throwable) {
            try { secure?.close() } catch (_: Throwable) {}
        }
        val insecure = device.createInsecureRfcommSocketToServiceRecord(SPP_UUID)
        try {
            insecure.connect()
            return insecure
        } catch (t: Throwable) {
            try { insecure.close() } catch (_: Throwable) {}
            throw t
        }
    }

    private fun runWifiLoop(seq: Int, host: String, port: Int, label: String) {
        var backoffMs = 5000L
        while (running.get() && sessionSeq.get() == seq) {
            try {
                onStatus("CONNECTING", "Menghubungkan Wi-Fi $label...", label)
                val socket = Socket()
                socket.connect(InetSocketAddress(host, port), 5000)
                socket.soTimeout = 600
                activeTcpSocket = socket
                backoffMs = 5000L
                runElmSession(seq, socket.getInputStream(), socket.getOutputStream(), "Wi-Fi • $label")
            } catch (e: Throwable) {
                if (!running.get() || sessionSeq.get() != seq) break
                Log.w(TAG, "Koneksi Wi-Fi OBD terputus: ${e.message}")
                onStatus("RECONNECTING", "Koneksi Wi-Fi OBD terputus, mencoba ulang...", label)
            } finally {
                closeActiveSockets()
            }
            if (!sleepInterruptibly(backoffMs)) break
            backoffMs = (backoffMs + 5000L).coerceAtMost(15000L)
        }
    }

    private fun runElmSession(seq: Int, input: InputStream, output: OutputStream, label: String) {
        // Inisialisasi standar ELM327
        sendCommand(input, output, "ATZ", timeoutMs = 2500L)
        sleepInterruptibly(450L)
        sendCommand(input, output, "ATE0")
        sendCommand(input, output, "ATL0")
        sendCommand(input, output, "ATS1")
        sendCommand(input, output, "ATH0")
        sendCommand(input, output, "ATSP0")
        val protoProbe = sendCommand(input, output, "0100", timeoutMs = 4000L)
        val protoDesc = sendCommand(input, output, "ATDP")
            .replace(">", "").replace("\r", " ").replace("\n", " ").trim()
            .ifBlank { "OBD-II Auto" }
            .take(32)

        if (protoProbe.uppercase().contains("UNABLE TO CONNECT")) {
            throw IllegalStateException("ECU belum merespons (pastikan kunci kontak ON / mesin hidup)")
        }

        onStatus("CONNECTED", "Terhubung • $protoDesc", label)

        var lastSpeed = 0
        var prevSpeedKmh = 0
        var lastSpeedElapsedMs: Long? = null
        var speedMissCount = 0
        var obdSessionDistKm = 0.0
        var obdSessionDrivingMs = 0L
        var obdWindowStartWall = 0L
        var obdWindowEndWall = 0L
        var lastRpm = 0
        var lastThrottle = 0
        var lastLoad = 0
        var lastCoolant: Int? = null
        var lastVolt: Double? = null
        var lastIat: Int? = null
        var lastStft: Double? = null
        var lastMaf: Double? = null
        var lastMap: Int? = null
        var lastEcuOdoKm: Double? = null
        var ecuOdoSupported = false
        var mafMissCount = 0
        var useMapFallback = false
        var emptyCycles = 0
        var cycle = 0

        // Baca coolant, aki, dan probe 1x odometer ECU standar (PID 01A6) di awal koneksi
        ObdProtocol.parseCoolantC(sendCommand(input, output, "0105"))?.let { lastCoolant = it }
        ObdProtocol.parseBatteryVoltage(sendCommand(input, output, "ATRV"))?.let { lastVolt = it }
        ObdProtocol.parseOdometerKm(sendCommand(input, output, "01A6", timeoutMs = 1200L))?.let { odo ->
            lastEcuOdoKm = odo
            ecuOdoSupported = true
        }

        try {
            while (running.get() && sessionSeq.get() == seq) {
                val cycleStart = SystemClock.elapsedRealtime()
                var receivedAny = false

                // Tangani permintaan Scan DTC (Mode 03, read-only) jika diminta pengguna
                if (dtcScanRequested.compareAndSet(true, false)) {
                    val rawDtc = sendCommand(input, output, "03", timeoutMs = 4000L)
                    val codes = ObdProtocol.parseDtcs(rawDtc)
                    val arr = JSONArray()
                    for (code in codes) {
                        val info = ObdProtocol.describeDtc(code)
                        arr.put(JSONObject().apply {
                            put("code", info.code)
                            put("title", info.title)
                            put("desc", info.description)
                        })
                    }
                    onDtcResult(JSONObject().apply {
                        put("count", codes.size)
                        put("codes", arr)
                        put("scannedAt", System.currentTimeMillis())
                    }.toString())
                }

                // Fast PIDs: kecepatan (PID 010D + integrasi jarak trapesium), RPM, throttle, load, MAF/MAP
                val rawSpeed = sendCommand(input, output, "010D")
                val speedNowElapsed = SystemClock.elapsedRealtime()
                val speedNowWall = System.currentTimeMillis()
                if (rawSpeed.isNotBlank()) receivedAny = true
                val parsedSpeed = ObdProtocol.parseSpeedKmh(rawSpeed)
                if (parsedSpeed != null) {
                    speedMissCount = 0
                    val prevElapsed = lastSpeedElapsedMs
                    if (prevElapsed != null) {
                        val dtMs = speedNowElapsed - prevElapsed
                        if (dtMs in 1L..5000L) {
                            obdSessionDistKm += ObdProtocol.integrateTrapezoidalDistanceKm(prevSpeedKmh, parsedSpeed, dtMs)
                            if (parsedSpeed >= 2 || prevSpeedKmh >= 2) {
                                obdSessionDrivingMs += dtMs
                            }
                        }
                    }
                    if (obdWindowStartWall == 0L) obdWindowStartWall = speedNowWall
                    obdWindowEndWall = speedNowWall
                    prevSpeedKmh = parsedSpeed
                    lastSpeed = parsedSpeed
                    lastSpeedElapsedMs = speedNowElapsed
                } else {
                    speedMissCount++
                    if (speedMissCount >= 2) {
                        lastSpeedElapsedMs = null
                    }
                }

                val rawRpm = sendCommand(input, output, "010C")
                if (rawRpm.isNotBlank()) receivedAny = true
                ObdProtocol.parseRpm(rawRpm)?.let { lastRpm = it }

                if (!receivedAny) {
                    emptyCycles++
                    if (emptyCycles >= 3) {
                        throw IllegalStateException("Adapter OBD tidak merespons")
                    }
                } else {
                    emptyCycles = 0
                }

                ObdProtocol.parseThrottlePct(sendCommand(input, output, "0111"))?.let { lastThrottle = it }
                ObdProtocol.parseEngineLoadPct(sendCommand(input, output, "0104"))?.let { lastLoad = it }

                if (!useMapFallback) {
                    val maf = ObdProtocol.parseMafGramsPerSec(sendCommand(input, output, "0110"))
                    if (maf != null) {
                        lastMaf = maf
                        mafMissCount = 0
                    } else {
                        mafMissCount++
                        if (mafMissCount >= 3) {
                            useMapFallback = true
                            lastMaf = null
                        }
                    }
                } else {
                    ObdProtocol.parseMapKpa(sendCommand(input, output, "010B"))?.let { lastMap = it }
                }

                // Slow PIDs: rotasi 1 sensor tiap 4 siklus (~1-2 detik)
                when (cycle % 4) {
                    0 -> ObdProtocol.parseCoolantC(sendCommand(input, output, "0105"))?.let { lastCoolant = it }
                    1 -> ObdProtocol.parseBatteryVoltage(sendCommand(input, output, "ATRV"))?.let { lastVolt = it }
                    2 -> ObdProtocol.parseIntakeTempC(sendCommand(input, output, "010F"))?.let { lastIat = it }
                    3 -> ObdProtocol.parseStftPct(sendCommand(input, output, "0106"))?.let { lastStft = it }
                }
                if (ecuOdoSupported && cycle % 8 == 0) {
                    ObdProtocol.parseOdometerKm(sendCommand(input, output, "01A6", timeoutMs = 1000L))?.let { lastEcuOdoKm = it }
                }
                cycle++

                val latencyMs = (SystemClock.elapsedRealtime() - cycleStart).coerceAtLeast(1L)
                val fuel = ObdProtocol.estimateFuelRate(
                    speedKmh = lastSpeed,
                    rpm = lastRpm,
                    mafGramsPerSec = lastMaf,
                    mapKpa = lastMap,
                    intakeTempC = lastIat,
                    engineLoadPct = lastLoad,
                    isDiesel = isDiesel,
                    engineDisplacementCc = engineDisplacementCc
                )

                val payload = JSONObject().apply {
                    put("connected", true)
                    put("protocol", protoDesc)
                    put("device", label)
                    put("latencyMs", latencyMs)
                    put("ts", System.currentTimeMillis())
                    put("speedKmh", lastSpeed)
                    put("rpm", lastRpm)
                    put("throttlePct", lastThrottle)
                    put("loadPct", lastLoad)
                    if (lastCoolant != null) put("coolantC", lastCoolant)
                    if (lastVolt != null) put("voltage", lastVolt)
                    if (lastIat != null) put("intakeC", lastIat)
                    if (lastStft != null) put("stftPct", lastStft)
                    if (lastMaf != null) put("maf", lastMaf)
                    if (lastMap != null) put("mapKpa", lastMap)
                    put("fuelLph", fuel.litersPerHour)
                    put("fuelKmL", fuel.kmPerLiter)
                    put("fuelMethod", fuel.method)
                    put("obdSessionId", seq)
                    put("obdSessionDistKm", obdSessionDistKm)
                    put("obdSessionDrivingSec", obdSessionDrivingMs / 1000.0)
                    if (obdWindowStartWall > 0L) {
                        put("obdWindowStartWall", obdWindowStartWall)
                        put("obdWindowEndWall", obdWindowEndWall)
                    }
                    if (lastEcuOdoKm != null) put("ecuOdoKm", lastEcuOdoKm)
                }.toString()
                latestConnectedPayloadJson = payload
                onTelemetry(payload)

                // Beri jeda singkat bila ECU sangat cepat agar tidak membebani bus CAN / WebView.
                val waitMs = (240L - latencyMs).coerceAtLeast(40L)
                if (!sleepInterruptibly(waitMs)) break
            }
        } finally {
            latestConnectedPayloadJson = null
        }
    }

    private fun sendCommand(input: InputStream, output: OutputStream, cmd: String, timeoutMs: Long = 1800L): String {
        output.write((cmd + "\r").toByteArray(Charsets.US_ASCII))
        output.flush()

        val sb = StringBuilder()
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        val buf = ByteArray(256)
        while (SystemClock.elapsedRealtime() < deadline) {
            val avail = try { input.available() } catch (_: Throwable) { 0 }
            if (avail > 0) {
                val read = input.read(buf, 0, avail.coerceAtMost(buf.size))
                if (read < 0) throw IllegalStateException("Stream OBD ditutup")
                if (read > 0) {
                    val chunk = String(buf, 0, read, Charsets.US_ASCII)
                    sb.append(chunk)
                    if (chunk.contains('>')) break
                }
            } else {
                // Untuk socket TCP dengan soTimeout atau BT tanpa available(), baca blok singkat
                if (activeTcpSocket != null) {
                    val b = try { input.read() } catch (_: java.net.SocketTimeoutException) { -2 }
                    if (b == -1) throw IllegalStateException("Socket Wi-Fi OBD ditutup")
                    if (b >= 0) {
                        val ch = b.toChar()
                        sb.append(ch)
                        if (ch == '>') break
                    }
                } else {
                    Thread.sleep(15)
                }
            }
        }
        return sb.toString()
    }

    private fun sleepInterruptibly(ms: Long): Boolean {
        return try {
            Thread.sleep(ms)
            true
        } catch (_: InterruptedException) {
            false
        }
    }
}
