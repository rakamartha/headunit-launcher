package com.pangdash.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TpmsProtocolTest {

    @Test
    fun parsesStandard8ByteTireFrameWithXorChecksum() {
        // FL (0x00), raw pressure 66 (~32.9 PSI / 2.27 Bar), raw temp 82 (32°C), status 0x00
        val payload = byteArrayOf(0x55, 0xAA.toByte(), 0x08, 0x00, 66, 82, 0x00, 0x00)
        payload[7] = TpmsProtocol.computeXorChecksum(payload, 7).toByte()

        val parsed = TpmsProtocol.parseFrame(payload) as? TpmsProtocol.Packet.TireUpdate
        assertNotNull(parsed)
        assertEquals(TpmsProtocol.TirePos.FL, parsed!!.position)
        assertEquals(32.9, parsed.pressurePsi, 0.15)
        assertEquals(2.27, parsed.pressureBar, 0.02)
        assertEquals(32, parsed.tempC)
        assertFalse(parsed.lowBattery)
        assertFalse(parsed.airLeak)
        assertFalse(parsed.noSignal)
    }

    @Test
    fun parsesAlertFlagsAndRearRightPosition() {
        // RR (0x11), low pressure raw 42 (~21.0 PSI), temp 94 (44°C), lowBat (0x08) + airLeak (0x20)
        val payload = byteArrayOf(0x55, 0xAA.toByte(), 0x08, 0x11, 42, 94, 0x28, 0x00)
        payload[7] = TpmsProtocol.computeXorChecksum(payload, 7).toByte()

        val parsed = TpmsProtocol.parseFrame(payload) as? TpmsProtocol.Packet.TireUpdate
        assertNotNull(parsed)
        assertEquals(TpmsProtocol.TirePos.RR, parsed!!.position)
        assertEquals(21.0, parsed.pressurePsi, 0.15)
        assertEquals(44, parsed.tempC)
        assertTrue(parsed.lowBattery)
        assertTrue(parsed.airLeak)
        assertFalse(parsed.noSignal)
    }

    @Test
    fun supportsDirectPsiAndFahrenheitCalibrationVariants() {
        val payload = byteArrayOf(0x55, 0xAA.toByte(), 0x08, 0x10, 34, 90, 0x00, 0x00)
        payload[7] = TpmsProtocol.computeXorChecksum(payload, 7).toByte()

        val parsed = TpmsProtocol.parseFrame(
            payload,
            pressureScale = TpmsProtocol.PressureScale.DIRECT_PSI,
            tempScale = TpmsProtocol.TempScale.FAHRENHEIT
        ) as? TpmsProtocol.Packet.TireUpdate
        assertNotNull(parsed)
        assertEquals(TpmsProtocol.TirePos.RL, parsed!!.position)
        assertEquals(34.0, parsed.pressurePsi, 0.01)
        assertEquals(32, parsed.tempC)
    }

    @Test
    fun rejectsCorruptChecksumAndHandlesFragmentedNoiseStream() {
        val bad = byteArrayOf(0x55, 0xAA.toByte(), 0x08, 0x01, 66, 82, 0x00, 0xFF.toByte())
        assertNull(TpmsProtocol.parseFrame(bad))

        val goodFr = byteArrayOf(0x55, 0xAA.toByte(), 0x08, 0x01, 68, 84, 0x00, 0x00)
        goodFr[7] = TpmsProtocol.computeXorChecksum(goodFr, 7).toByte()

        val sensorIdFl = byteArrayOf(0x55, 0xAA.toByte(), 0x09, 0x00, 0xA4.toByte(), 0xF2.toByte(), 0x11, 0x09, 0x00)
        sensorIdFl[8] = TpmsProtocol.computeXorChecksum(sensorIdFl, 8).toByte()

        // Gabungkan noise acak + frame terpotong di tengah chunk USB
        val stream = byteArrayOf(0x00, 0x13, 0x55, 0x01) + goodFr + sensorIdFl
        val parser = TpmsProtocol.StreamParser()
        val p1 = parser.feed(stream.copyOfRange(0, 8))
        val p2 = parser.feed(stream.copyOfRange(8, stream.size))
        val all = p1 + p2

        assertEquals(2, all.size)
        val fr = all[0] as TpmsProtocol.Packet.TireUpdate
        assertEquals(TpmsProtocol.TirePos.FR, fr.position)
        assertEquals(34, fr.tempC)

        val idPkt = all[1] as TpmsProtocol.Packet.SensorIdReport
        assertEquals(TpmsProtocol.TirePos.FL, idPkt.position)
        assertEquals("A4F21109", idPkt.sensorIdHex)
    }

    @Test
    fun buildsValidOutboundCommandsWithXorChecksum() {
        val query = TpmsProtocol.buildQueryAllCommand()
        assertEquals(6, query.size)
        assertTrue(TpmsProtocol.isValidFrameChecksum(query))

        val pairRr = TpmsProtocol.buildPairSensorCommand(TpmsProtocol.TirePos.RR)
        assertEquals(6, pairRr.size)
        assertEquals(0x01, pairRr[3].toInt() and 0xFF)
        assertEquals(0x11, pairRr[4].toInt() and 0xFF)
        assertTrue(TpmsProtocol.isValidFrameChecksum(pairRr))

        val swap = TpmsProtocol.buildSwapTiresCommand(TpmsProtocol.TirePos.FL, TpmsProtocol.TirePos.RL)
        assertEquals(7, swap.size)
        assertEquals(0x03, swap[3].toInt() and 0xFF)
        assertEquals(0x00, swap[4].toInt() and 0xFF)
        assertEquals(0x10, swap[5].toInt() and 0xFF)
        assertTrue(TpmsProtocol.isValidFrameChecksum(swap))
    }

    @Test
    fun computesExpectedCh340BaudRateDivisors() {
        val (r19200, f19200) = TpmsProtocol.computeCh340BaudRegisters(19200)
        assertEquals(0xD982, r19200)
        assertEquals(0x06, f19200)

        val (r9600, f9600) = TpmsProtocol.computeCh340BaudRegisters(9600)
        assertEquals(0xB282, r9600)
        assertEquals(0x0C, f9600)

        val (r115200, f115200) = TpmsProtocol.computeCh340BaudRegisters(115200)
        assertEquals(0xCC83, r115200)
        assertEquals(0x08, f115200)
    }
}
