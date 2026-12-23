package com.voltpulse.app

data class HistoryCsvImport(
    val samples: List<HistoryPoint>,
    val sessions: List<ChargeSession>
)

object HistoryCsvCodec {
    private val header = listOf(
        "type", "timestamp", "start_level", "end_level", "temperature_c",
        "voltage_mv", "current_ma", "status", "power_source",
        "charge_counter_uah", "screen_on", "session_type", "end_timestamp"
    )
    private val legacyHeader = header.dropLast(1)

    fun parse(csv: String): HistoryCsvImport {
        require(csv.isNotBlank()) { "The selected CSV file is empty." }
        val rows = parseRows(csv.removePrefix("\uFEFF"))
        val hasEndTimestamp = rows.isNotEmpty() && rows.first() == header
        require(hasEndTimestamp || (rows.isNotEmpty() && rows.first() == legacyHeader)) {
            "This is not a supported VoltPulse history CSV file."
        }
        val samples = mutableListOf<HistoryPoint>()
        val sessions = mutableListOf<ChargeSession>()
        rows.drop(1).forEachIndexed { index, row ->
            if (row.size == 1 && row[0].isBlank()) return@forEachIndexed
            require(row.size == if (hasEndTimestamp) header.size else legacyHeader.size) {
                "Invalid CSV row ${index + 2}: unexpected column count."
            }
            when (row[0]) {
                "sample" -> {
                    val time = row[1].toLongOrNull()
                        ?: error("Invalid timestamp on CSV row ${index + 2}.")
                    val level = row[2].toIntOrNull()
                        ?: error("Invalid battery level on CSV row ${index + 2}.")
                    require(time > 0L && level in 0..100) { "Out-of-range sample on CSV row ${index + 2}." }
                    val temperature = row[4].optionalDouble(index)
                    val voltage = row[5].optionalInt(index)
                    require(voltage == null || voltage >= 0) { "Out-of-range voltage on CSV row ${index + 2}." }
                    val current = row[6].optionalDouble(index)
                    val chargeCounter = row[9].optionalInt(index)
                    require(chargeCounter == null || chargeCounter >= 0) { "Out-of-range charge counter on CSV row ${index + 2}." }
                    val screenOn = when (row[10]) {
                        "" -> null
                        "screen_on" -> true
                        "screen_off" -> false
                        else -> error("Invalid screen state on CSV row ${index + 2}.")
                    }
                    samples += HistoryPoint(
                        time, level, temperature, voltage, row[7].ifBlank { null },
                        row[8].ifBlank { null }, chargeCounter, current, screenOn
                    )
                }
                "session" -> {
                    val start = row[1].toLongOrNull()
                        ?: error("Invalid session timestamp on CSV row ${index + 2}.")
                    val startLevel = row[2].toIntOrNull()
                        ?: error("Invalid session start level on CSV row ${index + 2}.")
                    val endLevel = row[3].optionalInt(index)
                    val type = row[11]
                    val endTime = if (!hasEndTimestamp || row[12].isBlank()) {
                        null
                    } else {
                        row[12].toLongOrNull()
                            ?: error("Invalid session end timestamp on CSV row ${index + 2}.")
                    }
                    require(start > 0L && (endTime == null || endTime >= start) && startLevel in 0..100 && (endLevel == null || endLevel in 0..100)) {
                        "Out-of-range session on CSV row ${index + 2}."
                    }
                    require(type == "Charging" || type == "Discharging") {
                        "Invalid session type on CSV row ${index + 2}."
                    }
                    sessions += ChargeSession(start, endTime, startLevel, endLevel, type)
                }
                else -> error("Unknown record type on CSV row ${index + 2}.")
            }
        }
        require(samples.isNotEmpty() || sessions.isNotEmpty()) { "The CSV contains no history records." }
        return HistoryCsvImport(samples, sessions)
    }

    private fun String.optionalDouble(rowIndex: Int): Double? {
        if (isBlank()) return null
        val value = toDoubleOrNull() ?: error("Invalid number on CSV row ${rowIndex + 2}.")
        require(value.isFinite()) { "Non-finite number on CSV row ${rowIndex + 2}." }
        return value
    }

    private fun String.optionalInt(rowIndex: Int): Int? {
        if (isBlank()) return null
        return toIntOrNull() ?: error("Invalid integer on CSV row ${rowIndex + 2}.")
    }

    private fun parseRows(input: String): List<List<String>> {
        val rows = mutableListOf<List<String>>()
        var row = mutableListOf<String>()
        val field = StringBuilder()
        var quoted = false
        var afterQuote = false
        var i = 0
        while (i < input.length) {
            val ch = input[i]
            if (quoted) {
                when {
                    ch == '"' && i + 1 < input.length && input[i + 1] == '"' -> {
                        field.append('"'); i++
                    }
                    ch == '"' -> { quoted = false; afterQuote = true }
                    else -> field.append(ch)
                }
            } else {
                when (ch) {
                    '"' -> {
                        require(field.isEmpty() && !afterQuote) { "Malformed CSV quoting." }
                        quoted = true
                    }
                    ',' -> { row += field.toString(); field.setLength(0); afterQuote = false }
                    '\n' -> {
                        row += field.toString(); field.setLength(0)
                        rows += row; row = mutableListOf(); afterQuote = false
                    }
                    '\r' -> Unit
                    else -> {
                        require(!afterQuote) { "Unexpected text after a quoted CSV field." }
                        field.append(ch)
                    }
                }
            }
            i++
        }
        require(!quoted) { "CSV contains an unterminated quoted field." }
        if (field.isNotEmpty() || row.isNotEmpty()) {
            row += field.toString()
            rows += row
        }
        return rows
    }
}
