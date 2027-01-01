package nl.sedici.dashboard

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Geocoder
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import android.webkit.JavascriptInterface
import org.json.JSONObject
import java.util.Locale
import kotlin.concurrent.thread

/** GPS (WGS84), dichtstbijzijnde adres en delen van de rittenlijst. */
@SuppressLint("MissingPermission")
class Gps(private val activity: Activity) : LocationListener {
    private var started = false
    @Volatile private var last: Location? = null
    @Volatile private var address = ""
    @Volatile private var addressAt: Location? = null
    @Volatile private var busy = false

    @JavascriptInterface fun start() {
        activity.runOnUiThread {
            val perm = "android.permission.ACCESS_FINE_LOCATION"
            if (activity.checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED) {
                activity.requestPermissions(arrayOf(perm, "android.permission.ACCESS_COARSE_LOCATION"), 2)
            } else if (!started) {
                val lm = activity.getSystemService(Context.LOCATION_SERVICE) as LocationManager
                if (lm.allProviders.contains(LocationManager.GPS_PROVIDER)) {
                    lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, this, Looper.getMainLooper())
                    started = true
                }
            }
        }
    }

    /** Laatste positie, of een lege tekst als er geen verse GPS-fix is. */
    @JavascriptInterface fun get(): String {
        val l = last ?: return ""
        if (System.currentTimeMillis() - l.time > 30000) return ""
        val near = addressAt?.let { it.distanceTo(l) < 100 } ?: false
        return JSONObject().put("lat", l.latitude).put("lon", l.longitude)
            .put("adres", if (near) address else "").toString()
    }

    @JavascriptInterface fun share(text: String) {
        val send = Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_SUBJECT, "Ritten Fiat Sedici").putExtra(Intent.EXTRA_TEXT, text)
        activity.startActivity(Intent.createChooser(send, "Ritten delen"))
    }

    override fun onLocationChanged(location: Location) {
        last = location
        val previous = addressAt
        if (busy || (previous != null && previous.distanceTo(location) < 30)) return
        busy = true
        thread {
            try {
                @Suppress("DEPRECATION")
                val found = Geocoder(activity, Locale("nl", "NL"))
                    .getFromLocation(location.latitude, location.longitude, 1)
                val line = found?.firstOrNull()?.getAddressLine(0)
                if (line != null) { address = line; addressAt = location }
            } catch (e: Exception) {
                // Geen internet of geen adresdienst: dan alleen coördinaten.
            } finally {
                busy = false
            }
        }
    }

    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    override fun onProviderEnabled(provider: String) {}
    override fun onProviderDisabled(provider: String) {}
}
