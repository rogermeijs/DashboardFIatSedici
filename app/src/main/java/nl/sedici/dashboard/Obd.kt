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
}            if (input.available() > 0) {
                val c = input.read()
                if (c == -1) throw IOException("Verbinding gesloten")
                if (c == '>'.code) return text.toString()
                if (c != 0) text.append(c.toChar())
            } else {
                Thread.sleep(10)
            }
        }
        return null
    }

    fun init() {
        send("ATZ", 5000)
        for (c in listOf("ATE0", "ATL0", "ATH0", "ATS1", "ATAT1", "ATSP0")) send(c)
    }

    /** Laat de adapter het protocol van de auto zoeken. Dit mag lang duren. */
    fun connectCar(): Boolean {
        val r = send("0100", 15000) ?: return false
        if (lines(r).none { it.startsWith("4100") }) return false
        val protocol = send("ATDPN")?.trim()?.removePrefix("A")?.firstOrNull() ?: '6'
        can = protocol in "6789ABC"
        return true
    }

    private fun lines(raw: String): List<String> =
        raw.split('\r', '\n').map { it.replace(" ", "").uppercase() }.filter { it.isNotEmpty() }

    /** Leest de databytes van een mode 01-waarde. Alleen een antwoord op exact deze PID telt. */
    fun pid(pid: String, count: Int): IntArray? {
        val raw = send("01$pid") ?: return null
        val prefix = "41$pid"
        val line = lines(raw).firstOrNull { it.startsWith(prefix) && it.length >= 4 + count * 2 }
            ?: return null
        return IntArray(count) { line.substring(4 + it * 2, 6 + it * 2).toIntOrNull(16) ?: return null }
    }

    fun voltage(): Double? {
        val raw = send("ATRV") ?: return null
        val m = Regex("^\\s*(\\d{1,2}\\.\\d)\\s*V\\s*$").find(raw.trim()) ?: return null
        return m.groupValues[1].toDouble()
    }

    /** mode "03" = opgeslagen codes, "07" = codes in afwachting. Null = uitlezen mislukt. */
    fun dtcs(mode: String): List<String>? {
        val raw = send(mode, 6000) ?: return null
        return parseDtcs(raw, mode, can)
    }

    fun clearDtcs(): Boolean {
        val raw = send("04", 6000) ?: return false
        return lines(raw).any { it.startsWith("44") }
    }

    companion object {
        fun parseDtcs(raw: String, mode: String, can: Boolean): List<String>? {
            val header = if (mode == "03") "43" else "47"
            val lines = raw.split('\r', '\n').map { it.replace(" ", "").uppercase() }
                .filter { it.isNotEmpty() && !it.startsWith("SEARCHING") }
            if (lines.any { it == "NODATA" }) return emptyList()

            val messages = mutableListOf<String>()
            // Lange CAN-antwoorden komen in delen: een lengteregel en daarna "0:", "1:", ...
            val parts = lines.filter { it.length > 2 && it[1] == ':' }
            if (parts.isNotEmpty()) {
                val joined = parts.joinToString("") { it.substring(2) }
                val length = lines.firstOrNull { it.length == 3 && it.toIntOrNull(16) != null }
                    ?.toInt(16)
                messages += if (length != null) joined.take(length * 2) else joined
            }
            messages += lines.filter { it.startsWith(header) }

            val valid = messages.filter { it.startsWith(header) }
            if (valid.isEmpty()) return null

            val codes = linkedSetOf<String>()
            for (m in valid) {
                var data = m.substring(2)
                if (can) {
                    val n = data.take(2).toIntOrNull(16) ?: continue
                    data = data.drop(2).take(n * 4)
                }
                data.chunked(4).filter { it.length == 4 && it != "0000" }.forEach { hex ->
                    val v = hex.toIntOrNull(16) ?: return@forEach
                    val letter = "PCBU"[v shr 14]
                    codes += "$letter${(v shr 12) and 3}" + "%03X".format(v and 0x0FFF)
                }
            }
            return codes.toList()
        }
    }
}
