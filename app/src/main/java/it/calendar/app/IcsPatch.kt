package it.calendar.app

import java.time.*
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

/** Changes made in the editor. A null field was not touched and stays as it is on the server. */
data class IcsEdit(
    val title: String? = null, val location: String? = null, val notes: String? = null,
    val reminderMin: Int? = null, val repeat: String? = null, val time: TimeEdit? = null
)

/** Old and new times as shown by the app, in the device zone. Ends are exclusive. */
data class TimeEdit(
    val oldStart: LocalDateTime, val oldEnd: LocalDateTime, val oldAllDay: Boolean,
    val newStart: LocalDateTime, val newEnd: LocalDateTime, val allDay: Boolean
)

/** The change cannot be written without damaging the event. The message is for the user. */
class IcsRefused(message: String) : Exception(message)

private val DAY = DateTimeFormatter.BASIC_ISO_DATE
private val STAMP = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss")
private val WEEKDAYS = listOf("MO", "TU", "WE", "TH", "FR", "SA", "SU")

fun unfoldIcs(ics: String): List<String> {
    val lines = mutableListOf<String>()
    ics.replace("\r\n", "\n").split("\n").forEach { line ->
        if ((line.startsWith(" ") || line.startsWith("\t")) && lines.isNotEmpty())
            lines[lines.lastIndex] = lines.last() + line.drop(1) else lines.add(line)
    }
    return lines
}

/** Lines of at most 75 bytes, never cutting a character in half. */
private fun foldLine(line: String): String {
    val out = StringBuilder(); var size = 0; var i = 0
    while (i < line.length) {
        val cp = line.codePointAt(i); val s = String(Character.toChars(cp)); val n = s.toByteArray().size
        if (size + n > 75) { out.append("\r\n "); size = 1 }
        out.append(s); size += n; i += s.length
    }
    return out.toString()
}

fun escapeIcs(s: String) = s.replace("\\", "\\\\").replace(",", "\\,").replace(";", "\\;")
    .replace("\r\n", "\n").replace("\n", "\\n")

fun unescapeIcs(s: String) = Regex("\\\\([\\\\,;nN])").replace(s) {
    val c = it.groupValues[1]; if (c == "n" || c == "N") "\n" else c
}

private fun isProp(line: String, name: String) =
    line.startsWith("$name:", true) || line.startsWith("$name;", true)

/** Body of a VEVENT, without its BEGIN and END lines. */
private class EventBody(val lines: MutableList<String>) {
    fun firstNested() = lines.indexOfFirst { it.startsWith("BEGIN:", true) }.let { if (it < 0) lines.size else it }
    private fun ownIndexes(name: String): List<Int> {
        var depth = 0; val out = mutableListOf<Int>()
        lines.forEachIndexed { i, l ->
            if (l.startsWith("BEGIN:", true)) depth++ else if (l.startsWith("END:", true)) depth--
            else if (depth == 0 && isProp(l, name)) out.add(i)
        }
        return out
    }
    fun get(name: String): String? = ownIndexes(name).firstOrNull()?.let { lines[it] }
    fun set(name: String, line: String?) {
        val at = ownIndexes(name)
        if (line == null) at.reversed().forEach { lines.removeAt(it) }
        else if (at.isEmpty()) lines.add(firstNested(), line)
        else lines[at.first()] = line
    }
}

/** Moves a DATE, UTC or local value by [delta], measured on the device's clock. */
private fun shiftValue(value: String, delta: Duration, zone: ZoneId): String = when {
    value.length == 8 -> LocalDate.parse(value, DAY).plusDays(delta.toDays()).format(DAY)
    value.endsWith("Z") -> LocalDateTime.parse(value.dropLast(1), STAMP).atOffset(ZoneOffset.UTC)
        .atZoneSameInstant(zone).toLocalDateTime().plus(delta).atZone(zone)
        .withZoneSameInstant(ZoneOffset.UTC).format(STAMP) + "Z"
    else -> LocalDateTime.parse(value.take(15), STAMP).plus(delta).format(STAMP)
}

private fun shiftLine(line: String, delta: Duration, zone: ZoneId): String {
    val head = line.substringBefore(":")
    return head + ":" + shiftValue(line.substringAfter(":").trim(), delta, zone)
}

private fun timeLine(name: String, t: LocalDateTime, allDay: Boolean, zone: ZoneId): String =
    if (allDay) "$name;VALUE=DATE:" + t.toLocalDate().format(DAY)
    else "$name:" + t.atZone(zone).withZoneSameInstant(ZoneOffset.UTC).format(STAMP) + "Z"

private fun moveRule(rule: String, t: TimeEdit, zone: ZoneId): String {
    val oldDay = t.oldStart.toLocalDate(); val newDay = t.newStart.toLocalDate()
    val days = ChronoUnit.DAYS.between(oldDay, newDay)
    val parts = rule.split(";").filter { it.isNotBlank() }.map { it.substringBefore("=").uppercase() to it.substringAfter("=") }
    val freq = parts.firstOrNull { it.first == "FREQ" }?.second?.uppercase()
    fun refuse(): Nothing = throw IcsRefused("ripetizione complessa, spostala da Nextcloud")
    return parts.joinToString(";") { (key, value) ->
        key + "=" + when {
            key == "UNTIL" -> if (t.allDay == t.oldAllDay) shiftValue(value, Duration.between(t.oldStart, t.newStart), zone) else {
                val last = if (value.endsWith("Z")) LocalDateTime.parse(value.dropLast(1), STAMP).atOffset(ZoneOffset.UTC)
                    .atZoneSameInstant(zone).toLocalDate() else LocalDate.parse(value.take(8), DAY)
                timeLine("X", last.plusDays(days).atTime(23, 59, 59), t.allDay, zone).substringAfter(":")
            }
            days == 0L || !key.startsWith("BY") -> value
            key == "BYDAY" && freq == "WEEKLY" -> value.split(",").joinToString(",") {
                val i = WEEKDAYS.indexOf(it.trim().uppercase()); if (i < 0) refuse()
                WEEKDAYS[Math.floorMod(i + days, 7L).toInt()]
            }
            key == "BYMONTHDAY" && (freq == "MONTHLY" || freq == "YEARLY") && value == oldDay.dayOfMonth.toString() ->
                newDay.dayOfMonth.toString()
            key == "BYMONTH" && freq == "YEARLY" && value == oldDay.monthValue.toString() -> newDay.monthValue.toString()
            else -> refuse()
        }
    }
}

