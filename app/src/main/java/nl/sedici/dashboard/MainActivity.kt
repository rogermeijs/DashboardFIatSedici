package nl.sedici.dashboard

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private var btSocket: BluetoothSocket? = null
    private var running = false

    // Standaard SPP UUID voor ELM327 / Vgate iCar Pro
    private val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        webView = WebView(this)
        val settings: WebSettings = webView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        webView.webViewClient = WebViewClient()
        webView.loadUrl("file:///android_asset/index.html")
        setContentView(webView)

        requestBluetoothPermissions()
    }

    private fun requestBluetoothPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val perms = arrayOf(
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.BLUETOOTH_SCAN
            )
            val missing = perms.any {
                ActivityCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
            }
            if (missing) {
                ActivityCompat.requestPermissions(this, perms, 1001)
                return
            }
        }
        startObdLoop()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1001) {
            startObdLoop()
        }
    }

    @SuppressLint("MissingPermission")
    private fun startObdLoop() {
        if (running) return
        running = true

        thread {
            while (running) {
                try {
                    val adapter = BluetoothAdapter.getDefaultAdapter() ?: continue
                    val device: BluetoothDevice = adapter.bondedDevices.firstOrNull {
                        it.name.contains("iCar", ignoreCase = true) ||
                        it.name.contains("OBD", ignoreCase = true) ||
                        it.name.contains("Vgate", ignoreCase = true) ||
                        it.name.contains("ELM", ignoreCase = true)
                    } ?: run {
                        pushStatus("Geen gekoppelde iCar Pro gevonden")
                        Thread.sleep(3000)
                        continue
                    }

                    pushStatus("Verbinden met ${device.name}...")
                    btSocket = device.createRfcommSocketToServiceRecord(SPP_UUID)
                    adapter.cancelDiscovery()
                    btSocket?.connect()

                    val outStream = btSocket!!.outputStream
                    val inStream = btSocket!!.inputStream

                    // ELM327 initialisatie
                    sendObd(outStream, inStream, "ATZ")
                    sendObd(outStream, inStream, "ATE0") // echo uit
                    sendObd(outStream, inStream, "ATL0") // linefeeds uit
                    sendObd(outStream, inStream, "ATSP0") // auto protocol

                    pushStatus("LIVE: ${device.name}")

                    while (running && btSocket?.isConnected == true) {
                        val rpm = parseRpm(sendObd(outStream, inStream, "010C"))
                        val speed = parseSingleByte(sendObd(outStream, inStream, "010D"))
                        val coolant = parseTemp(sendObd(outStream, inStream, "0105"))
                        val load = parsePercent(sendObd(outStream, inStream, "0104"))
                        val stft = parseFuelTrim(sendObd(outStream, inStream, "0106"))
                        val timing = parseTiming(sendObd(outStream, inStream, "010E"))
                        val iat = parseTemp(sendObd(outStream, inStream, "010F"))
                        val volt = sendObd(outStream, inStream, "ATRV").replace("V", "").trim().toDoubleOrNull() ?: 0.0

                        val js = """
                            if (window.updateObdData) {
                                window.updateObdData({
                                    rpm: $rpm,
                                    speed: $speed,
                                    coolant: $coolant,
                                    load: $load,
                                    stft: $stft,
                                    timing: $timing,
                                    iat: $iat,
                                    volt: $volt
                                });
                            }
                        """.trimIndent()
                        runOnUiThread { webView.evaluateJavascript(js, null) }
                        Thread.sleep(250)
                    }
                } catch (e: Exception) {
                    pushStatus("Opnieuw verbinden... (${e.message ?: "fout"})")
                    try { btSocket?.close() } catch (_: Exception) {}
                    Thread.sleep(3000)
                }
            }
        }
    }

    private fun sendObd(out: OutputStream, input: InputStream, cmd: String): String {
        out.write("$cmd\r".toByteArray())
        out.flush()
        val sb = StringBuilder()
        var c: Int
        while (input.read().also { c = it } != -1) {
            if (c.toChar() == '>') break
            sb.append(c.toChar())
        }
        return sb.toString().replace("\r", "").replace("\n", "").trim()
    }

    private fun extractBytes(resp: String, header: String): List<Int> {
        val clean = resp.replace(" ", "").uppercase()
        val idx = clean.indexOf(header)
        if (idx == -1) return emptyList()
        val data = clean.substring(idx + header.length)
        return data.chunked(2).mapNotNull { it.toIntOrNull(16) }
    }

    private fun parseRpm(resp: String): Int {
        val b = extractBytes(resp, "410C")
        return if (b.size >= 2) ((b[0] * 256) + b[1]) / 4 else 0
    }

    private fun parseSingleByte(resp: String): Int {
        val b = extractBytes(resp, "410D")
        return if (b.isNotEmpty()) b[0] else 0
    }

    private fun parseTemp(resp: String): Int {
        val b = extractBytes(resp, "4105").ifEmpty { extractBytes(resp, "410F") }
        return if (b.isNotEmpty()) b[0] - 40 else 0
    }

    private fun parsePercent(resp: String): Int {
        val b = extractBytes(resp, "4104")
        return if (b.isNotEmpty()) (b[0] * 100) / 255 else 0
    }

    private fun parseFuelTrim(resp: String): Double {
        val b = extractBytes(resp, "4106")
        return if (b.isNotEmpty()) Math.round(((b[0] - 128) * 100.0 / 128.0) * 10.0) / 10.0 else 0.0
    }

    private fun parseTiming(resp: String): Double {
        val b = extractBytes(resp, "410E")
        return if (b.isNotEmpty()) (b[0] / 2.0) - 64.0 else 0.0
    }

    private fun pushStatus(msg: String) {
        val safe = msg.replace("'", "")
        runOnUiThread {
            webView.evaluateJavascript("if (window.updateObdStatus) window.updateObdStatus('$safe');", null)
        }
    }

    override fun onDestroy() {
        running = false
        try { btSocket?.close() } catch (_: Exception) {}
        super.onDestroy()
    }
}
