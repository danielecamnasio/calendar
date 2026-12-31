package it.calendar.app

import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

/** Main VEVENT of a calendar object: its own lines, and those of its nested components (alarms). */
class VEvent(val own: List<String>, val nested: List<String>)

/** Position of the main VEVENT, BEGIN and END included. Prefers the series over its single modified occurrences. */
fun mainVEventRange(lines: List<String>): IntRange? {
    val ranges = mutableListOf<IntRange>(); var begin = -1
    lines.forEachIndexed { i, line ->
        when (line.trim().uppercase()) {
            "BEGIN:VEVENT" -> begin = i
            "END:VEVENT" -> { if (begin >= 0) ranges.add(begin..i); begin = -1 }
        }
    }
    return ranges.firstOrNull { r -> r.none { lines[it].uppercase().startsWith("RECURRENCE-ID") } } ?: ranges.firstOrNull()
}

/** Isolates the VEVENT, so that DTSTART and RRULE of a VTIMEZONE are never read as the event's. */
fun mainVEvent(lines: List<String>): VEvent? {
    val range = mainVEventRange(lines) ?: return null
    val own = mutableListOf<String>(); val nested = mutableListOf<String>(); var depth = 0
    for (line in lines.subList(range.first + 1, range.last)) {
        val upper = line.trim().uppercase()
        when {
            upper.startsWith("BEGIN:") -> depth++
            upper.startsWith("END:") -> depth--
            depth > 0 -> nested.add(line)
            else -> own.add(line)
        }
    }
    return VEvent(own, nested)
}

private fun unitOf(repeat: String): ChronoUnit? = when (repeat) {
    "daily" -> ChronoUnit.DAYS; "weekly" -> ChronoUnit.WEEKS
    "monthly" -> ChronoUnit.MONTHS; "yearly" -> ChronoUnit.YEARS; else -> null
}

private fun rulePart(rrule: String, name: String): String? =
    rrule.uppercase().split(";").firstOrNull { it.startsWith("$name=") }?.substringAfter("=")?.trim()

fun ruleInterval(rrule: String): Int = rulePart(rrule, "INTERVAL")?.toIntOrNull()?.coerceAtLeast(1) ?: 1

/** Last day of the series from UNTIL or COUNT, or null when it never ends. */
fun ruleLastDay(rrule: String, repeat: String, start: LocalDate): LocalDate? {
    rulePart(rrule, "UNTIL")?.let { until ->
        return runCatching { LocalDate.parse(until.take(8), DateTimeFormatter.BASIC_ISO_DATE) }.getOrNull()
    }
    val count = rulePart(rrule, "COUNT")?.toLongOrNull()?.coerceAtLeast(1) ?: return null
    val unit = unitOf(repeat) ?: return null
    val perPeriod = if (repeat == "weekly") rulePart(rrule, "BYDAY")?.split(",")?.size ?: 1 else 1
    val periods = (count + perPeriod - 1) / perPeriod
    return start.plus((periods - 1) * ruleInterval(rrule), unit)
}

/** Days between [from] and [to] on which a repeating event starts, however old the series is. */
fun occurrenceDays(start: LocalDate, repeat: String, interval: Int, lastDay: LocalDate?,
                   from: LocalDate, to: LocalDate): List<LocalDate> {
    val unit = unitOf(repeat) ?: return emptyList()
    val end = if (lastDay != null && lastDay.isBefore(to)) lastDay else to
    val out = mutableListOf<LocalDate>()
    var n = (unit.between(start, from) / interval).coerceAtLeast(0)
    while (true) {
        val d = start.plus(n++ * interval, unit)
        if (d.isAfter(end)) return out
        if (!d.isBefore(from)) out.add(d)
    }
}
