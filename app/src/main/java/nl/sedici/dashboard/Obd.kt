package nl.sedici.dashboard

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

data class DtcResult(val stored: List<String>?, val pending: List<String>?)

class Obd {
    private val sppUuid: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    private var socket: BluetoothSocket? = null
    private var input: InputStream? = null
    private var output: OutputStream? = null

    @SuppressLint("MissingPermission")
    fun connect(device: BluetoothDevice): Boolean {
        return try {
            BluetoothAdapter.getDefaultAdapter()?.cancelDiscovery()
            val s = device.createRfcommSocketToServiceRecord(sppUuid)
            s.connect()
            socket = s
            input = s.inputStream
            output = s.outputStream
            initAdapter()
            true
        } catch (_: Exception) {
            close()
            false
        }
    }

    fun isConnected(): Boolean = socket?.isConnected == true

    private fun initAdapter() {
        send("ATZ")
        send("ATE0")
        send("ATL0")
        send("ATS0")
        send("ATH0")
        send("ATSP0")
    }

    @Synchronized
    fun send(cmd: String): String {
        val out = output ?: return ""
        val inp = input ?: return ""
        return try {
            out.write((cmd + "\r").toByteArray())
            out.flush()
            val sb = StringBuilder()
            val buf = ByteArray(256)
            val deadline = System.currentTimeMillis() + 1500
            while (System.currentTimeMillis() < deadline) {
                if (inp.available() > 0) {
                    val n = inp.read(buf)
                    if (n > 0) {
                        val chunk = String(buf, 0, n)
                        sb.append(chunk)
                        if (chunk.contains('>')) break
                    }
                } else {
                    Thread.sleep(20)
                }
            }
            sb.toString().replace(">", "").replace("\r", "").replace("\n", "").trim()
        } catch (_: Exception) {
            ""
        }
    }

    fun readIntPid(pid: String): Int? {
        val raw = send(pid).replace(" ", "")
        val idx = raw.indexOf("41" + pid.takeLast(2), ignoreCase = true)
        if (idx < 0 || raw.length < idx + 6) return null
        return raw.substring(idx + 4, idx + 6).toIntOrNull(16)
    }

    fun readTwoBytePid(pid: String): Int? {
        val raw = send(pid).replace(" ", "")
        val idx = raw.indexOf("41" + pid.takeLast(2), ignoreCase = true)
        if (idx < 0 || raw.length < idx + 8) return null
        return raw.substring(idx + 4, idx + 8).toIntOrNull(16)
    }

    fun readVoltage(): Double? {
        val raw = send("ATRV").replace("V", "", ignoreCase = true).trim()
        return raw.toDoubleOrNull()
    }

    fun readSpeed(): Int? = readIntPid("010D")
    fun readRpm(): Int? = readTwoBytePid("010C")?.div(4)
    fun readCoolant(): Int? = readIntPid("0105")?.minus(40)
    fun readIat(): Int? = readIntPid("010F")?.minus(40)
    fun readLoad(): Double? = readIntPid("0104")?.let { it * 100.0 / 255.0 }
    fun readThrottle(): Double? = readIntPid("0111")?.let { it * 100.0 / 255.0 }
    fun readFuelPct(): Double? = readIntPid("012F")?.let { it * 100.0 / 255.0 }
    fun readStft(): Double? = readIntPid("0106")?.let { (it - 128) * 100.0 / 128.0 }
    fun readLtft(): Double? = readIntPid("0107")?.let { (it - 128) * 100.0 / 128.0 }
    fun readTiming(): Double? = readIntPid("010E")?.let { it / 2.0 - 64.0 }
    fun readMap(): Int? = readIntPid("010B")
    fun readMaf(): Double? = readTwoBytePid("0110")?.div(100.0)
    fun readAmbient(): Int? = readIntPid("0146")?.minus(40)

    fun readDtc(): DtcResult {
        val stored = parseDtc(send("03"), "43")
        val pending = parseDtc(send("07"), "47")
        return DtcResult(stored, pending)
    }

    fun clearDtc(): Boolean {
        val res = send("04")
        return res.contains("44", ignoreCase = true) || res.isNotEmpty()
    }

    private fun parseDtc(raw: String, prefix: String): List<String>? {
        if (raw.isBlank() || raw.contains("NODATA", true)) return emptyList()
        val clean = raw.replace(" ", "").uppercase()
        val idx = clean.indexOf(prefix)
        if (idx < 0) return emptyList()
        val data = clean.substring(idx + prefix.length)
        val out = mutableListOf<String>()
        var i = 0
        while (i + 3 < data.length) {
            val codeHex = data.substring(i, i + 4)
            i += 4
            if (codeHex == "0000") continue
            val first = codeHex[0].digitToIntOrNull(16) ?: continue
            val letter = when (first shr 2) {
                0 -> "P"
                1 -> "C"
                2 -> "B"
                else -> "U"
            }
            val second = (first and 0x03).toString()
            out.add(letter + second + codeHex.substring(1))
        }
        return out
    }

    fun close() {
        try { input?.close() } catch (_: Exception) {}
        try { output?.close() } catch (_: Exception) {}
        try { socket?.close() } catch (_: Exception) {}
        input = null
        output = null
        socket = null
    }
}
