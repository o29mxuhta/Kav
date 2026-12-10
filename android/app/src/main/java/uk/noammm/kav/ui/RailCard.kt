package uk.noammm.kav.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.spring
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.DirectionsWalk
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uk.noammm.kav.data.IsraelRail
import uk.noammm.kav.data.KavLive
import uk.noammm.kav.data.Transit
import uk.noammm.kav.data.Net
import uk.noammm.kav.data.PlanSettings
import uk.noammm.kav.data.RailTrip
import java.util.Date

// The stations a route's trains take, as the railway numbers them: from the first train's to the last one's. And the
// search they're for: way and asked, its Transit.TIME_* and time (0 for now); before, how long the route takes from
// setting out to the first train's station; after, from the last train to the end; board, the time at the stop the
// rider leaves before a train.
internal class RailPair(
    val from: Int, val to: Int, val fromName: String, val toName: String, val at: Long,
    val way: Int = Transit.TIME_DEPARTURE, val asked: Long = 0, val before: Long = 0, val after: Long = 0, val board: Long = 0,
)

// For the first route of the list itself that takes the train, the stations Israel Railways can be asked about. A train
// in the other sections, such as the bike taken along that most plans add, isn't a route the list suggests.
internal fun railPair(
    trips: List<Transit.Itinerary>, r: Transit.Resolved, way: Int = Transit.TIME_DEPARTURE, asked: Long = 0,
    spare: PlanSettings.Spare = PlanSettings.Spare.USUAL,
): RailPair? {
    for (t in trips) {
        if (t.sectionId >= 0 && t.sectionId != Transit.SECTION_MAIN) continue
        val trains = t.rides.filter(r::isTrain)
        if (trains.isEmpty()) continue
        val first = trains.first(); val last = trains.last()
        val from = r.stop(first.fromStop)?.ministryCode()?.let(IsraelRail::stationOf) ?: continue
        val to = r.stop(last.toStop)?.ministryCode()?.let(IsraelRail::stationOf) ?: continue
        if (from == to) continue
        // At the station once the way to it is done, not counting the wait on the platform.
        val there = t.legs.subList(0, t.legs.indexOf(first)).lastOrNull { it.kind != Transit.LegKind.WAIT }?.arr ?: first.dep
        return RailPair(
            from, to, r.stopName(first.fromStop).orEmpty(), r.stopName(last.toStop).orEmpty(), first.dep,
            way, asked, (there - t.dep).coerceAtLeast(0), (t.arr - last.arr).coerceAtLeast(0), RAIL_BOARD.getValue(spare),
        )
    }
    return null
}

// The time at the stop before a train, as Kav's server plans with it (server/live.py SPARE, the board slack), and the
// least time it leaves to change trains (TRAIN_CHANGE), whatever the setting, but where the railway boards the next train
// across the same platform island, its own change of two minutes (Tel Aviv HaHagana, Bat Yam to Lod).
private val RAIL_BOARD = mapOf(PlanSettings.Spare.TIGHT to 0L, PlanSettings.Spare.USUAL to 30L, PlanSettings.Spare.RELAXED to 90L)
private const val RAIL_CHANGE = 180L

// The railway's trains for the search, five at most, in the order they leave. Leaving at a time, the first that can
// still be caught from then: the way to the station and the time at the stop after it. Arriving by a time, the last
// that get there by then with the way on from the station; when none does, the first of the day, and fits is false.
// The last way tonight, from a little before the route's own train. A change Kav's planner wouldn't make is no train,
// unless it's across the platform.
internal class RailTrains(val trains: List<IsraelRail.Journey>, val fits: Boolean)

internal fun railTrains(pair: RailPair, journeys: List<IsraelRail.Journey>, now: Long): RailTrains {
    val asked = if (pair.asked > 0) pair.asked else now
    val made = journeys.filter { j -> j.trains.zipWithNext().all { (a, b) -> b.samePlatform || b.dep - a.arr >= RAIL_CHANGE } }
    return when (pair.way) {
        Transit.TIME_ARRIVAL -> {
            val inTime = made.filter { it.arr + pair.after <= asked }.takeLast(5)
            if (inTime.isNotEmpty()) RailTrains(inTime, true) else RailTrains(made.take(5), false)
        }
        Transit.TIME_LAST -> RailTrains(made.filter { it.dep >= pair.at - 600 }.take(5), true)
        else -> RailTrains(made.filter { it.dep >= asked + pair.before + pair.board }.take(5), true)
    }
}

