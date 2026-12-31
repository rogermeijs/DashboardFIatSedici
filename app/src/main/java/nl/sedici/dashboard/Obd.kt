package nl.sedici.dashboard

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

class Obd(
    private val input: InputStream,
    private val out: OutputStream
) {
    fun init() {
        drain()
        for (cmd in listOf("ATZ", "ATE0", "ATL0", "ATS0", "ATH0", "ATSP0")) {
            send(cmd, 900)
        }
    }

    fun connectCar(): Boolean {
        val resp = send("0100", 1800).uppercase()
        return resp.contains("4100") || resp.contains("41 00")
    }

    fun pid(code: String, expectedBytes: Int): IntArray? {
        val clean = code.trim().uppercase()
        val raw = send("01$clean", 900).uppercase()
        if (raw.contains("NO DATA") || raw.contains("ERROR") || raw.contains("UNABLE")) return null
        val hex = raw.replace(Regex("[^0-9A-F]"), "")
        val header = "41$clean"
        val idx = hex.indexOf(header)
        if (idx < 0) return null
        val payload = hex.substring(idx + header.length)
        val needed = expectedBytes * 2
        if (payload.length < needed) return null
        return IntArray(expectedBytes) { i ->
            payload.substring(i * 2, i * 2 + 2).toInt(16)
        }
    }

    fun voltage(): Double? {
        val raw = send("ATRV", 600)
        val match = Regex("(\\d{1,2}\\.\\d{1,2})").find(raw) ?: return null
        return match.groupValues[1].toDoubleOrNull()
    }

    fun dtcs(mode: String): List<String>? {
        val cleanMode = mode.trim().uppercase()
        val raw = send(cleanMode, 1400).uppercase()
        if (raw.contains("ERROR") || raw.contains("UNABLE")) return null
        if (raw.contains("NO DATA")) return emptyList()
        val bytes = extractResponseBytes(raw, cleanMode) ?: return emptyList()
        val outList = mutableListOf<String>()
        var i = 0
        while (i + 1 < bytes.size) {
            val b1 = bytes[i]
            val b2 = bytes[i + 1]
            i += 2
            if (b1 == 0 && b2 == 0) continue
            outList.add(decodeDtc(b1, b2))
        }
        return outList
    }

    fun clearDtcs(): Boolean {
        val raw = send("04", 1500).uppercase()
        return raw.contains("44") || (!raw.contains("ERROR") && !raw.contains("NO DATA"))
    }

    private fun extractResponseBytes(raw: String, mode: String): List<Int>? {
        val expectedHeader = (mode.toIntOrNull(16) ?: return null) + 0x40
        val headerHex = expectedHeader.toString(16).uppercase().padStart(2, '0')
        val lines = raw.split('\r', '\n')
        val bytes = mutableListOf<Int>()
        for (line in lines) {
            val cleaned = line.replace(Regex("[^0-9A-F]"), "")
            if (cleaned.length < 2) continue
            val start = cleaned.indexOf(headerHex)
            if (start < 0) continue
            val payload = cleaned.substring(start + 2)
            var j = 0
            while (j + 1 < payload.length) {
                bytes.add(payload.substring(j, j + 2).toInt(16))
                j += 2
            }
        }
        return bytes
    }

    private fun decodeDtc(b1: Int, b2: Int): String {
        val prefix = when ((b1 ushr 6) and 0x03) {
            0 -> 'P'
            1 -> 'C'
            2 -> 'B'
            else -> 'U'
        }
        val d1 = ((b1 ushr 4) and 0x03).toString(16).uppercase()
        val d2 = (b1 and 0x0F).toString(16).uppercase()
        val d3 = ((b2 ushr 4) and 0x0F).toString(16).uppercase()
        val d4 = (b2 and 0x0F).toString(16).uppercase()
        return "$prefix$d1$d2$d3$d4"
    }

    @Synchronized
    private fun send(cmd: String, timeoutMs: Int): String {
        drain()
        out.write((cmd.trim() + "\r").toByteArray(Charsets.US_ASCII))
        out.flush()
        return readUntilPrompt(timeoutMs)
    }

    private fun readUntilPrompt(timeoutMs: Int): String {
        val deadline = System.currentTimeMillis() + timeoutMs
        val sb = StringBuilder()
        val buf = ByteArray(256)
        while (System.currentTimeMillis() < deadline) {
            if (input.available() > 0) {
                val n = input.read(buf)
                if (n < 0) throw IOException("OBD-stroom gesloten")
                for (i in 0 until n) {
                    val ch = buf[i].toInt().toChar()
                    if (ch == '>') return sb.toString()
                    sb.append(ch)
                }
            } else {
                Thread.sleep(25)
            }
        }
        return sb.toString()
    }

    private fun drain() {
        val buf = ByteArray(256)
        while (input.available() > 0) {
            if (input.read(buf) <= 0) break
        }
    }
}
