package uk.noammm.kav

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import kotlinx.coroutines.runBlocking
import uk.noammm.kav.data.KavLive
import uk.noammm.kav.data.KavPlan
import uk.noammm.kav.data.PlanRequest
import uk.noammm.kav.data.Transit
import uk.noammm.kav.data.plannerFor
import uk.noammm.kav.data.LastRide
import uk.noammm.kav.data.LineAlert
import uk.noammm.kav.data.Net
import uk.noammm.kav.data.Schedules
import uk.noammm.kav.data.shownName
import uk.noammm.kav.ui.Shown
import uk.noammm.kav.ui.T
import uk.noammm.kav.ui.clockFormat
import java.time.Instant
import java.time.ZoneId
import java.time.LocalDate
import java.util.Date

// The phone's alarm, a restart, an update or a new clock: the last-bus warnings brought up to date and the next wake
// set, off the main thread.
class LastBusReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val done = goAsync()
        Thread {
            try {
                if (intent.action == LastBus.ACT_QUIET) {
                    LastBus.quiet(ctx, intent.getLongExtra(LastBus.EXTRA_ID, 0), intent.getLongExtra(LastBus.EXTRA_UNTIL, 0))
                }
                LastBus.run(ctx.applicationContext)
            } finally {
                done.finish()
            }
        }.start()
    }
}

// Last bus warnings: on the days a rider chose, one warning their chosen time before the day's last departure of
// their lines at their stop, far enough ahead to still reach it. When Kav's server has a live time for that last
// bus the warning says so, and says when it only knows the timetable's. The wake is an inexact alarm, which a
// sleeping phone may hold back a few minutes. The time logic itself, which day a departure belongs to, when to
// fire and when to stay quiet, lives in data/LastRide on plain values, tested without a phone.
object LastBus {
    const val ACT_WAKE = "uk.noammm.kav.LAST_BUS"
    const val ACT_QUIET = "uk.noammm.kav.LAST_BUS_QUIET"
    const val EXTRA_ID = "alert"
    const val EXTRA_UNTIL = "until"
    // The stop a tapped warning opens on the Stations tab.
    const val EXTRA_STOP = "uk.noammm.kav.STOP"
    private const val CHANNEL = "last-bus"
    private const val TAG = "last-bus"
    // The warning stays until this long after the departure, for a phone the alarm reached late.
    private const val GRACE = 10 * 60L
    // A live time this close to the timetable's last departure is taken to be that bus.
    private const val LIVE_MATCH = 30 * 60L

    // After the alerts change, and when Kav opens (a force stop drops its alarms).
    fun reschedule(ctx: Context) {
        val app = ctx.applicationContext
        // Kav is open when this is asked (a restart or the alarm go straight to run): the moment to measure the walk.
        Thread { runCatching { measureWalks(app) }; run(app) }.start()
    }

    // Swiped away while it shows: quiet until the bus's time passes.
    fun quiet(ctx: Context, id: Long, until: Long) {
        if (System.currentTimeMillis() / 1000 < until) Prefs.quietAlert(ctx, id, until)
    }

    // Every scheduled departure at the alert's stop, as plain rows for the time logic. For trains to stations the
    // rider picked on the way, only those that stop at one.
    private fun rows(net: Net, a: LineAlert): List<LastRide.Row> {
        val out = ArrayList<LastRide.Row>()
        val picked = a.picked.mapTo(HashSet()) { it.name }
        for (s in net.code.indices) {
            if (net.code[s] != a.code) continue
            for (i in net.dStart[s] until net.dStart[s + 1]) {
                val st = net.dConn[i]
                if (picked.isNotEmpty() && !KavLive.reaches(net, st, "", picked)) continue
                val trip = net.tripOf(st)
                val route = net.tripRoute[trip]
                var days = 0
                for (d in 0..6) if (net.runsOn(trip, d)) days = days or (1 shl d)
                out.add(LastRide.Row(net.rShort[route], net.name[net.tripLast(trip)], days, net.stDep[st].toLong()))
            }
        }
        return out
    }

    // The day's last departure of the alert's lines (or train ends) at its stop, epoch seconds; null when none runs.
    private fun lastDeparture(rows: List<LastRide.Row>, a: LineAlert, day: LocalDate): Long? =
        LastRide.lastDeparture(rows, a.lines.toSet(), a.toward.map { it.name }.toSet(), day.dayOfWeek.value % 7, Schedules.base(day))