private sealed class RailAnswer {
    object Asking : RailAnswer()
    object Failed : RailAnswer()
    class Found(val journeys: List<IsraelRail.Journey>) : RailAnswer()
}

// Israel Railways' own trains between those stations around the route's time. It opens on a tap, and only then asks the railway: it
// learns the two stations and the day. Once asked, closed, it names the next train.
@Composable
// onJourney: a train route tapped, to open like any other route.
internal fun RailCard(net: Net?, pair: RailPair, modifier: Modifier = Modifier, onJourney: ((IsraelRail.Journey) -> Unit)? = null) {
    val scope = rememberCoroutineScope()
    var answer by remember(pair.from, pair.to, pair.at) { mutableStateOf<RailAnswer?>(null) }
    var open by remember(pair.from, pair.to, pair.at) { mutableStateOf(false) }
    fun ask() {
        answer = RailAnswer.Asking
        scope.launch {
            answer = runCatching { withContext(Dispatchers.IO) { IsraelRail.search(pair.from, pair.to, pair.at * 1000) } }
                .fold({ RailAnswer.Found(it) }, { RailAnswer.Failed })
        }
    }
    val trains = (answer as? RailAnswer.Found)?.journeys?.let { railTrains(pair, it, System.currentTimeMillis() / 1000) }
    val soon = trains?.trains
    val clock = clockFormat()
    Column(modifier.fillMaxWidth().panel(K.rCard).animateContentSize(spring(dampingRatio = 1f, stiffness = 500f))) {
        Row(
            Modifier.fillMaxWidth()
                .clickable(role = Role.Button) {
                    open = !open
                    if (open && (answer == null || answer == RailAnswer.Failed)) ask()
                }
                .padding(K.gap4),
            // The mark and the chevron stay at the top while the words under the title change and wrap.
            verticalAlignment = Alignment.Top,
        ) {
            RailMark(22.dp)
            Spacer(Modifier.width(K.gap3))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(T("Israel Railways", "רכבת ישראל"), fontSize = 15.sp, color = K.text, fontWeight = FontWeight.SemiBold)
                // Arriving by a time, the one to take is the last that gets there.
                val arriving = pair.way == Transit.TIME_ARRIVAL
                val next = if (arriving) soon?.lastOrNull()?.takeIf { trains?.fits == true } else soon?.firstOrNull()
                // Kav's own names for the two stations, as the stop names are set, whichever planner made the trip.
                val from = stationName(net, pair.from).ifBlank { pair.fromName }
                val to = stationName(net, pair.to).ifBlank { pair.toName }
                // Opened or closed, the line under the title fades from one wording to the other as the card's size eases.
                AnimatedContent(
                    if (!open && next != null && arriving) T("Last train in time ${clock.format(Date(next.dep * 1000))}",
                        "הרכבת האחרונה שמגיעה בזמן ב־${clock.format(Date(next.dep * 1000))}")
                    else if (!open && next != null) T("Next train ${clock.format(Date(next.dep * 1000))}",
                        "הרכבת הבאה ב־${clock.format(Date(next.dep * 1000))}")
                    else T("Trains from $from to $to", "רכבות מ־$from אל $to"),
                    transitionSpec = {
                        (fadeIn(tween(220)) togetherWith fadeOut(tween(150)))
                            .using(SizeTransform(clip = false) { _, _ -> spring(dampingRatio = 1f, stiffness = 500f) })
                    },
                    label = "railLine",
                ) { line -> Text(line, fontSize = 14.sp, color = K.muted) }
            }
            Spacer(Modifier.width(K.gap2))
            Chevron(open)
        }
        AnimatedVisibility(
            open,
            enter = expandVertically(spring(dampingRatio = 1f, stiffness = 500f)) + fadeIn(tween(220, delayMillis = 60)),
            exit = shrinkVertically(spring(dampingRatio = 1f, stiffness = 500f)) + fadeOut(tween(160)),
        ) {
            Column(
                Modifier.fillMaxWidth().padding(start = K.gap4, end = K.gap4, bottom = K.gap4),
                verticalArrangement = Arrangement.spacedBy(K.gap3),
            ) {
                when (val a = answer) {
                    null, RailAnswer.Asking -> Asking()
                    RailAnswer.Failed -> Chip(T("Couldn't reach Israel Railways · Try again", "לא הצלחנו להגיע לרכבת ישראל · נסו שוב"), false) { ask() }
                    is RailAnswer.Found -> {
                        if (trains?.fits == false && !soon.isNullOrEmpty()) Note(T("No train gets there in time. The day's first trains:", "אף רכבת לא מגיעה בזמן. הרכבות הראשונות באותו יום:"))
                        if (soon.isNullOrEmpty()) Note(T("No more trains that day.", "אין עוד רכבות באותו יום."))
                        // Each train set against the whole day's, not just the few shown.
                        val marks = remember(a) { journeyMarks(a.journeys) }
                        soon.orEmpty().forEachIndexed { i, j ->
                            Box(
                                Modifier.popIn(i, a).then(
                                    if (onJourney == null) Modifier
                                    else Modifier.clip(RoundedCornerShape(K.rTile)).clickable(role = Role.Button) { onJourney(j) },
                                ),
                            ) { RailJourney(net, j, marks[j]) }
                        }
                        Text(
                            T("From Israel Railways' own timetable", "מלוח הזמנים של רכבת ישראל"),
                            fontSize = 12.sp, color = K.dim,
                        )
                    }
                }
            }
        }
    }
}

