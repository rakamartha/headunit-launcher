package com.pangdash.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ObdProtocolTest {

    @Test
    fun wifiHostValidationAllowsPrivateLanOnly() {
        assertTrue(ObdProtocol.isAllowedObdWifiHost("192.168.0.10", 35000))
        assertTrue(ObdProtocol.isAllowedObdWifiHost("10.0.0.5", 23))
        assertTrue(ObdProtocol.isAllowedObdWifiHost("172.16.1.1", 35000))
        assertTrue(ObdProtocol.isAllowedObdWifiHost("172.31.255.1", 35000))

        assertFalse(ObdProtocol.isAllowedObdWifiHost("8.8.8.8", 35000))
        assertFalse(ObdProtocol.isAllowedObdWifiHost("172.32.0.1", 35000))
        assertFalse(ObdProtocol.isAllowedObdWifiHost("127.0.0.1", 35000))
        assertFalse(ObdProtocol.isAllowedObdWifiHost("192.168.0.10", 0))
        assertFalse(ObdProtocol.isAllowedObdWifiHost("192.168.0.10", 70000))
        assertFalse(ObdProtocol.isAllowedObdWifiHost("example.com", 35000))
    }

    @Test
    fun parsesStandardMode01Pids() {
        // RPM: ((0x1A * 256) + 0xF8) / 4 = 6904 / 4 = 1726
        assertEquals(1726, ObdProtocol.parseRpm("41 0C 1A F8\r\n>"))
        // Speed: 0x3C = 60 km/h
        assertEquals(60, ObdProtocol.parseSpeedKmh("SEARCHING...\r\n41 0D 3C\r\n>"))
        // Coolant: 0x80 - 40 = 88 C
        assertEquals(88, ObdProtocol.parseCoolantC("41 05 80 >"))
        // Throttle: (0x33 * 100) / 255 = 20%
        assertEquals(20, ObdProtocol.parseThrottlePct("41 11 33"))
        // Engine Load: (0x66 * 100) / 255 = 40%
        assertEquals(40, ObdProtocol.parseEngineLoadPct("41 04 66"))
        // Intake Temp: 0x4B - 40 = 35 C
        assertEquals(35, ObdProtocol.parseIntakeTempC("41 0F 4B"))
        // MAF: ((0x03 * 256) + 0x20) / 100 = 8.00 g/s
        assertEquals(8.0, ObdProtocol.parseMafGramsPerSec("41 10 03 20")!!, 0.01)
        // MAP: 0x2A = 42 kPa
        assertEquals(42, ObdProtocol.parseMapKpa("41 0B 2A"))
        // STFT: (0x82 - 128) * 100 / 128 = +1.6%
        assertEquals(1.6, ObdProtocol.parseStftPct("41 06 82")!!, 0.1)
        // Battery voltage ATRV
        assertEquals(14.1, ObdProtocol.parseBatteryVoltage("14.1V\r\n>")!!, 0.01)
        assertNull(ObdProtocol.parseBatteryVoltage("25.0V"))
    }

    @Test
    fun rejectsErrorAndNoDataResponses() {
        assertNull(ObdProtocol.parseRpm("NO DATA\r\n>"))
        assertNull(ObdProtocol.parseSpeedKmh("UNABLE TO CONNECT>"))
        assertNull(ObdProtocol.parseCoolantC("CAN ERROR"))
        assertNull(ObdProtocol.parseMafGramsPerSec("?"))
    }

    @Test
    fun parsesLegacyCanAndMultiFrameDtcs() {
        // Legacy ISO 9141: P0133 + P0420 + trailing 0000
        assertEquals(
            listOf("P0133", "P0420"),
            ObdProtocol.parseDtcs("43 01 33 04 20 00 00\r\n>")
        )
        // CAN ISO 15765 with count byte (2 DTCs: P0171, C0123)
        assertEquals(
            listOf("P0171", "C0123"),
            ObdProtocol.parseDtcs("43 02 01 71 41 23\r\n>")
        )
        // CAN ISO-TP multi-frame (3 DTCs: P0300, B0010, U0100)
        assertEquals(
            listOf("P0300", "B0010", "U0100"),
            ObdProtocol.parseDtcs("00A\r\n0: 43 03 03 00 80 10\r\n1: C1 00 00 00 00 00\r\n>")
        )
        // Clean ECU (0 DTC)
        assertEquals(emptyList<String>(), ObdProtocol.parseDtcs("43 00\r\n>"))
        assertEquals(emptyList<String>(), ObdProtocol.parseDtcs("NO DATA\r\n>"))
    }

    @Test
    fun describesKnownAndUnknownDtcsInIndonesian() {
        val known = ObdProtocol.describeDtc("P0171")
        assertEquals("P0171", known.code)
        assertTrue(known.title.contains("Kurus"))

        val unknownCan = ObdProtocol.describeDtc("U0155")
        assertEquals("U0155", unknownCan.code)
        assertTrue(unknownCan.title.contains("CAN"))
    }

    @Test
    fun estimatesFuelViaMafAndMapFallbackForGasolineAndDiesel() {
        // Gasoline MAF cruise: 60 km/h, 10 g/s -> ~3.29 L/h -> ~18.2 km/L
        val mafGas = ObdProtocol.estimateFuelRate(
            speedKmh = 60,
            rpm = 2000,
            mafGramsPerSec = 10.0,
            mapKpa = null,
            intakeTempC = 35,
            engineLoadPct = 35,
            isDiesel = false,
            engineDisplacementCc = 1500
        )
        assertEquals("MAF", mafGas.method)
        assertEquals(3.29, mafGas.litersPerHour, 0.05)
        assertEquals(18.2, mafGas.kmPerLiter, 0.3)

        // Idle should report L/h > 0 and km/L = 0
        val idle = ObdProtocol.estimateFuelRate(
            speedKmh = 0,
            rpm = 800,
            mafGramsPerSec = 2.5,
            mapKpa = null,
            intakeTempC = 35,
            engineLoadPct = 20,
            isDiesel = false,
            engineDisplacementCc = 1500
        )
        assertTrue(idle.litersPerHour > 0.7 && idle.litersPerHour < 0.95)
        assertEquals(0.0, idle.kmPerLiter, 0.01)

        // MAP Speed-Density fallback (no MAF) for 1500cc gasoline
        val mapFallback = ObdProtocol.estimateFuelRate(
            speedKmh = 50,
            rpm = 2200,
            mafGramsPerSec = null,
            mapKpa = 55,
            intakeTempC = 35,
            engineLoadPct = 40,
            isDiesel = false,
            engineDisplacementCc = 1500
        )
        assertEquals("MAP", mapFallback.method)
        assertTrue(mapFallback.litersPerHour > 2.0 && mapFallback.litersPerHour < 6.0)
        assertTrue(mapFallback.kmPerLiter > 8.0 && mapFallback.kmPerLiter < 25.0)

        // Diesel should consume less volume per g/s air than stoichiometric gasoline
        val mafDiesel = ObdProtocol.estimateFuelRate(
            speedKmh = 60,
            rpm = 2000,
            mafGramsPerSec = 10.0,
            mapKpa = null,
            intakeTempC = 35,
            engineLoadPct = 35,
            isDiesel = true,
            engineDisplacementCc = 2400
        )
        assertEquals("MAF", mafDiesel.method)
        assertTrue(mafDiesel.litersPerHour < mafGas.litersPerHour)
    }

    @Test
    fun parsesEcuOdometerPid01A6AndRejectsInvalidValues() {
        // 0x0006D8E4 = 448740 tenths of km = 44874.0 km
        assertEquals(44874.0, ObdProtocol.parseOdometerKm("SEARCHING...\r\n41 A6 00 06 D8 E4\r\n>")!!, 0.01)
        // 0x00123456 = 1193046 -> 119304.6 km
        assertEquals(119304.6, ObdProtocol.parseOdometerKm("41 A6 00 12 34 56 >")!!, 0.01)
        assertNull(ObdProtocol.parseOdometerKm("41 A6 00 00 00 00"))
        assertNull(ObdProtocol.parseOdometerKm("41 A6 FF FF FF FF"))
        assertNull(ObdProtocol.parseOdometerKm("NO DATA\r\n>"))
        assertNull(ObdProtocol.parseOdometerKm("41 A6 00 06"))
    }

    @Test
    fun integratesTrapezoidalWheelSpeedDistanceAccurately() {
        // Steady 72 km/h for 1000 ms = 0.02 km
        assertEquals(0.02, ObdProtocol.integrateTrapezoidalDistanceKm(72, 72, 1000L), 0.0001)
        // Linear acceleration 0 -> 72 km/h over 1000 ms = avg 36 km/h = 0.01 km
        assertEquals(0.01, ObdProtocol.integrateTrapezoidalDistanceKm(0, 72, 1000L), 0.0001)
        // Stationary
        assertEquals(0.0, ObdProtocol.integrateTrapezoidalDistanceKm(0, 0, 1000L), 0.0001)
        // Stale or invalid intervals rejected
        assertEquals(0.0, ObdProtocol.integrateTrapezoidalDistanceKm(60, 60, 0L), 0.0001)
        assertEquals(0.0, ObdProtocol.integrateTrapezoidalDistanceKm(60, 60, 6000L), 0.0001)
    }
}
