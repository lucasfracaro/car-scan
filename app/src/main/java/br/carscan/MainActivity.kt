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
import java.io.IOException
import java.util.UUID
import java.util.concurrent.Executors

class MainActivity : Activity() {

    private val spp: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    private val worker = Executors.newSingleThreadExecutor()
    private val gate = JobGate()
    private val running: Boolean get() = gate.isRunning
    private var socket: BluetoothSocket? = null
    private var elm: Elm327? = null
    private var adapterVersion = ""
    @Volatile private var device: BluetoothDevice? = null
    private val caps by lazy { DiscoveryCache(File(filesDir, "capacidades.properties")) }
    private val store by lazy { SessionStore(File(filesDir, "sessions")) }
    /** Gravacao em andamento (para o botao Marcar giro). */
    @Volatile private var current: Session? = null
    @Volatile private var lastSession: File? = null
    /** Sessoes ainda nao exportadas para Downloads (recuperadas ou com falha ao exportar). */
    private val pending = linkedSetOf<File>()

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
        root.addView(row("PARAR" to ::stopJob, "Marcar giro" to ::markAttempt, "Salvar CSV" to ::saveCsv,
            "Apagar falhas" to ::confirmClear))
        root.addView(row("Preparar partida (com o carro funcionando)" to { job(::prepare) }))