// The railway being asked: a dot breathing beside the words.
@Composable
private fun Asking() {
    val pulse by rememberLivePulse()
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(16.dp), contentAlignment = Alignment.Center) {
            Box(Modifier.size(8.dp).graphicsLayer { scaleX = pulse; scaleY = pulse; alpha = 1.6f - pulse }.clip(CircleShape).background(K.accent))
        }
        Spacer(Modifier.width(K.gap2))
        Text(T("Asking Israel Railways…", "שואלים את רכבת ישראל…"), fontSize = 14.sp, color = K.muted)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RailJourney(net: Net?, j: IsraelRail.Journey, mark: JourneyMark? = null) {
    val clock = clockFormat()
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                T("${clock.format(Date(j.dep * 1000))} → ${clock.format(Date(j.arr * 1000))}",
                    "${clock.format(Date(j.dep * 1000))} ← ${clock.format(Date(j.arr * 1000))}"),
                style = Mono, fontSize = 17.sp, color = K.text, fontWeight = FontWeight.Medium,
            )
            Spacer(Modifier.weight(1f))
            Text(dur((j.arr - j.dep).toInt()), fontSize = 14.sp, color = K.muted)
        }
        val first = j.trains.first()
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Tag(when (val changes = j.trains.size - 1) {
                0 -> T("Direct", "ישירה")
                1 -> T("1 change", "החלפה אחת")
                else -> T("$changes changes", "$changes החלפות")
            })
            TrainTag(first.number)
            PlatformTag(first.fromPlatform)
            for (t in j.trains.drop(1)) {
                val at = stationName(net, t.from)
                // The train to change to, by its number, beside the station it's boarded at.
                val number = t.number.takeIf { it > 0 }
                when {
                    at.isNotBlank() && number != null -> Tag(T("Change at $at to $number", "החלפה ב$at לרכבת $number"))
                    at.isNotBlank() -> Tag(T("Change at $at", "החלפה ב$at"))
                    number != null -> Tag(T("Change to $number", "החלפה לרכבת $number"))
                }
                if (t.samePlatform) Tag(T("Same platform", "באותו רציף")) else PlatformTag(t.fromPlatform)
            }
            when (mark) {
                JourneyMark.WAIT -> MarkTag(T("Better to wait", "עדיף לחכות"), K.problem)
                JourneyMark.SLOW -> MarkTag(T("Slow train", "רכבת מאספת"), K.problem)
                JourneyMark.SHORT -> MarkTag(T("Short route", "מסלול קצר"), K.accentInk)
                null -> {}
            }
            val late = j.trains.mapNotNull { it.late }.maxOrNull()
            if (late != null && late > 0) Tag(lateLabel(late), late = true)
        }
    }
}

