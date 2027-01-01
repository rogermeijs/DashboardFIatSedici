package nl.sedici.dashboard

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** Praat met een ELM327-adapter. Geen Android-code, dus los te testen. */
class Elm(private val input: InputStream, private val out: OutputStream) {

    private var timeouts = 0
    private var can = true

    /** Stuurt een commando en wacht op de prompt '>'. Null als die niet op tijd komt. */
    fun send(cmd: String, timeoutMs: Long = 2000): String? {
        drain()                                   // oude, te late antwoorden weggooien
        out.write((cmd + "\r").toByteArray(Charsets.US_ASCII))
        out.flush()
        val answer = readUntilPrompt(timeoutMs)
        if (answer == null) {
            // Niet meteen iets nieuws sturen: dat breekt de adapter af. Eerst uitwachten.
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

    /** Suzuki-uitlezing (dienst 21, alleen lezen) bij een module op CAN. Geeft de bytes na "61 xx". */
    fun suzuki(tx: String, rx: String, lid: String): IntArray? {
        if (!can) return null
        send("ATSH$tx"); send("ATCRA$rx")
        val raw = send("21$lid", 3000)
        send("ATSH7DF"); send("ATAR")
        return if (raw == null) null else parseLocal(raw, lid)
    }

    /** Eenmalige proef: ruwe antwoorden van ECM, carrosserie, ABS en 4WD, via CAN en via K-lijn. */
    fun suzukiTest(): String {
        val report = StringBuilder()
        for ((name, tx, rx) in listOf(
            Triple("ECM CAN", "7E0", "7E8"),
            Triple("BCM CAN", "271", "671"),
            Triple("ABS/ESP CAN", "261", "661"),
            Triple("4WD CAN", "262", "662")
        )) {
            send("ATSH$tx"); send("ATCRA$rx")
            report.append("$name: ${send("2108", 3000)?.trim()}\n")
        }
        send("ATSH7DF"); send("ATAR")
        for ((name, address) in listOf("ECM SDS K-lijn" to "12", "BCM K-lijn" to "5A", "4WD K-lijn" to "21")) {
            send("ATSP5"); send("ATSH81${address}F1")
            val init = send("ATFI", 5000)?.trim()
            report.append("$name: $init / ${send("2108", 5000)?.trim()}\n")
            send("ATPC")
        }
        send("ATD"); init()
        connectCar()
        return report.toString()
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