        out = TextView(this).apply { typeface = Typeface.MONOSPACE; textSize = 13f; setTextIsSelectable(true) }
        scroll = ScrollView(this).apply { addView(out) }
        root.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)

        print("Car Scan - leitor OBD2 para ELM327\n\n1. Pareie o ELM327 nas configurações de Bluetooth do Android (senha 1234 ou 0000).\n" +
            "2. Ligue a chave do carro.\n3. Toque em Conectar.\n")
        recoverSessions()
    }

    /** Gravacoes que ficaram abertas (app fechado no meio) sao marcadas como incompletas e mantidas. */
    private fun recoverSessions() = worker.execute {
        try {
            store.recoverIncomplete()
            for (s in store.unexportedIncomplete()) {
                synchronized(pending) { pending.add(s.dir) }
                print("Gravação interrompida recuperada: ${s.id}. Os dados até a interrupção foram mantidos; toque em Salvar CSV para exportar.")
            }
        } catch (ex: Exception) {
            print("Não consegui verificar gravações anteriores: ${ex.message}")
        }
    }

    override fun onDestroy() {
        gate.stop()
        current?.close("app fechado", complete = false)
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
        if (!gate.tryStart()) { busy(); return }
        worker.execute {
            try { f(e) } catch (ex: Exception) { print("Erro: ${ex.message}") } finally {
                try { Obd.resetHeaders(elm ?: e) } catch (_: Exception) {}
                gate.finish() // so libera nova tarefa depois de fechar arquivos e restaurar o adaptador
            }
        }
    }

    private fun busy() = print(if (gate.state == JobGate.State.STOPPING) "Finalizando a tarefa anterior, aguarde." else "Aguarde ou toque em PARAR.")

    private fun stopJob() {
        if (gate.state == JobGate.State.RUNNING) print("Parando... (os dados ficam salvos)")
        gate.stop()
    }

    private fun markAttempt() {
        val s = current
        if (s == null || s.kind != "partida") { print("Use \"Marcar giro\" durante o modo Partida."); return }
        val id = s.toggleAttempt()
        if (id != null) { print("\n>>> TENTATIVA $id: girando. Toque em \"Marcar giro\" de novo ao soltar a chave.\n"); return }
        val ended = s.lastAttempt?.id ?: return
        print("\n<<< Fim da tentativa $ended.\n")
        val labels = arrayOf("Pegou", "Não pegou", "Inconclusiva")
        val values = arrayOf(Outcome.STARTED, Outcome.NOT_STARTED, Outcome.INCONCLUSIVE)
        AlertDialog.Builder(this).setTitle("Tentativa $ended: o motor pegou?")
            .setItems(labels) { _, i -> s.setOutcome(ended, values[i]); print("Tentativa $ended: ${labels[i]}") }
            .setNegativeButton("Depois", null).show()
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
        if (!gate.tryStart()) { busy(); return }
        setStatus("Conectando a ${dev.name}...")
        worker.execute {
            try {
                val (e, ver, first) = open(dev)
                elm = e
                adapterVersion = ver
                device = dev
                val ecuOk = e.parse(first).isNotEmpty()
                setStatus("Adaptador: $ver | ${e.protocolName()} | ECU ${if (ecuOk) "respondeu" else "sem resposta"}")
                print("Adaptador: $ver")
                if (!ecuOk) print("Aviso: o adaptador conectou, mas a central não respondeu (${first.joinToString(" ")}). Chave ligada?")
                else print("Carro respondeu. Pronto.")
            } catch (ex: Exception) {
                setStatus("Falha ao conectar")
                print("Não conectou: ${ex.message}")
            } finally {
                gate.finish()
            }
        }
    }

    /** Abre o Bluetooth e inicializa o ELM327. */
    @SuppressLint("MissingPermission")
    private fun open(dev: BluetoothDevice): Triple<Elm327, String, List<String>> {
        try { socket?.close() } catch (_: Exception) {}
        val s = try {
            dev.createRfcommSocketToServiceRecord(spp).also { it.connect() }
        } catch (e: Exception) {
            dev.createInsecureRfcommSocketToServiceRecord(spp).also { it.connect() }
        }
        socket = s
        val e = Elm327(s.inputStream, s.outputStream)
        val (ver, first) = e.init()
        return Triple(e, ver, first)
    }

    /** Usado pelo modo Partida quando o Bluetooth cai: reabre o mesmo adaptador. */
    private fun reconnect(): Elm327? {
        val dev = device ?: return null
        print("Bluetooth caiu; tentando reconectar...")
        val (e, _, _) = open(dev)
        elm = e
        print("Reconectado.")
        return e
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

    private fun meta(e: Elm327) = mapOf("protocol" to e.protocol, "adapter" to adapterVersion,
        "device" to "${Build.MANUFACTURER} ${Build.MODEL}", "android" to Build.VERSION.RELEASE)

    /**
     * Abre uma sessao em disco antes de ler qualquer coisa e garante (finally) que ela seja fechada e
     * exportada, mesmo se a comunicacao cair no meio.
     */
    private fun record(e: Elm327, kind: String, cols: List<Column>, body: (Session) -> Unit) {
        val s = store.start(kind, cols, meta(e))
        current = s
        var reason = "parado pelo usuário"
        var complete = true
        try {
            body(s)
        } catch (ex: Exception) {
            complete = false
            reason = if (ex is IOException) "conexão Bluetooth perdida: ${ex.message}" else "erro: ${ex.message}"
            s.event(if (ex is IOException) "DISCONNECT" else "ERROR", ex.toString())
            print("Erro: ${ex.message}. As leituras até aqui foram salvas.")
        } finally {
            s.close(reason, complete)
            current = null
            export(s.dir)
        }
    }

    /** Grava uma leitura na sessao e na celula da linha; queda do Bluetooth interrompe a gravacao. */
    private fun take(s: Session, cells: MutableMap<String, Cell>, id: String, unit: String, q: QueryResult, value: Any?) {
        s.sample(id, unit, q.status, value, q)
        cells[id] = Cell(value, q.status)
        if (q.status == QueryStatus.TRANSPORT_ERROR) throw IOException(q.error ?: "Bluetooth")
    }

    private fun live(e: Elm327) {
        show("Buscando sensores suportados...")
        val pids = Obd.supportedPids(e).filter { it in Obd.PIDS || it == 0x03 }
        val cols = listOf(Column("tensao_adaptador", "Tensão adaptador ATRV", "V")) + pids.map {
            Column("pid_01%02X".format(it), Obd.PIDS[it]?.name ?: "Sistema combustivel", Obd.PIDS[it]?.unit ?: "")
        }
        record(e, "aovivo", cols) { s ->
            while (running) {
                val t0 = System.currentTimeMillis()
                val wall = s.wallMs(); val ms = s.elapsedMs()
                val cells = LinkedHashMap<String, Cell>()
                val sb = StringBuilder("AO VIVO  (toque PARAR para terminar)\n\n")
                try {
                    val (vq, v) = e.adapterVoltage()
                    take(s, cells, "tensao_adaptador", "V", vq, v)
                    sb.append("%-24s %s V\n".format("Tensão bateria", v ?: vq.status.name))
                    for (p in pids) {
                        if (!running) break
                        val r = Obd.queryPid(e, p)
                        take(s, cells, "pid_01%02X".format(p), r.reading?.unit ?: "", r.query, r.reading?.value)
                        val name = Obd.PIDS[p]?.name ?: "Sistema combustivel"
                        sb.append("%-24s %s %s\n".format(name, r.reading?.let { Obd.fmt(it.value) } ?: r.status.name, r.reading?.unit ?: ""))
                    }
                } finally {
                    s.row(cells, wall, ms)
                }
                sb.append("\nciclo: ${System.currentTimeMillis() - t0} ms")
                show(sb.toString())
            }
        }
    }

    /** Descoberta separada (BUG-04): guarda o que a central responde para a Partida comecar sem esperar. */
    private fun prepare(e: Elm327) {
        show("Preparando o modo Partida (somente leitura)...\nIdeal: motor funcionando ou chave ligada.\n")
        val c = Discovery.run(e, readVin = true)
        caps.save(c)
        print("Protocolo ${c.protocol}. PIDs de partida suportados: " +
            Discovery.CRANK_PIDS.filter { it in c.pids || it == 0x0C }.joinToString(", ") { "01%02X".format(it) })
        print("Sinais Renault que responderam (${c.dids.size}):")
        for (d in c.dids) RenaultDuster.BY_DID[d].orEmpty().forEach { print("  22$d  ${it.name}") }
        if (c.failed.isNotEmpty()) {
            print("Não responderam (não serão lidos na Partida):")
            for ((k, v) in c.failed) print("  $k: $v")
        }
        print("\nPronto. O modo Partida vai usar essa lista e já começar gravando.")
    }

    private fun crank(e: Elm327) {
        show("Preparando modo partida...")
        val c = caps.get(e.protocol) ?: run {
            print("Sem preparação salva para este protocolo: fazendo uma rápida agora. Depois use \"Preparar partida\" com o carro funcionando.")
            Discovery.run(e, timeoutMs = 300, budgetMs = 4000).also { caps.save(it) }
        }
        if (e.isCan && c.dids.isNotEmpty() && !Obd.selectRenault(e)) print("Aviso: o adaptador não confirmou o cabeçalho 7E0.")
        val s = store.start("partida", CrankProfile.columns(c), meta(e) + mapOf("capacidades" to c.savedAt))
        s.event("PROFILE", "Partida rápida; DIDs ${c.dids.joinToString(" ")}; sem resposta: " +
            c.failed.entries.joinToString(" ") { "${it.key}=${it.value}" })
        current = s
        val extraNames = c.dids.flatMap { d -> RenaultDuster.BY_DID[d].orEmpty().map { it.name } }
        show("MODO PARTIDA / VIGIA (gravando em disco)\n" +
            "Pode deixar ligado enquanto desliga e religa o carro: a ECU sumir com a chave desligada é normal.\n" +
            "1. Toque em \"Marcar giro\" no momento em que girar a chave.\n" +
            "2. Toque em \"Marcar giro\" de novo ao soltar e diga se pegou.\n3. Toque PARAR quando terminar.\n" +
            "Deixe a tela ligada e o app aberto durante a gravação.\n" +
            (if (extraNames.isEmpty()) "" else "Sinais Renault: ${extraNames.joinToString(", ")}\n") + "\n")
        val report = try {
            CrankCapture(e, s, c, reconnect = ::reconnect).run({ running }) { print(it) }
        } finally {
            current = null
        }
        print("")
        report.summary().forEach(::print)
        export(s.dir)
    }

    private fun renault(e: Elm327) {
        if (!e.isCan) { show("Os comandos Renault só funcionam em rede CAN."); return }
        show("Procurando sinais Renault na injeção (7E0)...\nFonte: OBDb/Renault-Duster, CC BY-SA 4.0\n")
        Obd.selectRenault(e)
        val ok = mutableListOf<String>()
        for (did in RenaultDuster.BY_DID.keys) {
            if (!running) return
            val r = Obd.queryRenault(e, did)
            if (r.status == QueryStatus.TRANSPORT_ERROR) throw IOException(r.query.error ?: "Bluetooth")
            if (r.status == QueryStatus.OK) ok.add(did)
        }
        print("${ok.size} de ${RenaultDuster.BY_DID.size} comandos responderam.")
        if (ok.isEmpty()) { print("A central do seu carro não respondeu a esses comandos."); return }
        val sigs = ok.flatMap { RenaultDuster.BY_DID[it].orEmpty() }
        record(e, "renault", sigs.map { Column(CrankProfile.sigId(it), it.name, it.unit) }) { s ->
            while (running) {
                val t0 = System.currentTimeMillis()
                val wall = s.wallMs(); val ms = s.elapsedMs()
                val cells = LinkedHashMap<String, Cell>()
                val sb = StringBuilder("RENAULT - INJEÇÃO (toque PARAR para terminar)\n\n")
                try {
                    for (did in ok) {
                        if (!running) break
                        val r = Obd.queryRenault(e, did)
                        for (sig in RenaultDuster.BY_DID[did].orEmpty()) {
                            val x = r.values[sig]
                            val st = r.statusOf(sig)
                            s.sample(CrankProfile.sigId(sig), sig.unit, st, x, r.query)
                            cells[CrankProfile.sigId(sig)] = Cell(x, st)
                            sb.append("%-34s %s %s\n".format(sig.name, x?.let(Obd::fmt) ?: st.name, sig.unit))
                        }
                        if (r.status == QueryStatus.TRANSPORT_ERROR) throw IOException(r.query.error ?: "Bluetooth")
                    }
                } finally {
                    s.row(cells, wall, ms)
                }
                sb.append("\nciclo: ${System.currentTimeMillis() - t0} ms\nDados: OBDb (CC BY-SA 4.0)")
                show(sb.toString())
            }
        }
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

    // ---------------------------------------------------------------- Exportacao
    /**
     * Copia os arquivos da sessao (ja gravados na area privada do app) para Downloads/CarScan/<sessao>/.
     * Se falhar, a sessao continua guardada e fica pendente para o botao Salvar CSV.
     */
    private fun export(dir: File): Boolean {
        lastSession = dir
        return try {
            val files = Session.FILES.map { File(dir, it) }.filter { it.exists() }
            if (Build.VERSION.SDK_INT >= 29) {
                for (f in files) {
                    val cv = ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, f.name)
                        put(MediaStore.MediaColumns.MIME_TYPE, if (f.name.endsWith(".csv")) "text/csv" else "text/plain")
                        put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/CarScan/" + dir.name)
                    }
                    val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)
                        ?: throw IOException("sem acesso a Downloads")
                    contentResolver.openOutputStream(uri)!!.use { out -> f.inputStream().use { it.copyTo(out) } }
                }
                print("Gravação salva em Downloads/CarScan/${dir.name}/")
            } else {
                val dest = File(getExternalFilesDir(null), "CarScan/${dir.name}").apply { mkdirs() }
                for (f in files) f.copyTo(File(dest, f.name), overwrite = true)
                print("Gravação salva em ${dest.absolutePath}")
            }
            synchronized(pending) { pending.remove(dir) }
            runCatching { store.markExported(dir) }
            true
        } catch (ex: Exception) {
            synchronized(pending) { pending.add(dir) }
            print("Não exportou (${ex.message}). A gravação continua guardada no app; toque em Salvar CSV para tentar de novo.")
            false
        }
    }

    private fun saveCsv() {
        val dirs = synchronized(pending) { pending.toList() }.ifEmpty { listOfNotNull(lastSession) }
        if (dirs.isEmpty()) { print("Nenhuma gravação ainda (use Ao vivo, Partida ou Renault)."); return }
        Thread {
            for (d in dirs) {
                if (!export(d)) {
                    val content = File(d, "dados.csv").takeIf { it.exists() }?.readText() ?: continue
                    ui {
                        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"; putExtra(Intent.EXTRA_TEXT, content); putExtra(Intent.EXTRA_SUBJECT, d.name)
                        }, "Enviar CSV"))
                    }
                }
            }
        }.start()
    }
}
