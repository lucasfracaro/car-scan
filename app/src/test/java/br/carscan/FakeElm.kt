package br.carscan

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * ELM327 simulado. [responder] recebe o comando e devolve o texto da resposta (sem o prompt),
 * ou null para simular silencio (o prompt nunca chega -> timeout).
 */
class FakeElm(var responder: (String) -> String?) {
    @Volatile var disconnected = false
    /** Bluetooth "morto" sem erro: aceita bytes, nunca responde (available() fica em 0). */
    @Volatile var mute = false
    val commands = mutableListOf<String>()
    private val buffer = ArrayDeque<Byte>()

    val input = object : InputStream() {
        override fun available(): Int {
            if (disconnected) throw IOException("socket closed")
            return synchronized(buffer) { buffer.size }
        }
        override fun read(): Int {
            if (disconnected) throw IOException("socket closed")
            return synchronized(buffer) { buffer.removeFirstOrNull()?.toInt()?.and(0xFF) ?: -1 }
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (disconnected) throw IOException("socket closed")
            synchronized(buffer) {
                var n = 0
                while (n < len && buffer.isNotEmpty()) { b[off + n] = buffer.removeFirst(); n++ }
                return n
            }
        }
    }

    val output = object : OutputStream() {
        private val line = StringBuilder()
        override fun write(b: Int) {
            if (disconnected) throw IOException("socket closed")
            val c = b.toChar()
            if (c == '\r') {
                val cmd = line.toString(); line.clear()
                synchronized(commands) { commands.add(cmd) }
                if (mute) return
                val resp = responder(cmd) ?: return
                when {
                    // "RAW:texto" = bytes sem o prompt (resposta incompleta)
                    resp.startsWith("RAW:") -> push(resp.removePrefix("RAW:"))
                    // "DELAY:ms:texto" = resposta que chega atrasada, depois do prazo do app
                    resp.startsWith("DELAY:") -> {
                        val ms = resp.split(":")[1].toLong()
                        val text = resp.substringAfter(":").substringAfter(":")
                        Thread { Thread.sleep(ms); push(text + "\r\r>") }.start()
                    }
                    else -> push(resp + "\r\r>")
                }
            } else line.append(c)
        }
    }

    /** Coloca bytes na entrada como se o adaptador tivesse mandado agora. */
    fun inject(text: String) = push(text)

    private fun push(text: String) = synchronized(buffer) { text.toByteArray(Charsets.US_ASCII).forEach { buffer.addLast(it) } }

    fun elm(): Elm327 = Elm327(input, output, resyncMs = 30)

    companion object {
        /** Respostas de inicializacao de um adaptador em CAN 11 bits 500 kbps (protocolo 6). */
        fun init(cmd: String): String? = when (cmd) {
            "ATZ" -> "ELM327 v1.5"
            "ATI" -> "ELM327 v1.5"
            "ATDPN" -> "A6"
            "ATDP" -> "AUTO, ISO 15765-4 (CAN 11/500)"
            "0100" -> "7E8 06 41 00 BE 3E B8 11"
            "ATRV" -> "12.4V"
            else -> if (cmd.startsWith("AT")) "OK" else null
        }

        /** Monta uma resposta CAN de quadro unico (ex.: can("7E8", 0x41, 0x0C, 0x03, 0x70)). */
        fun can(rx: String, vararg bytes: Int) =
            "$rx %02X ".format(bytes.size) + bytes.joinToString(" ") { "%02X".format(it) }

        fun rpm(v: Double): String { val raw = (v * 4).toInt(); return can("7E8", 0x41, 0x0C, raw shr 8, raw and 0xFF) }
    }
}
