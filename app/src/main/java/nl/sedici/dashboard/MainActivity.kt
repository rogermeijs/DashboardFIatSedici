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
import org.json.JSONTokener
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
    private lateinit var gps: Gps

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
        gps = Gps(this)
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
        @JavascriptInterface fun connectBluetooth() { closeSocket(); runOnUiThread { if (hasPermission()) startWorker() } }
        @JavascriptInterface fun share(text: String) = gps.share(text)
        @JavascriptInterface fun suzukiTest() { requests.add("test") }
        @JavascriptInterface fun canScan() { requests.add("can_scan") }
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

    private fun orderedDevices(bt: BluetoothAdapter): List<BluetoothDevice> {
        val bonded = bt.bondedDevices?.toList().orEmpty()
        val saved = prefs().getString("adapter", null)
        val preferred = bonded.filter { it.address == saved }
        val others = bonded.filter { it.address != saved }
        return preferred + others
    }

    private fun startWorker() {
        if (worker?.isAlive == true) return
        worker = thread {
            while (alive) {
                try {
                    val bt = BluetoothAdapter.getDefaultAdapter()
                    val candidates = if (bt != null && bt.isEnabled) orderedDevices(bt) else emptyList()
                    when {
                        bt == null || !bt.isEnabled -> status("Bluetooth staat uit", "bad")
                        candidates.isEmpty() -> status("Koppel of kies je adapter met de knop Adapter", "bad")
                        else -> {
                            var connectedAny = false
                            for (device in candidates) {
                                if (!alive) break
                                try {
                                    session(bt, device)
                                    connectedAny = true
                                    break
                                } catch (e: InterruptedException) {
                                    throw e
                                } catch (e: Exception) {
                                    closeSocket()
                                }
                            }
                            if (!connectedAny && alive) {
                                status("Geen gepairde adapter reageerde, opnieuw proberen", "bad")
                            }
                        }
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

    /**
     * Probeert tankniveau uit ECM service 21 00.
     * Probeert meerdere mogelijke byte-offsets omdat Suzuki softwareversies verschillen.
     */
    private fun tryFuelFrom2100(elm: Elm): Double? {
        val raw = elm.rawService21("7E0", "7E8", "2100") ?: return null
        val hex = raw.replace(" ", "").replace("\r", "").replace("\n", "").uppercase()
        val idx = hex.indexOf("6100")
        if (idx < 0) return null
        val payload = hex.substring(idx + 4)

        // Meest voorkomende posities op Suzuki ECM (byte na 61 00)
        val candidates = listOf(101, 100, 99, 50, 48, 102, 98)
        for (byteIndex in candidates) {
            val pos = byteIndex * 2
            if (payload.length < pos + 2) continue
            val v = payload.substring(pos, pos + 2).toIntOrNull(16) ?: continue
            if (v in 1..254) {
                val pct = (v / 2.55).coerceIn(0.0, 100.0)
                // Filter pure 0% / 100% als die verdacht zijn bij stilstand
                if (pct in 0.5..99.5) return pct
            }
        }
        return null
    }

    private fun session(bt: BluetoothAdapter, device: BluetoothDevice) {
        status("Verbinden met ${device.name}...", "wait")
        try { bt.cancelDiscovery() } catch (e: SecurityException) { }
        val s = open(device)
        val elm = Elm(s.inputStream, s.outputStream)
        elm.init()

        var connected = false
        while (alive && !connected) {
            status("Adapter OK, auto zoeken (contact aan?)", "wait")
            connected = elm.connectCar()
            if (!connected) Thread.sleep(2000)
        }
        prefs().edit().putString("adapter", device.address).apply()
        status("Verbonden met de auto (${device.name ?: device.address})", "ok")
        gps.start()
        requests.add("read")

        var cycle = 0
        var bodyMisses = 0
        var awdMisses = 0
        var silent = 0
        var speed = 0
        var rpm = 0
        var lastFuelPct: Double? = null   // blijft staan tot er een nieuwe meting is

        while (alive) {
            val data = JSONObject()

            // Snelle PID's elke cyclus
            elm.pid("0C", 2)?.let { rpm = (it[0] * 256 + it[1]) / 4; data.put("rpm", rpm) }
            elm.pid("0D", 1)?.let { speed = it[0]; data.put("speed", speed) }
            elm.pid("04", 1)?.let { data.put("load", it[0] * 100.0 / 255) }
            elm.pid("06", 1)?.let { data.put("stft", (it[0] - 128) * 100.0 / 128) }
            elm.pid("0E", 1)?.let { data.put("timing", it[0] / 2.0 - 64) }
            elm.pid("11", 1)?.let { data.put("throttle", it[0] * 100.0 / 255) }

            if (cycle % 5 == 0) {
                elm.pid("0B", 1)?.let { data.put("map", it[0]) }
                elm.pid("10", 2)?.let { data.put("maf", (it[0] * 256 + it[1]) / 100.0) }

                // Tankniveau: eerst standaard PID 2F, anders service 21 00
                val fuelFrom2f = elm.pid("2F", 1)?.let { it[0] * 100.0 / 255 }
                if (fuelFrom2f != null) {
                    lastFuelPct = fuelFrom2f
                } else if (cycle % 10 == 0) {
                    tryFuelFrom2100(elm)?.let { lastFuelPct = it }
                }

                elm.pid("46", 1)?.let { data.put("ambient", it[0] - 40) }
                elm.pid("05", 1)?.let { data.put("coolant", it[0] - 40) }
                elm.pid("07", 1)?.let { data.put("ltft", (it[0] - 128) * 100.0 / 128) }
                elm.pid("0F", 1)?.let { data.put("iat", it[0] - 40) }
                elm.pid("01", 4)?.let { data.put("mil", it[0] >= 128) }
                elm.pid("03", 1)?.let {
                    data.put("loopStatus", it[0])
                    data.put("loop", when (it[0]) {
                        1 -> "Open (koud)"
                        2 -> "Closed Loop"
                        4 -> "Open (gas los / vollast)"
                        8 -> "Open (storing)"
                        16 -> "Closed (storing)"
                        else -> ""
                    })
                }
                elm.pid("14", 2)?.let { val v = it[0] / 200.0; data.put("o2b1s1", v); data.put("o2s1", v) }
                elm.pid("15", 2)?.let { val v = it[0] / 200.0; data.put("o2b1s2", v); data.put("o2s2", v) }
                elm.pid("2C", 1)?.let { val e = it[0] * 100.0 / 255.0; data.put("egrPct", e); data.put("egr", e) }
                elm.pid("3C", 2)?.let { val c = (it[0] * 256 + it[1]) / 10.0 - 40.0; data.put("catTempC", c); data.put("catTemp", c) }
                elm.voltage()?.let { data.put("volt", it) }
            }

            // Altijd de laatst bekende tankwaarde meesturen (UI knippert niet meer)
            lastFuelPct?.let { data.put("fuelPct", it) }

            // Body (deuren + lichten): eerst CAN 271, anders K-Line 5A (zoals SZ Viewer)
            if (cycle % 8 == 0 && bodyMisses < 4) {
                var p = elm.suzuki("271", "671", "08")
                if (p == null || p.size <= 40) {
                    p = elm.klineRead("5A", "08")   // BCM op K-lijn
                }
                if (p != null && p.size > 20) {
                    bodyMisses = 0
                    data.put("doorsKnown", true)
                    // Probeer meerdere mogelijke byte-offsets
                    val b39 = p.getOrNull(39) ?: p.getOrNull(20) ?: 0
                    val b46 = p.getOrNull(46) ?: p.getOrNull(25) ?: 0
                    val b51 = p.getOrNull(51) ?: p.getOrNull(30) ?: 0
                    data.put("doorFL", b39 and 1 != 0)
                    data.put("doorFR", b39 and 2 != 0)
                    data.put("trunkOpen", b39 and 4 != 0)
                    data.put("doorRR", b39 and 64 != 0)
                    data.put("doorRL", b39 and 128 != 0)
                    data.put("lowBeam", b46 and 1 != 0)
                    data.put("highBeam", b46 and 8 != 0)
                    data.put("wiper", b51 and 3 != 0)
                } else {
                    bodyMisses++
                }
            }

            // 4WD: eerst CAN, anders K-Line adres 21 (EMCD – zo doet SZ Viewer het)
            if (cycle % 8 == 4 && awdMisses < 4) {
                var got = false
                val pOld = elm.suzuki("262", "662", "08")
                if (pOld != null && pOld.size > 44) {
                    awdMisses = 0
                    data.put("awd", (pOld[43] * 256 + pOld[44]) / 256.0)
                    data.put("awdMode", if ((pOld.getOrNull(26) ?: 0) and 2 != 0) "2WD" else "AUTO")
                    got = true
                }
                if (!got) {
                    val pNew = elm.udsRead("772", "782", "1000")
                    if (pNew != null && pNew.isNotEmpty()) {
                        awdMisses = 0
                        data.put("awdMode", "AUTO")
                        got = true
                    }
                }
                if (!got) {
                    // K-Line 4WD / EMCD
                    val pK = elm.klineRead("21", "08") ?: elm.klineRead("21", "00")
                    if (pK != null && pK.isNotEmpty()) {
                        awdMisses = 0
                        // Ruwe mapping – finetunen met jouw test-output
                        val modeByte = pK.getOrNull(0) ?: 0
                        data.put("awdMode", when {
                            modeByte and 2 != 0 -> "LOCK"
                            modeByte and 1 != 0 -> "AUTO"
                            else -> "2WD"
                        })
                        if (pK.size > 2) {
                            data.put("awd", (pK.getOrNull(1) ?: 0).toDouble().coerceIn(0.0, 100.0))
                        }
                        got = true
                    }
                }
                if (!got) awdMisses++
            }

            cycle++
            silent = if (data.length() == 0) silent + 1 else 0
            if (silent >= 4) throw IOException("Auto antwoordt niet meer")

            val position: String? = gps.get()
            if (!position.isNullOrBlank()) {
                val parsed = JSONTokener(position).nextValue()
                if (parsed is JSONObject) {
                    data.put("lat", parsed.optDouble("lat"))
                        .put("lon", parsed.optDouble("lon"))
                        .put("address", parsed.optString("adres", ""))
                }
            }
            if (data.length() > 0) js("onData", data.toString())

            when (requests.poll()) {
                "read" -> readDtcs(elm)
                "test" -> js("onSuzukiTest", JSONObject.quote(
                    if (speed > 0) "Zet de auto eerst stil." else elm.suzukiTest()))
                "can_scan" -> {
                    status("Passieve CAN-scan bezig (3.5s)...", "wait")
                    val report = if (speed > 0) "Zet de auto eerst stil." else elm.passiveCanScan()
                    status("Verbonden met de auto (${device.name ?: device.address})", "ok")
                    js("onSuzukiTest", JSONObject.quote(report))
                }
                "clear" -> {
                    if (speed > 0 || rpm > 0) {
                        js("onClear", JSONObject.quote("Zet de motor uit en laat het contact aan."))
                    } else {
                        val ok = elm.clearDtcs()
                        js("onClear", JSONObject.quote(if (ok) "Foutcodes gewist." else "Wissen is niet gelukt."))
                        if (ok) readDtcs(elm)
                    }
                }
            }
            Thread.sleep(120)
        }
    }

    private fun readDtcs(elm: Elm) {
        val stored = elm.dtcs("03")
        val pending = elm.dtcs("07")
        val result = JSONObject()
        result.put("stored", if (stored == null) JSONObject.NULL else JSONArray(stored))
        result.put("pending", if (pending == null) JSONObject.NULL else JSONArray(pending))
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
