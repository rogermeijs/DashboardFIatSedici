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
            readUntilPrompt(1500)
            if (++timeouts >= 4) throw IOException("Adapter reageert niet")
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
                Thread.sleep(8)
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

    /** Probeert ruwe service 21-data en geeft hex-regels terug. */
    fun rawService21(tx: String, rx: String, sid: String = "2100"): String? {
        if (!can) return null
        send("ATSH$tx")
        send("ATCRA$rx")
        send("ATFCSH$tx")
        send("ATFCSD300000")
        send("ATFCSM1")
        val raw = send(sid, 2800)
        send("ATSH7DF")
        send("ATAR")
        return raw?.trim()
    }

    /**
     * Suzuki/Sedici-uitlezing (dienst 21, alleen lezen) bij een module op CAN.
     * Geeft de bytes na "61 xx".
     */
    fun suzuki(tx: String, rx: String, lid: String): IntArray? {
        if (!can) return null
        send("ATSH$tx")
        send("ATCRA$rx")
        send("ATFCSH$tx")
        send("ATFCSD300000")
        send("ATFCSM1")
        val raw = send("21$lid", 2500)
        send("ATSH7DF")
        send("ATAR")
        return if (raw == null) null else parseLocal(raw, lid)
    }

    /** UDS-achtige read (bijv. 22 10 00 op 4WD-controller). */
    fun udsRead(tx: String, rx: String, did: String): IntArray? {
        if (!can) return null
        send("ATSH$tx")
        send("ATCRA$rx")
        send("ATFCSH$tx")
        send("ATFCSD300000")
        send("ATFCSM1")
        val raw = send("22$did", 2500)
        send("ATSH7DF")
        send("ATAR")
        if (raw == null) return null
        val clean = raw.replace(" ", "").replace("\r", "").replace("\n", "").uppercase()
        val idx = clean.indexOf("62$did")
        if (idx < 0) return null
        val payload = clean.substring(idx + 2 + did.length)
        return payload.chunked(2).mapNotNull { if (it.length == 2) it.toIntOrNull(16) else null }.toIntArray()
    }

    /**
     * K-Line (ISO 14230 / KWP2000) – zoals SZ Viewer voor 4WD/EMCD/BCM op oudere Suzuki.
     * Probeert fast-init (ATFI) én 5-baud (ATSI), protocol 4 en 5.
     */
    fun klineRead(address: String, lid: String = "08"): IntArray? {
        val raw = klineRaw(address, "21$lid") ?: return null
        if (raw.startsWith("init mislukt") || raw.contains("NO DATA") || raw.contains("ERROR")) return null
        return parseLocal(raw, lid)
    }

    /**
     * Ruwe K-Line response. Probeert meerdere init-methodes.
     * address = ECU-adres, bv. "21" (4WD/EMCD), "5A" (BCM), "29" (ABS).
     */
    fun klineRaw(address: String, cmd: String = "2108"): String? {
        val attempts = listOf(
            // protocol, init-cmd, header
            Triple("5", "ATFI", "81${address}F1"),
            Triple("4", "ATFI", "81${address}F1"),
            Triple("5", "ATSI", "81${address}F1"),
            Triple("4", "ATSI", "81${address}F1"),
            // sommige modules willen tester-adres F1 met andere start
            Triple("5", "ATFI", "80${address}F1"),
            Triple("5", "ATSI", "80${address}F1")
        )
        var lastFail: String? = null
        for ((sp, initCmd, hdr) in attempts) {
            try {
                send("ATPC")
                send("ATSP$sp")
                send("ATH1")
                send("ATE0")
                send("ATSH$hdr")
                val init = send(initCmd, 5000)
                if (init == null || init.contains("ERROR", ignoreCase = true) ||
                    init.contains("UNABLE", ignoreCase = true) || init.contains("BUS INIT", ignoreCase = true) && init.contains("ERROR")) {
                    lastFail = "init $initCmd SP$sp hdr=$hdr: ${init ?: "null"}"
                    continue
                }
                val raw = send(cmd, 3000)?.trim()
                if (raw != null && raw.isNotEmpty() &&
                    !raw.contains("NO DATA", ignoreCase = true) &&
                    !raw.contains("ERROR", ignoreCase = true) &&
                    !raw.contains("UNABLE", ignoreCase = true) &&
                    !raw.contains("BUS INIT", ignoreCase = true)
                ) {
                    restoreCan()
                    return raw
                }
                lastFail = "cmd $cmd SP$sp: ${raw ?: "null"}"
            } catch (e: Exception) {
                lastFail = e.message
            }
        }
        restoreCan()
        return "init mislukt: ${lastFail ?: "onbekend"}"
    }

    private fun restoreCan() {
        try {
            send("ATPC")
            send("ATD")
            init()
            connectCar()
        } catch (_: Exception) {
        }
    }

    /** Uitgebreide scan: CAN + K-Line (fast + 5-baud, meerdere adressen). */
    fun suzukiTest(): String {
        val report = StringBuilder()
        report.append("--- CAN ---\n")
        val canTargets = listOf(
            Triple("ECM", "7E0", "7E8"),
            Triple("TCM/4WD?", "7E1", "7E9"),
            Triple("4WD/AWD?", "7E2", "7EA"),
            Triple("BCM", "271", "671"),
            Triple("4WD-oud", "262", "662"),
            Triple("4WD-nieuw", "772", "782"),
            Triple("ABS", "261", "661"),
            Triple("Cluster", "274", "674"),
            Triple("BCM-alt", "7A0", "7A8")
        )
        val cmds = listOf("2100", "2108", "2101", "2110", "22F190", "221000")
        for ((name, tx, rx) in canTargets) {
            send("ATSH$tx")
            send("ATCRA$rx")
            send("ATFCSH$tx")
            send("ATFCSD300000")
            send("ATFCSM1")
            val hits = mutableListOf<String>()
            for (cmd in cmds) {
                val resp = send(cmd, 1400)?.trim()?.replace("\r", " ")?.replace("\n", " ") ?: ""
                if (resp.isNotEmpty() && !resp.contains("NO DATA") && !resp.contains("ERROR") && !resp.contains("7F")) {
                    hits.add("$cmd=${resp.take(80)}")
                }
            }
            report.append("$name ($tx->$rx): ${if (hits.isEmpty()) "geen data" else hits.joinToString(" | ")}\n")
        }
        send("ATSH7DF")
        send("ATAR")

                // K-Line kort: op deze Sedici faalt bus-init meestal. 4WD komt uit CAN 3B0.
        report.append("--- K-Line (korte probe) ---\n")
        report.append("(Meestal BUS INIT ERROR – 4WD via passieve CAN 3B0)\n")
        val klineTargets = listOf(
            "4WD/EMCD" to "21",
            "ABS" to "29",
            "BCM" to "5A"
        )
        for ((name, addr) in klineTargets) {
            val r = klineRawQuick(addr, "2108")
            report.append("$name (K-$addr): ${(r ?: "geen data").take(90)}\n")
        }
        restoreCan()
        return report.toString()
    }

    /** Eén snelle K-Line poging (SP5+ATFI), voorkomt BT-disconnect. */
    fun klineRawQuick(address: String, cmd: String = "2108"): String? {
        return try {
            send("ATPC")
            send("ATSP5")
            send("ATSH81${address}F1")
            val init = send("ATFI", 3000)
            if (init == null || init.contains("ERROR", ignoreCase = true) ||
                init.contains("UNABLE", ignoreCase = true)
            ) {
                "init mislukt: ${init ?: "null"}"
            } else {
                send(cmd, 2000)?.trim() ?: "geen data"
            }
        } catch (e: Exception) {
            "fout: ${e.message}"
        }
    }

    /** Passieve CAN-monitor (ATMA). */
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
                    Thread.sleep(8)
                }
            }
        } finally {
            try {
                out.write("\r".toByteArray(Charsets.US_ASCII))
                out.flush()
                Thread.sleep(200)
                drain()
            } catch (_: Exception) {
            }
        }

        send("ATPC")
        send("ATD")
        init()
        connectCar()

        if (seen.isEmpty()) return "Passieve CAN-scan: geen frames ontvangen (check protocol/verbinding)."
        val sb = StringBuilder()
        sb.append("Passieve CAN-scan ($totalLines frames, ${seen.size} unieke ID's):\n")
        for ((id, pair) in seen.entries.sortedBy { it.key }) {
            sb.append("$id (${pair.first}x): ${pair.second}\n")
        }
        return sb.toString()
    }


    /**
     * Kort passief meeluisteren op specifieke 11-bit CAN-ID's (bijv. "3B0","3D0").
     * Geeft map id -> laatste payload-hex (spaties).
     */
    fun sampleCanIds(ids: List<String>, durationMs: Long = 900): Map<String, String> {
        val want = ids.map { it.uppercase().replace(" ", "").let { x -> if (x.length >= 3) x.takeLast(3) else x.padStart(3, '0') } }.toSet()
        val last = linkedMapOf<String, String>()
        drain()
        send("ATH1")
        send("ATS1")
        out.write("ATMA\r".toByteArray(Charsets.US_ASCII))
        out.flush()
        val buf = StringBuilder()
        val end = System.currentTimeMillis() + durationMs
        try {
            while (System.currentTimeMillis() < end) {
                if (input.available() > 0) {
                    val c = input.read()
                    if (c == -1) break
                    if (c == '\r'.code || c == '\n'.code) {
                        val line = buf.toString().trim().uppercase()
                        buf.setLength(0)
                        if (line.isEmpty() || line.contains("STOPPED") || line.contains("BUFFER")) continue
                        val parts = line.split(Regex("\\s+")).filter { it.isNotEmpty() }
                        if (parts.size >= 2) {
                            var id = parts[0]
                            if (id.length > 3) id = id.takeLast(3)
                            id = id.padStart(3, '0')
                            if (id in want) {
                                last[id] = parts.drop(1).joinToString(" ")
                            }
                        }
                    } else if (c != '>'.code && c != 0) {
                        buf.append(c.toChar())
                    }
                } else {
                    Thread.sleep(5)
                }
            }
        } finally {
            try {
                out.write("\r".toByteArray(Charsets.US_ASCII))
                out.flush()
                Thread.sleep(150)
                drain()
            } catch (_: Exception) {
            }
        }
        send("ATPC")
        send("ATSP0")
        send("0100", 8000)
        return last
    }

    fun voltage(): Double? {
        val raw = send("ATRV") ?: return null
        val m = Regex("^\\s*(\\d{1,2}\\.\\d)\\s*V\\s*$").find(raw.trim()) ?: return null
        return m.groupValues[1].toDouble()
    }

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
                val length = lines.firstOrNull { it.length == 3 && it.toIntOrNull(16) != null }?.toInt(16)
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
