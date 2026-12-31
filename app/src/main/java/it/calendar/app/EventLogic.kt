package it.calendar.app

import java.time.*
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

/** Weekday of a BYDAY entry, with its position in the month: 1MO is (1, Monday), -1FR the last Friday, MO is (0, Monday). */
typealias RuleDay = Pair<Int, DayOfWeek>

/** The parts of an RRULE that say on which days a series falls, besides its frequency. */
data class RepeatRule(
    val interval: Int = 1, val byDay: List<RuleDay> = emptyList(), val byMonthDay: List<Int> = emptyList(),
    val byMonth: List<Int> = emptyList(), val setPos: List<Int> = emptyList(), val weekStart: DayOfWeek = DayOfWeek.MONDAY
)

private val WEEKDAY_CODES = listOf("MO", "TU", "WE", "TH", "FR", "SA", "SU")
private fun weekdayOf(code: String): DayOfWeek? = WEEKDAY_CODES.indexOf(code).takeIf { it >= 0 }?.let { DayOfWeek.of(it + 1) }

private fun rulePart(rrule: String, name: String): String? =
    rrule.uppercase().split(";").firstOrNull { it.trim().startsWith("$name=") }?.substringAfter("=")?.trim()

fun parseRule(rrule: String): RepeatRule {
    fun list(name: String) = rulePart(rrule, name)?.split(",")?.map { it.trim() } ?: emptyList()
    return RepeatRule(
        interval = rulePart(rrule, "INTERVAL")?.toIntOrNull()?.coerceAtLeast(1) ?: 1,
        byDay = list("BYDAY").mapNotNull { d -> weekdayOf(d.takeLast(2))?.let { (d.dropLast(2).toIntOrNull() ?: 0) to it } },
        byMonthDay = list("BYMONTHDAY").mapNotNull { it.toIntOrNull() },
        byMonth = list("BYMONTH").mapNotNull { it.toIntOrNull() },
        setPos = list("BYSETPOS").mapNotNull { it.toIntOrNull() },
        weekStart = rulePart(rrule, "WKST")?.let(::weekdayOf) ?: DayOfWeek.MONDAY)
}

private fun daysOfMonth(month: YearMonth, rule: RepeatRule): List<LocalDate> {
    val all = (1..month.lengthOfMonth()).map { month.atDay(it) }
    return all.filter { d ->
        val fromEnd = d.dayOfMonth - month.lengthOfMonth() - 1
        val nth = (d.dayOfMonth - 1) / 7 + 1; val nthFromEnd = (fromEnd + 1) / 7 - 1
        (rule.byMonthDay.isEmpty() || d.dayOfMonth in rule.byMonthDay || fromEnd in rule.byMonthDay) &&
            (rule.byDay.isEmpty() || rule.byDay.any { (pos, day) -> day == d.dayOfWeek && (pos == 0 || pos == nth || pos == nthFromEnd) })
    }
}

/** Days of the series in the [n]-th day, week, month or year from its start, in order. */
private fun daysInPeriod(start: LocalDate, unit: ChronoUnit, rule: RepeatRule, n: Long): List<LocalDate> {
    val base = start.plus(n, unit)
    val days = when (unit) {
        ChronoUnit.DAYS -> listOf(base).filter { d -> (rule.byDay.isEmpty() || rule.byDay.any { it.second == d.dayOfWeek }) &&
            (rule.byMonthDay.isEmpty() || d.dayOfMonth in rule.byMonthDay) }
        ChronoUnit.WEEKS -> if (rule.byDay.isEmpty()) listOf(base) else {
            val monday = weekOf(base, rule)
            (0L..6L).map { monday.plusDays(it) }.filter { d -> rule.byDay.any { it.second == d.dayOfWeek } }
        }
        ChronoUnit.MONTHS -> if (rule.byDay.isEmpty() && rule.byMonthDay.isEmpty()) listOf(base) else daysOfMonth(YearMonth.from(base), rule)
        else -> {
            val months = rule.byMonth.ifEmpty { listOf(start.monthValue) }.filter { it in 1..12 }.sorted()
            when {
                rule.byMonthDay.isNotEmpty() || (rule.byDay.isNotEmpty() && rule.byMonth.isNotEmpty()) ->
                    months.flatMap { daysOfMonth(YearMonth.of(base.year, it), rule) }
                rule.byMonth.isNotEmpty() -> months.map { YearMonth.of(base.year, it) }
                    .map { it.atDay(minOf(start.dayOfMonth, it.lengthOfMonth())) }
                else -> listOf(base)
            }
        }
    }.filter { unit == ChronoUnit.YEARS || rule.byMonth.isEmpty() || it.monthValue in rule.byMonth }
    if (rule.setPos.isEmpty()) return days
    return days.filterIndexed { i, _ -> (i + 1) in rule.setPos || (i - days.size) in rule.setPos }
}

