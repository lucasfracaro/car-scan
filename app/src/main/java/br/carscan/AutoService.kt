package br.carscan

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import java.io.File
import java.util.UUID

/** Preferencias guardadas no aparelho. */
class Prefs(ctx: Context) {
    private val sp = ctx.getSharedPreferences("carscan", Context.MODE_PRIVATE)
    var autoEnabled: Boolean
        get() = sp.getBoolean("auto", false)
        set(v) { sp.edit().putBoolean("auto", v).apply() }
    var deviceMac: String?
        get() = sp.getString("device", null)
        set(v) { sp.edit().putString("device", v).apply() }
    var retentionDays: Int
        get() = sp.getInt("days", 7)
        set(v) { sp.edit().putInt("days", v).apply() }
    var maxMb: Int
        get() = sp.getInt("mb", 500)
        set(v) { sp.edit().putInt("mb", v).apply() }

    fun settings() = AutoSettings(retentionDays, maxMb.toLong() * 1024 * 1024)

    companion object {
        val DAYS = listOf(3, 7, 15, 30)
        val MBS = listOf(200, 500, 1000, 2000)
    }
}

/**
 * Gravacao automatica em segundo plano (servico em primeiro plano, com notificacao fixa): conecta sozinho
 * ao ELM327 escolhido em "Conectar", grava quando a central responde e aplica o limite de armazenamento.
 */
class AutoService : Service() {
    private val spp: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    private var thread: Thread? = null
    @Volatile private var enabled = false
    @Volatile private var socket: BluetoothSocket? = null
    private var recorder: AutoRecorder? = null
    private var lastStatus = "Iniciando"
    private var wake: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> { Prefs(this).autoEnabled = false; shutdown(); stopSelf(); return START_NOT_STICKY }
            ACTION_MARK -> { mark(); return START_STICKY }
        }
        startInForeground()
        if (thread == null) start()
        return START_STICKY
    }

    private fun startInForeground() {
        val n = notification(lastStatus)
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        else startForeground(NOTIF_ID, n)
    }

    private fun start() {
        if (Build.VERSION.SDK_INT >= 31 && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            update("Sem permissão de Bluetooth: abra o app e toque em Conectar"); return
        }
        enabled = true
        val prefs = Prefs(this)
        val store = SessionStore(File(filesDir, "sessions"))
        runCatching { store.recoverIncomplete() }
        val rec = AutoRecorder(
            connect = ::open,
            store = store,
            cache = DiscoveryCache(File(filesDir, "capacidades.properties")),
            settings = { prefs.settings() },
            isEnabled = { enabled && prefs.autoEnabled },
            status = ::update,
            meta = { mapOf("device" to "${Build.MANUFACTURER} ${Build.MODEL}", "android" to Build.VERSION.RELEASE, "modo" to "automatico") },
            onReport = { s, _ -> update("Última gravação: ${s.id}") },
            awake = ::awake,
        )
        recorder = rec
        wake = (getSystemService(POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "carscan:auto")
            .apply { setReferenceCounted(false) }
        thread = Thread({
            try { rec.runLoop() } finally { closeSocket(); stopSelf() }
        }, "carscan-auto").apply { start() }
    }

    /** Abre o Bluetooth com o adaptador salvo e inicializa. null se estiver fora de alcance. */
    @SuppressLint("MissingPermission")
    private fun open(): Elm327? {
        val mac = Prefs(this).deviceMac ?: run { update("Escolha o adaptador em Conectar"); return null }
        val adapter = (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter ?: return null
        if (!adapter.isEnabled) { update("Bluetooth do celular desligado"); return null }
        closeSocket()
        val dev = adapter.getRemoteDevice(mac)
        val s = try {
            dev.createRfcommSocketToServiceRecord(spp).also { it.connect() }
        } catch (e: Exception) {
            try { dev.createInsecureRfcommSocketToServiceRecord(spp).also { it.connect() } } catch (e2: Exception) { return null }
        }
        if (!enabled) { runCatching { s.close() }; return null }
        socket = s
        val e = Elm327(s.inputStream, s.outputStream)
        e.init()
        return e
    }

    /** Segura o processador acordado so com o adaptador conectado (no carro); procurando, deixa o celular dormir. */
    private fun awake(on: Boolean) {
        val w = wake ?: return
        runCatching { if (on && !w.isHeld) w.acquire() else if (!on && w.isHeld) w.release() }
    }

    private fun closeSocket() { runCatching { socket?.close() }; socket = null }

    private fun mark() {
        val s = recorder?.current ?: run { update("Nada gravando agora: a central ainda não respondeu"); return }
        val id = s.toggleAttempt()
        update(if (id != null) "Tentativa $id marcada: toque de novo ao soltar a chave" else "Fim da tentativa ${s.lastAttempt?.id}")
    }

    private fun shutdown() {
        enabled = false
        closeSocket()  // desbloqueia leituras pendentes; a sessao em andamento fecha no finally da captura
        awake(false)
    }

    override fun onDestroy() {
        shutdown()
        running = false
        super.onDestroy()
    }

    private fun update(text: String) {
        lastStatus = text
        statusListener?.invoke(text)
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(NOTIF_ID, notification(text))
    }

    private fun notification(text: String): Notification {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL) == null)
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Gravação automática", NotificationManager.IMPORTANCE_LOW))
        fun pi(action: String, code: Int) = PendingIntent.getService(this, code, Intent(this, AutoService::class.java).setAction(action),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        @Suppress("DEPRECATION")
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL) else Notification.Builder(this)
        return b.setContentTitle("Car Scan: gravação automática")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Marcar partida", pi(ACTION_MARK, 1)).build())
            .addAction(Notification.Action.Builder(null, "Desligar", pi(ACTION_STOP, 2)).build())
            .build()
    }

    companion object {
        const val ACTION_STOP = "br.carscan.STOP"
        const val ACTION_MARK = "br.carscan.MARK"
        private const val CHANNEL = "auto"
        private const val NOTIF_ID = 1
        @Volatile var running = false
        @Volatile var statusListener: ((String) -> Unit)? = null

        fun start(ctx: Context) {
            running = true
            val i = Intent(ctx, AutoService::class.java)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }

        fun stop(ctx: Context) {
            running = false
            ctx.startService(Intent(ctx, AutoService::class.java).setAction(ACTION_STOP))
        }
    }
}

/** Religa a gravacao automatica depois que o celular reinicia, se ela estava ligada. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED && Prefs(context).autoEnabled) AutoService.start(context)
    }
}
