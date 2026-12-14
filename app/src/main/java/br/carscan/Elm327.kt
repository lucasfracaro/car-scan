package br.carscan

import java.io.InputStream
import java.io.OutputStream

/** Comunicacao com o adaptador ELM327 (mesma logica do desktop/obd_scan.py). */
class Elm327(private val input: InputStream, private val output: OutputStream) {

    var protocol: String = ""
        private set
    var isCan: Boolean = false
        private set
    var log: ((String) -> Unit)? = null

    private val errors = listOf(
        "NO DATA", "UNABLE TO CONNECT", "CAN ERROR", "BUS ERROR", "BUS BUSY", "STOPPED",
        "ERROR", "?", "FB ERROR", "DATA ERROR", "BUFFER FULL", "<RX ERROR"
    )

    @Synchronized
    fun send(cmd: String, timeoutMs: Long = 5000): List<String> {
        while (input.available() > 0) input.read()
        output.write((cmd + "\r").toByteArray(Charsets.US_ASCII))
        output.flush()
        val sb = StringBuilder()
        val end = System.currentTimeMillis() + timeoutMs
        val buf = ByteArray(256)
        while (System.currentTimeMillis() < end) {
            if (input.available() > 0) {
                val n = input.read(buf)
                if (n > 0) sb.append(String(buf, 0, n, Charsets.US_ASCII))
                if (sb.contains('>')) break
            } else {
                Thread.sleep(5)
            }
        }
        val lines = sb.toString().replace(">", "").replace("\r", "\n").split("\n")
            .map { it.trim() }
            .filter {
                it.isNotEmpty() && it != cmd && !it.startsWith("SEARCHING") && !it.startsWith("BUS INIT")
            }
        log?.invoke(">> $cmd  << ${lines.joinToString(" | ")}")
        return lines
    }

    /** Inicializa o adaptador. Devolve a versao e a resposta ao primeiro pedido (0100). */
    fun init(): Pair<String, List<String>> {
        send("ATZ", 3000)
        Thread.sleep(500)
        for (c in listOf("ATE0", "ATL0", "ATS1", "ATH1", "ATAT1", "ATSP0")) send(c)
        val version = send("ATI").joinToString(" ")
        val first = send("0100", 10000)
        protocol = send("ATDPN").joinToString("").uppercase().trimStart('A')
        isCan = protocol in setOf("6", "7", "8", "9", "A", "B", "C")
        return version to first
    }

    fun protocolName(): String = send("ATDP").joinToString(" ")

    fun batteryVoltage(): Double? =
        send("ATRV").firstOrNull()?.uppercase()?.replace("V", "")?.trim()?.toDoubleOrNull()

    /** Agrupa os bytes de dados por modulo. Chave = cabecalho de quem respondeu (ex.: 7E8). */
    fun parse(lines: List<String>): Map<String, List<Int>> {
        val out = LinkedHashMap<String, List<Int>>()
        val frames = LinkedHashMap<String, MutableList<List<Int>>>()
        for (line in lines) {
            val up = line.uppercase()
            if (errors.any { up.startsWith(it) }) continue
            val toks = up.split(Regex("\\s+")).filter { it.isNotEmpty() }
            if (toks.isEmpty()) continue
            try {
                if (isCan) {
                    if (toks[0].length == 3) {
                        frames.getOrPut(toks[0]) { mutableListOf() }
                            .add(toks.drop(1).map { it.toInt(16) })
                    } else if (toks.size > 4) {
                        frames.getOrPut(toks.take(4).joinToString("")) { mutableListOf() }
                            .add(toks.drop(4).map { it.toInt(16) })
                    }
                } else {
                    val b = toks.map { it.toInt(16) }
                    if (b.size < 5) continue
                    val ecu = "%02X".format(b[2])
                    out[ecu] = (out[ecu] ?: emptyList()) + b.subList(3, b.size - 1)
                }
            } catch (e: NumberFormatException) {
                continue
            }
        }
        // remontagem ISO-TP
        for ((ecu, fl) in frames) {
            var payload = mutableListOf<Int>()
            var length: Int? = null
            for (f in fl) {
                if (f.isEmpty()) continue
                when (f[0] shr 4) {
                    0 -> { length = f[0] and 0x0F; payload = f.drop(1).take(length).toMutableList() }
                    1 -> if (f.size > 1) {
                        length = ((f[0] and 0x0F) shl 8) or f[1]; payload = f.drop(2).toMutableList()
                    }
                    2 -> payload.addAll(f.drop(1))
                }
            }
            out[ecu] = if (length != null) payload.take(length) else payload
        }
        return out
    }

    fun query(cmd: String, timeoutMs: Long = 5000) = parse(send(cmd, timeoutMs))
}
