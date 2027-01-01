package nl.sedici.dashboard

import android.content.Context
import org.json.JSONArray
import kotlin.math.*

data class StreetPoint(val name: String, val lat: Double, val lon: Double)

class OfflineGeocoder(context: Context) {
    private val points: List<StreetPoint>

    init {
        val list = mutableListOf<StreetPoint>()
        try {
            val raw = context.assets.open("streets.json").bufferedReader().use { it.readText() }
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                list.add(
                    StreetPoint(
                        obj.getString("name"),
                        obj.getDouble("lat"),
                        obj.getDouble("lon")
                    )
                )
            }
        } catch (_: Exception) {
        }
        points = list
    }

    fun lookup(lat: Double, lon: Double, maxMeters: Double = 120.0): String {
        if (points.isEmpty()) return "%.4f, %.4f".format(lat, lon)
        var bestName: String? = null
        var bestDist = Double.MAX_VALUE
        for (p in points) {
            val d = haversineMeters(lat, lon, p.lat, p.lon)
            if (d < bestDist) {
                bestDist = d
                bestName = p.name
            }
        }
        return if (bestName != null && bestDist <= maxMeters) {
            bestName
        } else {
            "%.4f, %.4f".format(lat, lon)
        }
    }

    private fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6371000.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2).pow(2) +
                cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) *
                sin(dLon / 2).pow(2)
        return 2 * r * atan2(sqrt(a), sqrt(1 - a))
    }
}
