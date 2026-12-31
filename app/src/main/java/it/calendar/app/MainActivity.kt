package it.calendar.app

import android.app.*
import android.content.*
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.widget.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URL
import java.text.SimpleDateFormat
import java.time.*
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.*

data class CalEvent(
    var id: String = UUID.randomUUID().toString(),
    var title: String = "",
    var start: Long = System.currentTimeMillis(),
    var end: Long = System.currentTimeMillis() + 3600000,
    var allDay: Boolean = false,
    var location: String = "",
    var notes: String = "",
    var calendar: String = "Calendario",
    var calendarUrl: String = "",
    var reminderMin: Int = 10,
    var repeat: String = "none",
    var isReminder: Boolean = false,
    var href: String = "",
    var color: Int = 0xff3b82f6.toInt(),
    var rule: RepeatRule = RepeatRule(),
    var lastDay: LocalDate? = null
)

data class CalInfo(val name: String, val url: String, val color: Int)

class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val title = intent.getStringExtra("title") ?: "Promemoria"
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(
            NotificationChannel("reminders", "Promemoria", NotificationManager.IMPORTANCE_HIGH))
        val n = Notification.Builder(ctx, "reminders")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title).setContentText("Calendario").setAutoCancel(true).build()
        runCatching { nm.notify((System.currentTimeMillis() % 100000).toInt(), n) }
    }
}


class DayChangeReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        MainActivity.updateLauncherIcon(ctx)
        MainActivity.scheduleDayChange(ctx)
    }
}

class MainActivity : Activity() {
    fun seslIcon(name: String, fallback: Int): Int { val id = resources.getIdentifier(name, "drawable", "androidx.appcompat"); return if (id != 0) id else fallback }

    companion object {
        @Synchronized
        fun updateLauncherIcon(ctx: Context) {
            val today = LocalDate.now()
            val active = ComponentName(ctx, "it.calendar.app.Day${today.dayOfMonth}_${today.dayOfWeek.value - 1}")
            val fallback = ComponentName(ctx, "it.calendar.app.Launcher")
            val pm = ctx.packageManager
            val changes = mutableListOf<Pair<ComponentName, Int>>()

            fun addChange(component: ComponentName, isDefaultEnabled: Boolean = false) {
                val current = pm.getComponentEnabledSetting(component)
                val shouldEnable = component == active
                val isEnabled = current == PackageManager.COMPONENT_ENABLED_STATE_ENABLED ||
                    (current == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT && isDefaultEnabled)
                if (isEnabled != shouldEnable) {
                    changes.add(component to if (shouldEnable)
                        PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                    else PackageManager.COMPONENT_ENABLED_STATE_DISABLED)
                }
            }

            // Always enable today's component before removing the previous one.
            addChange(active)
            for (dow in 0..6) for (dom in 1..31) {
                val component = ComponentName(ctx, "it.calendar.app.Day${dom}_$dow")
                if (component != active) addChange(component)
            }
            addChange(fallback, isDefaultEnabled = true)
            if (changes.isEmpty()) return
            if (Build.VERSION.SDK_INT >= 33) {
                val updated = runCatching {
                    pm.setComponentEnabledSettings(changes.map { (component, state) ->
                        PackageManager.ComponentEnabledSetting(component, state, PackageManager.DONT_KILL_APP)
                    })
                }.isSuccess
                if (updated) return
            }
            for ((component, state) in changes) {
                // In the non-atomic fallback, do not disable the old icon if enabling the new one fails.
                val success = runCatching {
                    pm.setComponentEnabledSetting(component, state, PackageManager.DONT_KILL_APP)
                }.isSuccess
                if (!success && component == active) return
            }
        }

        fun scheduleDayChange(ctx: Context) {
            val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val midnight = LocalDate.now().plusDays(1).atStartOfDay(ZoneId.systemDefault())
                .toInstant().toEpochMilli() + 5000
            val pi = PendingIntent.getBroadcast(ctx, 9911,
                Intent(ctx, DayChangeReceiver::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            if (am.canScheduleExactAlarms() &&
                runCatching { am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, midnight, pi) }.isSuccess) return
            runCatching { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, midnight, pi) }
        }
    }
    private val prefs by lazy { getSharedPreferences("calendar", MODE_PRIVATE) }
    private var viewMode = "month" // year month week day agenda
    private var selected: LocalDate = LocalDate.now()
    private var cursorMonth: YearMonth = YearMonth.now()
    private var events = mutableListOf<CalEvent>()
    private var calendars = mutableListOf<CalInfo>()
    // Deleted (or being deleted) on Nextcloud: a sync already in flight must not bring them back.
    private val deletedHrefs = mutableSetOf<String>()
    private var hiddenCals = mutableSetOf<String>()
    private var searchQuery = ""
    private var todayCell: View? = null

    private val dark get() = when (prefs.getString("theme", "system")) { "dark" -> true; "light" -> false; else -> resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES }
    private val bg get() = if (dark) 0xff000000.toInt() else 0xfff7f7f9.toInt()
    private val card get() = if (dark) 0xff171719.toInt() else 0xffffffff.toInt()
    private val ink get() = if (dark) 0xffffffff.toInt() else 0xff111114.toInt()
    private val muted get() = if (dark) 0xffa7a7ad.toInt() else 0xff6e6e73.toInt()
    private val line get() = if (dark) 0xff2c2c2e.toInt() else 0xffe3e3e8.toInt()
    private val accent = 0xff0aa06e.toInt()
    private val red = 0xffe5484d.toInt()
    private val itLocale = Locale.ITALY

    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
    private fun col() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun row() = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
    private fun shape(c: Int, r: Int) = GradientDrawable().apply { setColor(c); cornerRadius = dp(r).toFloat() }
    private fun txt(s: String, z: Float = 16f, b: Boolean = false, c: Int = ink) = TextView(this).apply {
        text = s; textSize = z; setTextColor(c); if (b) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private fun divider() = View(this).apply { setBackgroundColor(line) }
    private fun dottedDivider() = txt("•   ".repeat(40), 6f, false, if (dark) 0xff8a7f72.toInt() else 0xffc9c9d1.toInt()).apply {
        setSingleLine(true); gravity = Gravity.CENTER
    }

    private var touchDownX = 0f; private var touchDownY = 0f
    private var monthExpanded = false
    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        if (viewMode == "month" || viewMode == "year") {
            when (ev.action) {
                android.view.MotionEvent.ACTION_DOWN -> { touchDownX = ev.x; touchDownY = ev.y }
                android.view.MotionEvent.ACTION_UP -> {
                    val dx = ev.x - touchDownX; val dy = ev.y - touchDownY
                    if (kotlin.math.abs(dy) > dp(70) && kotlin.math.abs(dy) > kotlin.math.abs(dx) * 2) {
                        monthExpanded = dy > 0; render(); return true
                    }
                    if (kotlin.math.abs(dx) > dp(70) && kotlin.math.abs(dx) > kotlin.math.abs(dy) * 2) {
                        if (touchDownX < dp(28) && dx > 0) { sideMenu(); return true }
                        if (viewMode == "year") { cursorMonth = if (dx < 0) cursorMonth.plusYears(1) else cursorMonth.minusYears(1); render(); return true }
                        if (ev.y < resources.displayMetrics.heightPixels / 2) {
                            cursorMonth = if (dx < 0) cursorMonth.plusMonths(1) else cursorMonth.minusMonths(1)
                            val f = cursorMonth.atDay(1)
                            selected = f.minusDays((f.dayOfWeek.value - 1).toLong())
                        } else {
                            selected = if (dx < 0) selected.plusDays(1) else selected.minusDays(1)
                            cursorMonth = YearMonth.from(selected)
                        }
                        render(); return true
                    }
                }
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        viewMode = prefs.getString("initial_view", "month")!!
        loadLocal()
        hiddenCals = prefs.getStringSet("hidden", emptySet())!!.toMutableSet()
        if (Build.VERSION.SDK_INT >= 33) runCatching { requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1) }
        render()
        if (prefs.getString("nc_url", null) != null) syncNextcloud(false)
    }

    override fun onResume() {
        super.onResume()
        updateLauncherIcon(this)
        scheduleDayChange(this)
    }

    // ---------- storage ----------
    private fun loadLocal() {
        events.clear()
        val raw = prefs.getString("events", "[]")!!
        val arr = runCatching { JSONArray(raw) }.getOrElse { JSONArray() }
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            events.add(CalEvent(
                o.optString("id", UUID.randomUUID().toString()), o.optString("title"),
                o.optLong("start"), o.optLong("end"), o.optBoolean("allDay"),
                o.optString("location"), o.optString("notes"), o.optString("calendar", "Calendario"),
                o.optString("calendarUrl"), o.optInt("reminderMin", 10), o.optString("repeat", "none"),
                o.optBoolean("isReminder"), o.optString("href"), o.optInt("color", 0xff3b82f6.toInt())))
        }
    }
    private fun saveLocal() {
        val arr = JSONArray()
        events.filter { it.href.isEmpty() }.forEach { e ->
            arr.put(JSONObject().apply {
                put("id", e.id); put("title", e.title); put("start", e.start); put("end", e.end)
                put("allDay", e.allDay); put("location", e.location); put("notes", e.notes)
                put("calendar", e.calendar); put("calendarUrl", e.calendarUrl)
                put("reminderMin", e.reminderMin); put("repeat", e.repeat)
                put("isReminder", e.isReminder); put("href", e.href); put("color", e.color)
            })
        }
        prefs.edit().putString("events", arr.toString()).apply()
    }

