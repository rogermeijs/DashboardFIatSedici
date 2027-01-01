// ... bestaande imports en class-header blijven hetzelfde ...

    private fun tryFuelFrom2100(elm: Elm): Double? {
        // Probeer eerst standaard 2100 op ECM
        val raw = elm.rawService21("7E0", "7E8", "2100") ?: return null
        val hex = raw.replace(" ", "").replace("\r", "").replace("\n", "").uppercase()
        val idx = hex.indexOf("6100")
        if (idx < 0) return null
        val payload = hex.substring(idx + 4)

        // Suzuki ECM: vaak byte 101 (0-based na 61 00)
        val candidates = listOf(101, 100, 99, 50, 48)
        for (byteIndex in candidates) {
            val pos = byteIndex * 2
            if (payload.length >= pos + 2) {
                val v = payload.substring(pos, pos + 2).toIntOrNull(16) ?: continue
                if (v in 1..255) {
                    val pct = (v / 2.55).coerceIn(0.0, 100.0)
                    if (pct in 1.0..99.0) return pct   // negeer pure 0 of 100 als verdacht
                }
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

                // Tankniveau
                val fuelFrom2f = elm.pid("2F", 1)?.let { it[0] * 100.0 / 255 }
                if (fuelFrom2f != null) {
                    data.put("fuelPct", fuelFrom2f)
                } else if (cycle % 15 == 0) {
                    tryFuelFrom2100(elm)?.let { data.put("fuelPct", it) }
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

            // Body (deuren + lichten) – header 271
            if (cycle % 6 == 0 && bodyMisses < 3) {
                val p = elm.suzuki("271", "671", "08")
                if (p != null && p.size > 50) {
                    bodyMisses = 0
                    data.put("doorsKnown", true)
                    // Byte-offsets kunnen per software iets verschillen; dit zijn de meest voorkomende
                    data.put("doorFL", (p.getOrNull(39) ?: 0) and 1 != 0)
                    data.put("doorFR", (p.getOrNull(39) ?: 0) and 2 != 0)
                    data.put("trunkOpen", (p.getOrNull(39) ?: 0) and 4 != 0)
                    data.put("doorRR", (p.getOrNull(39) ?: 0) and 64 != 0)
                    data.put("doorRL", (p.getOrNull(39) ?: 0) and 128 != 0)
                    data.put("lowBeam", (p.getOrNull(46) ?: 0) and 1 != 0)
                    data.put("highBeam", (p.getOrNull(46) ?: 0) and 8 != 0)
                    data.put("wiper", (p.getOrNull(51) ?: 0) and 3 != 0)
                } else {
                    bodyMisses++
                }
            }

            // 4WD – eerst oude header, dan nieuwe
            if (cycle % 6 == 3 && awdMisses < 3) {
                var got = false
                val pOld = elm.suzuki("262", "662", "08")
                if (pOld != null && pOld.size > 44) {
                    awdMisses = 0
                    data.put("awd", (pOld[43] * 256 + pOld[44]) / 256.0)
                    data.put("awdMode", if ((pOld.getOrNull(26) ?: 0) and 2 != 0) "2WD" else "AUTO")
                    got = true
                }
                if (!got) {
                    // Nieuwere 4WD controller (UDS)
                    val pNew = elm.udsRead("772", "782", "1000")
                    if (pNew != null && pNew.isNotEmpty()) {
                        awdMisses = 0
                        // Placeholder – exacte mapping later finetunen met jouw test-output
                        data.put("awdMode", "AUTO")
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

// ... rest van de class (readDtcs, status, js, closeSocket, onDestroy) blijft hetzelfde
