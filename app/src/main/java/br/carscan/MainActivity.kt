package br.carscan

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors

class MainActivity : Activity() {

    private val spp: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    private val worker = Executors.newSingleThreadExecutor()
    @Volatile private var running = false
    private var socket: BluetoothSocket? = null
    private var elm: Elm327? = null
    private var lastCsv: String? = null
    private var lastCsvName: String? = null

    private lateinit var status: TextView
    private lateinit var out: TextView
    private lateinit var scroll: ScrollView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(16, 16, 16, 16) }
        // Android 15+ desenha por baixo das barras do sistema: afasta o conteudo delas
        root.setOnApplyWindowInsetsListener { v, insets ->
            if (Build.VERSION.SDK_INT >= 30) {
                val b = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                v.setPadding(b.left + 16, b.top + 16, b.right + 16, b.bottom + 16)
            } else {
                @Suppress("DEPRECATION")
                v.setPadding(insets.systemWindowInsetLeft + 16, insets.systemWindowInsetTop + 16,
                    insets.systemWindowInsetRight + 16, insets.systemWindowInsetBottom + 16)
            }
            insets
        }
        val title = TextView(this).apply { text = "Car Scan"; textSize = 22f; setTypeface(typeface, Typeface.BOLD) }
        root.addView(title)
        status = TextView(this).apply { text = "Desconectado"; textSize = 15f; setPadding(0, 4, 0, 8) }
        root.addView(status)

        // botoes em grade (4 por linha), todos visiveis sem rolar
        fun row(vararg buttons: Pair<String, () -> Unit>): LinearLayout {
            val l = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for ((label, action) in buttons) {
                l.addView(Button(this).apply {
                    text = label; textSize = 12f; isAllCaps = false; setPadding(4, 0, 4, 0)
                    setOnClickListener { action() }
                }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            }
            return l
        }
        root.addView(row("Conectar" to ::pickDevice, "Info" to { job(::info) }, "Falhas" to { job(::dtcs) },
            "Freeze frame" to { job(::freeze) }))
        root.addView(row("Ao vivo" to { job(::live) }, "Partida" to { job(::crank) }, "Renault" to { job(::renault) },
            "Módulos" to { job(::modules) }))
        root.addView(row("PARAR" to { running = false }, "Salvar CSV" to ::saveCsv, "Apagar falhas" to ::confirmClear))

        out = TextView(this).apply { typeface = Typeface.MONOSPACE; textSize = 13f; setTextIsSelectable(true) }
        scroll = ScrollView(this).apply { addView(out) }
        root.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)

        print("Car Scan - leitor OBD2 para ELM327\n\n1. Pareie o ELM327 nas configurações de Bluetooth do Android (senha 1234 ou 0000).\n" +
            "2. Ligue a chave do carro.\n3. Toque em Conectar.\n")
    }

    override fun onDestroy() {
        running = false
        try { socket?.close() } catch (_: Exception) {}
        worker.shutdownNow()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- UI helpers
    private fun ui(f: () -> Unit) = runOnUiThread(f)
    private fun print(s: String) = ui { out.append(s + "\n"); scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) } }
    private fun show(s: String) = ui { out.text = s }
    private fun setStatus(s: String) = ui { status.text = s }

    private fun job(f: (Elm327) -> Unit) {
        val e = elm
        if (e == null) { print("Conecte ao ELM327 primeiro."); return }
        if (running) { print("Aguarde ou toque em PARAR."); return }
        running = true
        worker.execute {
            try { f(e) } catch (ex: Exception) { print("Erro: ${ex.message}") } finally {
                running = false
                try { Obd.resetHeaders(e) } catch (_: Exception) {}
            }
        }
    }

    // ---------------------------------------------------------------- Bluetooth
    @SuppressLint("MissingPermission")
    private fun pickDevice() {
        if (Build.VERSION.SDK_INT >= 31 && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), 1)
            return
        }
        val adapter: BluetoothAdapter? = (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter
        if (adapter == null || !adapter.isEnabled) { print("Ligue o Bluetooth do celular."); return }
        val devices: List<BluetoothDevice> = adapter.bondedDevices.toList()
        if (devices.isEmpty()) { print("Nenhum aparelho pareado. Pareie o ELM327 nas configurações de Bluetooth."); return }
        val names = devices.map { "${it.name ?: "?"}\n${it.address}" }.toTypedArray()
        AlertDialog.Builder(this).setTitle("Escolha o ELM327")
            .setItems(names) { _, i -> connect(devices[i]) }.show()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) pickDevice()
        else print("Sem permissão de Bluetooth não dá para conectar.")
    }

    @SuppressLint("MissingPermission")
    private fun connect(dev: BluetoothDevice) {
        if (running) return
        running = true
        setStatus("Conectando a ${dev.name}...")
        worker.execute {
            try {
                try { socket?.close() } catch (_: Exception) {}
                val s = try {
                    dev.createRfcommSocketToServiceRecord(spp).also { it.connect() }
                } catch (e: Exception) {
                    dev.createInsecureRfcommSocketToServiceRecord(spp).also { it.connect() }
                }
                socket = s
                val e = Elm327(s.inputStream, s.outputStream)
                val (ver, first) = e.init()
                elm = e
                setStatus("Conectado: $ver | ${e.protocolName()}")
                print("Adaptador: $ver")
                if (e.parse(first).isEmpty()) print("Aviso: o carro não respondeu (${first.joinToString(" ")}). Chave ligada?")
                else print("Carro respondeu. Pronto.")
            } catch (ex: Exception) {
                setStatus("Falha ao conectar")
                print("Não conectou: ${ex.message}")
            } finally {
                running = false
            }
        }
    }

    // ---------------------------------------------------------------- Funcoes
    private fun info(e: Elm327) {
        show("Lendo informações...\n")
        print("Protocolo: ${e.protocolName()}")
        val v = e.batteryVoltage()
        print("Tensão bateria: ${v ?: "?"} V")
        if (v != null && v < 12.2) print("  -> baixa com motor desligado (bateria fraca?)")
        if (v != null && v > 14.8) print("  -> alta: verificar regulador do alternador")
        print("VIN: ${Obd.readVin(e) ?: "não informado"}")
        Obd.readPid(e, 0x01)?.let { print("${it.name}: ${it.value}") }
        Obd.readPid(e, 0x03)?.let { print("${it.name}: ${it.value}") }
        val pids = Obd.supportedPids(e)
        print("\nPIDs suportados (${pids.size}):")
        for (p in pids) print("  01%02X  %s".format(p, Obd.PIDS[p]?.name ?: "(sem decodificação)"))
    }

    private fun dtcs(e: Elm327) {
        show("Códigos de falha da injeção (padrão OBD2)\n")
        for ((mode, label) in listOf(3 to "GRAVADOS", 7 to "PENDENTES (ainda não confirmados)", 0x0A to "PERMANENTES")) {
            val r = Obd.readDtcs(e, mode)
            print("\n$label:")
            if (r.isEmpty()) print("  (sem resposta)")
            for ((ecu, codes) in r) print("  módulo $ecu: ${if (codes.isEmpty()) "nenhum" else codes.joinToString(", ")}")
        }
        print("\nDica: use também 'Módulos' para ver falhas do imobilizador, ABS etc.")
    }

    private fun freeze(e: Elm327) {
        show("Freeze frame (foto dos sensores no momento da falha)\n")
        val d = Obd.firstEcu(e.query("020200"), 0x42)
        if (d == null || d.size < 5 || (d[3] == 0 && d[4] == 0)) { print("Nenhum freeze frame gravado."); return }
        print("Gerado pelo código ${Obd.dtcToStr(d[3], d[4])}:")
        for (p in Obd.supportedPids(e, 2)) {
            if (!running) break
            Obd.readPid(e, p, 2)?.let { print("  %-24s %s %s".format(it.name, Obd.fmt(it.value), it.unit)) }
        }
    }

    private val stamp get() = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())

    private fun live(e: Elm327) {
        show("Buscando sensores suportados...")
        val pids = Obd.supportedPids(e).filter { it in Obd.PIDS || it == 0x03 }
        val csv = StringBuilder("hora;bateria_V;" + pids.joinToString(";") { Obd.PIDS[it]?.name ?: "01%02X".format(it) } + "\n")
        while (running) {
            val t0 = System.currentTimeMillis()
            val v = e.batteryVoltage()
            val sb = StringBuilder("AO VIVO  (toque PARAR para terminar)\n\n")
            sb.append("%-24s %s V\n".format("Tensão bateria", v ?: "?"))
            val row = mutableListOf(stamp, (v ?: "").toString())
            for (p in pids) {
                if (!running) break
                val r = Obd.readPid(e, p)
                row.add(r?.let { Obd.fmt(it.value) } ?: "")
                if (r != null) sb.append("%-24s %s %s\n".format(r.name, Obd.fmt(r.value), r.unit))
            }
            csv.append(row.joinToString(";")).append("\n")
            sb.append("\nciclo: ${System.currentTimeMillis() - t0} ms")
            show(sb.toString())
        }
        keepCsv("aovivo", csv.toString())
    }

    private fun crank(e: Elm327) {
        show("Preparando modo partida...")
        val extra = mutableListOf<String>()
        if (e.isCan) {
            Obd.selectRenault(e)
            for (did in RenaultDuster.CRANK_DIDS) if (Obd.readRenault(e, did) != null) extra.add(did)
        }
        val extraNames = extra.flatMap { d -> RenaultDuster.BY_DID[d].orEmpty().map { it.name } }
        show("MODO PARTIDA\nCom a chave ligada e o motor parado, dê a partida agora.\nToque PARAR quando terminar.\n" +
            (if (extra.isEmpty()) "" else "Sinais Renault: ${extraNames.joinToString(", ")}\n") + "\n")
        val csv = StringBuilder("hora;bateria_V;rpm;temp_agua_C;temp_ar_C" +
            extraNames.joinToString("") { ";$it" } + "\n")
        var maxRpm = 0.0; var minV = 99.0; var n = 0
        val syncSeen = mutableSetOf<String>()
        var lossFirst: Double? = null; var lossLast: Double? = null
        while (running) {
            val v = e.batteryVoltage()
            val vals = listOf(0x0C, 0x05, 0x0F).map { Obd.readPid(e, it)?.value }
            val ext = mutableListOf<Pair<RSig, Double>>()
            for (did in extra) { if (!running) break; Obd.readRenault(e, did)?.let { ext.addAll(it) } }
            val t = stamp
            csv.append("$t;${v ?: ""};" + vals.joinToString(";") { it?.let(Obd::fmt) ?: "" } +
                ext.joinToString("") { ";" + Obd.fmt(it.second) } + "\n")
            n++
            if (v != null) minV = minOf(minV, v)
            (vals[0] as? Double)?.let { maxRpm = maxOf(maxRpm, it) }
            for ((sig, x) in ext) {
                if (sig.did == "2016" || sig.did == "2014") syncSeen.add("${sig.name}=${Obd.fmt(x)}")
                if (sig.did == "2162") { if (lossFirst == null) lossFirst = x; lossLast = x }
            }
            print("$t  bat ${v ?: "?"}V  rpm ${vals[0]?.let(Obd::fmt) ?: "-"}  água ${vals[1]?.let(Obd::fmt) ?: "-"}  ar ${vals[2]?.let(Obd::fmt) ?: "-"}" +
                ext.joinToString("") { "\n   ${it.first.name}: ${Obd.fmt(it.second)} ${it.first.unit}" })
        }
        print("\nResumo: $n leituras, tensão mínima ${if (minV < 99) minV else "?"} V, rpm máximo ${Obd.fmt(maxRpm)}.")
        if (n > 0 && maxRpm == 0.0) print("RPM ficou em 0: a central NÃO viu o motor girar -> sensor de rotação, chicote ou conector.")
        else if (maxRpm in 1.0..399.0) print("A central viu o motor girar e ele não pegou -> sinal de rotação OK; suspeitar de combustível ou ignição.")
        if (minV < 9.6) print("Tensão caiu abaixo de 9,6 V: bateria/cabos fracos podem atrapalhar a partida.")
        if (syncSeen.isNotEmpty()) print("Estados de sincronismo vistos: ${syncSeen.joinToString(", ")}")
        val lf = lossFirst; val ll = lossLast
        if (lf != null && ll != null && ll > lf) print("O contador de perdas de sincronismo AUMENTOU (${Obd.fmt(lf)} -> ${Obd.fmt(ll)}): a central perdeu o sinal de rotação/fase durante a partida.")
        keepCsv("partida", csv.toString())
    }

    private fun renault(e: Elm327) {
        if (!e.isCan) { show("Os comandos Renault só funcionam em rede CAN."); return }
        show("Procurando sinais Renault na injeção (7E0)...\nFonte: OBDb/Renault-Duster, CC BY-SA 4.0\n")
        Obd.selectRenault(e)
        val ok = mutableListOf<String>()
        for (did in RenaultDuster.BY_DID.keys) {
            if (!running) return
            if (Obd.readRenault(e, did) != null) ok.add(did)
        }
        print("${ok.size} de ${RenaultDuster.BY_DID.size} comandos responderam.")
        if (ok.isEmpty()) { print("A central do seu carro não respondeu a esses comandos."); return }
        val names = ok.flatMap { d -> RenaultDuster.BY_DID[d].orEmpty().map { "${it.name} (${it.unit})" } }
        val csv = StringBuilder("hora;" + names.joinToString(";") + "\n")
        while (running) {
            val t0 = System.currentTimeMillis()
            val sb = StringBuilder("RENAULT - INJEÇÃO (toque PARAR para terminar)\n\n")
            val row = mutableListOf(stamp)
            for (did in ok) {
                if (!running) break
                val r = Obd.readRenault(e, did)
                val sigs = RenaultDuster.BY_DID[did].orEmpty()
                for (sig in sigs) {
                    val x = r?.firstOrNull { it.first === sig }?.second
                    row.add(x?.let(Obd::fmt) ?: "")
                    sb.append("%-34s %s %s\n".format(sig.name, x?.let(Obd::fmt) ?: "-", sig.unit))
                }
            }
            csv.append(row.joinToString(";")).append("\n")
            sb.append("\nciclo: ${System.currentTimeMillis() - t0} ms\nDados: OBDb (CC BY-SA 4.0)")
            show(sb.toString())
        }
        keepCsv("renault", csv.toString())
    }

    private fun modules(e: Elm327) {
        show("Procurando módulos (endereços Renault/Dacia)...\n")
        if (!e.isCan) { print("A varredura só funciona em carros com rede CAN."); return }
        val found = mutableListOf<Triple<String, String, String>>()
        for ((tx, pair) in Obd.RENAULT_MODULES) {
            if (!running) break
            val (rx, name) = pair
            val ok = Obd.moduleAlive(e, tx, rx)
            print("  %-30s %s".format(name, if (ok) "RESPONDEU" else "-"))
            if (ok) found.add(Triple(tx, rx, name))
        }
        print("\nFalhas por módulo:")
        for ((tx, rx, name) in found) {
            if (!running) break
            e.send("ATSH$tx"); e.send("ATCRA$rx")
            val r = Obd.moduleDtcs(e)
            print(when {
                r == null -> "  $name: não respondeu ao pedido de falhas"
                r.second.isEmpty() -> "  $name: nenhuma falha"
                else -> "  $name:\n    " + r.second.joinToString("\n    ")
            })
        }
    }

    private fun confirmClear() {
        val e = elm ?: run { print("Conecte primeiro."); return }
        AlertDialog.Builder(this).setTitle("Apagar falhas?")
            .setMessage("Isso apaga os códigos, o freeze frame e os testes de prontidão. Anote tudo antes.")
            .setPositiveButton("Apagar") { _, _ -> job { print("Resposta: ${it.send("04").joinToString(" ")}") } }
            .setNegativeButton("Cancelar", null).show()
        if (e.protocol.isEmpty()) print("Aviso: protocolo não detectado.")
    }

    // ---------------------------------------------------------------- CSV
    private fun keepCsv(prefix: String, content: String) {
        lastCsv = content
        lastCsvName = "carscan_${prefix}_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())}.csv"
        ui { saveCsv() }
    }

    private fun saveCsv() {
        val content = lastCsv ?: run { print("Nenhuma gravação ainda (use Ao vivo ou Partida)."); return }
        val name = lastCsvName ?: "carscan.csv"
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                val cv = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, "text/csv")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/CarScan")
                }
                val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)!!
                contentResolver.openOutputStream(uri)!!.use { it.write(content.toByteArray()) }
                print("CSV salvo em Downloads/CarScan/$name")
            } else {
                val f = File(getExternalFilesDir(null), name)
                f.writeText(content)
                print("CSV salvo em ${f.absolutePath}")
            }
            lastCsv = null
        } catch (ex: Exception) {
            print("Não salvou o arquivo (${ex.message}). Compartilhando como texto.")
            startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"; putExtra(Intent.EXTRA_TEXT, content); putExtra(Intent.EXTRA_SUBJECT, name)
            }, "Enviar CSV"))
        }
    }
}