    @Synchronized fun run(ctx: Context) {
        T.lang = Prefs.lang(ctx)
        Shown.twelveHour = Prefs.twelveHour(ctx)
        val now = System.currentTimeMillis() / 1000
        val nm = NotificationManagerCompat.from(ctx)
        // With notifications off, nothing to wake for: Kav sets the alarm again when it's let post them.
        if (!nm.areNotificationsEnabled() || nm.getNotificationChannel(CHANNEL)?.importance == NotificationManagerCompat.IMPORTANCE_NONE) {
            schedule(ctx, null)
            return
        }
        val alerts = Prefs.lineAlerts(ctx).filter { it.lastRide }
        if (alerts.isEmpty()) {
            schedule(ctx, null)
            return
        }
        val net = Loaded.net ?: runBlocking { runCatching { loadNet(ctx) }.getOrNull() }
        if (net == null) {
            // The timetable could not be read: try again in an hour rather than dropping the warnings.
            schedule(ctx, now + 3600)
            return
        }
        val zone = ZoneId.of("Asia/Jerusalem")
        val today = Instant.ofEpochSecond(now).atZone(zone).toLocalDate()
        // Each alert's next last departure, today or the first day it runs on after it.
        // Its own id when it is the "leave now" one, so each is quieted on its own.
        class Due(val a: LineAlert, val at: Long, val leave: Boolean, val min: Int) { val id get() = if (leave) -a.id else a.id }
        // The phone's last known position, only for alerts that ask to be told when to leave; it stays on the phone.
        val here = if (alerts.any { it.leaveNow }) lastKnown(ctx) else null
        val walkSource = HashMap<Long, Int>()
        val dues = alerts.flatMap { a ->
            val rows = rows(net, a)
            // Yesterday's service day too: after midnight its last bus can still be ahead.
            val ats = (-1L..7L).mapNotNull { d ->
                val day = today.plusDays(d)
                if (a.days and (1 shl (day.dayOfWeek.value % 7)) == 0) null else lastDeparture(rows, a, day)
            }
            // A routed walk measured while Kav was open, while the phone is still near there; else the straight-line
            // estimate from its last known position; else the 10 minutes.
            val snap = if (a.leaveNow) Prefs.walkSnap(ctx, a.id)?.takeIf { now - it.at < SNAPSHOT_MAX_AGE } else null
            val moved = if (snap != null && here != null) metres(here.latitude, here.longitude, snap.lat, snap.lon) else null
            val routed = snap != null && LastRide.snapshotHolds(moved)
            walkSource[a.id] = if (routed) 2 else if (here != null) 1 else 0
            val leaveMin = when {
                !a.leaveNow -> 0
                routed -> snap!!.minutes
                else -> LastRide.leaveMinutes(here?.let { metresTo(net, a, it) })
            }
            val out = ArrayList<Due>()
            // A walk as long as the warning's lead would come at the same time or before it: then only "leave now".
            if (!a.leaveNow || leaveMin < a.warnMin) {
                LastRide.pick(ats, a.warnMin, Prefs.alertQuietUntil(ctx, a.id), now, GRACE)?.let { out.add(Due(a, it, false, a.warnMin)) }
            }
            if (a.leaveNow) {
                LastRide.pick(ats, leaveMin, Prefs.alertQuietUntil(ctx, -a.id), now, GRACE)?.let { out.add(Due(a, it, true, leaveMin)) }
            }
            out
        }
        // Which to fire and when to wake, from the tested time logic; the wake first, so a run the system cuts
        // short for taking too long has already set the next one.
        val plan = LastRide.plan(
            dues.map { LastRide.State(it.id, it.at, it.min, Prefs.alertQuietUntil(ctx, it.id)) }, now, GRACE,
        )
        schedule(ctx, plan.wakeAt?.let { LastRide.approach(it, now) })
        val due = dues.filter { it.id in plan.fire }
        // Deleted, finished or swiped away.
        runCatching { ctx.getSystemService(android.app.NotificationManager::class.java).activeNotifications }.getOrNull().orEmpty()
            .filter { it.tag == TAG && due.none { d -> notificationId(d.a, d.leave) == it.id } }
            .forEach { nm.cancel(TAG, it.id) }
        for (d in due) {
            // Fired: quiet until its bus's time passes, so a rerun, a boot or an update today does not warn twice.
            Prefs.quietAlert(ctx, d.id, d.at + GRACE)
            post(ctx, net, d.a, d.at, now, d.leave, d.min, walkSource[d.a.id] ?: 0)
        }
    }

