package dev.dz0ny.promet.car

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** What a driver can report. Keep in sync with worker/src/reports.js. */
enum class ReportType(val id: String, val label: String, val ttlMinutes: Int) {
    RADAR("radar", "Radar", 120),
    POLICE("policija", "Policija", 60),
    ACCIDENT("nesreca", "Nesreča", 90),
    OBSTACLE("ovira", "Ovira na cesti", 90),
    JAM("zastoj", "Zastoj", 45);

    companion object {
        fun of(id: String): ReportType? = entries.firstOrNull { it.id == id }
    }
}

enum class CarItemKind { ACCIDENT, CLOSED, JAM, ROADWORKS, OTHER, REPORT, CAMERA }

/** One thing on the car screen: a promet.si event or camera, or a driver report. */
data class CarItem(
    val id: String,
    val title: String,
    val detail: String,
    val lat: Double,
    val lon: Double,
    val kind: CarItemKind,
    /** Lower is more important (events: the feed's priority). */
    val priority: Int,
    val report: ReportType? = null,
    val reportedAt: Long = 0,
    val reportCount: Int = 0,
    /** A camera's live picture. */
    val image: String = "",
) {
    fun distanceMeters(fromLat: Double, fromLon: Double): Double {
        val r = 6371000.0
        val dLat = Math.toRadians(lat - fromLat)
        val dLon = Math.toRadians(lon - fromLon)
        val a = sin(dLat / 2) * sin(dLat / 2) +
            cos(Math.toRadians(fromLat)) * cos(Math.toRadians(lat)) * sin(dLon / 2) * sin(dLon / 2)
        return 2 * r * atan2(sqrt(a), sqrt(1 - a))
    }
}

/**
 * The data behind the car screens, fetched natively (like the home screen
 * widget): Flutter does not run on the car display.
 */
object CarFeed {
    private const val EVENTS = "https://www.promet.si/dc/agg.dogodki.v2"
    private const val CAMERAS = "https://www.promet.si/dc/agg.kamere.v2"
    const val REPORTS = "https://prometnik-cams.dz0ny.workers.dev/reports"

    /** promet.si events with a position. Throws when the feed can't be read. */
    fun events(): List<CarItem> {
        val body = request(EVENTS) ?: throw java.io.IOException("events")
        return parseEvents(body)
    }

    /** Live driver reports; empty when the service can't be reached. */
    fun reports(now: Long = System.currentTimeMillis()): List<CarItem> =
        runCatching { parseReports(request(REPORTS) ?: return emptyList(), now) }
            .getOrDefault(emptyList())

    /** Traffic cameras; empty when the feed can't be read. */
    fun cameras(): List<CarItem> =
        runCatching { parseCameras(request(CAMERAS) ?: return emptyList()) }
            .getOrDefault(emptyList())

