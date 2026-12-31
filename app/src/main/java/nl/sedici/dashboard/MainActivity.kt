package nl.sedici.dashboard

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private val ioExecutor = Executors.newSingleThreadExecutor()

    @Volatile
    private var running = false
    private var socket: BluetoothSocket? = null

    private val sppUuid: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        startObdLoop()
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        webView = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#131a22"))
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = true
            settings.cacheMode = WebSettings.LOAD_NO_CACHE

            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    pushStatus("WebView gereed")
                }

                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: WebResourceError?
                ) {
                    super.onReceivedError(view, request, error)
                    if (request?.isForMainFrame == true) {
                        val msg = error?.description?.toString() ?: "Onbekende WebView-fout"
                        showFallbackError(msg)
                    }
                }

                override fun onRenderProcessGone(
                    view: WebView?,
                    detail: RenderProcessGoneDetail?
                ): Boolean {
                    running = false
                    closeSocketQuietly()
                    recreate()
                    return true
                }
            }
            webChromeClient = WebChromeClient()
            loadUrl("file:///android_asset/index.html")
        }
        setContentView(webView)

        ensureBluetoothPermissionsAndConnect()
    }

    private fun showFallbackError(message: String) {
        val escaped = message
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
        val html = """
            <!DOCTYPE html>
            <html lang="nl">
            <body style="background:#131a22;color:#e8eef5;font-family:sans-serif;padding:24px;">
              <h2>Dashboard kon niet laden</h2>
              <p>$escaped</p>
              <p style="color:#93a4b8;">Controleer app/src/main/assets/index.html en de CSS/JS-syntax.</p>
            </body>
            </html>
        """.trimIndent()
        webView.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null)
    }

    private fun ensureBluetoothPermissionsAndConnect() {
        val needed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            listOf(
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.BLUETOOTH_SCAN
            )
        } else {
            listOf(
                Manifest.permission.BLUETOOTH,
                Manifest.permission.BLUETOOTH_ADMIN
            )
        }

        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }

        if (missing.isEmpty()) {
            startObdLoop()
        } else {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    @SuppressLint("MissingPermission")
    private fun startObdLoop() {
        if (running) return
        running = true

        ioExecutor.execute {
            runObdPollingLoop()
        }
    }

    @SuppressLint("MissingPermission")
    private fun runObdPollingLoop() {
        val bluetoothManager = getSystemService(BluetoothManager::class.java)
        val adapter: BluetoothAdapter? = bluetoothManager?.adapter

        if (adapter == null || !adapter.isEnabled) {
            pushStatus("Bluetooth uit / niet beschikbaar")
            running = false
            return
        }

        val device: BluetoothDevice? = adapter.bondedDevices?.firstOrNull { dev ->
            val name = dev.name ?: ""
            name.contains("iCar", ignoreCase = true) ||
                name.contains("Vgate", ignoreCase = true) ||
                name.contains("OBD", ignoreCase = true)
        }

        if (device == null) {
            pushStatus("Koppel iCar Pro in Android Bluetooth")
            running = false
            return
        }

        while (running && !Thread.currentThread().isInterrupted) {
            try {
                pushStatus("Verbinden met ${device.name ?: device.address}...")
                val btSocket = device.createRfcommSocketToServiceRecord(sppUuid)
                socket = btSocket
                btSocket.connect()

                val outStream = btSocket.outputStream
                val inStream = btSocket.inputStream

                sendCmd(outStream, inStream, "ATZ")
                sendCmd(outStream, inStream, "ATE0")
                sendCmd(outStream, inStream, "ATL0")
                sendCmd(outStream, inStream, "ATH0")
                sendCmd(outStream, inStream, "ATSP0")
                pushStatus("Verbonden (${device.name ?: "iCar Pro"})")

                while (running && !Thread.currentThread().isInterrupted && btSocket.isConnected) {
                    val rpm = parsePid(sendCmd(outStream, inStream, "010C")) { b ->
                        if (b.size >= 2) ((b[0] * 256) + b[1]) / 4.0 else null
                    }
                    val speed = parsePid(sendCmd(outStream, inStream, "010D")) { b ->
                        if (b.isNotEmpty()) b[0].toDouble() else null
                    }
                    val load = parsePid(sendCmd(outStream, inStream, "0104")) { b ->
                        if (b.isNotEmpty()) (b[0] * 100.0) / 255.0 else null
                    }
                    val coolant = parsePid(sendCmd(outStream, inStream, "0105")) { b ->
                        if (b.isNotEmpty()) (b[0] - 40).toDouble() else null
                    }
                    val stft = parsePid(sendCmd(outStream, inStream, "0106")) { b ->
                        if (b.isNotEmpty()) ((b[0] - 128) * 100.0) / 128.0 else null
                    }
                    val timing = parsePid(sendCmd(outStream, inStream, "010E")) { b ->
                        if (b.isNotEmpty()) (b[0] / 2.0) - 64.0 else null
                    }
                    val volt = parseVolt(sendCmd(outStream, inStream, "ATRV"))

                    val payload = JSONObject().apply {
                        rpm?.let { put("rpm", it) }
                        speed?.let { put("speed", it) }
                        load?.let { put("load", it) }
                        coolant?.let { put("coolant", it) }
                        stft?.let { put("stft", it) }
                        timing?.let { put("timing", it) }
                        volt?.let { put("volt", it) }
                    }
                    if (payload.length() > 0) {
                        pushObdPayload(payload.toString())
                    }
                    Thread.sleep(350)
                }
            } catch (_: IOException) {
                if (running) {
                    pushStatus("Geen OBD-verbinding — opnieuw...")
                    closeSocketQuietly()
                    try {
                        Thread.sleep(2000)
                    } catch (_: InterruptedException) {
                        running = false
                    }
                }
            } catch (_: InterruptedException) {
                running = false
            }
        }
    }

    private fun sendCmd(out: OutputStream, input: InputStream, cmd: String): String {
        out.write((cmd + "\r").toByteArray(Charsets.US_ASCII))
        out.flush()

        val sb = StringBuilder()
        val deadline = System.currentTimeMillis() + 900L
        var done = false
        while (!done && System.currentTimeMillis() < deadline) {
            if (input.available() > 0) {
                val ch = input.read()
                if (ch == -1) {
                    done = true
                } else {
                    val c = ch.toChar()
                    if (c == '>') {
                        done = true
                    } else {
                        sb.append(c)
                    }
                }
            } else {
                Thread.sleep(15)
            }
        }
        return sb.toString()
    }

    private fun parsePid(raw: String, parser: (List<Int>) -> Double?): Double? {
        val cleaned = raw.replace(Regex("[^0-9A-Fa-f]"), " ")
            .trim()
            .split(Regex("\\s+"))
        val idx = cleaned.indexOfFirst { it.equals("41", ignoreCase = true) }
        if (idx == -1 || idx + 2 >= cleaned.size) return null
        val bytes = cleaned.drop(idx + 2).mapNotNull { it.toIntOrNull(16) }
        return if (bytes.isNotEmpty()) parser(bytes) else null
    }

    private fun parseVolt(raw: String): Double? {
        val match = Regex("(\\d+\\.?\\d*)\\s*V?").find(raw) ?: return null
        return match.groupValues[1].toDoubleOrNull()
    }

    private fun pushStatus(msg: String) {
        val safe = JSONObject.quote(msg)
        runOnUiThread {
            if (::webView.isInitialized) {
                webView.evaluateJavascript("window.updateObdStatus && window.updateObdStatus($safe);", null)
            }
        }
    }

    private fun pushObdPayload(json: String) {
        runOnUiThread {
            if (::webView.isInitialized) {
                webView.evaluateJavascript("window.updateObdData && window.updateObdData($json);", null)
            }
        }
    }

    private fun closeSocketQuietly() {
        try {
            socket?.close()
        } catch (_: IOException) {
        }
        socket = null
    }

    override fun onDestroy() {
        running = false
        closeSocketQuietly()
        ioExecutor.shutdownNow()
        super.onDestroy()
    }
}