private fun patchTime(ev: EventBody, t: TimeEdit, zone: ZoneId) {
    val start = ev.get("DTSTART") ?: throw IcsRefused("evento senza data di inizio")
    if (t.allDay != t.oldAllDay) {
        ev.set("DURATION", null)
        ev.set("DTSTART", timeLine("DTSTART", t.newStart, t.allDay, zone))
        ev.set("DTEND", timeLine("DTEND", t.newEnd, t.allDay, zone))
    } else {
        ev.set("DTSTART", shiftLine(start, Duration.between(t.oldStart, t.newStart), zone))
        val end = ev.get("DTEND")
        if (end != null) ev.set("DTEND", shiftLine(end, Duration.between(t.oldEnd, t.newEnd), zone))
        else if (Duration.between(t.oldStart, t.oldEnd) != Duration.between(t.newStart, t.newEnd)) {
            ev.set("DURATION", null)
            ev.set("DTEND", "DTEND" + shiftLine(start, Duration.between(t.oldStart, t.newEnd), zone).drop("DTSTART".length))
        }
    }
    ev.get("RRULE")?.let { ev.set("RRULE", "RRULE:" + moveRule(it.substringAfter(":").trim(), t, zone)) }
}

private fun patchReminder(ev: EventBody, minutes: Int, title: String) {
    val lines = ev.lines
    if (minutes < 0) {
        while (true) {
            val a = lines.indexOfFirst { it.trim().equals("BEGIN:VALARM", true) }; if (a < 0) return
            val b = (a until lines.size).firstOrNull { lines[it].trim().equals("END:VALARM", true) } ?: return
            repeat(b - a + 1) { lines.removeAt(a) }
        }
    }
    val trigger = lines.indexOfFirst { isProp(it, "TRIGGER") }
    if (trigger >= 0) lines[trigger] = "TRIGGER:-PT${minutes}M"
    else lines.addAll(listOf("BEGIN:VALARM", "ACTION:DISPLAY", "DESCRIPTION:" + escapeIcs(title),
        "TRIGGER:-PT${minutes}M", "END:VALARM"))
}

/**
 * Applies only what changed to the calendar object read from the server: attendees, exceptions,
 * time zones, categories and anything the app does not know are written back as they were.
 */
fun patchIcs(ics: String, edit: IcsEdit, zone: ZoneId, now: Instant): String {
    val all = unfoldIcs(ics).filter { it.isNotEmpty() }
    val range = mainVEventRange(all) ?: throw IcsRefused("evento non leggibile")
    val ev = EventBody(all.subList(range.first + 1, range.last).toMutableList())

    val isSeries = ev.get("RRULE") != null || ev.get("RDATE") != null
    val movesSeries = edit.repeat != null ||
        edit.time?.let { it.oldStart != it.newStart || it.oldAllDay != it.allDay } == true
    if (isSeries && movesSeries && (ev.get("EXDATE") != null || ev.get("RDATE") != null ||
            all.any { isProp(it, "RECURRENCE-ID") }))
        throw IcsRefused("la serie ha date modificate singolarmente, cambiala da Nextcloud")

    edit.title?.let { ev.set("SUMMARY", "SUMMARY:" + escapeIcs(it)) }
    edit.location?.let { ev.set("LOCATION", if (it.isBlank()) null else "LOCATION:" + escapeIcs(it)) }
    edit.notes?.let { ev.set("DESCRIPTION", if (it.isBlank()) null else "DESCRIPTION:" + escapeIcs(it)) }
    // The new rule replaces the old one, so the old one must not block a move.
    edit.repeat?.let { ev.set("RRULE", if (it == "none") null else "RRULE:FREQ=" + it.uppercase()) }
    edit.time?.let { patchTime(ev, it, zone) }
    edit.reminderMin?.let { patchReminder(ev, it, edit.title ?: ev.get("SUMMARY")?.substringAfter(":")?.let(::unescapeIcs) ?: "") }

    val stamp = now.atOffset(ZoneOffset.UTC).format(STAMP) + "Z"
    ev.set("DTSTAMP", "DTSTAMP:$stamp")
    if (ev.get("LAST-MODIFIED") != null) ev.set("LAST-MODIFIED", "LAST-MODIFIED:$stamp")
    ev.get("SEQUENCE")?.substringAfter(":")?.trim()?.toIntOrNull()?.let { ev.set("SEQUENCE", "SEQUENCE:${it + 1}") }

    val out = all.subList(0, range.first + 1) + ev.lines + all.subList(range.last, all.size)
    return out.joinToString("") { foldLine(it) + "\r\n" }
}
