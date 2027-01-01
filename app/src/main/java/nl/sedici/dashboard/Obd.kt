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
