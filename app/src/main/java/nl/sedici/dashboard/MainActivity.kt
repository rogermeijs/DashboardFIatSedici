package nl.sedici.dashboard

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.WebView
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

class MainActivity : Activity(), LocationListener {

    private lateinit var web: WebView
    private lateinit var geocoder: OfflineGeocoder
    private val obd = Obd()
    private var selectedDevice: BluetoothDevice? = null
    private var poller: ScheduledExecutorService? = null
    private var lastLat: Double? = null
    private var lastLon: Double? = null
    private var lastAddress: String? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        geocoder = OfflineGeocoder(this)
        web = WebView(this)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.addJavascriptInterface(AndroidBridge(), "Android")
        setContentView(web)
        web.loadUrl("file:///android_asset/index.html")
        requestNeededPermissions()
    }

    private fun requestNeededPermissions() {
        val perms = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            perms.add(Manifest.permission.BLUETOOTH_CONNECT)
            perms.add(Manifest.permission.BLUETOOTH_SCAN)
        }
        val missing = perms.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), 101)
        } else {
            startGps()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        startGps()
    }

    @SuppressLint("MissingPermission")
    private fun startGps() {
        try {
            val lm = getSystemService(LOCATION_SERVICE) as LocationManager
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 2000L, 5f, this)
        } catch (_: Exception) {
        }
    }

    override fun onLocationChanged(location: Location) {
        lastLat = location.latitude
        lastLon = location.longitude
        lastAddress = geocoder.lookup(location.latitude, location.longitude)
        val json = JSONObject()
            .put("lat", location.latitude)
            .put("lon", location.longitude)
            .put("address", lastAddress)
        pushJs("window.onData($json)")
    }

    @SuppressLint("MissingPermission")
    private fun showAdapterPicker() {
        val adapter = BluetoothAdapter.getDefaultAdapter() ?: return
        val devices = adapter.bondedDevices?.toList() ?: emptyList()
        if (devices.isEmpty()) {
            pushStatus("Geen gekoppelde Bluetooth-adapters", "bad")
            return
        }
        val names = devices.map { "${it.name} (${it.address})" }.toTypedArray()
        runOnUiThread {
            AlertDialog.Builder(this)
                .setTitle("Kies Vgate iCar Pro")
                .setItems(names) { _, idx ->
                    selectedDevice = devices[idx]
                    pushStatus("Gekozen: ${devices[idx].name}", "wait")
                }
                .show()
        }
    }

    private fun connectAndPoll() {
        val dev = selectedDevice ?: run {
            showAdapterPicker()
            return
        }
        pushStatus("Verbinden met ${dev.name}...", "wait")
        Executors.newSingleThreadExecutor().execute {
            val ok = obd.connect(dev)
            if (ok) {
                pushStatus("Verbonden met ${dev.name}", "ok")
                readAndPushDtc()
                startPolling()
            } else {
                pushStatus("Verbinding mislukt", "bad")
            }
        }
    }

    private fun startPolling() {
        poller?.shutdownNow()
        poller = Executors.newSingleThreadScheduledExecutor()
        poller?.scheduleWithFixedDelay({
            if (!obd.isConnected()) return@scheduleWithFixedDelay
            val j = JSONObject()
            obd.readSpeed()?.let { j.put("speed", it) }
            obd.readRpm()?.let { j.put("rpm", it) }
            obd.readCoolant()?.let { j.put("coolant", it) }
            obd.readIat()?.let { j.put("iat", it) }
            obd.readLoad()?.let { j.put("load", it) }
            obd.readThrottle()?.let { j.put("throttle", it) }
            obd.readFuelPct()?.let { j.put("fuelPct", it) }
            obd.readStft()?.let { j.put("stft", it) }
            obd.readLtft()?.let { j.put("ltft", it) }
            obd.readTiming()?.let { j.put("timing", it) }
            obd.readMap()?.let { j.put("map", it) }
            obd.readMaf()?.let { j.put("maf", it) }
            obd.readAmbient()?.let { j.put("ambient", it) }
            obd.readVoltage()?.let { j.put("volt", it) }
            if (lastLat != null && lastLon != null) {
                j.put("lat", lastLat)
                j.put("lon", lastLon)
                j.put("address", lastAddress ?: "")
            }
            pushJs("window.onData($j)")
        }, 0, 600, TimeUnit.MILLISECONDS)
    }

    private fun readAndPushDtc() {
        Executors.newSingleThreadExecutor().execute {
            val res = obd.readDtc()
            val j = JSONObject()
            j.put("stored", if (res.stored != null) JSONArray(res.stored) else JSONObject.NULL)
            j.put("pending", if (res.pending != null) JSONArray(res.pending) else JSONObject.NULL)
            pushJs("window.onDtc($j)")
        }
    }

    private fun pushStatus(text: String, state: String) {
        val safe = JSONObject.quote(text)
        pushJs("window.onStatus($safe, '$state')")
    }

    private fun pushJs(script: String) {
        runOnUiThread { web.evaluateJavascript(script, null) }
    }

    inner class AndroidBridge {
        @JavascriptInterface fun ready() { pushStatus("Klaar om te verbinden", "wait") }
        @JavascriptInterface fun chooseAdapter() { showAdapterPicker() }
        @JavascriptInterface fun connectBluetooth() { connectAndPoll() }
        @JavascriptInterface fun readDtc() { if (obd.isConnected()) readAndPushDtc() }
        @JavascriptInterface fun clearDtc() {
            if (!obd.isConnected()) return
            Executors.newSingleThreadExecutor().execute {
                val ok = obd.clearDtc()
                pushStatus(if (ok) "DTC's gewist" else "Wissen mislukt", if (ok) "ok" else "bad")
                readAndPushDtc()
            }
        }
    }

    override fun onDestroy() {
        poller?.shutdownNow()
        obd.close()
        super.onDestroy()
    }
}
