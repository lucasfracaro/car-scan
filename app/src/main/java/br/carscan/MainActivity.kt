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
import android.os.PowerManager
import android.provider.Settings
import android.net.Uri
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
    private val goodStart by lazy { GoodStart(File(filesDir, AutoService.GOOD_START)) }
    private val store by lazy { SessionStore(File(filesDir, "sessions")) }
    /** Gravacao em andamento (para o botao Marcar giro). */
    @Volatile private var current: Session? = null
    /** A leitura Renault (padrao) esta rodando: outros botoes podem encerra-la. */
    @Volatile private var reading = false
    /** Funcao pedida durante a leitura padrao; comeca quando ela fechar. */
    @Volatile private var next: ((Elm327) -> Unit)? = null
    @Volatile private var lastSession: File? = null
    /** Sessoes ainda nao exportadas para Downloads (recuperadas ou com falha ao exportar). */
    private val pending = linkedSetOf<File>()

    private val prefs by lazy { Prefs(this) }
    private lateinit var autoButton: Button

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
        val made = mutableMapOf<String, Button>()
        fun row(vararg buttons: Pair<String, () -> Unit>): LinearLayout {
            val l = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for ((label, action) in buttons) {
                l.addView(Button(this).apply {
                    text = label; textSize = 12f; isAllCaps = false; setPadding(4, 0, 4, 0)
                    setOnClickListener { action() }
                    made[label] = this
                }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            }
            return l
        }
        root.addView(row("Conectar" to ::pickDevice, "Info" to { job(::info) }, "Falhas" to { job(::dtcs) },
            "Freeze frame" to { job(::freeze) }))
        root.addView(row("Renault" to ::startReading, "Partida" to { job(::crank) }, "Ao vivo" to { job(::live) },
            "Módulos" to { job(::modules) }))
        root.addView(row("PARAR" to ::stopJob, "Marcar giro" to ::markAttempt, "Salvar CSV" to ::saveCsv,
            "Apagar falhas" to ::confirmClear))
        root.addView(row("Preparar partida" to { job(::prepare) }, "Varredura completa" to { job(::fullScan) },
            "Testar adaptador" to { job(::checkAdapter) }))
        root.addView(row("Automático" to ::toggleAuto, "Guardar dados" to ::pickRetention))
        autoButton = made.getValue("Automático")
        refreshAuto()

        out = TextView(this).apply { typeface = Typeface.MONOSPACE; textSize = 13f; setTextIsSelectable(true) }
        scroll = ScrollView(this).apply { addView(out) }
        root.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)

        print("Car Scan - leitor OBD2 para ELM327\n\n1. Pareie o ELM327 nas configurações de Bluetooth do Android (senha 1234 ou 0000).\n" +
            "2. Ligue a chave do carro.\n3. Toque em Conectar: a leitura Renault (completa) começa sozinha.\n")
        recoverSessions()
    }

    /** Gravacoes que ficaram abertas (app fechado no meio) sao marcadas como incompletas e mantidas. */
    private fun recoverSessions() = worker.execute {
        try {
            // com o automatico ligado, a sessao dele pode estar gravando: nao mexe nas sessoes abertas
            if (!AutoService.running && AdapterOwner.owner != AutoService.OWNER) store.recoverIncomplete()
            for (s in store.unexportedIncomplete()) {
                synchronized(pending) { pending.add(s.dir) }
                print("Gravação interrompida recuperada: ${s.id}. Os dados até a interrupção foram mantidos; toque em Salvar CSV para exportar.")
            }
        } catch (ex: Exception) {
            print("Não consegui verificar gravações anteriores: ${ex.message}")
        }
    }

    override fun onDestroy() {
        AutoService.statusListener = null
        if (isChangingConfigurations) { super.onDestroy(); return }
        gate.stop()
        current?.close("app fechado", complete = false)
        try { socket?.close() } catch (_: Exception) {}
        AdapterOwner.release(OWNER)
        worker.shutdownNow()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- UI helpers
    private fun ui(f: () -> Unit) = runOnUiThread(f)
    /** Mostra no maximo as ultimas [MAX_CHARS] letras: a tela nao cresce sem limite (os dados ficam no disco). */
    private fun print(s: String) = ui {
        out.append(s + "\n")
        val t = out.text
        if (t.length > MAX_CHARS) out.text = t.subSequence(t.length - MAX_CHARS / 2, t.length)
        scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
    }
    private fun show(s: String) = ui { out.text = s }
    private fun setStatus(s: String) = ui { status.text = s }

    private fun job(f: (Elm327) -> Unit) {
        if (AdapterOwner.owner == AutoService.OWNER) { print("A gravação automática está usando o adaptador. Desligue o Automático para usar os botões."); return }
        val e = elm
        if (e == null) { print("Conecte ao ELM327 primeiro."); return }
        if (!gate.tryStart()) {
            // a leitura padrao fica sempre rodando: outro botao a encerra e assume o lugar (menos com um giro marcado)
            if (reading && current?.attemptId == null) {
                next = f
                if (gate.state == JobGate.State.RUNNING) print("Encerrando a leitura Renault para começar a outra função...")
                gate.stop()
            } else busy()
            return
        }
        worker.execute {
            try { f(e) } catch (ex: Exception) { print("Erro: ${ex.message}") } finally {
                try { Obd.resetHeaders(elm ?: e) } catch (_: Exception) {}
                reading = false
                gate.finish() // so libera nova tarefa depois de fechar arquivos e restaurar o adaptador
                ui { next?.let { n -> next = null; job(n) } }
            }
        }
    }

    /** Comeca o modo Renault (leitura padrao); se ele ja estiver rodando, nao reinicia. */
    private fun startReading() {
        if (reading) { print("A leitura Renault já está gravando."); return }
        job { e -> reading = true; renault(e) }
    }

    private fun busy() = print(if (gate.state == JobGate.State.STOPPING) "Finalizando a tarefa anterior, aguarde." else "Aguarde ou toque em PARAR.")

    private fun stopJob() {
        if (gate.state == JobGate.State.RUNNING) print("Parando... (os dados ficam salvos)")
        next = null
        gate.stop()
    }

    private fun markAttempt() {
        val s = current
        if (s == null || s.kind !in setOf("partida", "renault")) { print("Use \"Marcar giro\" com o modo Renault ou o Partida gravando."); return }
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
        if (AdapterOwner.owner == AutoService.OWNER) {
            print(if (prefs.autoEnabled) "Desligue o Automático antes de conectar manualmente." else "Aguarde: o automático está encerrando a conexão.")
            return
        }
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
        if (!AdapterOwner.tryAcquire(OWNER)) { print("O adaptador está em uso pelo automático."); return }
        if (!gate.tryStart()) { busy(); return }
        setStatus("Conectando a ${dev.name}...")
        worker.execute {
            var ready = false
            try {
                val (e, ver, first) = open(dev)
                elm = e
                adapterVersion = ver
                device = dev
                prefs.deviceMac = dev.address
                if (e.initIssues.isNotEmpty()) print("Aviso: o adaptador não confirmou: ${e.initIssues.joinToString("; ")}")
                if (e.isCan && !e.isCan11) print("Aviso: protocolo ${e.protocol} (CAN 29 bits ou outro): os sinais Renault 7E0/7E8 não funcionam neste protocolo.")
                val ecuOk = e.parse(first).isNotEmpty()
                setStatus("Adaptador: $ver | ${e.protocolName()} | ECU ${if (ecuOk) "respondeu" else "sem resposta"}")
                print("Adaptador: $ver")
                if (!ecuOk) print("Aviso: o adaptador conectou, mas a central não respondeu (${first.joinToString(" ")}). Ligue a chave e toque em Renault.")
                else { print("Carro respondeu. Começando a leitura Renault..."); ready = true }
            } catch (ex: Exception) {
                try { socket?.close() } catch (_: Exception) {}
                AdapterOwner.release(OWNER)
                setStatus("Falha ao conectar")
                print("Não conectou: ${ex.message}")
            } finally {
                gate.finish()
                if (ready) ui { if (!running && elm != null) startReading() }  // leitura padrao, sem tocar em nada
            }
        }
    }

    /** Abre o Bluetooth e inicializa o ELM327. */
    @SuppressLint("MissingPermission")
    private fun open(dev: BluetoothDevice): Triple<Elm327, String, List<String>> {
        try { socket?.close() } catch (_: Exception) {}
        val s = try {
            dev.createRfcommSocketToServiceRecord(spp).also { socket = it; it.connect() }
        } catch (e: Exception) {
            runCatching { socket?.close() }
            dev.createInsecureRfcommSocketToServiceRecord(spp).also { socket = it; it.connect() }
        }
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
        if (e.isCan11) {
            if (!e.speed.measured) FastRead.measure(e)
            Obd.selectRenault(e)
        }
        record(e, "aovivo", cols) { s ->
            if (e.speed.measured) s.event("READ_SPEED", e.speed.note)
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
        if (!caps.save(c)) print("Atenção: esta preparação achou menos sinais que a anterior (ou não terminou). " +
            "A anterior foi mantida; esta ficou guardada à parte.")
        print("Protocolo ${c.protocol}. PIDs de partida suportados: " +
            Discovery.CRANK_PIDS.filter { it in c.pids || it == 0x0C }.joinToString(", ") { "01%02X".format(it) })
        print("Sinais Renault que responderam (${c.dids.size}):")
        for (d in c.dids) RenaultDuster.BY_DID[d].orEmpty().forEach { print("  22$d  ${it.name}") }
        if (c.failed.isNotEmpty()) {
            print("Não responderam (não serão lidos na Partida):")
            for ((k, v) in c.failed) print("  $k: $v")
        }
        print("\nFalhas atuais (referência com o carro bom; nada é apagado):")
        for (r in Obd.dtcSnapshot(e)) print("  ${r.mode}${if (r.ecu.isNotEmpty()) "@${r.ecu}" else ""}: " +
            if (r.status == QueryStatus.OK) r.codes.joinToString(" ").ifEmpty { "nenhuma" } else r.status.name)
        print("\nPronto. O modo Partida vai usar essa lista e já começar gravando.")
    }

    /** Varredura completa: todos os sinais do catalogo, para a gravacao automatica. Pode levar ~1 min. */
    private fun fullScan(e: Elm327) {
        show("Varredura completa (somente leitura). Com o carro funcionando; pode levar até 1 minuto...\n")
        val c = Discovery.run(e, timeoutMs = 400, budgetMs = 90_000, readVin = true, full = true)
        val saved = caps.save(c, DiscoveryCache.SLOT_FULL)
        print("PIDs padrão: ${c.pids.size}. Sinais Renault que responderam: ${c.dids.size} de ${RenaultDuster.BY_DID.size}.")
        for (d in c.dids) RenaultDuster.BY_DID[d].orEmpty().forEach { print("  22$d  ${it.name}") }
        if (!saved) print("Esta varredura achou menos sinais que a anterior; a anterior foi mantida.")
        print("\nA gravação automática vai usar essa lista.")
    }

    private fun checkAdapter(e: Elm327) {
        show("Testando o adaptador (só comandos de leitura)...\n")
        AdapterCheck.run(e).lines().forEach(::print)
    }

    // ---------------------------------------------------------------- Automatico
    private fun refreshAuto() = ui {
        autoButton.text = if (prefs.autoEnabled) "Automático: LIGADO" else "Automático: desligado"
        AutoService.statusListener = if (prefs.autoEnabled) { t -> setStatus("Automático: $t") } else null
    }

    private fun toggleAuto() {
        if (prefs.autoEnabled) {
            prefs.autoEnabled = false
            AutoService.stop(this)
            print("Gravação automática desligada.")
            refreshAuto()
            return
        }
        if (prefs.deviceMac == null) { print("Toque em Conectar e escolha o adaptador uma vez antes de ligar o automático."); return }
        if (running) { print("Pare a tarefa atual antes."); return }
        if (AdapterOwner.owner == AutoService.OWNER) { print("Aguarde: o automático anterior ainda está encerrando."); return }
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2)
        // libera o Bluetooth: o servico abre a propria conexao
        try { socket?.close() } catch (_: Exception) {}
        elm = null
        AdapterOwner.release(OWNER)
        setStatus("Desconectado")
        prefs.autoEnabled = true
        AutoService.start(this)
        refreshAuto()
        print("Gravação automática ligada. O app procura o adaptador sozinho e, conectado, fica de vigia: grava quando a central responde, " +
            "quando você marca uma partida na notificação (mesmo sem resposta da central) ou quando a tensão cai como na partida. " +
            "Guarda ${prefs.retentionDays} dias ou ${prefs.maxMb} MB. Toque em \"Marcar partida\" na notificação para marcar uma tentativa.")
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        if (Build.VERSION.SDK_INT >= 23 && !pm.isIgnoringBatteryOptimizations(packageName)) {
            AlertDialog.Builder(this).setTitle("Economia de bateria")
                .setMessage("Para gravar com a tela desligada, o Android precisa deixar o Car Scan rodar em segundo plano. Permitir?")
                .setPositiveButton("Permitir") { _, _ ->
                    runCatching {
                        @SuppressLint("BatteryLife")
                        val i = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
                        startActivity(i)
                    }
                }.setNegativeButton("Agora não", null).show()
        }
    }

    private fun pickRetention() {
        val days = Prefs.DAYS
        AlertDialog.Builder(this).setTitle("Guardar gravações por")
            .setItems(days.map { "$it dias" }.toTypedArray()) { _, i ->
                prefs.retentionDays = days[i]
                val mbs = Prefs.MBS
                AlertDialog.Builder(this).setTitle("Espaço máximo")
                    .setItems(mbs.map { if (it >= 1000) "${it / 1000} GB" else "$it MB" }.toTypedArray()) { _, j ->
                        prefs.maxMb = mbs[j]
                        print("Guardando até ${prefs.retentionDays} dias e ${prefs.maxMb} MB. O excesso é apagado começando pelas mais antigas " +
                            "(cópias já exportadas para Downloads não são apagadas).")
                        print("Gravações com tentativa que não pegou, perda da central ou incompletas não são apagadas até serem exportadas.")
                        Thread {
                            runCatching { Retention.prune(store.root, prefs.retentionDays, prefs.maxMb * 1024L * 1024, keep = setOfNotNull(current?.dir)) }
                                .getOrNull()?.let { r ->
                                    if (r.deleted.isNotEmpty()) print("Apagadas: ${r.deleted.size} gravação(ões) antiga(s).")
                                    if (r.overLimit) print("Atenção: as gravações protegidas sozinhas passam do limite. Exporte (Salvar CSV) para liberar.")
                                }
                        }.start()
                    }.show()
            }.show()
    }

    private fun crank(e: Elm327) {
        show("Preparando modo partida...")
        val saved = caps.get(e.protocol, ecu = e.ecuSignature)
            // sem a preparacao, a varredura completa do modo Renault ja tem os sinais da partida
            ?: caps.get(e.protocol, DiscoveryCache.SLOT_FULL, e.ecuSignature)?.let { f -> f.copy(dids = f.dids.filter { it in Discovery.CRANK_DIDS }) }
        val c = saved ?: run {
            print("Sem preparação salva: gravando só rotação e tensão, para não perder o início da partida. " +
                "Use \"Preparar partida\" com o carro funcionando para incluir os outros sinais.")
            Capabilities.minimal(e.protocol)
        }
        if (e.isCan11 && c.dids.isNotEmpty() && !Obd.selectRenault(e)) print("Aviso: o adaptador não confirmou o cabeçalho 7E0.")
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
            CrankCapture(e, s, c, reconnect = ::reconnect, dtcSnapshots = true, goodStart = goodStart,
                onSpin = { _, l -> print("\n" + l.joinToString("\n") + "\n") }).run({ running }) { print(it) }
        } finally {
            current = null
        }
        print("")
        report.summary().forEach(::print)
        export(s.dir)
    }

    /** Sinais da varredura completa guardada; na primeira vez, varre agora (uns 15 s) e guarda. Null se PARAR. */
    private fun fullCaps(e: Elm327): Capabilities? {
        caps.get(e.protocol, DiscoveryCache.SLOT_FULL, e.ecuSignature)?.takeIf { !it.aborted }?.let { return it }
        print("Primeira vez neste carro: descobrindo todos os sinais que a central responde (só leitura, até 1 minuto)...")
        val c = Discovery.run(e, timeoutMs = 400, budgetMs = 90_000, readVin = true, full = true, keepGoing = { running })
        if (!running) return null
        // sem nenhum sinal, a central pode so nao ter respondido agora: nao guarda, para tentar de novo na proxima
        if (c.dids.isNotEmpty()) caps.save(c, DiscoveryCache.SLOT_FULL)
        return c
    }

    /**
     * Modo Renault, a leitura padrao (comeca sozinha ao conectar): RPM, tensoes, PIDs padrao e todos os sinais da
     * injecao numa gravacao so. O que muda rapido e lido mais vezes; "Marcar giro" funciona aqui tambem.
     */
    private fun renault(e: Elm327) {
        show("Preparando a leitura completa...\n")
        val c = fullCaps(e) ?: return
        if (c.dids.isEmpty()) print("A injeção não respondeu aos sinais Renault; gravando os sensores padrão.")
        if (!e.speed.measured) { FastRead.measure(e); print(e.speed.note) }
        if (!running) return
        if (e.isCan11 && !Obd.selectRenault(e)) print("Aviso: o adaptador não confirmou o cabeçalho 7E0.")
        val s = store.start("renault", CrankProfile.columns(c, full = true), meta(e) + mapOf("capacidades" to c.savedAt, "ecu" to e.ecuSignature))
        s.event("PROFILE", "Renault (leitura completa); DIDs ${c.dids.joinToString(" ")}; sem resposta: " +
            c.failed.entries.joinToString(" ") { "${it.key}=${it.value}" })
        current = s
        var lastShown = 0L
        val capture = CrankCapture(e, s, c, reconnect = ::reconnect, dtcSnapshots = true, complete = true, goodStart = goodStart)
        val report = try {
            capture.run({ running }) {
                val t = System.currentTimeMillis()
                if (t - lastShown >= SCREEN_MS) {
                    lastShown = t
                    show("RENAULT - LEITURA COMPLETA (gravando; PARAR termina)\n" +
                        (s.attemptId?.let { ">>> GIRO MARCADO ($it): toque em \"Marcar giro\" ao soltar a chave\n" }
                            ?: "Vai dar partida? Toque em \"Marcar giro\" ao girar a chave\n") +
                        capture.lastSpin.joinToString("") { "$it\n" } +
                        "\n${capture.table()}\n\nDados: OBDb (CC BY-SA 4.0)")
                }
            }
        } finally {
            current = null
        }
        print("")
        report.summary().forEach(::print)
        export(s.dir)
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
                // cada arquivo fica pendente (invisivel) ate ser escrito por inteiro; se algum falhar, todos saem
                val written = mutableListOf<Uri>()
                try {
                    for (f in files) {
                        val cv = ContentValues().apply {
                            put(MediaStore.MediaColumns.DISPLAY_NAME, f.name)
                            put(MediaStore.MediaColumns.MIME_TYPE, if (f.name.endsWith(".csv")) "text/csv" else "text/plain")
                            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/CarScan/" + dir.name)
                            put(MediaStore.MediaColumns.IS_PENDING, 1)
                        }
                        val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)
                            ?: throw IOException("sem acesso a Downloads")
                        written.add(uri)
                        contentResolver.openOutputStream(uri)!!.use { out -> f.inputStream().use { it.copyTo(out) } }
                    }
                    for (u in written) contentResolver.update(u, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
                } catch (ex: Exception) {
                    for (u in written) runCatching { contentResolver.delete(u, null, null) }
                    throw ex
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

    /** Lista as gravacoes guardadas no app (as mais novas primeiro) para exportar. */
    private fun saveCsv() {
        val all = runCatching { store.list() }.getOrDefault(emptyList()).reversed()
        if (all.isEmpty()) { print("Nenhuma gravação guardada (use Ao vivo, Partida, Renault ou o Automático)."); return }
        val labels = all.map { s ->
            val st = when (s.status) { Session.STATUS_COMPLETE -> ""; Session.STATUS_INCOMPLETE -> " (incompleta)"; else -> " (gravando)" }
            "${s.id}$st${if (s.exported) " ✓" else ""}"
        }.toTypedArray()
        AlertDialog.Builder(this).setTitle("Exportar para Downloads")
            .setItems(labels) { _, i ->
                if (all[i].status == Session.STATUS_RECORDING) print("Essa gravação ainda está em andamento; exporte quando terminar.")
                else exportAsync(listOf(all[i].dir))
            }
            .setPositiveButton("Todas não exportadas") { _, _ -> exportAsync(all.filter { !it.exported && it.status != Session.STATUS_RECORDING }.map { it.dir }) }
            .setNegativeButton("Cancelar", null).show()
    }

    private fun exportAsync(dirs: List<File>) {
        if (dirs.isEmpty()) { print("Nada para exportar."); return }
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

    companion object {
        private const val MAX_CHARS = 60_000
        /** Intervalo minimo entre duas atualizacoes da tabela na tela (a gravacao nao espera por ela). */
        private const val SCREEN_MS = 300L
        private const val OWNER = "manual"
    }
}