    private const val SNAPSHOT_MAX_AGE = 7 * 86400L

    // Kav is open, so its position is at hand: the walk from here to each "leave now" alert's stop, routed by the trip
    // planner, kept on the phone for the alert to use later. The position goes to the planner now, as when planning a
    // trip, and only when there is no routed walk yet, the phone moved more than SNAPSHOT_METRES from where it was
    // measured, or it is a week old. Nothing is asked when no planner answers or there is no position.
    private fun measureWalks(ctx: Context) {
        val alerts = Prefs.lineAlerts(ctx).filter { it.lastRide && it.leaveNow }
        if (alerts.isEmpty() || !hasLocationPermission(ctx)) return
        val net = Loaded.net ?: runBlocking { runCatching { loadNet(ctx) }.getOrNull() } ?: return
        val planner = KavPlan.planner() ?: return
        var fix: Pair<Double, Double>? = null
        val got = java.util.concurrent.CountDownLatch(1)
        requestLocationOnce(ctx, onFail = { got.countDown() }) { fix = it; got.countDown() }
        got.await(20, java.util.concurrent.TimeUnit.SECONDS)
        val here = fix ?: return
        val now = System.currentTimeMillis() / 1000
        for (a in alerts) {
            val old = Prefs.walkSnap(ctx, a.id)
            if (old != null && now - old.at < SNAPSHOT_MAX_AGE && LastRide.snapshotHolds(metres(here.first, here.second, old.lat, old.lon))) continue
            val s = net.code.indices.firstOrNull { net.code[it] == a.code } ?: continue
            val secs = runCatching {
                plannerFor(planner).plan(PlanRequest(here, net.lat[s].toDouble() to net.lon[s].toDouble(), 0L, Transit.TIME_DEPARTURE, emptyList(), false, settings = KavPlan.settings))
                    .plan.itineraries.firstOrNull { it.legs.isNotEmpty() && it.legs.all { l -> l.kind == Transit.LegKind.WALK } }
                    ?.legs?.sumOf { (it.arr - it.dep).coerceAtLeast(0) }
            }.getOrNull() ?: continue
            if (secs > 0) Prefs.setWalkSnap(ctx, a.id, Prefs.WalkSnap(LastRide.routedMinutes(secs), here.first, here.second, now))
        }
    }

    private fun metres(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val out = FloatArray(1)
        android.location.Location.distanceBetween(lat1, lon1, lat2, lon2, out)
        return out[0].toDouble()
    }

    private fun notificationId(a: LineAlert, leave: Boolean = false) = (if (leave) -a.id else a.id).hashCode()

    // The phone's last known position, if Kav may use one. Nothing is asked of a server with it.
    private fun lastKnown(ctx: Context): android.location.Location? {
        if (!hasLocationPermission(ctx)) return null
        return try {
            val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as android.location.LocationManager
            (locationProviders(lm) + android.location.LocationManager.PASSIVE_PROVIDER)
                .mapNotNull { runCatching { lm.getLastKnownLocation(it) }.getOrNull() }
                .maxByOrNull { it.elapsedRealtimeNanos }
        } catch (_: SecurityException) { null }
    }

    // Straight-line metres from the phone's position to the alert's stop; null when the stop is not in the timetable.
    private fun metresTo(net: Net, a: LineAlert, here: android.location.Location): Double? {
        val s = net.code.indices.firstOrNull { net.code[it] == a.code } ?: return null
        val out = FloatArray(1)
        android.location.Location.distanceBetween(here.latitude, here.longitude, net.lat[s].toDouble(), net.lon[s].toDouble(), out)
        return out[0].toDouble()
    }