    private fun scheduleReminder(e: CalEvent) {
        if (e.reminderMin < 0) return
        val at = e.start - e.reminderMin * 60000L
        if (at <= System.currentTimeMillis()) return
        val am = getSystemService(ALARM_SERVICE) as AlarmManager
        val pi = PendingIntent.getBroadcast(this, e.id.hashCode(),
            Intent(this, ReminderReceiver::class.java).putExtra("title", e.title),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        runCatching {
            if (Build.VERSION.SDK_INT >= 31 && am.canScheduleExactAlarms())
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
            else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
        }
    }

    // ---------- helpers ----------
    private fun dateOf(ms: Long): LocalDate = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).toLocalDate()
    private fun timeOf(ms: Long): LocalTime = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).toLocalTime()
    private fun msOf(d: LocalDate, t: LocalTime): Long = d.atTime(t).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    private fun fmtTime(ms: Long) = String.format(itLocale, "%02d:%02d", timeOf(ms).hour, timeOf(ms).minute)
    private fun monthName(ym: YearMonth) = ym.month.getDisplayName(TextStyle.FULL, itLocale)
    private fun dayShort(d: LocalDate) = d.dayOfWeek.getDisplayName(TextStyle.SHORT, itLocale).replace(".", "") +
        ", " + d.dayOfMonth + " " + d.month.getDisplayName(TextStyle.SHORT, itLocale).replace(".", "")

    private fun occurrences(e: CalEvent, from: LocalDate, to: LocalDate): List<CalEvent> {
        val startDate = dateOf(e.start); val dur = e.end - e.start
        if (e.repeat == "none") {
            val endDate = dateOf(maxOf(e.start, e.end - 1))
            return if (!endDate.isBefore(from) && !startDate.isAfter(to)) listOf(e) else emptyList()
        }
        // Also the occurrences that began before the period and are still going on.
        val span = java.time.temporal.ChronoUnit.DAYS.between(startDate, dateOf(maxOf(e.start, e.end - 1)))
        return occurrenceDays(startDate, e.repeat, e.rule, e.lastDay, from.minusDays(span), to).map { d ->
            val s = msOf(d, timeOf(e.start))
            e.copy(start = s, end = s + dur)
        }
    }
    private fun eventsBetween(from: LocalDate, to: LocalDate): List<CalEvent> =
        events.filter { it.calendar !in hiddenCals }
            .filter { searchQuery.isBlank() || it.title.contains(searchQuery, true) }
            .flatMap { occurrences(it, from, to) }
            .sortedWith(compareBy({ it.start }, { it.title.lowercase() }))
    private fun eventsOn(d: LocalDate) = eventsBetween(d, d)

    // ---------- UI ----------
    private fun render() {
        window.statusBarColor = bg; window.navigationBarColor = bg
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = if (dark) 0 else View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        val root = FrameLayout(this).apply { setBackgroundColor(bg) }
        root.setOnApplyWindowInsetsListener { v, i ->
            val bars = i.getInsets(WindowInsets.Type.systemBars()); v.setPadding(bars.left, bars.top, bars.right, bars.bottom); i
        }
        val main = col()
        main.addView(header())
        val fixedTop = col().apply { setPadding(dp(14), dp(18), dp(14), 0); clipChildren = false; clipToPadding = false }
        main.addView(fixedTop)
        val scroll = ScrollView(this).apply { isFillViewport = true; if (viewMode == "year") setOnTouchListener { _, _ -> true } }
        val body = col().apply { setPadding(dp(14), dp(6), dp(14), if (viewMode == "year") dp(6) else dp(110)) }
        when (viewMode) {
            "year" -> yearView(body)
            "week" -> weekView(body, fixedTop)
            "day" -> dayView(body, fixedTop)
            "agenda" -> agendaView(body)
            "settings" -> settingsView(body)
            else -> monthView(body)
        }
        scroll.addView(body)
        main.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(main, FrameLayout.LayoutParams(-1, -1))
        // pillola aggiungi
        val add = row().apply {
            background = shape(if (dark) 0xf22e2e30.toInt() else 0xf2ffffff.toInt(), 36)
            elevation = dp(3).toFloat(); setPadding(dp(26), 0, dp(20), 0)
            addView(txt("Aggiungi a " + selected.dayOfMonth + " " +
                selected.month.getDisplayName(TextStyle.SHORT, itLocale).replace(".", ""), 17f, false, muted).apply { gravity = Gravity.CENTER_VERTICAL },
                LinearLayout.LayoutParams(0, -1, 1f).apply { gravity = Gravity.CENTER_VERTICAL })
            addView(txt("+", 30f, false, ink).apply { gravity = Gravity.CENTER_VERTICAL })
            setOnClickListener { editor(null, selected) }
        }
        val w = (resources.displayMetrics.widthPixels * 0.72f).toInt()
        if (viewMode != "year" && viewMode != "settings") root.addView(add, FrameLayout.LayoutParams(w, dp(64), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
            .apply { bottomMargin = dp(20) })
        androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(root); root.requestApplyInsets()
    }

    private fun settingsView(body: LinearLayout) {
        fun card(title: String): LinearLayout {
            body.addView(txt(title, 15f, true, muted).apply { setPadding(dp(6), dp(18), 0, dp(8)) })
            val c = col().apply { background = shape(card, 22); setPadding(dp(18), dp(6), dp(18), dp(6)) }
            body.addView(c); return c
        }
        fun rowIn(c: LinearLayout, icon: Int, label: String, sub: String, click: (() -> Unit)? = null) {
            val r = row().apply { setPadding(0, dp(14), 0, dp(14)); if (click != null) setOnClickListener { click() } }
            r.addView(android.widget.ImageView(this@MainActivity).apply { setImageResource(icon); setColorFilter(Color.WHITE); setPadding(dp(7),dp(7),dp(7),dp(7)); background = shape(accent, 18) },
                LinearLayout.LayoutParams(dp(36), dp(36)).apply { rightMargin = dp(14) })
            val t = col(); t.addView(txt(label, 18f)); if (sub.isNotEmpty()) t.addView(txt(sub, 14f, false, muted))
            r.addView(t, LinearLayout.LayoutParams(0, -2, 1f))
            if (click != null) r.addView(txt("›", 22f, false, muted))
            c.addView(r)
        }
        val ncUrl = prefs.getString("nc_url", null); val ncUser = prefs.getString("nc_user", "")!!
        val a = card("Account")
        rowIn(a, R.drawable.ic_cloud, "Nextcloud", if (ncUrl == null) "Non collegato" else ncUser) { accountDialog() }
        rowIn(a, R.drawable.ic_sync, "Sincronizza adesso", "") { syncNextcloud(true) }
        val c = card("Calendari visibili")
        val names = (calendars.map { it.name } + events.map { it.calendar }).distinct().filter { !it.contains("trash", true) }
            .sortedBy { when(it){"Appuntamenti"->0;"Compleanni"->1;else->2} }
        if (names.isEmpty()) rowIn(c, R.drawable.ic_calendar, "Nessun calendario", "Collega Nextcloud")
        names.forEach { name ->
            val r = row().apply { setPadding(0, dp(14), 0, dp(14)) }
            val color = calendars.firstOrNull { it.name == name }?.color ?: accent
            val mark = txt("", 13f, true, Color.WHITE).apply { gravity = Gravity.CENTER }
            fun paint() { val on = name !in hiddenCals; mark.text = if (on) "✓" else ""
                mark.background = GradientDrawable().apply { shape = GradientDrawable.OVAL
                    if (on) setColor(color) else { setColor(Color.TRANSPARENT); setStroke(dp(2), muted) } } }
            paint(); r.addView(mark, LinearLayout.LayoutParams(dp(24), dp(24)).apply { rightMargin = dp(14) })
            r.addView(txt(name, 18f), LinearLayout.LayoutParams(0, -2, 1f))
            r.setOnClickListener { if (name in hiddenCals) hiddenCals.remove(name) else hiddenCals.add(name)
                prefs.edit().putStringSet("hidden", hiddenCals).apply(); paint() }
            c.addView(r)
        }
        val v = card("Vista")
        rowIn(v, R.drawable.ic_grid, "Vista iniziale", mapOf("month" to "Mese","week" to "Settimana","day" to "Giorno","year" to "Anno","agenda" to "Programma")[prefs.getString("initial_view","month")] ?: "Mese") {
            val labels = arrayOf("Mese","Settimana","Giorno","Anno","Programma"); val modes = arrayOf("month","week","day","year","agenda")
            AlertDialog.Builder(this).setTitle("Vista iniziale").setItems(labels) { _, i -> prefs.edit().putString("initial_view", modes[i]).apply(); render() }.show() }
        rowIn(v, R.drawable.ic_theme, "Tema", mapOf("system" to "Come il telefono","dark" to "Scuro","light" to "Chiaro")[prefs.getString("theme","system")] ?: "Come il telefono") {
            val labels = arrayOf("Come il telefono","Scuro","Chiaro"); val vals = arrayOf("system","dark","light")
            AlertDialog.Builder(this).setTitle("Tema").setItems(labels) { _, i -> prefs.edit().putString("theme", vals[i]).apply(); render() }.show() }
        val i = card("Informazioni")
        rowIn(i, R.drawable.ic_info, "Calendario", packageManager.getPackageInfo(packageName, 0).versionName ?: "")
    }

    private fun header(): View {
        val h = row().apply { setPadding(dp(10), dp(10), dp(14), dp(8)) }
        h.addView(android.widget.ImageView(this).apply { setImageResource(if (viewMode == "settings") R.drawable.ic_back else R.drawable.ic_menu_hamburger); setColorFilter(ink); setPadding(dp(12), dp(12), dp(12), dp(12)); contentDescription = if (viewMode == "settings") "Indietro" else "Menu"; setOnClickListener { if (viewMode == "settings") { viewMode = "month"; render() } else sideMenu() } }, LinearLayout.LayoutParams(dp(48), dp(48)))
        val title = when (viewMode) {
            "year" -> cursorMonth.year.toString()
            "agenda" -> "Programma"
            "settings" -> "Impostazioni"
            else -> monthName(cursorMonth)
        }
        h.addView(txt(title, 23f, true), LinearLayout.LayoutParams(0, -2, 1f))
        if (viewMode != "settings") h.addView(android.widget.ImageView(this).apply {
            setImageResource(R.drawable.ic_search); setColorFilter(ink)
            setPadding(dp(10), dp(8), dp(10), dp(8)); contentDescription = "Cerca"
            setOnClickListener { searchDialog() }
        }, LinearLayout.LayoutParams(dp(48), dp(48)))
        val todayBox = txt(LocalDate.now().dayOfMonth.toString(), 12f, true).apply {
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(Color.TRANSPARENT); cornerRadius = dp(8).toFloat(); setStroke(dp(2), ink)
            }
            contentDescription = "Oggi"
            setOnClickListener { selected = LocalDate.now(); cursorMonth = YearMonth.now(); viewMode = "month"; render()
                todayCell?.post { todayCell?.elevation = dp(8).toFloat(); todayCell?.animate()?.scaleX(1.45f)?.scaleY(1.45f)?.setDuration(180)
                    ?.withEndAction { todayCell?.animate()?.scaleX(1f)?.scaleY(1f)?.setDuration(220)?.start() }?.start() } }
        }
        if (viewMode != "settings") h.addView(todayBox, LinearLayout.LayoutParams(dp(28), dp(28)))
        return h
    }

    private fun searchDialog() {
        val input = EditText(this).apply { hint = "Cerca eventi"; setText(searchQuery); setSingleLine(true) }
        AlertDialog.Builder(this).setTitle("Cerca").setView(input)
            .setPositiveButton("Cerca") { _, _ -> searchQuery = input.text.toString().trim(); viewMode = "agenda"; render() }
            .setNeutralButton("Mostra tutti") { _, _ -> searchQuery = ""; render() }
            .setNegativeButton("Annulla", null).show()
    }

    private fun monthView(body: LinearLayout) {
        val names = listOf("LUN", "MAR", "MER", "GIO", "VEN", "SAB", "DOM")
        val head = row()
        names.forEachIndexed { i, n ->
            head.addView(txt(n, 13f, true, if (i == 6) red else muted).apply { gravity = Gravity.CENTER },
                LinearLayout.LayoutParams(0, -2, 1f))
        }
        body.addView(head)
        val grid = col().apply { clipChildren = false; clipToPadding = false }
        body.clipChildren = false; body.clipToPadding = false
        val first = cursorMonth.atDay(1)
        val offset = first.dayOfWeek.value - 1
        val weeks = weeksInGrid(cursorMonth)
        // Folded, a sixth week makes the grid taller, so that the cells keep their height.
        val gridH = if (monthExpanded) resources.displayMetrics.heightPixels - dp(230)
            else (resources.displayMetrics.heightPixels / 2 - dp(110)) * weeks / 5
        body.addView(grid, LinearLayout.LayoutParams(-1, gridH))
        val start = first.minusDays(offset.toLong())
        val monthEvents = eventsBetween(start, start.plusDays(weeks * 7L - 1))
        for (week in 0 until weeks) {
            val r = row().apply { clipChildren = false; clipToPadding = false }
            for (dow in 0 until 7) {
                val d = start.plusDays((week * 7 + dow).toLong())
                val inMonth = YearMonth.from(d) == cursorMonth
                val cell = col().apply { clipChildren = false; clipToPadding = false
                    background = shape(if (inMonth) card else if (dark) 0xff0c0c0e.toInt() else 0xffececf0.toInt(), 10)
                    if (d == selected) (background as GradientDrawable).setStroke(dp(1), muted)
                    setPadding(dp(4), dp(5), dp(4), dp(4))
                    setOnClickListener { selected = d; cursorMonth = YearMonth.from(d); render() }
                    setOnLongClickListener { editor(null, d); true }
                }
                val num = txt(d.dayOfMonth.toString(), 16f, d == LocalDate.now(),
                    when { dow == 6 -> if (inMonth) red else 0xff8a3438.toInt(); !inMonth -> if (dark) 0xff55555c.toInt() else 0xffb9b9c0.toInt(); else -> ink }).apply { gravity = Gravity.CENTER }
                if (d == LocalDate.now()) todayCell = num
                if (d == LocalDate.now()) num.background = shape(if (dark) Color.WHITE else ink, 8).also {
                    num.setTextColor(if (dark) Color.BLACK else Color.WHITE) }
                cell.addView(num, LinearLayout.LayoutParams(dp(30), dp(28)).apply { gravity = Gravity.CENTER_HORIZONTAL })
                monthEvents.filter { d in dateOf(it.start)..dateOf(maxOf(it.start, it.end - 1)) }.take(if (!monthExpanded) 2 else if (weeks > 5) 4 else 5).forEach { e ->
                    cell.addView(txt(e.title, 9f, false, Color.WHITE).apply {
                        setSingleLine(true); ellipsize = android.text.TextUtils.TruncateAt.END
                        background = shape(e.color, 4); setPadding(dp(3), 0, dp(3), 0)
                    }, LinearLayout.LayoutParams(-1, dp(14)).apply { topMargin = dp(2) })
                }
                r.addView(cell, LinearLayout.LayoutParams(0, -1, 1f).apply { setMargins(dp(2), dp(2), dp(2), dp(2)) })
            }
            grid.addView(r, LinearLayout.LayoutParams(-1, 0, 1f))
        }
        if (monthExpanded) return
        val selHead = row().apply { setPadding(dp(4), dp(12), 0, dp(8)) }
        selHead.addView(txt(selected.dayOfMonth.toString(), 19f, true))
        selHead.addView(txt("  " + selected.dayOfWeek.getDisplayName(TextStyle.SHORT, itLocale).uppercase(itLocale), 15f, true))
        body.addView(selHead)
        val dayEvents = eventsOn(selected)
        if (dayEvents.isEmpty()) body.addView(txt("Nessun evento\nBuona giornata!", 16f, false, muted)
            .apply { gravity = Gravity.CENTER; setPadding(0, dp(26), 0, dp(26)) })
        dayEvents.forEach { body.addView(eventRow(it)) }
    }

    private fun eventRow(e: CalEvent): View {
        val r = row().apply {
            setPadding(dp(6), dp(12), dp(6), dp(12))
            setOnClickListener { editor(e, dateOf(e.start)) }
        }
        r.addView(txt(if (e.allDay) "Tutto il\ngiorno" else fmtTime(e.start), 15f, false, muted)
            .apply { gravity = Gravity.CENTER }, LinearLayout.LayoutParams(dp(64), -2))
        r.addView(View(this).apply { setBackgroundColor(e.color) },
            LinearLayout.LayoutParams(dp(4), dp(42)).apply { setMargins(dp(8), 0, dp(12), 0) })
        val texts = col()
        texts.addView(txt((if (e.isReminder) "✓ " else "") + e.title, 18f))
        val sub = buildString {
            if (!e.allDay) append(fmtTime(e.start) + " - " + fmtTime(e.end))
            if (e.location.isNotBlank()) { if (isNotEmpty()) append("  "); append(e.location) }
        }
        if (sub.isNotBlank()) texts.addView(txt(sub, 14f, false, muted).apply {
            setSingleLine(true); ellipsize = android.text.TextUtils.TruncateAt.END })
        r.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
        val wrap = col(); wrap.addView(r); wrap.addView(divider(), LinearLayout.LayoutParams(-1, dp(1)))
        return wrap
    }

    private fun agendaView(body: LinearLayout) {
        val from = LocalDate.now().minusDays(60); val to = LocalDate.now().plusDays(365)
        val list = eventsBetween(from, to)
        if (list.isEmpty()) {
            body.addView(txt("Nessun evento\nBuona giornata!", 16f, false, muted)
                .apply { gravity = Gravity.CENTER; setPadding(0, dp(40), 0, dp(40)) }); return
        }
        var lastDay: LocalDate? = null
        list.forEach { e ->
            val d = dateOf(e.start)
            if (d != lastDay) {
                lastDay = d
                val label = row().apply { setPadding(dp(2), dp(20), 0, dp(8)) }
                if (d == LocalDate.now()) label.addView(txt("Oggi", 14f, true, if (dark) Color.BLACK else Color.WHITE)
                    .apply { background = shape(if (dark) Color.WHITE else ink, 7); setPadding(dp(8), dp(2), dp(8), dp(2)) })
                label.addView(txt("  " + dayShort(d) + if (d.year != LocalDate.now().year) ", " + d.year else "", 17f, true))
                body.addView(label)
            }
            body.addView(eventRow(e))
        }
    }

    private fun hourLines(body: LinearLayout, days: List<LocalDate>) {
        val eventsByDay = days.associateWith { eventsOn(it) }
        val now = LocalTime.now()
        for (hour in 0..23) {
            val r = row().apply { minimumHeight = dp(56) }
            r.addView(txt(hour.toString(), 13f, false, muted).apply { gravity = Gravity.TOP or Gravity.CENTER },
                LinearLayout.LayoutParams(dp(34), -2))
            days.forEach { d ->
                val cell = FrameLayout(this)
                cell.addView(divider(), FrameLayout.LayoutParams(-1, dp(1), Gravity.TOP))
                if (d == LocalDate.now() && hour == now.hour) {
                    val y = dp(56) * now.minute / 60
                    cell.addView(View(this).apply { setBackgroundColor(red) },
                        FrameLayout.LayoutParams(-1, dp(2), Gravity.TOP).apply { topMargin = y })
                }
                eventsByDay[d]!!.filter { !it.allDay && timeOf(it.start).hour == hour }.forEach { e ->
                    val y = dp(56) * timeOf(e.start).minute / 60
                    val h = maxOf(dp(24), (dp(56) * ((e.end - e.start) / 3600000.0)).toInt())
                    cell.addView(txt(e.title, 12f, false, Color.WHITE).apply {
                        background = shape(e.color, 6); setPadding(dp(6), dp(3), dp(6), dp(3))
                        setOnClickListener { editor(e, d) }
                    }, FrameLayout.LayoutParams(-1, h, Gravity.TOP).apply { topMargin = y; setMargins(dp(2), y, dp(2), 0) })
                }
                cell.setOnClickListener { selected = d; editor(null, d, hour) }
                r.addView(cell, LinearLayout.LayoutParams(0, dp(56), 1f))
            }
            body.addView(r)
        }
    }

    private fun weekView(body: LinearLayout, fixedTop: LinearLayout) {
        val monday = selected.minusDays((selected.dayOfWeek.value - 1).toLong())
        val days = (0..6).map { monday.plusDays(it.toLong()) }
        val names = listOf("LUN", "MAR", "MER", "GIO", "VEN", "SAB", "DOM")
        val head = row(); head.addView(View(this), LinearLayout.LayoutParams(dp(34), dp(1)))
        days.forEachIndexed { i, d ->
            val c = col().apply {
                background = shape(card, 8); setPadding(0, dp(6), 0, dp(8))
                if (d == selected) (background as GradientDrawable).setStroke(dp(1), muted)
                setOnClickListener { selected = d; cursorMonth = YearMonth.from(d); render() }
            }
            c.addView(txt(names[i], 12f, true, if (i == 6) red else muted).apply { gravity = Gravity.CENTER })
            val num = txt(d.dayOfMonth.toString(), 17f, d == LocalDate.now(), if (i == 6) red else ink)
                .apply { gravity = Gravity.CENTER }
            if (d == LocalDate.now()) { num.background = shape(if (dark) Color.WHITE else ink, 8)
                num.setTextColor(if (dark) Color.BLACK else Color.WHITE) }
            c.addView(num, LinearLayout.LayoutParams(dp(32), dp(30)).apply { gravity = Gravity.CENTER_HORIZONTAL })
            head.addView(c, LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(dp(2), 0, dp(2), dp(6)) })
        }
        fixedTop.addView(head)
        hourLines(body, days)
    }

    private fun dayView(body: LinearLayout, fixedTop: LinearLayout) {
        val head = row().apply { setPadding(dp(4), dp(6), 0, dp(12)) }
        head.addView(txt(selected.dayOfMonth.toString(), 19f, true, if (dark) Color.BLACK else Color.WHITE)
            .apply { background = shape(if (dark) Color.WHITE else ink, 9); gravity = Gravity.CENTER }, LinearLayout.LayoutParams(dp(42), dp(42)))
        head.addView(txt("  " + selected.dayOfWeek.getDisplayName(TextStyle.FULL, itLocale), 18f))
        fixedTop.addView(head)
        eventsOn(selected).filter { it.allDay }.forEach { body.addView(eventRow(it)) }
        hourLines(body, listOf(selected))
    }

    private fun yearView(body: LinearLayout) {
        val year = cursorMonth.year
        for (q in 0 until 4) {
            val r = row().apply { gravity = Gravity.TOP }
            for (m in 1..3) {
                val ym = YearMonth.of(year, q * 3 + m)
                val box = col().apply {
                    setPadding(dp(4), dp(2), dp(4), dp(1))
                    setOnClickListener { cursorMonth = ym; selected = ym.atDay(1); viewMode = "month"; render() }
                }
                val label = txt(ym.month.getDisplayName(TextStyle.SHORT, itLocale).replace(".", ""), 19f)
                    .apply { gravity = Gravity.CENTER }
                if (ym == YearMonth.now()) { label.background = shape(if (dark) Color.WHITE else ink, 7)
                    label.setTextColor(if (dark) Color.BLACK else Color.WHITE); label.setPadding(dp(8), 0, dp(8), 0) }
                box.addView(label, LinearLayout.LayoutParams(-2, -2).apply { gravity = Gravity.CENTER_HORIZONTAL })
                val dow = row()
                listOf("L", "M", "M", "G", "V", "S", "D").forEachIndexed { i, s ->
                    dow.addView(txt(s, 10f, false, if (i == 6) red else muted).apply { gravity = Gravity.CENTER },
                        LinearLayout.LayoutParams(0, -2, 1f))
                }
                box.addView(dow)
                val first = ym.atDay(1); val offset = first.dayOfWeek.value - 1
                var day = 1 - offset
                while (day <= ym.lengthOfMonth()) {
                    val wr = row()
                    for (i in 0 until 7) {
                        val d = day++
                        val t = txt(if (d in 1..ym.lengthOfMonth()) d.toString() else "", 9f, false,
                            if (i == 6) red else ink).apply { gravity = Gravity.CENTER }
                        if (d in 1..ym.lengthOfMonth()) {
                            t.background = shape(card, 4)
                            if (ym.atDay(d) == LocalDate.now()) {
                                t.background = shape(if (dark) Color.WHITE else ink, 4)
                                t.setTextColor(if (dark) Color.BLACK else Color.WHITE)
                            }
                        }
                        wr.addView(t, LinearLayout.LayoutParams(0, dp(17), 1f).apply { setMargins(dp(1), dp(1), dp(1), dp(1)) })
                    }
                    box.addView(wr)
                }
                r.addView(box, LinearLayout.LayoutParams(0, -2, 1f))
            }
            body.addView(r)
        }
    }

    private fun sideMenu() {
        val d = Dialog(this)
        val p = col().apply {
            background = GradientDrawable().apply {
                setColor(if (dark) 0xe6211a14.toInt() else 0xe6ffffff.toInt())
                cornerRadii = floatArrayOf(0f,0f, dp(28).toFloat(),dp(28).toFloat(), dp(28).toFloat(),dp(28).toFloat(), 0f,0f)
            }
            setPadding(dp(16), dp(16), dp(16), dp(20))
        }
        val head = row().apply { gravity = Gravity.END }
        head.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_menu_gear); setColorFilter(ink)
            setPadding(dp(10), dp(4), dp(10), dp(4)); contentDescription = "Impostazioni"
            setOnClickListener { d.dismiss(); viewMode = "settings"; render() }
        }, LinearLayout.LayoutParams(dp(42), dp(35)))
        p.addView(head)
        p.addView(dottedDivider(), LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(6), dp(2), dp(6), dp(10)) })
        val views = listOf(Triple("year", "Anno", R.drawable.ic_menu_year), Triple("month", "Mese", R.drawable.ic_menu_month),
            Triple("week", "Settimana", R.drawable.ic_menu_week), Triple("day", "Giorno", R.drawable.ic_menu_day), Triple("agenda", "Programma", R.drawable.ic_menu_agenda))
        views.forEach { (mode, label, icon) ->
            val item = row().apply {
                setPadding(dp(16), dp(14), dp(12), dp(14))
                if (mode == viewMode) background = shape(if (dark) 0xff3a332c.toInt() else 0xffececf1.toInt(), 14)
                setOnClickListener { viewMode = mode; d.dismiss(); render() }
            }
            item.addView(ImageView(this).apply { setImageResource(icon); setColorFilter(ink) }, LinearLayout.LayoutParams(dp(25), dp(25)).apply { rightMargin = dp(14) })
            item.addView(txt(label, 20f, mode == viewMode))
            p.addView(item)
        }
        p.addView(dottedDivider(), LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(6), dp(14), dp(6), dp(14)) })
        val ncUrl = prefs.getString("nc_url", null)
        val ncUser = prefs.getString("nc_user", "")!!
        val calBox = col()
        val accountRow = row().apply { setPadding(dp(16), dp(10), dp(12), dp(10)) }
        accountRow.addView(android.widget.ImageView(this@MainActivity).apply { setImageResource(R.drawable.ic_nextcloud_brand) }, LinearLayout.LayoutParams(dp(36), dp(36)).apply { rightMargin = dp(14) })
        val accountTexts = col()
        accountTexts.addView(txt(if (ncUrl == null) "Nextcloud" else "Nextcloud", 20f, true))
        accountTexts.addView(txt(if (ncUrl == null) "Tocca per collegare" else ncUser, 14f, false, muted))
        accountRow.addView(accountTexts, LinearLayout.LayoutParams(0, -2, 1f))
        val chevron = txt("⌃", 20f, false, muted)
        accountRow.addView(chevron)
        accountRow.setOnClickListener {
            if (ncUrl == null) { d.dismiss(); accountDialog() }
            else {
                val show = calBox.visibility != View.VISIBLE
                calBox.visibility = if (show) View.VISIBLE else View.GONE
                chevron.text = if (show) "⌃" else "⌄"
            }
        }
        p.addView(accountRow)
        val calNames = (calendars.map { it.name } + events.map { it.calendar }).distinct().filter { !it.contains("trash", true) }.sortedBy { when(it){"Appuntamenti"->0;"Compleanni"->1;else->2} }
        calNames.forEach { name ->
            val visible = name !in hiddenCals
            val color = calendars.firstOrNull { it.name == name }?.color ?: accent
            val item = row().apply { setPadding(dp(20), dp(12), dp(12), dp(12)) }
            val mark = txt("", 13f, true, Color.WHITE).apply { gravity = Gravity.CENTER }
            fun paintMark() {
                val on = name !in hiddenCals
                mark.text = if (on) "✓" else ""
                mark.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    if (on) setColor(color) else { setColor(Color.TRANSPARENT); setStroke(dp(2), muted) }
                }
            }
            paintMark()
            item.addView(mark, LinearLayout.LayoutParams(dp(22), dp(22)).apply { rightMargin = dp(14) })
            item.addView(txt(name, 18f), LinearLayout.LayoutParams(0, -2, 1f))
            item.setOnClickListener {
                if (name in hiddenCals) hiddenCals.remove(name) else hiddenCals.add(name)
                prefs.edit().putStringSet("hidden", hiddenCals).apply()
                paintMark()
            }
            calBox.addView(item)
        }
        p.addView(calBox)
        p.addView(dottedDivider(), LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(6), dp(14), dp(6), dp(10)) })
        val trashRow = row().apply { setPadding(dp(16), dp(13), dp(12), dp(13))
            setOnClickListener { d.dismiss(); Toast.makeText(this@MainActivity, "Cestino: in arrivo", Toast.LENGTH_SHORT).show() } }
        trashRow.addView(ImageView(this).apply { setImageResource(R.drawable.ic_menu_trash); setColorFilter(ink) }, LinearLayout.LayoutParams(dp(26), dp(26)).apply { rightMargin = dp(14) })
        trashRow.addView(txt("Cestino", 19f))
        p.addView(trashRow)
        val syncRow = row().apply { setPadding(dp(16), dp(13), dp(12), dp(13))
            setOnClickListener { d.dismiss(); syncNextcloud(true) } }
        syncRow.addView(txt("⟳", 22f), LinearLayout.LayoutParams(dp(40), -2))
        syncRow.addView(txt("Sincronizza adesso", 19f))
        p.addView(syncRow)
        val addCalPill = row().apply {
            background = shape(0xff5b4a68.toInt(), 28); setPadding(dp(20), dp(10), dp(20), dp(10))
            setOnClickListener { d.dismiss(); accountDialog() }
        }
        addCalPill.addView(txt("Aggiungi calendario", 17f, true, Color.WHITE), LinearLayout.LayoutParams(0, -2, 1f))
        addCalPill.addView(txt("+", 30f, false, Color.WHITE))
        p.addView(addCalPill, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(18), dp(18), dp(18), dp(8)) })
        var menuDownX = 0f
        p.setOnTouchListener { _, ev ->
            when (ev.action) {
                android.view.MotionEvent.ACTION_DOWN -> menuDownX = ev.x
                android.view.MotionEvent.ACTION_UP -> if (menuDownX - ev.x > dp(60)) d.dismiss()
            }; false
        }
        val scroll = ScrollView(this).apply { isFillViewport = true; if (viewMode == "year") setOnTouchListener { _, _ -> true } }
        scroll.addView(p, LinearLayout.LayoutParams(-1, -1))
        d.setOnDismissListener { render() }
        p.translationX = -(resources.displayMetrics.widthPixels * 0.86f)
        p.post { p.animate().translationX(0f).setDuration(240).start() }
        d.setContentView(scroll, LinearLayout.LayoutParams(-1, -1))
        d.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent); setWindowAnimations(0)
            setGravity(Gravity.LEFT or Gravity.TOP)
            setLayout((resources.displayMetrics.widthPixels * 0.86f).toInt(), android.view.WindowManager.LayoutParams.MATCH_PARENT)
        }
        d.show()
    }

    private fun accountDialog() {
        val d = Dialog(this)
        val body = col().apply {
            background = shape(card, 28); setPadding(dp(22), dp(22), dp(22), dp(18))
        }
        body.addView(txt("Aggiungi calendario", 22f, true))
        body.addView(txt("Collega il tuo Nextcloud", 14f, false, muted).apply { setPadding(0, dp(4), 0, dp(14)) })
        fun field(hint: String, value: String = "") = EditText(this).apply {
            this.hint = hint; setText(value); setSingleLine(true); textSize = 16f
            setTextColor(ink); setHintTextColor(muted); background = shape(if (dark) 0xff2a2a2e.toInt() else 0xffececf1.toInt(), 16)
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        val urlIn = field("https://cloud.esempio.it", prefs.getString("nc_url", "")!!)
        val userIn = field("Nome utente", prefs.getString("nc_user", "")!!)
        val passIn = field("Password app Nextcloud").apply {
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val eye = txt("👁", 20f).apply {
            gravity = Gravity.CENTER; setPadding(dp(10), dp(10), dp(10), dp(10))
            setOnClickListener {
                val hidden = passIn.inputType and android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD != 0
                passIn.inputType = android.text.InputType.TYPE_CLASS_TEXT or
                    if (hidden) android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD else android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
                passIn.setSelection(passIn.text.length)
            }
        }
        val passRow = row(); passRow.addView(passIn, LinearLayout.LayoutParams(0, -2, 1f)); passRow.addView(eye)
        listOf(urlIn, userIn).forEach { body.addView(it, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) }) }
        body.addView(passRow)
        body.addView(txt("Usa una password app revocabile dalle impostazioni Nextcloud.", 13f, false, muted)
            .apply { setPadding(0, dp(10), 0, dp(16)) })
        val buttons = row()
        buttons.addView(txt("Annulla", 15f, true, muted).apply {
            gravity = Gravity.CENTER; setSingleLine(true); setPadding(dp(8), dp(14), dp(8), dp(14)); setOnClickListener { d.dismiss() }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        if (prefs.getString("nc_url", null) != null) buttons.addView(txt("Scollega", 15f, true, red).apply {
            gravity = Gravity.CENTER; setSingleLine(true); setPadding(dp(8), dp(14), dp(8), dp(14))
            setOnClickListener {
                prefs.edit().remove("nc_url").remove("nc_user").remove("nc_pass").apply()
                events.removeAll { it.href.isNotEmpty() }; calendars.clear(); d.dismiss(); render()
                Toast.makeText(this@MainActivity, "Account scollegato", Toast.LENGTH_SHORT).show()
            }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        buttons.addView(txt("Collega", 15f, true, Color.WHITE).apply {
            gravity = Gravity.CENTER; setSingleLine(true); background = shape(0xff0aa06e.toInt(), 24); setPadding(dp(12), dp(14), dp(12), dp(14))
            setOnClickListener {
                var url = urlIn.text.toString().trim().trimEnd('/')
                if (url.isNotBlank() && !url.startsWith("http")) url = "https://$url"
                if (!url.startsWith("https://")) {
                    Toast.makeText(this@MainActivity, "Serve un indirizzo HTTPS", Toast.LENGTH_LONG).show(); return@setOnClickListener
                }
                prefs.edit().putString("nc_url", url).putString("nc_user", userIn.text.toString().trim())
                    .putString("nc_pass", passIn.text.toString().trim().replace(" ", "")).apply()
                d.dismiss(); syncNextcloud(true)
            }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        body.addView(buttons)
        d.setContentView(body)
        d.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            setLayout((resources.displayMetrics.widthPixels * 0.92f).toInt(), android.view.WindowManager.LayoutParams.WRAP_CONTENT)
        }
        d.show()
    }

    // ---------- editor ----------
    private fun editor(existing: CalEvent?, date: LocalDate, hour: Int = 8) {
        val e = existing?.copy() ?: CalEvent(
            start = msOf(date, LocalTime.of(hour.coerceIn(0, 22), 0)),
            end = msOf(date, LocalTime.of((hour + 1).coerceIn(1, 23), 0)))
        val d = Dialog(this)
        val scroll = ScrollView(this)
        val body = col().apply { setPadding(dp(14), dp(18), dp(14), dp(110)) }
        scroll.addView(body)
        val root = FrameLayout(this).apply { setBackgroundColor(bg) }
        root.addView(scroll, FrameLayout.LayoutParams(-1, -1))

        fun rebuild() {
            body.removeAllViews()
            // toggle Evento / Promemoria
            val toggle = row().apply {
                background = shape(if (dark) 0xff4a3f35.toInt() else 0xffe8e0d5.toInt(), 30)
                setPadding(dp(3), dp(3), dp(3), dp(3))
            }
            listOf(false to "Evento", true to "Promemoria").forEach { (rem, label) ->
                toggle.addView(txt(label, 17f, e.isReminder == rem,
                    if (e.isReminder == rem) Color.WHITE else muted).apply {
                    gravity = Gravity.CENTER; setPadding(0, dp(11), 0, dp(11))
                    if (e.isReminder == rem) background = shape(accent, 27)
                    setOnClickListener { e.isReminder = rem; rebuild() }
                }, LinearLayout.LayoutParams(0, -2, 1f))
            }
            body.addView(toggle, LinearLayout.LayoutParams(-1, -2).apply {
                setMargins(dp(40), 0, dp(40), dp(16)) })

            val cardBox = col().apply {
                background = shape(if (dark) 0xff211a14.toInt() else 0xffffffff.toInt(), 26)
                setPadding(dp(20), dp(10), dp(20), dp(10))
            }
            val titleIn = EditText(this).apply {
                hint = "Titolo"; setText(e.title); textSize = 22f; background = null
                setTextColor(ink); setHintTextColor(muted)
            }
            cardBox.addView(titleIn)
            fun fieldRow(icon: Int, label: String, color: Int = ink, click: () -> Unit) {
                cardBox.addView(divider(), LinearLayout.LayoutParams(-1, dp(1)))
                val r = row().apply { setPadding(0, dp(16), 0, dp(16)); setOnClickListener { click() } }
                r.addView(android.widget.ImageView(this@MainActivity).apply { setImageResource(icon); setColorFilter(muted); setPadding(dp(4),dp(4),dp(12),dp(4)) }, LinearLayout.LayoutParams(dp(40), dp(32)))
                r.addView(txt(label, 18f, false, color), LinearLayout.LayoutParams(0, -2, 1f))
                cardBox.addView(r)
            }
            fun pickDateTime(isStart: Boolean) {
                val cur = if (isStart) e.start else e.end
                val cd = dateOf(cur); val ct = timeOf(cur)
                DatePickerDialog(this, { _, y, m, day ->
                    TimePickerDialog(this, { _, hh, mm ->
                        val v = msOf(LocalDate.of(y, m + 1, day), LocalTime.of(hh, mm))
                        if (isStart) { val dur = e.end - e.start; e.start = v; if (e.end <= v) e.end = v + dur }
                        else e.end = maxOf(v, e.start + 60000)
                        e.title = titleIn.text.toString(); rebuild()
                    }, ct.hour, ct.minute, true).show()
                }, cd.year, cd.monthValue - 1, cd.dayOfMonth).show()
            }
            if (!e.isReminder) {
                cardBox.addView(divider(), LinearLayout.LayoutParams(-1, dp(1)))
                val r = row().apply { setPadding(0, dp(14), 0, dp(14)) }
                r.addView(android.widget.ImageView(this@MainActivity).apply { setImageResource(R.drawable.ic_time); setColorFilter(muted); setPadding(dp(4),dp(4),dp(12),dp(4)) }, LinearLayout.LayoutParams(dp(40), dp(32)))
                r.addView(txt("Tutto il giorno", 18f), LinearLayout.LayoutParams(0, -2, 1f))
                r.addView(Switch(this).apply {
                    isChecked = e.allDay
                    setOnCheckedChangeListener { _, v -> e.allDay = v; e.title = titleIn.text.toString(); rebuild() }
                })
                cardBox.addView(r)
            }
            fieldRow(R.drawable.ic_calendar, dayShort(dateOf(e.start)) + if (e.allDay) "" else "   " + fmtTime(e.start)) { pickDateTime(true) }
            if (!e.isReminder && !e.allDay)
                fieldRow(R.drawable.ic_arrow, dayShort(dateOf(e.end)) + "   " + fmtTime(e.end)) { pickDateTime(false) }
            if (!e.isReminder) {
                val locIn = EditText(this).apply {
                    hint = "Posizione"; setText(e.location); background = null
                    setTextColor(ink); setHintTextColor(muted); textSize = 18f
                }
                cardBox.addView(divider(), LinearLayout.LayoutParams(-1, dp(1)))
                val lr = row(); lr.addView(android.widget.ImageView(this@MainActivity).apply { setImageResource(R.drawable.ic_location); setColorFilter(muted); setPadding(dp(4),dp(4),dp(12),dp(4)) }, LinearLayout.LayoutParams(dp(40), dp(32)))
                lr.addView(locIn, LinearLayout.LayoutParams(0, -2, 1f)); cardBox.addView(lr)
                fieldRow(R.drawable.ic_calendar, e.calendar) {
                    val names = (listOf("Calendario") + calendars.map { it.name }).distinct()
                    AlertDialog.Builder(this).setTitle("Calendario")
                        .setItems(names.toTypedArray()) { _, i ->
                            e.calendar = names[i]
                            e.calendarUrl = calendars.firstOrNull { it.name == names[i] }?.url ?: ""
                            e.color = calendars.firstOrNull { it.name == names[i] }?.color ?: e.color
                            e.title = titleIn.text.toString(); e.location = locIn.text.toString(); rebuild()
                        }.show()
                }
                // salva posizione quando si ricostruisce
                locIn.setOnFocusChangeListener { _, has -> if (!has) e.location = locIn.text.toString() }
                body.tag = locIn
            }
            val reminderLabels = listOf(-1 to "Nessun preavviso", 0 to "All'ora dell'evento",
                10 to "10 minuti prima", 30 to "30 minuti prima", 60 to "1 ora prima", 1440 to "1 giorno prima")
            fieldRow(R.drawable.ic_sound, reminderLabels.firstOrNull { it.first == e.reminderMin }?.second ?: "Preavviso",
                if (e.reminderMin < 0) muted else ink) {
                AlertDialog.Builder(this).setTitle("Preavviso")
                    .setItems(reminderLabels.map { it.second }.toTypedArray()) { _, i ->
                        e.reminderMin = reminderLabels[i].first; e.title = titleIn.text.toString(); rebuild()
                    }.show()
            }
            val repeatLabels = listOf("none" to "Non ripetere", "daily" to "Ogni giorno",
                "weekly" to "Ogni settimana", "monthly" to "Ogni mese", "yearly" to "Ogni anno")
            fieldRow(R.drawable.ic_repeat, repeatLabels.firstOrNull { it.first == e.repeat }?.second ?: "Ripeti",
                if (e.repeat == "none") muted else ink) {
                AlertDialog.Builder(this).setTitle("Ripetizione")
                    .setItems(repeatLabels.map { it.second }.toTypedArray()) { _, i ->
                        e.repeat = repeatLabels[i].first; e.title = titleIn.text.toString(); rebuild()
                    }.show()
            }
            if (!e.isReminder) {
                val notesIn = EditText(this).apply {
                    hint = "Note"; setText(e.notes); background = null
                    setTextColor(ink); setHintTextColor(muted); textSize = 18f; minLines = 1
                }
                cardBox.addView(divider(), LinearLayout.LayoutParams(-1, dp(1)))
                val nr = row(); nr.addView(android.widget.ImageView(this@MainActivity).apply { setImageResource(R.drawable.ic_notes); setColorFilter(muted); setPadding(dp(4),dp(4),dp(12),dp(4)) }, LinearLayout.LayoutParams(dp(40), dp(32)))
                nr.addView(notesIn, LinearLayout.LayoutParams(0, -2, 1f)); cardBox.addView(nr)
                notesIn.setOnFocusChangeListener { _, has -> if (!has) e.notes = notesIn.text.toString() }
                root.tag = notesIn
            }
            body.addView(cardBox)
            if (existing != null) body.addView(txt("Elimina", 17f, true, red).apply {
                gravity = Gravity.CENTER; setPadding(0, dp(22), 0, dp(10))
                setOnClickListener {
                    AlertDialog.Builder(this@MainActivity).setTitle("Eliminare?")
                        .setMessage(e.title)
                        .setPositiveButton("Elimina") { _, _ -> deleteEvent(e); d.dismiss() }
                        .setNegativeButton("Annulla", null).show()
                }
            })
            // barra Annulla | Salva
            root.removeAllViews(); root.addView(scroll, FrameLayout.LayoutParams(-1, -1))
            val bar = row().apply {
                background = shape(if (dark) 0xf22e2e30.toInt() else 0xf2ffffff.toInt(), 36)
                elevation = dp(3).toFloat(); gravity = Gravity.CENTER
            }
            bar.addView(txt("Annulla", 18f, true).apply {
                gravity = Gravity.CENTER; setPadding(0, dp(16), 0, dp(16))
                setOnClickListener { d.dismiss() }
            }, LinearLayout.LayoutParams(0, -1, 1f))
            bar.addView(View(this).apply { setBackgroundColor(line) }, LinearLayout.LayoutParams(dp(1), dp(26)))
            bar.addView(txt("Salva", 18f, true, accent).apply {
                gravity = Gravity.CENTER; setPadding(0, dp(16), 0, dp(16))
                setOnClickListener {
                    e.title = titleIn.text.toString().trim()
                    (body.tag as? EditText)?.let { e.location = it.text.toString() }
                    (root.tag as? EditText)?.let { e.notes = it.text.toString() }
                    if (e.title.isBlank()) {
                        Toast.makeText(this@MainActivity, "Scrivi un titolo", Toast.LENGTH_SHORT).show()
                        return@setOnClickListener
                    }
                    if (e.allDay) {
                        val first = dateOf(e.start)
                        // The editor has no end date for all-day events: keep the length they had.
                        val days = if (existing?.allDay == true) allDayLength(existing)
                            else java.time.temporal.ChronoUnit.DAYS.between(first, dateOf(maxOf(e.start, e.end - 1))) + 1
                        e.start = msOf(first, LocalTime.MIDNIGHT)
                        e.end = msOf(first.plusDays(days), LocalTime.MIDNIGHT)
                    }
                    saveEvent(e, existing); d.dismiss()
                }
            }, LinearLayout.LayoutParams(0, -1, 1f))
            val w = (resources.displayMetrics.widthPixels * 0.66f).toInt()
            root.addView(bar, FrameLayout.LayoutParams(w, dp(62), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
                .apply { bottomMargin = dp(20) })
        }
        rebuild()
        d.setContentView(root)
        d.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent); setWindowAnimations(0)
            setLayout(-1, -1)
        }
        d.show()
    }

    private fun allDayLength(e: CalEvent): Long = Math.round((e.end - e.start) / 86400000.0).coerceAtLeast(1)

    /** [shown] is what the editor was opened on: for a series, a single occurrence of it. */
    private fun saveEvent(e: CalEvent, shown: CalEvent?) {
        val idx = events.indexOfFirst { it.id == e.id }
        val stored = events.getOrNull(idx)
        if (stored != null && shown != null && stored.repeat != "none" && e.repeat != "none") {
            // The change is for the whole series: move its first day by as much as this occurrence moved.
            val moved = java.time.temporal.ChronoUnit.DAYS.between(dateOf(shown.start), dateOf(e.start))
            val first = dateOf(stored.start).plusDays(moved)
            val length = e.end - e.start; val days = allDayLength(e)
            e.start = msOf(first, timeOf(e.start))
            e.end = if (e.allDay) msOf(first.plusDays(days), LocalTime.MIDNIGHT) else e.start + length
            e.lastDay = stored.lastDay?.plusDays(moved)
        }
        if (stored != null && stored.repeat != e.repeat) { e.rule = RepeatRule(); e.lastDay = null }
        if (stored != null && stored.href.isNotBlank()) { updateRemote(stored, e); return }
        if (idx >= 0) events[idx] = e else events.add(e)
        saveLocal(); scheduleReminder(e); render()
        if (e.calendarUrl.isNotBlank()) pushEvent(e)
        else Toast.makeText(this, "Salvato", Toast.LENGTH_SHORT).show()
    }

    /** Changes only the edited fields of the event on Nextcloud, starting from its current version there. */
    private fun updateRemote(old: CalEvent, e: CalEvent) {
        val movedCalendar = e.calendarUrl != old.calendarUrl
        e.calendar = old.calendar; e.calendarUrl = old.calendarUrl; e.color = old.color
        fun local(ms: Long) = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).toLocalDateTime()
        fun endOf(x: CalEvent) = if (x.allDay) dateOf(x.start).plusDays(allDayLength(x)).atStartOfDay() else local(x.end)
        val time = TimeEdit(local(old.start), endOf(old), old.allDay, local(e.start), endOf(e), e.allDay)
        val edit = IcsEdit(
            title = e.title.takeIf { it != old.title.trim() },
            location = e.location.takeIf { it != old.location }, notes = e.notes.takeIf { it != old.notes },
            reminderMin = e.reminderMin.takeIf { it != old.reminderMin }, repeat = e.repeat.takeIf { it != old.repeat },
            time = time.takeIf { it.oldStart != it.newStart || it.oldEnd != it.newEnd || it.oldAllDay != it.allDay })
        val notMoved = "Il calendario non è cambiato: sposta l'evento da Nextcloud"
        if (edit == IcsEdit()) {
            Toast.makeText(this, if (movedCalendar) notMoved else "Nessuna modifica", Toast.LENGTH_LONG).show(); return
        }
        fun replace(with: CalEvent) {
            val i = events.indexOfFirst { it.id == old.id }
            if (i >= 0) events[i] = with
            render()
        }
        replace(e)
        val target = absolute(old.href)
        Thread {
            val result = runCatching {
                // identity: a compressed answer can carry a different ETag.
                val get = Request.Builder().url(target).header("Authorization", authHeader())
                    .header("Accept-Encoding", "identity").build()
                val (ics, etag) = httpClient.newCall(get).execute().use { r ->
                    if (!r.isSuccessful) throw Exception(if (r.code == 404) "l'evento non esiste più su Nextcloud" else "Nextcloud ha risposto ${r.code}")
                    (r.body?.string() ?: "") to r.header("ETag")
                }
                val updated = patchIcs(ics, edit, ZoneId.systemDefault(), Instant.now())
                val put = Request.Builder().url(target).header("Authorization", authHeader())
                    .put(updated.toRequestBody("text/calendar; charset=utf-8".toMediaType()))
                if (etag != null && !etag.startsWith("W/")) put.header("If-Match", etag)
                val code = httpClient.newCall(put.build()).execute().use { it.code }
                if (code == 412) throw Exception("è stato modificato altrove, riprova")
                if (code !in 200..299) throw Exception("Nextcloud ha risposto $code")
                parseIcs(updated, CalInfo(old.calendar, old.calendarUrl, old.color), old.href) ?: e
            }
            runOnUiThread {
                val saved = result.getOrNull()
                if (saved != null) {
                    replace(saved); scheduleReminder(saved)
                    Toast.makeText(this, if (movedCalendar) "Salvato. $notMoved" else "Salvato su Nextcloud",
                        if (movedCalendar) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()
                } else {
                    replace(old)
                    val ex = result.exceptionOrNull()
                    val why = if (ex is java.io.IOException) "Nextcloud non raggiungibile" else ex?.message
                    Toast.makeText(this, "Modifica non salvata: $why", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }
    private fun deleteEvent(e: CalEvent) {
        // e can be a single occurrence: keep the stored event, to restore it if Nextcloud refuses.
        val removed = events.filter { it.id == e.id }
        events.removeAll { it.id == e.id }; saveLocal(); render()
        if (e.href.isBlank()) { Toast.makeText(this, "Eliminato", Toast.LENGTH_SHORT).show(); return }
        val target = absolute(e.href)
        deletedHrefs.add(target)
        Thread {
            val result = runCatching { http("DELETE", target, null).first }
            val code = result.getOrNull()
            // 404 and 410: it was already gone from the server.
            val done = code != null && (code in 200..299 || code == 404 || code == 410)
            runOnUiThread {
                if (done) Toast.makeText(this, "Eliminato", Toast.LENGTH_SHORT).show()
                else {
                    deletedHrefs.remove(target)
                    if (events.none { it.id == e.id }) events.addAll(removed)
                    saveLocal(); render()
                    val why = if (code != null) "Nextcloud ha risposto $code" else "Nextcloud non raggiungibile"
                    Toast.makeText(this, "Evento non eliminato: $why", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    // ---------- Nextcloud CalDAV ----------
    private fun authHeader(): String {
        val u = prefs.getString("nc_user", "")!!; val p = prefs.getString("nc_pass", "")!!
        return "Basic " + android.util.Base64.encodeToString("$u:$p".toByteArray(), android.util.Base64.NO_WRAP)
    }
    private fun absolute(href: String): String {
        if (href.startsWith("http")) return href
        val base = prefs.getString("nc_url", "")!!
        val origin = URL(base).let { it.protocol + "://" + it.host + if (it.port > 0) ":" + it.port else "" }
        return origin + if (href.startsWith("/")) href else "/$href"
    }
    private val httpClient by lazy { OkHttpClient.Builder()
        .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(60, java.util.concurrent.TimeUnit.SECONDS).build() }
    private fun http(method: String, url: String, body: String?, depth: String? = null): Pair<Int, String> {
        val rb = Request.Builder().url(url)
            .header("Authorization", authHeader())
            .header("Content-Type", "application/xml; charset=utf-8")
        if (depth != null) rb.header("Depth", depth)
        rb.method(method, body?.toRequestBody("application/xml; charset=utf-8".toMediaType()))
        httpClient.newCall(rb.build()).execute().use { r ->
            return r.code to (r.body?.string() ?: "")
        }
    }

    private fun syncNextcloud(announce: Boolean) {
        val base = prefs.getString("nc_url", null) ?: return
        val user = prefs.getString("nc_user", "")!!
        if (announce) Toast.makeText(this, "Sincronizzazione…", Toast.LENGTH_SHORT).show()
        Thread {
            try {
                val calHome = "$base/remote.php/dav/calendars/" + java.net.URLEncoder.encode(user, "UTF-8").replace("+", "%20") + "/"
                val propfind = """<?xml version="1.0"?><d:propfind xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav" xmlns:cs="http://calendarserver.org/ns/" xmlns:ic="http://apple.com/ns/ical/"><d:prop><d:displayname/><d:resourcetype/><ic:calendar-color/><c:supported-calendar-component-set/></d:prop></d:propfind>"""
                val (code, xml) = http("PROPFIND", calHome, propfind, "1")
                if (code !in 200..299) throw Exception("Nextcloud ha risposto $code")
                val found = mutableListOf<CalInfo>()
                val responses = Regex("<d:response>(.*?)</d:response>", RegexOption.DOT_MATCHES_ALL).findAll(xml)
                val palette = listOf(0xff3b82f6.toInt(), 0xff22c55e.toInt(), 0xfff59e0b.toInt(),
                    0xffec4899.toInt(), 0xff8b5cf6.toInt(), 0xff06b6d4.toInt())
                for (r in responses) {
                    val block = r.groupValues[1]
                    if (!block.contains("calendar") || block.contains("schedule-inbox") || block.contains("schedule-outbox")) continue
                    val href = Regex("<d:href>(.*?)</d:href>").find(block)?.groupValues?.get(1)?.trim() ?: continue
                    if (href.trimEnd('/').endsWith(user)) continue
                    val name = Regex("<d:displayname>(.*?)</d:displayname>").find(block)?.groupValues?.get(1)?.trim()
                        ?.ifBlank { null } ?: href.trimEnd('/').substringAfterLast('/')
                    val colorHex = Regex("calendar-color[^>]*>(#[0-9a-fA-F]{6})").find(block)?.groupValues?.get(1)
                    val color = colorHex?.let { runCatching { Color.parseColor(it) }.getOrNull() }
                        ?: palette[found.size % palette.size]
                    val rawName = unescapeXml(name)
                    if (rawName.contains("trash", true) || href.contains("trashbin", true)) continue
                    val displayName = when {
                        rawName.equals("Personale", true) || rawName.equals("Personal", true) -> "Appuntamenti"
                        rawName.contains("nascita", true) || rawName.contains("birthday", true) || rawName.contains("birthdays", true) -> "Compleanni"
                        else -> rawName
                    }
                    found.add(CalInfo(displayName, absolute(href), color))
                }
                if (found.isEmpty()) throw Exception("Nessun calendario trovato su Nextcloud")
                val report = """<?xml version="1.0"?><c:calendar-query xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav"><d:prop><d:getetag/><c:calendar-data/></d:prop><c:filter><c:comp-filter name="VCALENDAR"><c:comp-filter name="VEVENT"/></c:comp-filter></c:filter></c:calendar-query>"""
                val remote = mutableListOf<CalEvent>()
                val failed = mutableListOf<CalInfo>()
                for (cal in found) {
                    val (rc, rxml) = http("REPORT", cal.url, report, "1")
                    if (rc !in 200..299) { failed.add(cal); continue }
                    for (r in Regex("<d:response>(.*?)</d:response>", RegexOption.DOT_MATCHES_ALL).findAll(rxml)) {
                        val block = r.groupValues[1]
                        val href = Regex("<d:href>(.*?)</d:href>").find(block)?.groupValues?.get(1)?.trim() ?: continue
                        val data = Regex("calendar-data[^>]*>(.*?)</c:calendar-data>", RegexOption.DOT_MATCHES_ALL)
                            .find(block)?.groupValues?.get(1) ?: continue
                        parseIcs(unescapeXml(data), cal, href)?.let { remote.add(it) }
                    }
                }
                runOnUiThread {
                    calendars = found
                    // A calendar that could not be read keeps the events it already had.
                    val failedUrls = failed.map { it.url }
                    events.removeAll { it.href.isNotEmpty() && it.calendarUrl !in failedUrls }
                    val current = remote.filter { absolute(it.href) !in deletedHrefs }
                    events.addAll(current)
                    // Android allows 500 alarms per app: only set those of the coming months.
                    val alarmLimit = msOf(LocalDate.now().plusMonths(4), LocalTime.MIDNIGHT)
                    current.filter { it.start < alarmLimit }.forEach { scheduleReminder(it) }
                    render()
                    if (failed.isNotEmpty()) Toast.makeText(this,
                        "Calendari non aggiornati: ${failed.joinToString { it.name }}", Toast.LENGTH_LONG).show()
                    else if (announce) Toast.makeText(this,
                        "Sincronizzato: ${found.size} calendari, ${current.size} eventi", Toast.LENGTH_LONG).show()
                }
            } catch (ex: Exception) {
                runOnUiThread {
                    Toast.makeText(this, "Sincronizzazione non riuscita: ${ex.message}", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun unescapeXml(s: String) = s.replace("&lt;", "<").replace("&gt;", ">")
        .replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&")

    private fun parseIcs(ics: String, cal: CalInfo, href: String): CalEvent? {
        val lines = unfoldIcs(ics)
        val vevent = mainVEvent(lines) ?: return null
        fun field(name: String): String? = vevent.own.firstOrNull {
            it.uppercase().startsWith("$name:") || it.uppercase().startsWith("$name;")
        }?.substringAfter(":")?.trim()
        fun parseDate(v: String?): Pair<Long, Boolean>? {
            if (v.isNullOrBlank()) return null
            val clean = v.trim()
            return try {
                when {
                    clean.matches(Regex("\\d{8}")) -> {
                        val d = LocalDate.parse(clean, DateTimeFormatter.BASIC_ISO_DATE)
                        msOf(d, LocalTime.MIDNIGHT) to true
                    }
                    clean.endsWith("Z") -> {
                        val dt = LocalDateTime.parse(clean.dropLast(1),
                            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss"))
                        dt.toInstant(ZoneOffset.UTC).toEpochMilli() to false
                    }
                    else -> {
                        val dt = LocalDateTime.parse(clean.take(15),
                            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss"))
                        dt.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli() to false
                    }
                }
            } catch (e: Exception) { null }
        }
        val start = parseDate(field("DTSTART")) ?: return null
        val end = parseDate(field("DTEND"))?.first ?: (start.first + if (start.second) 86400000L else 3600000L)
        val rrule = field("RRULE") ?: ""
        val repeat = when {
            rrule.contains("FREQ=DAILY") -> "daily"; rrule.contains("FREQ=WEEKLY") -> "weekly"
            rrule.contains("FREQ=MONTHLY") -> "monthly"; rrule.contains("FREQ=YEARLY") -> "yearly"
            else -> "none"
        }
        val alarm = vevent.nested.joinToString("\n").let {
            Regex("TRIGGER[^:\\n]*:(-?P[^\\n]*)").find(it)?.groupValues?.get(1)
        }
        val reminder = when {
            alarm == null -> -1
            alarm.contains("PT0M") || alarm == "-PT0S" -> 0
            else -> Regex("(\\d+)M").find(alarm)?.groupValues?.get(1)?.toIntOrNull()
                ?: Regex("(\\d+)H").find(alarm)?.groupValues?.get(1)?.toIntOrNull()?.times(60)
                ?: Regex("(\\d+)D").find(alarm)?.groupValues?.get(1)?.toIntOrNull()?.times(1440) ?: 10
        }
        return CalEvent(
            id = field("UID") ?: href,
            title = unescapeIcs(field("SUMMARY") ?: "(senza titolo)"),
            start = start.first, end = end, allDay = start.second,
            location = unescapeIcs(field("LOCATION") ?: ""),
            notes = unescapeIcs(field("DESCRIPTION") ?: ""),
            calendar = cal.name, calendarUrl = cal.url, reminderMin = reminder,
            repeat = repeat, isReminder = false, href = href, color = cal.color,
            rule = parseRule(rrule), lastDay = ruleLastDay(rrule, repeat,
                dateOf(start.first).atTime(timeOf(start.first)), start.second, ZoneId.systemDefault()))
    }

    private fun pushEvent(e: CalEvent) {
        Thread {
            try {
                val uid = if (e.id.contains("@")) e.id else e.id + "@calendar-next"
                val fmtUtc = SimpleDateFormat("yyyyMMdd'T'HHmmss'Z'", Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("UTC") }
                val fmtDay = SimpleDateFormat("yyyyMMdd", Locale.US)
                fun esc(s: String) = s.replace("\\", "\\\\").replace(",", "\\,")
                    .replace(";", "\\;").replace("\n", "\\n")
                val ics = buildString {
                    append("BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//calendar-next//IT\r\nBEGIN:VEVENT\r\n")
                    append("UID:$uid\r\n")
                    append("DTSTAMP:${fmtUtc.format(Date())}\r\n")
                    if (e.allDay) {
                        append("DTSTART;VALUE=DATE:${fmtDay.format(Date(e.start))}\r\n")
                        append("DTEND;VALUE=DATE:${fmtDay.format(Date(e.end))}\r\n")
                    } else {
                        append("DTSTART:${fmtUtc.format(Date(e.start))}\r\n")
                        append("DTEND:${fmtUtc.format(Date(e.end))}\r\n")
                    }
                    append("SUMMARY:${esc(e.title)}\r\n")
                    if (e.location.isNotBlank()) append("LOCATION:${esc(e.location)}\r\n")
                    if (e.notes.isNotBlank()) append("DESCRIPTION:${esc(e.notes)}\r\n")
                    if (e.repeat != "none") append("RRULE:FREQ=${e.repeat.uppercase()}\r\n")
                    if (e.reminderMin >= 0) {
                        append("BEGIN:VALARM\r\nACTION:DISPLAY\r\nDESCRIPTION:${esc(e.title)}\r\n")
                        append("TRIGGER:-PT${e.reminderMin}M\r\nEND:VALARM\r\n")
                    }
                    append("END:VEVENT\r\nEND:VCALENDAR\r\n")
                }
                val target = e.calendarUrl.trimEnd('/') + "/" + uid.substringBefore("@") + ".ics"
                val req = Request.Builder().url(target)
                    .header("Authorization", authHeader())
                    .put(ics.toRequestBody("text/calendar; charset=utf-8".toMediaType())).build()
                val code = httpClient.newCall(req).execute().use { it.code }
                runOnUiThread {
                    if (code in 200..299) {
                        e.href = target; e.id = uid; saveLocal()
                        Toast.makeText(this, "Salvato su Nextcloud", Toast.LENGTH_SHORT).show()
                    } else Toast.makeText(this, "Nextcloud ha risposto $code", Toast.LENGTH_LONG).show()
                }
            } catch (ex: Exception) {
                runOnUiThread {
                    Toast.makeText(this, "Salvataggio Nextcloud non riuscito: ${ex.message}",
                        Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }
}
