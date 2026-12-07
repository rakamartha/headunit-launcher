package com.pangdash.launcher

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pengelola USB Host native untuk receiver TPMS Android (433.92 MHz).
 * Mendukung chipset CH340/CH341, CP210x, PL2303, FTDI, CDC-ACM, dan HID tanpa
 * dependensi eksternal. Seluruh I/O berjalan di satu thread latar aman.
 */
internal class UsbTpmsManager(
    private val context: Context,
    private val onStatus: (state: String, message: String, deviceLabel: String) -> Unit,
    private val onUpdate: (json: String) -> Unit
) {
    companion object {
        private const val TAG = "PangDashTPMS"
        const val ACTION_USB_PERMISSION = "com.pangdash.launcher.USB_TPMS_PERMISSION"
        private const val MAX_RAW_HEX_LOG = 10
        private const val POLL_QUERY_INTERVAL_MS = 2500L
        private const val SILENCE_RECONNECT_MS = 18000L

        private const val VID_CH340 = 0x1A86
        private const val VID_CP210X = 0x10C4
        private const val VID_PL2303 = 0x067B
        private const val VID_FTDI = 0x0403
    }

    enum class ChipType(val label: String) {
        CH340("CH340/CH341"),
        CP210X("CP210x"),
        PL2303("PL2303"),
        FTDI("FTDI"),
        CDC_ACM("USB CDC-ACM"),
        HID("USB HID"),
        GENERIC_BULK("USB Serial")
    }

    private data class TireSnapshot(
        var psi: Double? = null,
        var bar: Double? = null,
        var kpa: Double? = null,
        var tempC: Int? = null,
        var pressureRaw: Int? = null,
        var tempRaw: Int? = null,
        var statusFlags: Int = 0,
        var lowBattery: Boolean = false,
        var noSignal: Boolean = false,
        var airLeak: Boolean = false,
        var highPressureFlag: Boolean = false,
        var lowPressureFlag: Boolean = false,
        var sensorId: String = "",
        var updatedAtMs: Long = 0L
    )

    private val usbManager: UsbManager? = try {
        context.getSystemService(Context.USB_SERVICE) as? UsbManager
    } catch (_: Throwable) {
        null
    }

    private val running = AtomicBoolean(false)
    private val sessionSeq = AtomicInteger(0)
    private val parser = TpmsProtocol.StreamParser()
    private val outboundQueue = ConcurrentLinkedQueue<Pair<ByteArray, String>>()

    private val stateLock = Any()
    private val tires = linkedMapOf(
        TpmsProtocol.TirePos.FL to TireSnapshot(),
        TpmsProtocol.TirePos.FR to TireSnapshot(),
        TpmsProtocol.TirePos.RL to TireSnapshot(),
        TpmsProtocol.TirePos.RR to TireSnapshot()
    )
    private val rawHexLog = ArrayDeque<String>(MAX_RAW_HEX_LOG + 2)
    private var totalPackets = 0L
    private var lastPacketAtMs = 0L
    private var activeChipLabel = ""
    private var activeDeviceLabel = ""
    private var pairingPosition: TpmsProtocol.TirePos? = null

    @Volatile private var workerThread: Thread? = null
    @Volatile private var activeConnection: UsbDeviceConnection? = null
    @Volatile private var activeInterface: UsbInterface? = null
    @Volatile private var activeOutEndpoint: UsbEndpoint? = null
    @Volatile private var pendingDeviceName: String? = null
    @Volatile private var configuredBaudRate: Int = 19200
    @Volatile private var autoConnectEnabled: Boolean = true

    private val permissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent?.action != ACTION_USB_PERMISSION) return
            val device = extractUsbDevice(intent)
            val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
            if (granted && device != null) {
                pendingDeviceName = null
                openAndStartDevice(device)
            } else {
                val label = device?.let { formatDeviceLabel(it) } ?: ""
                onStatus("ERROR", "Izin USB TPMS ditolak oleh pengguna.", label)
            }
        }
    }

    private val attachDetachReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            when (intent?.action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    val device = extractUsbDevice(intent) ?: return
                    if (isLikelyTpmsDevice(device) && autoConnectEnabled && !running.get()) {
                        Log.i(TAG, "USB TPMS terdeteksi otomatis: ${formatDeviceLabel(device)}")
                        connectDevice(device.deviceName)
                    }
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    val device = extractUsbDevice(intent) ?: return
                    if (running.get() && activeDeviceLabel.contains(device.deviceName)) {
                        stopSession(notify = true, message = "Receiver USB TPMS dicabut.")
                    }
                }
            }
        }
    }

    private var receiversRegistered = false

    // Suppress lint: flag RECEIVER_NOT_EXPORTED / RECEIVER_EXPORTED sudah eksplisit di Android 13+;
    // konstanta RECEIVER_* tidak tersedia di cabang Android 12 ke bawah.
    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    fun registerReceivers() {
        if (receiversRegistered) return
        try {
            val permFilter = IntentFilter(ACTION_USB_PERMISSION)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(permissionReceiver, permFilter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                context.registerReceiver(permissionReceiver, permFilter)
            }
            val usbFilter = IntentFilter().apply {
                addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
                addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(attachDetachReceiver, usbFilter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                context.registerReceiver(attachDetachReceiver, usbFilter)
            }
            receiversRegistered = true
        } catch (e: Throwable) {
            Log.w(TAG, "Gagal mendaftarkan receiver USB TPMS", e)
        }
    }

    fun shutdown() {
        stopSession(notify = false)
        if (receiversRegistered) {
            try { context.unregisterReceiver(permissionReceiver) } catch (_: Throwable) {}
            try { context.unregisterReceiver(attachDetachReceiver) } catch (_: Throwable) {}
            receiversRegistered = false
        }
    }

    fun configure(baudRate: Int, pressureScaleKey: String, tempScaleKey: String, autoConnect: Boolean) {
        val safeBaud = when (baudRate) {
            9600, 19200, 38400, 57600, 115200 -> baudRate
            else -> 19200
        }
        val baudChanged = safeBaud != configuredBaudRate
        configuredBaudRate = safeBaud
        parser.pressureScale = TpmsProtocol.PressureScale.fromKey(pressureScaleKey)
        parser.tempScale = TpmsProtocol.TempScale.fromKey(tempScaleKey)
        autoConnectEnabled = autoConnect

        // Rehitung pembacaan raw tersimpan secara instan saat skala diubah!
        synchronized(stateLock) {
            for (snap in tires.values) {
                snap.pressureRaw?.let { raw ->
                    snap.psi = TpmsProtocol.decodePressurePsi(raw, parser.pressureScale)
                    snap.bar = TpmsProtocol.decodePressureBar(raw, parser.pressureScale)
                    snap.kpa = TpmsProtocol.decodePressureKpa(raw, parser.pressureScale)
                }
                snap.tempRaw?.let { raw ->
                    snap.tempC = TpmsProtocol.decodeTempC(raw, parser.tempScale)
                }
            }
        }
        if (lastPacketAtMs > 0L) {
            onUpdate(buildSnapshotJson())
        }
        if (baudChanged && running.get()) {
            val currentName = activeDeviceLabel.substringBefore(" •").trim()
            if (currentName.isNotEmpty()) {
                connectDevice(currentName)
            }
        }
    }

    fun listUsbDevicesJson(): String {
        val mgr = usbManager ?: return "[]"
        return try {
            val devices = mgr.deviceList.values.sortedByDescending { scoreTpmsCandidate(it) }
            val arr = JSONArray()
            for (dev in devices) {
                val chip = detectChipType(dev)
                val obj = JSONObject()
                obj.put("deviceName", dev.deviceName)
                obj.put("vendorId", String.format("0x%04X", dev.vendorId))
                obj.put("productId", String.format("0x%04X", dev.productId))
                obj.put("productName", dev.productName ?: dev.manufacturerName ?: "USB Device")
                obj.put("chipType", chip.label)
                obj.put("likelyTpms", isLikelyTpmsDevice(dev))
                obj.put("hasPermission", mgr.hasPermission(dev))
                arr.put(obj)
            }
            arr.toString()
        } catch (e: Throwable) {
            Log.w(TAG, "Gagal membaca daftar perangkat USB", e)
            "[]"
        }
    }

    fun getSnapshotJson(): String = buildSnapshotJson()

    /**
     * Hubungkan ke perangkat USB tertentu (jika deviceName kosong, pilih kandidat TPMS terbaik otomatis).
     */
    fun connectDevice(deviceName: String = "") {
        val mgr = usbManager
        if (mgr == null) {
            onStatus("ERROR", "USB Host tidak tersedia pada perangkat ini.", "")
            return
        }
        val list = mgr.deviceList.values
        if (list.isEmpty()) {
            onStatus("DISCONNECTED", "Belum ada receiver USB TPMS terpasang di port USB.", "")
            return
        }
        val target = if (deviceName.isNotBlank()) {
            list.firstOrNull { it.deviceName == deviceName.trim() }
        } else {
            list.maxByOrNull { scoreTpmsCandidate(it) }?.takeIf { scoreTpmsCandidate(it) > 0 }
        }
        if (target == null) {
            onStatus(
                "DISCONNECTED",
                "Receiver USB TPMS (CH340/CP2102/PL2303/CDC) belum terdeteksi. Pilih manual di Atur TPMS.",
                ""
            )
            return
        }

        val label = formatDeviceLabel(target)
        if (!mgr.hasPermission(target)) {
            pendingDeviceName = target.deviceName
            onStatus("CONNECTING", "Meminta izin akses USB untuk $label...", label)
            val intent = Intent(ACTION_USB_PERMISSION).setPackage(context.packageName)
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val pi = PendingIntent.getBroadcast(context, 4339, intent, flags)
            try {
                mgr.requestPermission(target, pi)
            } catch (e: Throwable) {
                onStatus("ERROR", "Gagal meminta izin USB: ${e.message}", label)
            }
            return
        }

        openAndStartDevice(target)
    }

    fun disconnect() {
        stopSession(notify = true, message = "USB TPMS diputus.")
    }

    fun requestQueryAll() {
        enqueueCommand(TpmsProtocol.buildQueryAllCommand(), "QUERY_ALL")
    }

    /** Dipanggil saat headunit bangun dari tidur (onResume) agar pembacaan ban langsung segar. */
    fun onHostResume() {
        if (running.get()) {
            requestQueryAll()
            return
        }
        if (!autoConnectEnabled) return
        val mgr = usbManager ?: return
        val candidate = try {
            mgr.deviceList.values.maxByOrNull { scoreTpmsCandidate(it) }
                ?.takeIf { isLikelyTpmsDevice(it) && mgr.hasPermission(it) }
        } catch (_: Throwable) {
            null
        }
        if (candidate != null) {
            openAndStartDevice(candidate)
        }
    }

    fun startPairing(posKey: String) {
        val pos = TpmsProtocol.TirePos.fromKey(posKey) ?: return
        synchronized(stateLock) { pairingPosition = pos }
        enqueueCommand(TpmsProtocol.buildPairSensorCommand(pos), "PAIR_${pos.key.uppercase()}")
        onUpdate(buildSnapshotJson())
    }

    fun stopPairing() {
        synchronized(stateLock) { pairingPosition = null }
        enqueueCommand(TpmsProtocol.buildStopPairCommand(), "STOP_PAIR")
        onUpdate(buildSnapshotJson())
    }

    fun swapTires(posAKey: String, posBKey: String) {
        val a = TpmsProtocol.TirePos.fromKey(posAKey) ?: return
        val b = TpmsProtocol.TirePos.fromKey(posBKey) ?: return
        if (a == b) return
        enqueueCommand(TpmsProtocol.buildSwapTiresCommand(a, b), "SWAP_${a.key.uppercase()}_${b.key.uppercase()}")
        synchronized(stateLock) {
            val snapA = tires[a]
            val snapB = tires[b]
            if (snapA != null && snapB != null) {
                tires[a] = snapB
                tires[b] = snapA
            }
        }
        onUpdate(buildSnapshotJson())
    }

    private fun enqueueCommand(frame: ByteArray, label: String) {
        if (!running.get()) return
        if (outboundQueue.size > 16) outboundQueue.poll()
        outboundQueue.offer(frame to label)
    }

    private fun openAndStartDevice(device: UsbDevice) {
        val mgr = usbManager ?: return
        stopSession(notify = false)
        val seq = sessionSeq.incrementAndGet()
        running.set(true)
        outboundQueue.clear()
        val chip = detectChipType(device)
        val label = formatDeviceLabel(device)
        activeChipLabel = chip.label
        activeDeviceLabel = "${device.deviceName} • ${chip.label}"
        onStatus("CONNECTING", "Menghubungkan ${chip.label} (${configuredBaudRate} bps)...", label)

        val thread = Thread({
            runUsbSessionLoop(seq, mgr, device.deviceName, label)
        }, "PangDash-TPMS-RX")
        workerThread = thread
        thread.start()
    }

    /**
     * Loop USB tunggal dengan polling QUERY_ALL otomatis setiap 2,5 detik dan pemulihan
     * otomatis jika koneksi CH340/USB macet atau baru bangun dari sleep headunit.
     */
    private fun runUsbSessionLoop(
        seq: Int,
        mgr: UsbManager,
        initialDeviceName: String,
        initialLabel: String
    ) {
        var preferredName = initialDeviceName
        var lastLabel = initialLabel
        var retryAttempt = 0

        while (running.get() && seq == sessionSeq.get() && !Thread.currentThread().isInterrupted) {
            val device = resolvePermittedDevice(mgr, preferredName)
            if (device == null) {
                if (seq == sessionSeq.get() && running.get()) {
                    running.set(false)
                    onStatus("DISCONNECTED", "Receiver USB TPMS tidak terdeteksi / dicabut.", "")
                }
                return
            }
            preferredName = device.deviceName
            val chip = detectChipType(device)
            val label = formatDeviceLabel(device)
            lastLabel = label
            activeChipLabel = chip.label
            activeDeviceLabel = "${device.deviceName} • ${chip.label}"

            var conn: UsbDeviceConnection? = null
            var iface: UsbInterface? = null
            var needReconnect = false

            try {
                conn = mgr.openDevice(device)
                if (conn == null) {
                    needReconnect = true
                } else {
                    val selected = findBestInterfaceAndEndpoints(device, chip)
                    if (selected == null) {
                        if (seq == sessionSeq.get()) {
                            running.set(false)
                            onStatus("ERROR", "Endpoint USB serial/HID tidak ditemukan pada $label.", label)
                        }
                        return
                    }
                    iface = selected.first
                    val inEp = selected.second
                    val outEp = selected.third

                    if (!conn.claimInterface(iface, true)) {
                        if (seq == sessionSeq.get()) {
                            running.set(false)
                            onStatus("ERROR", "Interface USB sedang dipakai aplikasi lain (tutup app TPMS bawaan).", label)
                        }
                        return
                    }

                    activeConnection = conn
                    activeInterface = iface
                    activeOutEndpoint = outEp
                    parser.reset()
                    retryAttempt = 0

                    configureSerialChip(conn, chip, iface.id, configuredBaudRate)

                    if (seq == sessionSeq.get()) {
                        onStatus("CONNECTED", "Terhubung: ${chip.label} • ${configuredBaudRate} bps (Auto-Sync)", label)
                    }

                    // Kirim QUERY_ALL awal agar receiver segera mengirim pembacaan terbaru 4 ban.
                    val nowStart = System.currentTimeMillis()
                    var lastPollMs = nowStart
                    var lastAnyRxMs = nowStart
                    var pollCount = 0
                    var consecutiveTxFailures = 0

                    if (outEp != null) {
                        val query = TpmsProtocol.buildQueryAllCommand()
                        val w = try { conn.bulkTransfer(outEp, query, query.size, 400) } catch (_: Throwable) { -1 }
                        if (w < 0) consecutiveTxFailures++
                    }

                    val buf = ByteArray(inEp.maxPacketSize.coerceIn(64, 512))

                    while (running.get() && seq == sessionSeq.get() && !Thread.currentThread().isInterrupted) {
                        // 1. Kirim perintah tertunda dari UI (Segarkan / Tukar Ban / Pairing) di thread tunggal.
                        if (outEp != null) {
                            while (true) {
                                val nextCmd = outboundQueue.poll() ?: break
                                val written = try {
                                    conn.bulkTransfer(outEp, nextCmd.first, nextCmd.first.size, 400)
                                } catch (_: Throwable) {
                                    -1
                                }
                                Log.d(TAG, "Kirim ${nextCmd.second} (${TpmsProtocol.toHex(nextCmd.first)}) -> $written byte")
                                if (written < 0) consecutiveTxFailures++ else consecutiveTxFailures = 0
                            }
                        }

                        // 2. Baca paket masuk dari USB receiver (timeout singkat 350ms agar polling selalu tepat waktu).
                        val read = conn.bulkTransfer(inEp, buf, buf.size, 350)
                        val now = System.currentTimeMillis()
                        if (read > 0) {
                            lastAnyRxMs = now
                            consecutiveTxFailures = 0
                            val hexSample = TpmsProtocol.toHex(buf, 0, read.coerceAtMost(24))
                            val packets = parser.feed(buf, read)
                            if (packets.isEmpty()) {
                                appendRawHex("RAW: $hexSample")
                            } else {
                                for (pkt in packets) {
                                    handleParsedPacket(pkt)
                                }
                                onUpdate(buildSnapshotJson())
                            }
                        }

                        // 3. Polling berkala QUERY_ALL (55 AA 06 07 00) setiap 2,5 detik — terpisah dari read>0!
                        // Ini memastikan perubahan tekanan (mis. habis isi angin 27 -> 35 PSI) langsung terbaca otomatis.
                        if (outEp != null && now - lastPollMs >= POLL_QUERY_INTERVAL_MS) {
                            lastPollMs = now
                            pollCount++
                            val frame = if (pollCount % 4 == 0) {
                                TpmsProtocol.buildHeartbeatCommand()
                            } else {
                                TpmsProtocol.buildQueryAllCommand()
                            }
                            val written = try {
                                conn.bulkTransfer(outEp, frame, frame.size, 350)
                            } catch (_: Throwable) {
                                -1
                            }
                            if (written < 0) consecutiveTxFailures++ else consecutiveTxFailures = 0
                        }

                        // 4. Deteksi pipa USB macet / habis sleep: sambungkan ulang otomatis!
                        if (consecutiveTxFailures >= 2 || (outEp != null && now - lastAnyRxMs >= SILENCE_RECONNECT_MS)) {
                            Log.w(TAG, "USB TPMS tidak merespons (txFail=$consecutiveTxFailures, silence=${now - lastAnyRxMs}ms), menyambung ulang...")
                            needReconnect = true
                            break
                        }
                    }
                }
            } catch (e: Throwable) {
                Log.w(TAG, "Loop USB TPMS terganggu: ${e.message}")
                needReconnect = true
            } finally {
                try { if (iface != null) conn?.releaseInterface(iface) } catch (_: Throwable) {}
                try { conn?.close() } catch (_: Throwable) {}
                if (seq == sessionSeq.get()) {
                    activeConnection = null
                    activeInterface = null
                    activeOutEndpoint = null
                }
            }

            if (!running.get() || seq != sessionSeq.get() || Thread.currentThread().isInterrupted) {
                break
            }
            if (needReconnect) {
                retryAttempt++
                onStatus("CONNECTING", "Menyambung ulang USB TPMS (percobaan #$retryAttempt)...", lastLabel)
                try {
                    Thread.sleep((retryAttempt.coerceAtMost(4) * 1200L))
                } catch (_: InterruptedException) {
                    break
                }
            }
        }
    }

    private fun resolvePermittedDevice(mgr: UsbManager, preferredName: String): UsbDevice? {
        return try {
            val all = mgr.deviceList.values
            val exact = all.firstOrNull { it.deviceName == preferredName && mgr.hasPermission(it) }
            if (exact != null) return exact
            all.maxByOrNull { scoreTpmsCandidate(it) }
                ?.takeIf { isLikelyTpmsDevice(it) && mgr.hasPermission(it) }
        } catch (_: Throwable) {
            null
        }
    }

    private fun handleParsedPacket(pkt: TpmsProtocol.Packet) {
        val now = System.currentTimeMillis()
        synchronized(stateLock) {
            totalPackets++
            lastPacketAtMs = now
            when (pkt) {
                is TpmsProtocol.Packet.TireUpdate -> {
                    val snap = tires[pkt.position] ?: return
                    snap.psi = pkt.pressurePsi
                    snap.bar = pkt.pressureBar
                    snap.kpa = pkt.pressureKpa
                    snap.tempC = pkt.tempC
                    snap.pressureRaw = pkt.pressureRaw
                    snap.tempRaw = pkt.tempRaw
                    snap.statusFlags = pkt.statusFlags
                    snap.lowBattery = pkt.lowBattery
                    snap.noSignal = pkt.noSignal
                    snap.airLeak = pkt.airLeak
                    snap.highPressureFlag = pkt.highPressureFlag
                    snap.lowPressureFlag = pkt.lowPressureFlag
                    snap.updatedAtMs = now
                    appendRawHexLocked("${pkt.position.key.uppercase()} ${pkt.pressurePsi}PSI ${pkt.tempC}C | ${pkt.rawHex}")
                }
                is TpmsProtocol.Packet.SensorIdReport -> {
                    val snap = tires[pkt.position] ?: return
                    snap.sensorId = pkt.sensorIdHex
                    snap.updatedAtMs = now
                    appendRawHexLocked("ID ${pkt.position.key.uppercase()}=${pkt.sensorIdHex} | ${pkt.rawHex}")
                }
                is TpmsProtocol.Packet.PairAck -> {
                    if (pkt.completed) pairingPosition = null
                    appendRawHexLocked("PAIR_ACK ${pkt.position?.key?.uppercase() ?: "-"} | ${pkt.rawHex}")
                }
                is TpmsProtocol.Packet.SwapAck -> {
                    appendRawHexLocked("SWAP_ACK | ${pkt.rawHex}")
                }
                is TpmsProtocol.Packet.Heartbeat -> {
                    appendRawHexLocked("HB 0x${pkt.command.toString(16)} | ${pkt.rawHex}")
                }
            }
        }
    }

    private fun appendRawHex(entry: String) {
        synchronized(stateLock) {
            appendRawHexLocked(entry)
        }
    }

    private fun appendRawHexLocked(entry: String) {
        if (rawHexLog.size >= MAX_RAW_HEX_LOG) rawHexLog.removeFirst()
        rawHexLog.addLast(entry)
    }

    private fun buildSnapshotJson(): String {
        val root = JSONObject()
        synchronized(stateLock) {
            root.put("connected", running.get())
            root.put("chip", activeChipLabel)
            root.put("device", activeDeviceLabel)
            root.put("baudRate", configuredBaudRate)
            root.put("pressureScale", parser.pressureScale.key)
            root.put("tempScale", parser.tempScale.key)
            root.put("totalPackets", totalPackets)
            root.put("lastPacketAtMs", lastPacketAtMs)
            root.put("pairingPosition", pairingPosition?.key ?: "")

            val tiresObj = JSONObject()
            for ((pos, snap) in tires) {
                val t = JSONObject()
                t.put("hasData", snap.psi != null)
                t.put("psi", snap.psi ?: JSONObject.NULL)
                t.put("bar", snap.bar ?: JSONObject.NULL)
                t.put("kpa", snap.kpa ?: JSONObject.NULL)
                t.put("tempC", snap.tempC ?: JSONObject.NULL)
                t.put("statusFlags", snap.statusFlags)
                t.put("lowBattery", snap.lowBattery)
                t.put("noSignal", snap.noSignal)
                t.put("airLeak", snap.airLeak)
                t.put("highPressureFlag", snap.highPressureFlag)
                t.put("lowPressureFlag", snap.lowPressureFlag)
                t.put("sensorId", snap.sensorId)
                t.put("updatedAtMs", snap.updatedAtMs)
                tiresObj.put(pos.key, t)
            }
            root.put("tires", tiresObj)

            val hexArr = JSONArray()
            for (line in rawHexLog) hexArr.put(line)
            root.put("rawHexLog", hexArr)
        }
        return root.toString()
    }

    private fun stopSession(notify: Boolean, message: String = "USB TPMS diputus.") {
        sessionSeq.incrementAndGet()
        running.set(false)
        synchronized(stateLock) { pairingPosition = null }
        val iface = activeInterface
        val conn = activeConnection
        activeOutEndpoint = null
        activeInterface = null
        activeConnection = null
        try { if (iface != null) conn?.releaseInterface(iface) } catch (_: Throwable) {}
        try { conn?.close() } catch (_: Throwable) {}
        workerThread?.interrupt()
        workerThread = null
        if (notify) {
            onStatus("DISCONNECTED", message, "")
        }
    }

    private fun detectChipType(dev: UsbDevice): ChipType {
        when (dev.vendorId) {
            VID_CH340 -> return ChipType.CH340
            VID_CP210X -> return ChipType.CP210X
            VID_PL2303 -> return ChipType.PL2303
            VID_FTDI -> return ChipType.FTDI
        }
        for (i in 0 until dev.interfaceCount) {
            val iface = dev.getInterface(i)
            if (iface.interfaceClass == UsbConstants.USB_CLASS_COMM || iface.interfaceClass == UsbConstants.USB_CLASS_CDC_DATA) {
                return ChipType.CDC_ACM
            }
        }
        for (i in 0 until dev.interfaceCount) {
            if (dev.getInterface(i).interfaceClass == UsbConstants.USB_CLASS_HID) {
                return ChipType.HID
            }
        }
        return ChipType.GENERIC_BULK
    }

    private fun scoreTpmsCandidate(dev: UsbDevice): Int {
        val name = ((dev.productName ?: "") + " " + (dev.manufacturerName ?: "")).lowercase()
        var score = 0
        if (name.contains("tpms") || name.contains("tire")) score += 100
        when (detectChipType(dev)) {
            ChipType.CH340 -> score += 80
            ChipType.CP210X -> score += 70
            ChipType.PL2303 -> score += 65
            ChipType.CDC_ACM -> score += 50
            ChipType.FTDI -> score += 45
            ChipType.HID -> if (name.contains("tpms") || name.contains("tire")) score += 60
            ChipType.GENERIC_BULK -> score += 0
        }
        // Hindari mencocokkan USB flash disk / kamera / audio secara tidak sengaja.
        for (i in 0 until dev.interfaceCount) {
            val cls = dev.getInterface(i).interfaceClass
            if (cls == UsbConstants.USB_CLASS_MASS_STORAGE || cls == UsbConstants.USB_CLASS_VIDEO || cls == UsbConstants.USB_CLASS_AUDIO) {
                score -= 90
            }
        }
        return score
    }

    private fun isLikelyTpmsDevice(dev: UsbDevice): Boolean = scoreTpmsCandidate(dev) >= 45

    private fun formatDeviceLabel(dev: UsbDevice): String {
        val chip = detectChipType(dev).label
        val prod = dev.productName?.takeIf { it.isNotBlank() } ?: chip
        return "$prod (${String.format("%04X:%04X", dev.vendorId, dev.productId)})"
    }

    private fun findBestInterfaceAndEndpoints(
        dev: UsbDevice,
        chip: ChipType
    ): Triple<UsbInterface, UsbEndpoint, UsbEndpoint?>? {
        // Prioritaskan interface dengan BULK IN (+ BULK OUT) untuk serial bridge / CDC data.
        for (i in 0 until dev.interfaceCount) {
            val iface = dev.getInterface(i)
            var bulkIn: UsbEndpoint? = null
            var bulkOut: UsbEndpoint? = null
            for (e in 0 until iface.endpointCount) {
                val ep = iface.getEndpoint(e)
                if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                    if (ep.direction == UsbConstants.USB_DIR_IN && bulkIn == null) bulkIn = ep
                    if (ep.direction == UsbConstants.USB_DIR_OUT && bulkOut == null) bulkOut = ep
                }
            }
            if (bulkIn != null) {
                return Triple(iface, bulkIn, bulkOut)
            }
        }
        // Fallback untuk receiver USB HID TPMS (Interrupt IN/OUT).
        if (chip == ChipType.HID) {
            for (i in 0 until dev.interfaceCount) {
                val iface = dev.getInterface(i)
                var intIn: UsbEndpoint? = null
                var intOut: UsbEndpoint? = null
                for (e in 0 until iface.endpointCount) {
                    val ep = iface.getEndpoint(e)
                    if (ep.type == UsbConstants.USB_ENDPOINT_XFER_INT) {
                        if (ep.direction == UsbConstants.USB_DIR_IN && intIn == null) intIn = ep
                        if (ep.direction == UsbConstants.USB_DIR_OUT && intOut == null) intOut = ep
                    }
                }
                if (intIn != null) return Triple(iface, intIn, intOut)
            }
        }
        return null
    }

    private fun configureSerialChip(
        conn: UsbDeviceConnection,
        chip: ChipType,
        interfaceId: Int,
        baudRate: Int
    ) {
        when (chip) {
            ChipType.CH340 -> {
                val (val1312, val0f2c) = TpmsProtocol.computeCh340BaudRegisters(baudRate)
                conn.controlTransfer(0x40, 0xA1, 0, 0, null, 0, 500)
                conn.controlTransfer(0x40, 0x9A, 0x2518, 0x00C3, null, 0, 500)
                conn.controlTransfer(0x40, 0x9A, 0x1312, val1312, null, 0, 500)
                conn.controlTransfer(0x40, 0x9A, 0x0F2C, val0f2c, null, 0, 500)
                val handshake = ((1 shl 5) or (1 shl 6)).inv() and 0xFF
                conn.controlTransfer(0x40, 0xA4, handshake, 0, null, 0, 500)
            }
            ChipType.CP210X -> {
                conn.controlTransfer(0x41, 0x00, 0x0001, interfaceId, null, 0, 500)
                val baudBytes = byteArrayOf(
                    (baudRate and 0xFF).toByte(),
                    ((baudRate ushr 8) and 0xFF).toByte(),
                    ((baudRate ushr 16) and 0xFF).toByte(),
                    ((baudRate ushr 24) and 0xFF).toByte()
                )
                conn.controlTransfer(0x41, 0x1E, 0, interfaceId, baudBytes, baudBytes.size, 500)
                conn.controlTransfer(0x41, 0x03, 0x0800, interfaceId, null, 0, 500)
                conn.controlTransfer(0x41, 0x07, 0x0303, interfaceId, null, 0, 500)
            }
            ChipType.CDC_ACM, ChipType.PL2303 -> {
                val lineCoding = byteArrayOf(
                    (baudRate and 0xFF).toByte(),
                    ((baudRate ushr 8) and 0xFF).toByte(),
                    ((baudRate ushr 16) and 0xFF).toByte(),
                    ((baudRate ushr 24) and 0xFF).toByte(),
                    0x00, // 1 stop bit
                    0x00, // no parity
                    0x08  // 8 data bits
                )
                conn.controlTransfer(0x21, 0x20, 0, interfaceId, lineCoding, lineCoding.size, 500)
                conn.controlTransfer(0x21, 0x22, 0x0003, interfaceId, null, 0, 500)
            }
            ChipType.FTDI -> {
                conn.controlTransfer(0x40, 0x00, 0x0000, 0, null, 0, 500)
                val div = (3000000 / baudRate.coerceAtLeast(1200)).coerceIn(1, 0x3FFF)
                conn.controlTransfer(0x40, 0x03, div, 0, null, 0, 500)
                conn.controlTransfer(0x40, 0x04, 0x0008, 0, null, 0, 500)
                conn.controlTransfer(0x40, 0x01, 0x0303, 0, null, 0, 500)
            }
            ChipType.HID, ChipType.GENERIC_BULK -> {
                // HID / generic endpoint langsung membaca stream interrupt/bulk.
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun extractUsbDevice(intent: Intent): UsbDevice? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }
    }
}