    private fun post(ctx: Context, net: Net, a: LineAlert, at: Long, now: Long, leave: Boolean = false, leaveMin: Int = 0, source: Int = 0) {
        val nm = NotificationManagerCompat.from(ctx)
        if (!nm.areNotificationsEnabled()) return
        nm.createNotificationChannel(
            NotificationChannelCompat.Builder(CHANNEL, NotificationManagerCompat.IMPORTANCE_HIGH)
                .setName(T("Last bus warnings", "אזהרות אוטובוס אחרון"))
                .setDescription(T(
                    "A warning before the day's last ride of the lines you chose, on the days you chose",
                    "אזהרה לפני הנסיעה האחרונה של היום בקווים שבחרתם, בימים שבחרתם",
                ))
                .build(),
        )
        val clock = clockFormat()
        // Live when the server knows this bus, marked as live; the timetable's time otherwise, marked as such.
        val live = runCatching {
            Prefs.loadSources(ctx)
            val board = KavLive.stops(listOf(a.code))
            val arrivals = board.due.filter { it.stop == a.code && it.expected > 0 }
                .filter { a.picked.isEmpty() || LineAlerts.forTrain(net, a, it, board.lines[it.route], now) }.map { d ->
                LastRide.Live(d.number, board.lines[d.route]?.to ?: "", d.expected)
            }
            LastRide.liveLast(arrivals, a.lines.toSet(), a.toward.map { it.name }.toSet(), at, LIVE_MATCH)
        }.getOrNull()
        val time = clock.format(Date(at * 1000))
        val text = if (leave) {
            val bus = clock.format(Date((live ?: at) * 1000))
            if (source == 2) T(
                "Leave now to catch the last one at $bus. The walk is about ${leaveMin - 1} min, by the route Kav measured when you last had it open.",
                "צאו עכשיו כדי להספיק את האחרון ב-$bus. ההליכה כ-${leaveMin - 1} דקות, לפי המסלול שקאב מדדה כשפתחתם אותה לאחרונה.",
            ) else if (source == 1) T(
                "Leave now to catch the last one at $bus. The walk is about ${leaveMin - 1} min, estimated on your phone from its last position.",
                "צאו עכשיו כדי להספיק את האחרון ב-$bus. ההליכה כ-${leaveMin - 1} דקות, הערכה במכשיר לפי המיקום האחרון שלו.",
            ) else T(
                "Leave now to catch the last one at $bus. Kav has no position for you, so this is $leaveMin minutes before it.",
                "צאו עכשיו כדי להספיק את האחרון ב-$bus. לקאב אין מיקום שלכם, לכן זה $leaveMin דקות לפניו.",
            )
        } else if (live != null) T(
            "Live: the last one is expected at ${clock.format(Date(live * 1000))} (timetable: $time)",
            "זמן אמת: האחרון צפוי ב-${clock.format(Date(live * 1000))} (לוח הזמנים: $time)",
        ) else T(
            "By the timetable the last one leaves at $time. No live time for it.",
            "לפי לוח הזמנים האחרון יוצא ב-$time. אין זמן אמת עבורו.",
        )
        val lines = if (a.toward.isNotEmpty()) T("Trains to ", "רכבות אל ") + a.stations.joinToString(", ") { shownName(it.name) }
            else a.lines.joinToString(", ")
        val open = PendingIntent.getActivity(
            ctx, notificationId(a, leave),
            Intent(ctx, MainActivity::class.java).putExtra(EXTRA_STOP, a.stop).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val swiped = PendingIntent.getBroadcast(
            ctx, notificationId(a, leave),
            Intent(ctx, LastBusReceiver::class.java).setAction(ACT_QUIET).putExtra(EXTRA_ID, if (leave) -a.id else a.id).putExtra(EXTRA_UNTIL, at + GRACE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val n = NotificationCompat.Builder(ctx, CHANNEL)
            .setSmallIcon(R.drawable.ic_trip_notice)
            .setContentTitle(
                if (leave) T("Time to leave: $lines at ${a.name}", "הגיע הזמן לצאת: $lines ב${a.name}")
                else T("Last ride: $lines at ${a.name}", "נסיעה אחרונה: $lines ב${a.name}"),
            )
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setColor(Prefs.accent(ctx))
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            // Gone once the bus's time has passed even if the phone holds the next wake back.
            .setTimeoutAfter((at + GRACE - now).coerceAtLeast(1) * 1000)
            .setContentIntent(open)
            .setDeleteIntent(swiped)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .build()
        try { nm.notify(TAG, notificationId(a, leave), n) } catch (_: SecurityException) {}
    }

    private fun schedule(ctx: Context, at: Long?) {
        val am = ctx.getSystemService(AlarmManager::class.java) ?: return
        val pi = PendingIntent.getBroadcast(
            ctx, 0, Intent(ctx, LastBusReceiver::class.java).setAction(ACT_WAKE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        if (at == null) am.cancel(pi) else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at * 1000, pi)
    }
}
