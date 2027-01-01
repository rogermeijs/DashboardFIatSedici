package nl.sedici.dashboard

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** Praat met een ELM327 / iCar Pro-adapter. Geen Android-code, dus los te testen. */
class Elm(private val input: InputStream, private val out: OutputStream) {

    private var timeouts = 0
    private var can = true

    /** Stuurt een commando en wacht op de prompt '>'. Null als die niet op tijd komt. */
    fun send(cmd: String, timeoutMs: Long = 2000): String? {
        drain()
        out.write((cmd + "\r").toByteArray(Charsets.US_ASCII))
        out.flush()
        val answer = readUntilPrompt(timeoutMs)
        if (answer == null) {
            readUntilPrompt(2000)
            if (++timeouts >= 3) throw IOException("Adapter reageert niet")
        } else {
            timeouts = 0
        }
        return answer
    }

    private fun drain() {
        while (input.available() > 0) input.read()
    }

    private fun readUntilPrompt(timeoutMs: Long): String? {
        val text = StringBuilder()
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (input.available() > 0) {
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
        for (c in listOf("ATE0", "ATL0", "ATH1", "ATS1", "ATAT1", "ATSP0")) send(c)
    }

    /** Laat de adapter het protocol van de auto zoeken. Dit mag lang duren. */
    fun connectCar(): Boolean {
        val r = send("0100", 15000) ?: return false
        if (lines(r).none { it.contains("4100") }) return false
        val protocol = send("ATDPN")?.trim()?.removePrefix("A")?.firstOrNull() ?: '6'
        can = protocol in "6789ABC"
        return true
    }

    private fun lines(raw: String): List<String> =
        raw.split('\r', '\n').map { it.replace(" ", "").uppercase() }.filter { it.isNotEmpty() }

    /** Leest de databytes van een mode 01-waarde. Werkt met ATH1 (header vooraan). */
    fun pid(pid: String, count: Int): IntArray? {
        val raw = send("01$pid") ?: return null
        val prefix = "41$pid"
        for (rawLine in lines(raw)) {
            val idx = rawLine.indexOf(prefix)
            if (idx >= 0 && rawLine.length >= idx + 4 + count * 2) {
                val hex = rawLine.substring(idx)
                return IntArray(count) { hex.substring(4 + it * 2, 6 + it * 2).toIntOrNull(16) ?: return null }
            }
        }
        return null
    }

    /** Probeert ruwe service 21-data (bijv. 2100 op 7E0->7E8) en geeft hex-regels terug. */
    fun rawService21(tx: String, rx: String, sid: String = "2100"): String? {
        if (!can) return null
        send("ATSH$tx")
        send("ATCRA$rx")
        val raw = send(sid, 2500)
        send("ATSH7DF")
        send("ATAR")
        return raw?.trim()
    }

    /** Suzuki/Sedici-uitlezing (dienst 21, alleen lezen) bij een module op CAN. Geeft de bytes na "61 xx". */
    fun suzuki(tx: String, rx: String, lid: String): IntArray? {
        if (!can) return null
        send("ATSH$tx"); send("ATCRA$rx")
        val raw = send("21$lid", 2000)
        send("ATSH7DF"); send("ATAR")
        return if (raw == null) null else parseLocal(raw, lid)
    }

    /** Uitgebreide eenmalige scan: zoekt reagerende CAN-headers, DID's en K-lijn-adressen. */
    fun suzukiTest(): String {
        val report = StringBuilder()
        val canTargets = listOf(
            Triple("ECM", "7E0", "7E8"),
            Triple("TCM/4WD?", "7E1", "7E9"),
            Triple("4WD/AWD?", "7E2", "7EA"),
            Triple("BCM-alt", "7A0", "7A8"),
            Triple("4WD-alt", "7B0", "7B8"),
            Triple("BCM-271", "271", "671"),
            Triple("ABS-261", "261", "661"),
            Triple("4WD-262", "262", "662"),
            Triple("CAN-260", "260", "660")
        )
        val cmds = listOf("2100", "2108", "2101", "2102", "2110", "2120", "2125", "22F190")
        for ((name, tx, rx) in canTargets) {
            send("ATSH$tx"); send("ATCRA$rx")
            val hits = mutableListOf<String>()
            for (cmd in cmds) {
                val resp = send(cmd, 1200)?.trim()?.replace("\r", " ")?.replace("\n", " ") ?: ""
                if (resp.isNotEmpty() && !resp.contains("NO DATA") && !resp.contains("ERROR") && !resp.contains("7F")) {
                    hits.add("$cmd=$resp")
                }
            }
            report.append("$name ($tx->$rx):${if (hits.isEmpty()) "geen data" else hits.joinToString(" | ")}\n")
        }
        send("ATSH7DF"); send("ATAR")
        for ((name, address) in listOf(
            "ECM K-lijn" to "12",
            "4WD K-lijn" to "21",
            "ABS K-lijn" to "29",
            "BCM K-lijn" to "5A",
            "AWD2 K-lijn" to "9C"
        )) {
            send("ATSP5"); send("ATSH81${address}F1")
            val init = send("ATFI", 3500)?.trim()
            val resp = if (init?.contains("OK") == true) {
                send("2108", 2000)?.trim() ?: send("2101", 2000)?.trim()
            } else null
            report.append("$name ($address): ${init ?: "-"} / ${resp ?: "-"}\n")
            send("ATPC")
        }
        send("ATD"); init()
        connectCar()
        return report.toString()
    }

    /** Passieve CAN-monitor (ATMA) met harde tijd- en regellimiet voor iCar Pro. */
    fun passiveCanScan(durationMs: Long = 3500, maxLines: Int = 250): String {
        drain()
        send("ATH1")
        send("ATS1")
        send("ATCAF1")
        out.write("ATMA\r".toByteArray(Charsets.US_ASCII))
        out.flush()

        val seen = linkedMapOf<String, Pair<Int, String>>()
        val buf = StringBuilder()
        val end = System.currentTimeMillis() + durationMs
        var totalLines = 0

        try {
            while (System.currentTimeMillis() < end && totalLines < maxLines) {
                if (input.available() > 0) {
                    val c = input.read()
                    if (c == -1) break
                    if (c == '\r'.code || c == '\n'.code) {
                        val line = buf.toString().trim().uppercase()
                        buf.setLength(0)
                        if (line.isNotEmpty() && !line.contains("STOPPED") && !line.contains("BUFFER FULL")) {
                            totalLines++
                            val parts = line.split(Regex("\\s+")).filter { it.isNotEmpty() }
                            if (parts.size >= 2) {
                                val id = parts[0]
                                val payload = parts.drop(1).joinToString(" ")
                                val prevCount = seen[id]?.first ?: 0
                                seen[id] = (prevCount + 1) to payload
                            }
                        }
                    } else if (c != '>'.code && c != 0) {
                        buf.append(c.toChar())
                    }
                } else {
                    Thread.sleep(10)
                }
            }
        } finally {
            try {
                out.write("\r".toByteArray(Charsets.US_ASCII))
                out.flush()
                Thread.sleep(250)
                drain()
            } catch (_: Exception) { }
        }

        send("ATPC")
        send("ATD")
        init()
        connectCar()

        if (seen.isEmpty()) return "Passieve CAN-scan: geen frames ontvangen (check protocol/verbinding)."
        val sb = StringBuilder()
        sb.append("Passieve CAN-scan ($totalLines frames,${seen.size} unieke ID's):\n")
        for ((id, pair) in seen.entries.sortedBy { it.key }) {
            sb.append("$id (${pair.first}x):${pair.second}\n")
        }
        return sb.toString()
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
        return lines(raw).any { it.contains("44") }
    }

    companion object {
        fun parseLocal(raw: String, lid: String): IntArray? {
            val lines = raw.split('\r', '\n').map { it.replace(" ", "").uppercase() }.filter { it.isNotEmpty() }
            val parts = lines.filter { it.length > 2 && it[1] == ':' }
            val message = if (parts.isNotEmpty()) {
                val joined = parts.joinToString("") { it.substring(2) }
                val length = lines.firstOrNull { it.length == 3 && it.toIntOrNull(16) != null }?.toInt(16)
                if (length != null) joined.take(length * 2) else joined
            } else lines.firstOrNull { it.startsWith("61$lid") } ?: return null
            if (!message.startsWith("61$lid")) return null
            return message.drop(4).chunked(2).mapNotNull { if (it.length == 2) it.toIntOrNull(16) else null }.toIntArray()
        }

        fun parseDtcs(raw: String, mode: String, can: Boolean): List<String>? {
            val header = if (mode == "03") "43" else "47"
            val lines = raw.split('\r', '\n').map { it.replace(" ", "").uppercase() }
                .filter { it.isNotEmpty() && !it.startsWith("SEARCHING") }
            if (lines.any { it == "NODATA" }) return emptyList()

            val messages = mutableListOf<String>()
            val parts = lines.filter { it.length > 2 && it[1] == ':' }
            if (parts.isNotEmpty()) {
                val joined = parts.joinToString("") { it.substring(2) }
                val length = lines.firstOrNull { it.length == 3 && it.toIntOrNull(16) != null }
                    ?.toInt(16)
                messages += if (length != null) joined.take(length * 2) else joined
            }
            messages += lines.filter { it.contains(header) }

            val valid = messages.filter { it.contains(header) }
            if (valid.isEmpty()) return null

            val codes = linkedSetOf<String>()
            for (m in valid) {
                val idx = m.indexOf(header)
                if (idx < 0) continue
                var data = m.substring(idx + 2)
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
