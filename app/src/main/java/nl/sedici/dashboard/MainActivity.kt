package nl.sedici.dashboard

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.concurrent.thread

@SuppressLint("MissingPermission")
class MainActivity : Activity() {

    private lateinit var webView: WebView
    private val sppUuid: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    private val requests = ConcurrentLinkedQueue<String>()

    @Volatile private var alive = true
    @Volatile private var socket: BluetoothSocket? = null
    @Volatile private var lastStatus = "Opstarten..."
    @Volatile private var lastState = "wait"
    private var worker: Thread? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        webView = WebView(this)
        webView.setBackgroundColor(Color.parseColor("#0b0f14"))
        webView.settings.javaScriptEnabled = true
        webView.settings.domStorageEnabled = true
        webView.setWebViewClient(WebViewClient())
        webView.setWebChromeClient(WebChromeClient())
        webView.addJavascriptInterface(Bridge(), "Android")
        webView.loadUrl("file:///android_asset/index.html")
        setContentView(webView)

        if (hasPermission()) startWorker()
        else requestPermissions(
            arrayOf("android.permission.BLUETOOTH_CONNECT", "android.permission.BLUETOOTH_SCAN"), 1
        )
    }

    private fun hasPermission(): Boolean =
        Build.VERSION.SDK_INT < 31 ||
            checkSelfPermission("android.permission.BLUETOOTH_CONNECT") == PackageManager.PERMISSION_GRANTED

    override fun onRequestPermissionsResult(code: Int, permissions: Array<String>, results: IntArray) {
        if (hasPermission()) startWorker()
        else status("Geen Bluetooth-toestemming: zet 'Apparaten in de buurt' aan bij de app-instellingen", "bad")
    }

    override fun onResume() {
        super.onResume()
        if (hasPermission()) startWorker()
    }

    inner class Bridge {
        @JavascriptInterface fun ready() = status(lastStatus, lastState)
        @JavascriptInterface fun readDtc() { requests.add("read") }
        @JavascriptInterface fun clearDtc() { requests.add("clear") }
        @JavascriptInterface fun chooseAdapter() { runOnUiThread { showAdapterDialog() } }
    }

    private fun prefs() = getSharedPreferences("sedici", Context.MODE_PRIVATE)

    private fun showAdapterDialog() {
        if (!hasPermission()) return
        val bt = BluetoothAdapter.getDefaultAdapter() ?: return
        val devices = bt.bondedDevices.toList()
        if (devices.isEmpty()) {
            status("Geen gekoppelde apparaten: koppel eerst de adapter in Android (pincode 1234)", "bad")
            return
        }
        val names = devices.map { "${it.name ?: "Onbekend"}\n${it.address}" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Kies je OBD-adapter")
            .setItems(names) { _, i ->
                prefs().edit().putString("adapter", devices[i].address).apply()
                closeSocket()
            }
            .show()
    }

    private fun findDevice(bt: BluetoothAdapter): BluetoothDevice? {
        val bonded = bt.bondedDevices
        val saved = prefs().getString("adapter", null)
        bonded.firstOrNull { it.address == saved }?.let { return it }
        val keys = listOf("vlink", "v-link", "icar", "vgate", "obd", "elm327")
        return bonded
            .filter { d -> keys.any { (d.name ?: "").lowercase().contains(it) } }
            .sortedBy { if ((it.name ?: "").lowercase().startsWith("ios")) 1 else 0 }
            .firstOrNull()
    }

    private fun startWorker() {
        if (worker?.isAlive == true) return
        worker = thread {
            while (alive) {
                try {
                    val bt = BluetoothAdapter.getDefaultAdapter()
                    val device = if (bt != null && bt.isEnabled) findDevice(bt) else null
                    when {
                        bt == null || !bt.isEnabled -> status("Bluetooth staat uit", "bad")
                        device == null -> status("Geen adapter gevonden: koppel hem in Android of kies 'Adapter'", "bad")
                        else -> session(bt, device)
                    }
                } catch (e: InterruptedException) {
                    break
                } catch (e: Exception) {
                    status("Verbinding verbroken, opnieuw proberen", "bad")
                }
                closeSocket()
                try { Thread.sleep(3000) } catch (e: InterruptedException) { break }
            }
        }
    }

    private fun open(device: BluetoothDevice): BluetoothSocket {
        try {
            val s = device.createRfcommSocketToServiceRecord(sppUuid)
            socket = s
            s.connect()
            return s
        } catch (e: IOException) {
            closeSocket()
            val s = device.createInsecureRfcommSocketToServiceRecord(sppUuid)
            socket = s
            s.connect()
            return s
        }
    }

    private fun session(bt: BluetoothAdapter, device: BluetoothDevice) {
        status("Verbinden met ${device.name}...", "wait")
        try { bt.cancelDiscovery() } catch (e: SecurityException) { }
        val s = open(device)
        val obd = Obd(s.inputStream, s.outputStream)
        obd.init()

        var connected = false
        while (alive && !connected) {
            status("Adapter OK, auto zoeken (contact aan?)", "wait")
            connected = obd.connectCar()
            if (!connected) Thread.sleep(2000)
        }
        status("Verbonden met de auto", "ok")
        requests.add("read")

        var cycle = 0
        var silent = 0
        var speed = 0
        var rpm = 0
        while (alive) {
            val data = JSONObject()

            obd.pid("0C", 2)?.let { bytes ->
                rpm = (bytes[0] * 256 + bytes[1]) / 4
                data.put("rpm", rpm)
            }
            obd.pid("0D", 1)?.let { bytes ->
                speed = bytes[0]
                data.put("speed", speed)
            }
            obd.pid("04", 1)?.let { bytes ->
                data.put("load", bytes[0] * 100.0 / 255.0)
            }
            obd.pid("06", 1)?.let { bytes ->
                data.put("stft", (bytes[0] - 128) * 100.0 / 128.0)
            }
            obd.pid("0E", 1)?.let { bytes ->
                data.put("timing", bytes[0] / 2.0 - 64.0)
            }

            if (cycle % 5 == 0) {
                obd.pid("05", 1)?.let { bytes ->
                    data.put("coolant", bytes[0] - 40)
                }
                obd.pid("07", 1)?.let { bytes ->
                    data.put("ltft", (bytes[0] - 128) * 100.0 / 128.0)
                }
                obd.pid("0F", 1)?.let { bytes ->
                    data.put("iat", bytes[0] - 40)
                }
                obd.pid("2F", 1)?.let { bytes ->
                    data.put("fuelPct", bytes[0] * 100.0 / 255.0)
                }
                obd.pid("01", 4)?.let { bytes ->
                    val mil = bytes[0] >= 128
                    data.put("mil", mil)
                    data.put("o2Status", if (mil) "CHECK" else "OK")
                }
                obd.voltage()?.let { volts ->
                    data.put("volt", volts)
                }
            }
            cycle++

            silent = if (data.length() == 0) silent + 1 else 0
            if (silent >= 3) throw IOException("Auto antwoordt niet meer")
            if (data.length() > 0) js("onData", data.toString())

            when (requests.poll()) {
                "read" -> readDtcs(obd)
                "clear" -> {
                    if (speed > 0 || rpm > 0) {
                        js("onClear", JSONObject.quote("Zet de motor uit en laat het contact aan."))
                    } else {
                        val ok = obd.clearDtcs()
                        js("onClear", JSONObject.quote(if (ok) "Foutcodes gewist." else "Wissen is niet gelukt."))
                        if (ok) readDtcs(obd)
                    }
                }
            }
            Thread.sleep(100)
        }
    }

    private fun readDtcs(obd: Obd) {
        val stored = obd.dtcs("03")
        val pending = obd.dtcs("07")
        val result = JSONObject()
        result.put("stored", if (stored == null) JSONObject.NULL else JSONArray(stored as Collection<*>))
        result.put("pending", if (pending == null) JSONObject.NULL else JSONArray(pending as Collection<*>))
        js("onDtc", result.toString())
    }

    private fun status(text: String, state: String) {
        lastStatus = text
        lastState = state
        js("onStatus", "${JSONObject.quote(text)}, ${JSONObject.quote(state)}")
    }

    private fun js(fn: String, args: String) {
        runOnUiThread {
            if (alive) webView.evaluateJavascript("window.$fn && window.$fn($args);", null)
        }
    }

    private fun closeSocket() {
        try { socket?.close() } catch (e: IOException) { }
        socket = null
    }

    override fun onDestroy() {
        alive = false
        worker?.interrupt()
        closeSocket()
        webView.destroy()
        super.onDestroy()
    }
}
