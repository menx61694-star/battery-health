package com.voltpulse.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoryCsvCodecTest {
    private val header = "type,timestamp,start_level,end_level,temperature_c,voltage_mv,current_ma,status,power_source,charge_counter_uah,screen_on,session_type,end_timestamp"
    private val legacyHeader = header.substringBeforeLast(",")

    @Test fun parsesCurrentExportAndPreservesSessionEndTimestamp() {
        val csv = listOf(
            header,
            "sample,1700000000000,80,,31.5,4000,250.0,Discharging,Battery,3200000,screen_off,,",
            "session,1700000000000,80,65,,,,,,,,Discharging,1700003600000",
            "session,1700000001000,50,,,,,,,,,Charging,"
        ).joinToString("\n")
        val result = HistoryCsvCodec.parse(csv)
        assertEquals(1, result.samples.size)
        assertEquals(80, result.samples.single().level)
        assertEquals(false, result.samples.single().screenOn)
        assertEquals(2, result.sessions.size)
        assertEquals("Discharging", result.sessions.first().type)
        assertEquals(1700003600000L, result.sessions.first().end)
        assertEquals("Charging", result.sessions.last().type)
        assertNull(result.sessions.last().end)
    }

    @Test fun acceptsLegacyExportsWithoutSessionEndTimestamp() {
        val csv = listOf(
            legacyHeader,
            "session,1700000000000,80,65,,,,,,,,Discharging"
        ).joinToString("\n")
        val session = HistoryCsvCodec.parse(csv).sessions.single()
        assertEquals("Discharging", session.type)
        assertNull(session.end)
    }

    @Test fun acceptsQuotedCommasAndEscapedQuotes() {
        val csv = listOf(
            header,
            "sample,1700000000000,50,,30,4000,100,\"Discharging, normal\",\"Battery \"\"main\"\"\",,,,"
        ).joinToString("\n")
        val result = HistoryCsvCodec.parse(csv)
        assertEquals("Discharging, normal", result.samples.single().status)
        assertEquals("Battery \"main\"", result.samples.single().source)
    }

    @Test fun rejectsWrongHeaderAndInvalidLevels() {
        assertTrue(runCatching { HistoryCsvCodec.parse("a,b,c") }.isFailure)
        val invalid = listOf(header, "sample,1700000000000,150,,,,,,,,,,").joinToString("\n")
        assertTrue(runCatching { HistoryCsvCodec.parse(invalid) }.isFailure)
    }

    @Test fun keepsMissingOptionalFieldsNullAndAcceptsUtf8Bom() {
        val csv = listOf(header, "sample,1700000000000,50,,,,,,,,,,").joinToString("\n")
        val sample = HistoryCsvCodec.parse("\uFEFF$csv").samples.single()
        assertNull(sample.temperatureC)
        assertNull(sample.chargeCounterUah)
    }

    @Test fun rejectsCorruptEndLevelAndNegativeMeasurements() {
        val badEndLevel = listOf(header, "session,1700000000000,80,abc,,,,,,,,Discharging,1700003600000").joinToString("\n")
        assertTrue(runCatching { HistoryCsvCodec.parse(badEndLevel) }.isFailure)

        val negVoltage = listOf(header, "sample,1700000000000,50,,30,-4000,100,Discharging,Battery,3000000,screen_on,,").joinToString("\n")
        assertTrue(runCatching { HistoryCsvCodec.parse(negVoltage) }.isFailure)

        val negCounter = listOf(header, "sample,1700000000000,50,,30,4000,100,Discharging,Battery,-100,screen_on,,").joinToString("\n")
        assertTrue(runCatching { HistoryCsvCodec.parse(negCounter) }.isFailure)
    }
}