    /** A camera's current picture, sized for the car screen. */
    fun picture(url: String): android.graphics.Bitmap? = runCatching {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 8000
            c.readTimeout = 8000
            c.useCaches = false
            if (c.responseCode !in 200..299) return null
            val bytes = c.inputStream.use { it.readBytes() }
            val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            var sample = 1
            while (bounds.outWidth / (sample * 2) >= 640) sample *= 2
            android.graphics.BitmapFactory.decodeByteArray(
                bytes, 0, bytes.size,
                android.graphics.BitmapFactory.Options().apply { inSampleSize = sample },
            )
        } finally {
            c.disconnect()
        }
    }.getOrNull()

    fun parseCameras(body: String): List<CarItem> {
        val features = JSONObject(body).optJSONArray("features") ?: return emptyList()
        val out = ArrayList<CarItem>()
        for (i in 0 until features.length()) {
            val f = features.optJSONObject(i) ?: continue
            val coords = f.optJSONObject("geometry")?.optJSONArray("coordinates") ?: continue
            if (coords.length() < 2) continue
            val p = f.optJSONObject("properties") ?: continue
            val image = p.optString("Image").trim()
            if (!image.startsWith("https://")) continue
            val lat = coords.optDouble(1)
            val lon = coords.optDouble(0)
            if (lat.isNaN() || lon.isNaN()) continue
            out += CarItem(
                id = "camera:" + p.optString("Id"),
                title = p.optString("Title").trim().ifEmpty { "Kamera" },
                detail = p.optString("Description").trim(),
                lat = lat,
                lon = lon,
                kind = CarItemKind.CAMERA,
                priority = 9,
                image = image,
            )
        }
        return out
    }

    /** Sends a report; true when the service took it. */
    fun send(type: ReportType, lat: Double, lon: Double): Boolean = runCatching {
        val body = JSONObject().put("type", type.id).put("lat", lat).put("lon", lon).toString()
        request(REPORTS, body) != null
    }.getOrDefault(false)

    /** Events in force at [now]; ones without a position are left out. */
    fun parseEvents(body: String, now: Long = System.currentTimeMillis()): List<CarItem> {
        val features = JSONObject(body).optJSONArray("features") ?: return emptyList()
        // "2026-05-22T08:00:00+02:00"; an unreadable date does not hide an event.
        fun time(v: String): Long? = if (v.isEmpty()) null else runCatching {
            java.time.OffsetDateTime.parse(v).toInstant().toEpochMilli()
        }.getOrNull()
        val out = ArrayList<CarItem>()
        for (i in 0 until features.length()) {
            val f = features.optJSONObject(i) ?: continue
            val coords = f.optJSONObject("geometry")?.optJSONArray("coordinates") ?: continue
            if (coords.length() < 2) continue
            val p = f.optJSONObject("properties") ?: continue
            fun flag(k: String) = p.opt(k).let { it == true || it == "true" || it == 1 }
            val from = time(p.optString("VeljavnostOd"))
            val to = time(p.optString("VeljavnostDo"))
            if ((from != null && now < from) || (to != null && now > to)) continue
            val road = p.optString("Cesta").trim()
            val cause = p.optString("VzrokShortName").trim()
            val title = p.optString("Title").trim()
            out += CarItem(
                id = p.optString("Id"),
                title = listOf(road, cause.replaceFirstChar { it.uppercase() })
                    .filter { it.isNotEmpty() }.joinToString(" · ").ifEmpty { title.ifEmpty { "Dogodek" } },
                detail = listOf(title, p.optString("Description").trim())
                    .filter { it.isNotEmpty() }.distinct().joinToString("\n\n"),
                lat = coords.optDouble(1),
                lon = coords.optDouble(0),
                kind = when {
                    // The feed has no flag for accidents, only the cause's name.
                    cause.contains("nesreč", ignoreCase = true) -> CarItemKind.ACCIDENT
                    flag("IsRoadClosed") -> CarItemKind.CLOSED
                    flag("IsZastoj") -> CarItemKind.JAM
                    flag("IsDelo") -> CarItemKind.ROADWORKS
                    else -> CarItemKind.OTHER
                },
                priority = p.optInt("PrioritetaVal", 9),
            )
        }
        return out.filter { !it.lat.isNaN() && !it.lon.isNaN() }
    }

    fun parseReports(body: String, now: Long): List<CarItem> {
        val arr = JSONObject(body).optJSONArray("reports") ?: return emptyList()
        val out = ArrayList<CarItem>()
        for (i in 0 until arr.length()) {
            val r = arr.optJSONObject(i) ?: continue
            val type = ReportType.of(r.optString("type")) ?: continue
            val at = r.optLong("at")
            if (now - at > type.ttlMinutes * 60_000L) continue
            val lat = r.optDouble("lat")
            val lon = r.optDouble("lon")
            if (lat.isNaN() || lon.isNaN()) continue
            out += CarItem(
                id = "report:" + r.optString("id"),
                title = type.label,
                detail = "",
                lat = lat,
                lon = lon,
                kind = CarItemKind.REPORT,
                priority = 0,
                report = type,
                reportedAt = at,
                reportCount = r.optInt("count", 1),
            )
        }
        return out
    }

    /** GET, or POST when [json] is given. Null for anything but a 2xx. */
    private fun request(url: String, json: String? = null, timeoutMs: Int = 10000): String? {
        val c = URL(url).openConnection() as HttpURLConnection
        return try {
            c.connectTimeout = timeoutMs
            c.readTimeout = timeoutMs
            c.setRequestProperty("Accept", "application/json")
            c.setRequestProperty("User-Agent", "promet-android-car/1.0 (+https://www.promet.si/)")
            if (json != null) {
                c.requestMethod = "POST"
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                c.outputStream.use { it.write(json.toByteArray()) }
            }
            if (c.responseCode !in 200..299) null
            else c.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
        } finally {
            c.disconnect()
        }
    }
}

/** "pred 5 min", "pravkar". */
fun agoText(at: Long, now: Long = System.currentTimeMillis()): String {
    val min = ((now - at) / 60_000).toInt()
    return when {
        min < 1 -> "pravkar"
        min < 60 -> "pred $min min"
        else -> "pred ${min / 60} h"
    }
}