private fun weekOf(d: LocalDate, rule: RepeatRule): LocalDate =
    d.minusDays(Math.floorMod(d.dayOfWeek.value - rule.weekStart.value, 7).toLong())

/** Last day of the series from UNTIL or COUNT, or null when it never ends. */
fun ruleLastDay(rrule: String, repeat: String, start: LocalDateTime, allDay: Boolean, zone: ZoneId): LocalDate? {
    rulePart(rrule, "UNTIL")?.let { until ->
        return runCatching {
            if (until.length < 15) return LocalDate.parse(until.take(8), DateTimeFormatter.BASIC_ISO_DATE)
            val written = LocalDateTime.parse(until.take(15), DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss"))
            if (allDay) return written.toLocalDate()
            val end = if (until.endsWith("Z")) written.atOffset(ZoneOffset.UTC).atZoneSameInstant(zone).toLocalDateTime() else written
            if (end.toLocalTime() < start.toLocalTime()) end.toLocalDate().minusDays(1) else end.toLocalDate()
        }.getOrNull()
    }
    val count = rulePart(rrule, "COUNT")?.toIntOrNull()?.coerceAtLeast(1) ?: return null
    val unit = unitOf(repeat) ?: return null
    val rule = parseRule(rrule); val first = start.toLocalDate()
    var last = first; var seen = 1; var n = 0L; var empty = 0
    while (seen < count && empty < 1000) {
        val days = daysInPeriod(first, unit, rule, n).filter { it.isAfter(first) }
        empty = if (days.isEmpty()) empty + 1 else 0
        for (d in days) if (seen < count) { last = d; seen++ }
        n += rule.interval
    }
    return last
}

/** Days between [from] and [to] on which a repeating event starts, however old the series is. */
fun occurrenceDays(start: LocalDate, repeat: String, rule: RepeatRule, lastDay: LocalDate?,
                   from: LocalDate, to: LocalDate): List<LocalDate> {
    val unit = unitOf(repeat) ?: return emptyList()
    val end = if (lastDay != null && lastDay.isBefore(to)) lastDay else to
    val out = mutableListOf<LocalDate>()
    // The first day always belongs to the series, even when the rule does not name it.
    if (!start.isBefore(from) && !start.isAfter(end)) out.add(start)
    // One period of margin: a week, month or year begins before the day it is counted from.
    var n = (unit.between(start, from) / rule.interval - 1).coerceAtLeast(0) * rule.interval
    while (true) {
        val base = start.plus(n, unit)
        val periodStart = when (unit) {
            ChronoUnit.DAYS -> base; ChronoUnit.WEEKS -> weekOf(base, rule)
            ChronoUnit.MONTHS -> base.withDayOfMonth(1); else -> base.withDayOfYear(1)
        }
        if (periodStart.isAfter(end)) return out
        daysInPeriod(start, unit, rule, n).filterTo(out) { it.isAfter(start) && !it.isBefore(from) && !it.isAfter(end) }
        n += rule.interval
    }
}

/** Weeks, from Monday, that the month view needs to show every day of [month]: 5, or 6 when they do not fit. */
fun weeksInGrid(month: YearMonth): Int =
    maxOf(5, (month.atDay(1).dayOfWeek.value - 1 + month.lengthOfMonth() + 6) / 7)