// A train's number, as the railway gives it, in the same box as its platform.
@Composable
private fun TrainTag(number: Int) {
    if (number <= 0) return
    Row(
        Modifier.panel(K.rBadge)
            .padding(horizontal = 6.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            T("Train $number", "רכבת $number"),
            fontSize = 12.sp, color = K.text, fontWeight = FontWeight.Medium,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun Tag(text: String, late: Boolean = false) {
    Box(Modifier.panel(6.dp).padding(horizontal = 6.dp, vertical = 2.dp)) {
        Text(text, fontSize = 12.sp, color = if (late) K.critical else K.muted, fontWeight = FontWeight.Medium, maxLines = 1)
    }
}

@Composable
private fun Chevron(open: Boolean) {
    val turn by animateFloatAsState(if (open) 180f else 0f, tween(260), label = "railChevron")
    Canvas(Modifier.size(14.dp).graphicsLayer { rotationZ = turn }) {
        val w = size.width
        drawLine(K.muted, Offset(w * .2f, w * .38f), Offset(w * .5f, w * .66f), w * .12f, StrokeCap.Round)
        drawLine(K.muted, Offset(w * .5f, w * .66f), Offset(w * .8f, w * .38f), w * .12f, StrokeCap.Round)
    }
}

// A station's name in Kav's timetable, by the railway's id for it.
private fun stationName(net: Net?, station: Int): String {
    val timetable = net ?: return ""
    val stop = IsraelRail.codeOf(station)?.let { KavLive.stopOfCode(timetable, it) }?.takeIf { it >= 0 } ?: return ""
    return timetable.stopName(stop)
}

// Changing from one train to another at a station, as Better Rail tells it: the platform the next one leaves from, set
// against the one the first comes in at, whether that's across the same platform (the railway says so of its own
// journeys), and the wait between them.
internal class TrainChange(
    val station: String, val inAt: String, val out: String, val across: Boolean, val waitMin: Int,
    // Changing to a light rail or a bus: its own line in words (a light rail has no platform numbers, so its direction).
    val onward: String? = null,
)

// Which way a light rail goes, as its line's end: "towards Bat Yam". Null when the line doesn't say.
internal fun lightRailToward(next: Transit.Leg, r: Transit.Resolved): String? =
    r.line(next.lineId)?.destination?.takeIf { it.isNotBlank() }?.let { T("towards $it", "לכיוון $it") }

internal fun trainChange(arriving: Transit.Leg, next: Transit.Leg, nextWait: Transit.Leg?, r: Transit.Resolved): TrainChange? {
    if (!r.isTrain(arriving)) return null
    val toTrain = r.isTrain(next)
    // The same station by the ministry's code; an extension's stops only by their own ids.
    val code = r.stop(next.fromStop)?.ministryCode()?.toString()
    val alight = r.stop(arriving.toStop)?.ministryCode()?.toString()
    if (next.fromStop != arriving.toStop && (code.isNullOrBlank() || code != alight)) return null
    val inAt = r.alightPlatform(arriving)
    val out = r.platform(next, nextWait)
    val onward = if (toTrain) null
        else if (legMode(next, r) == Mode.TRAM) lightRailToward(next, r)?.let { T("Light rail $it", "הרכבת הקלה $it") }
        else out.takeIf { it.isNotBlank() }?.let { T("Your bus leaves from platform $it", "האוטובוס יוצא מרציף $it") }
    val leaves = r.departures(next, nextWait).firstOrNull { it.tripId == next.tripId }?.timeUtc ?: next.dep
    return TrainChange(
        r.stopName(arriving.toStop).orEmpty(), inAt, out,
        across = inAt.isNotBlank() && out.isNotBlank() && inAt != out && RailTrip.across(next),
        waitMin = ((leaves - r.alightAt(arriving)) / 60).toInt().coerceAtLeast(1),
        onward = onward,
    )
}

// A change of trains: the station, then a line each for the platform, the way across and the wait.
@Composable
internal fun ChangeBlock(c: TrainChange, modifier: Modifier = Modifier) {
    Column(
        modifier.fillMaxWidth().clip(RoundedCornerShape(K.rTile)).background(K.fill).padding(K.gap3),
        verticalArrangement = Arrangement.spacedBy(K.gap1),
    ) {
        if (c.station.isNotBlank()) Text(T("Change at ${c.station}", "החלפה ב${c.station}"), style = K.type.bodyStrong)
        if (c.onward != null && c.inAt.isNotBlank()) ChangeLine(Icons.Rounded.SwapHoriz, T("You arrive on platform ${c.inAt}", "מגיעים לרציף ${c.inAt}"))
        when {
            c.onward != null -> c.onward
            c.out.isBlank() -> null
            c.inAt == c.out -> T("Stay at platform ${c.out}", "יש להישאר ברציף ${c.out}")
            c.inAt.isBlank() -> T("Your next train leaves from platform ${c.out}", "הרכבת הבאה יוצאת מרציף ${c.out}")
            else -> T("Switch to platform ${c.out}", "יש לעבור לרציף ${c.out}")
        }?.let { ChangeLine(Icons.Rounded.SwapHoriz, it) }
        if (c.across) ChangeLine(Icons.AutoMirrored.Rounded.DirectionsWalk, T("Across the platform", "בצד השני של הרציף"))
        ChangeLine(Icons.Rounded.Schedule, T("Wait about ${durMinutes(c.waitMin)}", "זמן המתנה כ-${durMinutes(c.waitMin)}"))
    }
}

@Composable
private fun ChangeLine(icon: ImageVector, text: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(K.gap2)) {
        Icon(icon, contentDescription = null, tint = K.textSecondary, modifier = Modifier.size(18.dp))
        Text(text, style = K.type.subhead, color = K.text)
    }
}

// How late a departure runs against its timetable time, in whole minutes, when it does.
internal fun lateBy(d: Transit.Departure): Int? =
    d.takeIf { it.rtUtc > 0 && it.staticUtc > 0 }?.let { ((it.rtUtc - it.staticUtc) / 60).toInt() }?.takeIf { it > 0 }

internal fun lateLabel(minutes: Int): String = T("$minutes min late", "באיחור של $minutes דק׳")
internal fun earlyLabel(minutes: Int): String = T("$minutes min early", "בהקדמה של $minutes דק׳")

// What a journey is beside the others that day, as Better Rail (github.com/better-rail/app) marks its trains: a later
// train that gets there first, with no more changes, makes this one not worth rushing for (WAIT); one leaving within
// the hour that gets there much sooner makes it SLOW; one leaving within the hour that takes much longer makes it SHORT.
// Much is 30 minutes, or 15 between a train with a change and a direct one. At most one mark, in that order.
internal enum class JourneyMark { WAIT, SLOW, SHORT }

internal fun journeyMarks(journeys: List<IsraelRail.Journey>): Map<IsraelRail.Journey, JourneyMark> {
    fun near(a: IsraelRail.Journey, b: IsraelRail.Journey) = kotlin.math.abs(a.dep - b.dep) < 60 * 60
    fun takes(j: IsraelRail.Journey) = j.arr - j.dep
    fun direct(j: IsraelRail.Journey) = j.trains.size == 1
    val marks = HashMap<IsraelRail.Journey, JourneyMark>()
    for (j in journeys) {
        val overtaken = journeys.any { o ->
            o !== j && o.trains.size <= j.trains.size && o.dep >= j.dep && o.arr <= j.arr && (o.dep > j.dep || o.arr < j.arr)
        }
        val slow = journeys.any { o ->
            o !== j && near(j, o) && takes(j) - takes(o) >= (if (!direct(j) && direct(o)) 15 else 30) * 60
        }
        val short = journeys.any { o ->
            o !== j && near(j, o) && takes(o) - takes(j) >= (if (direct(j) && !direct(o)) 15 else 30) * 60
        }
        when {
            overtaken -> marks[j] = JourneyMark.WAIT
            slow -> marks[j] = JourneyMark.SLOW
            short -> marks[j] = JourneyMark.SHORT
        }
    }
    return marks
}

@Composable
private fun MarkTag(text: String, color: androidx.compose.ui.graphics.Color) {
    Box(Modifier.panel(6.dp).padding(horizontal = 6.dp, vertical = 2.dp)) {
        Text(text, fontSize = 12.sp, color = color, fontWeight = FontWeight.Medium, maxLines = 1)
    }
}
