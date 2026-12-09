package uk.noammm.kav.data

import android.content.Context
import org.json.JSONObject
import java.io.File
import uk.noammm.kav.ActiveJourney

// Trips the rider kept from a trip's page, reopened as they were saved; live times follow a bus again once one is on
// it. Each in its own file, named by when it was saved.
object SavedTrips {
    class Entry(val id: Long, val journey: ActiveJourney)

    private fun dir(ctx: Context) = File(ctx.filesDir, "saved-trips")

    // Newest first.
    fun list(ctx: Context): List<Entry> {
        val files = dir(ctx).listFiles { f -> f.extension == "json" } ?: return emptyList()
        return files.mapNotNull { f ->
            val id = f.nameWithoutExtension.toLongOrNull() ?: return@mapNotNull null
            val parsed = runCatching { JourneyFile.parse(JSONObject(f.readText())) }.getOrNull() ?: return@mapNotNull null
            Entry(id, parsed.first)
        }.sortedByDescending { it.id }
    }

    fun save(ctx: Context, journey: ActiveJourney): Long {
        val id = System.currentTimeMillis()
        val d = dir(ctx).apply { mkdirs() }
        val f = File(d, "$id.json")
        val tmp = File(d, "$id.tmp")
        try {
            tmp.writeText(JourneyFile.json(journey, 0).put("saved", id).toString())
            if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
        } catch (e: Exception) {
            tmp.delete()
        }
        return id
    }

    fun remove(ctx: Context, id: Long) {
        File(dir(ctx), "$id.json").delete()
    }

    // A trip is the one kept when it's the same plan leaving at the same time. Its guid names it where one was given;
    // an extension's trip may not have one, so its rides and times do.
    fun keyOf(trip: Transit.Itinerary): String =
        if (trip.guid.isNotEmpty()) "${trip.guid}:${trip.dep}"
        else trip.legs.joinToString("|") { "${it.lineId}.${it.tripId}.${it.fromStop}.${it.toStop}.${it.dep}" }
}
