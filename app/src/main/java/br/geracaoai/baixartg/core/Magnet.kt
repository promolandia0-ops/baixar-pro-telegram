package br.geracaoai.baixartg.core

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.IBinder
import android.os.PowerManager
import br.geracaoai.baixartg.R
import br.geracaoai.baixartg.tg.Td
import br.geracaoai.baixartg.tg.Uploader
import br.geracaoai.baixartg.ui.MainActivity
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.libtorrent4j.*
import org.libtorrent4j.alerts.*
import org.libtorrent4j.swig.remove_flags_t
import org.libtorrent4j.swig.settings_pack
import org.libtorrent4j.swig.torrent_flags_t
import java.io.File
import java.util.concurrent.Executors

/**
 * Magnet (torrent): baixa os arquivos no celular e manda cada um para as Mensagens Salvas; depois apaga do celular.
 * Velocidade depende de quantos seeds o torrent tem; a sessão é configurada para achar o máximo de fontes (DHT,
 * muitos rastreadores públicos, muitas conexões). Toda chamada à biblioteca nativa roda numa única thread.
 */
object Magnet {
    enum class Fase { METADADOS, BAIXANDO, ENVIANDO, PRONTO, ERRO, PARADO }
    data class Tarefa(
        val id: Long, val magnet: String, val nome: String, val fase: Fase = Fase.METADADOS,
        val baixado: Long = 0, val total: Long = 0, val velocidade: Long = 0, val peers: Int = 0, val seeds: Int = 0,
        val arquivos: Int = 0, val enviados: Int = 0, val msg: String = "",
    ) { val prog get() = if (total > 0) (baixado.toFloat() / total).coerceIn(0f, 1f) else 0f }

    val jobs = MutableStateFlow<List<Tarefa>>(emptyList())
    private lateinit var app: Context
    private val nativo = Executors.newSingleThreadExecutor { Thread(it, "magnet-nativo") }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var sessao: SessionManager? = null
    private val hashes = HashMap<Long, String>()          // id → info-hash (hex)
    private val escolhidos = HashMap<Long, List<Int>>()   // id → arquivos baixados
    private var poll: Job? = null
    private var nextId = 1L

    private val TRACKERS = listOf(
        "udp://tracker.opentrackr.org:1337/announce", "udp://open.demonii.com:1337/announce", "udp://open.stealth.si:80/announce",
        "udp://tracker.torrent.eu.org:451/announce", "udp://exodus.desync.com:6969/announce", "udp://tracker.moeking.me:6969/announce",
        "udp://explodie.org:6969/announce", "udp://tracker.dler.org:6969/announce", "udp://tracker.tiny-vps.com:6969/announce",
        "udp://opentracker.io:6969/announce", "udp://tracker.theoks.net:6969/announce", "udp://tracker1.bt.moack.co.kr:80/announce",
        "udp://tracker.bittor.pw:1337/announce", "udp://p4p.arenabg.com:1337/announce", "https://tracker.tamersunion.org:443/announce",
        "http://tracker.openbittorrent.com:80/announce", "udp://9.rarbg.com:2810/announce", "udp://tracker.internetwarriors.net:1337/announce",
    )

    fun ehMagnet(t: String) = t.trim().startsWith("magnet:?", ignoreCase = true)
    fun achar(texto: String): List<String> = Regex("""magnet:\?[^\s"'<>]+""", RegexOption.IGNORE_CASE).findAll(texto).map { it.value }.distinct().toList()

    private fun nomeDe(m: String) = Regex("""[?&]dn=([^&]+)""").find(m)?.groupValues?.get(1)?.let { runCatching { java.net.URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) } ?: "Torrent"
    private fun set(id: Long, f: (Tarefa) -> Tarefa) = jobs.update { l -> l.map { if (it.id == id) f(it) else it } }
    private fun pasta() = File(app.getExternalFilesDir(null) ?: app.filesDir, "torrents").apply { mkdirs() }

    fun adicionar(c: Context, magnet: String) {
        app = c.applicationContext
        if (jobs.value.any { it.magnet == magnet && it.fase !in setOf(Fase.PRONTO, Fase.ERRO, Fase.PARADO) }) return
        val id = nextId++
        jobs.update { it + Tarefa(id, magnet, nomeDe(magnet)) }
        MagnetService.iniciar(app)
        nativo.execute {
            try {
                val s = garantirSessao()
                // mais rastreadores = mais fontes = mais velocidade
                val m = magnet + TRACKERS.filter { !magnet.contains(java.net.URLEncoder.encode(it, "UTF-8")) && !magnet.contains(it) }
                    .joinToString("") { "&tr=" + java.net.URLEncoder.encode(it, "UTF-8") }
                val hex = Regex("""btih:([0-9a-fA-F]{40}|[A-Za-z2-7]{32})""").find(magnet)?.groupValues?.get(1)
                s.download(m, pasta(), torrent_flags_t())
                if (hex != null && hex.length == 40) hashes[id] = hex.lowercase()
                else hashes[id] = "?"   // resolvido pelo alerta de adicionado
                ultimoPendente = id
            } catch (e: Throwable) { set(id) { it.copy(fase = Fase.ERRO, msg = "Magnet inválido: ${e.message}") } }
        }
        iniciarPoll()
    }
    @Volatile private var ultimoPendente = 0L

    private fun garantirSessao(): SessionManager {
        sessao?.let { return it }
        System.loadLibrary("torrent4j")
        val s = SessionManager()
        s.addListener(object : AlertListener {
            override fun types(): IntArray? = null
            override fun alert(alert: Alert<*>) {
                when (alert.type()) {
                    AlertType.ADD_TORRENT -> {
                        val hex = runCatching { (alert as AddTorrentAlert).handle()?.infoHash()?.toHex() }.getOrNull()
                        if (hex != null) nativo.execute { hashes.entries.firstOrNull { it.value == "?" }?.let { it.setValue(hex.lowercase()) } }
                    }
                    AlertType.METADATA_RECEIVED -> nativo.execute { escolherArquivos() }
                    else -> Unit
                }
            }
        })
        // gravação simples (sem mmap: evita fechar o app se o arquivo some ou o disco enche)
        s.start(SessionParams().also { it.setPosixDiskIO() })
        runCatching {
            val p = s.settings()
            fun i(k: settings_pack.int_types, v: Int) { runCatching { p.setInteger(k.swigValue(), v) } }
            fun b(k: settings_pack.bool_types, v: Boolean) { runCatching { p.setBoolean(k.swigValue(), v) } }
            // Sem freios: feito para Wi-Fi rápido (centenas de Mbps). Quem limita é o número de seeds do torrent.
            i(settings_pack.int_types.download_rate_limit, 0)            // download sem limite
            i(settings_pack.int_types.upload_rate_limit, 0)              // envio sem limite: os outros retribuem mais rápido
            i(settings_pack.int_types.connections_limit, 1000)
            i(settings_pack.int_types.connection_speed, 500)             // abre conexões novas bem mais rápido
            i(settings_pack.int_types.torrent_connect_boost, 100)
            i(settings_pack.int_types.peer_connect_timeout, 7)
            i(settings_pack.int_types.active_downloads, 8)
            i(settings_pack.int_types.active_limit, 16)
            i(settings_pack.int_types.unchoke_slots_limit, 40)
            i(settings_pack.int_types.max_out_request_queue, 1500)       // pede muitos pedaços de cada vez para cada fonte
            i(settings_pack.int_types.max_allowed_in_request_queue, 2000)
            i(settings_pack.int_types.aio_threads, 16)                    // grava no disco em paralelo (UFS 4.0 aguenta)
            i(settings_pack.int_types.hashing_threads, 4)
            i(settings_pack.int_types.max_queued_disk_bytes, 128 * 1024 * 1024)
            i(settings_pack.int_types.send_buffer_watermark, 8 * 1024 * 1024)
            i(settings_pack.int_types.send_buffer_low_watermark, 1024 * 1024)
            i(settings_pack.int_types.send_buffer_watermark_factor, 150)
            i(settings_pack.int_types.recv_socket_buffer_size, 4 * 1024 * 1024)
            i(settings_pack.int_types.send_socket_buffer_size, 4 * 1024 * 1024)
            b(settings_pack.bool_types.enable_dht, true)
            b(settings_pack.bool_types.enable_lsd, true)
            b(settings_pack.bool_types.announce_to_all_trackers, true)
            b(settings_pack.bool_types.announce_to_all_tiers, true)
            s.applySettings(p)
        }
        sessao = s
        return s
    }

    private fun handle(id: Long): TorrentHandle? {
        val hex = hashes[id]?.takeIf { it.length == 40 } ?: return null
        return runCatching { sessao?.find(Sha1Hash.parseHex(hex))?.takeIf { it.isValid() } }.getOrNull()
    }

    /** Metadados chegaram: baixa os vídeos (se não tiver vídeo, todos os arquivos). */
    private fun escolherArquivos() {
        for (j in jobs.value.filter { it.fase == Fase.METADADOS }) {
            val h = handle(j.id) ?: continue
            val fs = h.torrentFile()?.files() ?: continue
            val todos = (0 until fs.numFiles()).filter { fs.fileSize(it) > 0 && !fs.filePath(it).contains(".pad") }
            val videos = todos.filter { ehVideo(fs.filePath(it)) }
            val pegar = videos.ifEmpty { todos }
            for (i in 0 until fs.numFiles()) h.filePriority(i, if (i in pegar) Priority.DEFAULT else Priority.IGNORE)
            escolhidos[j.id] = pegar
            val total = pegar.sumOf { fs.fileSize(it) }
            val livre = pasta().usableSpace
            if (total > livre - 200L * 1024 * 1024) {
                set(j.id) { it.copy(fase = Fase.ERRO, msg = "Sem espaço: precisa de ${fmt(total)}, livre ${fmt(livre)}") }
                runCatching { sessao?.remove(h, remove_flags_t.from_int(1)) }
                continue
            }
            h.resume()
            set(j.id) { it.copy(fase = Fase.BAIXANDO, nome = h.torrentFile()?.name()?.ifBlank { j.nome } ?: j.nome, total = total, arquivos = pegar.size) }
        }
    }

    private fun ehVideo(p: String) = p.substringAfterLast('.').lowercase() in setOf("mp4", "mkv", "mov", "avi", "webm", "m4v", "ts", "wmv", "flv", "3gp")

    private fun iniciarPoll() {
        if (poll?.isActive == true) return
        poll = scope.launch {
            while (isActive) {
                delay(1000)
                val ativos = jobs.value.filter { it.fase == Fase.METADADOS || it.fase == Fase.BAIXANDO }
                if (ativos.isEmpty() && jobs.value.none { it.fase == Fase.ENVIANDO }) { MagnetService.parar(app); break }
                for (j in ativos) nativo.execute {
                    val h = handle(j.id) ?: return@execute
                    val st = runCatching { h.status() }.getOrNull() ?: return@execute
                    if (j.fase == Fase.METADADOS) {
                        if (h.torrentFile() != null) escolherArquivos()
                        else set(j.id) { it.copy(peers = st.numPeers(), seeds = st.numSeeds(), msg = "Procurando quem tem o arquivo… ${st.numPeers()} conexões") }
                        return@execute
                    }
                    val feito = st.totalWantedDone(); val tot = st.totalWanted()
                    set(j.id) { it.copy(baixado = feito, total = tot, velocidade = st.downloadPayloadRate().toLong(), peers = st.numPeers(), seeds = st.numSeeds(), msg = "") }
                    if (tot > 0 && feito >= tot) {
                        set(j.id) { it.copy(fase = Fase.ENVIANDO, velocidade = 0) }
                        val fs = h.torrentFile()?.files()
                        val arqs = escolhidos[j.id].orEmpty().mapNotNull { i -> fs?.let { File(pasta(), it.filePath(i)) } }
                        scope.launch { enviar(j.id, arqs) }
                    }
                }
            }
        }
    }

    private suspend fun enviar(id: Long, arqs: List<File>) {
        if (!Td.ready && !Td.awaitReady(120_000)) { set(id) { it.copy(fase = Fase.ERRO, msg = "Telegram não conectado") }; return }
        val limite = if (Td.isPremium.value) 4000L * 1024 * 1024 else 2000L * 1024 * 1024
        var ok = 0; val erros = ArrayList<String>()
        for (f in arqs) {
            if (!f.exists()) { erros += "${f.name}: não encontrado"; continue }
            if (f.length() > limite) { erros += "${f.name}: maior que ${if (Td.isPremium.value) "4" else "2"} GB (limite do Telegram)"; continue }
            set(id) { it.copy(msg = "Enviando ${ok + 1} de ${arqs.size}: ${f.name}") }
            try {
                Uploader.upload(f, f.nameWithoutExtension + "\n(torrent)", asVideo = ehVideo(f.name)) { p -> set(id) { it.copy(msg = "Enviando ${ok + 1} de ${arqs.size}: ${(p * 100).toInt()}%") } }
                ok++; set(id) { it.copy(enviados = ok) }
            } catch (e: CancellationException) { throw e } catch (e: Exception) { erros += "${f.name}: ${e.message}" }
        }
        // apaga do celular (já está no Telegram)
        nativo.execute { handle(id)?.let { h -> runCatching { sessao?.remove(h, remove_flags_t.from_int(1)) } } }
        set(id) { it.copy(fase = if (ok > 0 || erros.isEmpty()) Fase.PRONTO else Fase.ERRO, msg = if (erros.isEmpty()) "$ok arquivo(s) nas Mensagens Salvas" else "$ok enviado(s) • " + erros.joinToString("; ").take(300)) }
    }

    fun parar(id: Long) {
        nativo.execute { handle(id)?.let { h -> runCatching { sessao?.remove(h, remove_flags_t.from_int(1)) } } }
        set(id) { it.copy(fase = Fase.PARADO, velocidade = 0, msg = "Parado (arquivos apagados)") }
    }
    fun limparFeitos() = jobs.update { l -> l.filter { it.fase !in setOf(Fase.PRONTO, Fase.ERRO, Fase.PARADO) } }

    fun fmt(b: Long): String = when { b >= 1L shl 30 -> "%.2f GB".format(b / 1073741824.0); b >= 1L shl 20 -> "%.1f MB".format(b / 1048576.0); else -> "%.0f KB".format(b / 1024.0) }
}

/** Mantém o torrent baixando com a tela apagada. */
class MagnetService : Service() {
    private var wl: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // recusado (ex.: iniciado com o app em segundo plano) derrubava o app; agora só registra e para o serviço
        try { startForeground(ID, notif("Começando…", 0), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) }
        catch (e: Exception) { CrashLog.write("torrent: startForeground recusado", e); stopSelf(); return START_NOT_STICKY }
        if (wl == null) wl = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "baixartg:magnet").apply { setReferenceCounted(false); acquire(12 * 3600_000L) }
        @Suppress("DEPRECATION")
        if (wifi == null) wifi = runCatching { (applicationContext.getSystemService(WIFI_SERVICE) as WifiManager).createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "baixartg:magnet").apply { setReferenceCounted(false); acquire() } }.getOrNull()
        scope.coroutineContext.cancelChildren()
        scope.launch {
            Magnet.jobs.collect { l ->
                val a = l.filter { it.fase == Magnet.Fase.BAIXANDO || it.fase == Magnet.Fase.METADADOS || it.fase == Magnet.Fase.ENVIANDO }
                if (a.isEmpty()) return@collect
                val vel = a.sumOf { it.velocidade }
                val prog = (a.sumOf { it.baixado }.toDouble() / a.sumOf { it.total }.coerceAtLeast(1)).toFloat()
                getSystemService(android.app.NotificationManager::class.java).notify(ID, notif("${a.size} torrent(s) • ${Magnet.fmt(vel)}/s • ${(prog * 100).toInt()}%", (prog * 100).toInt()))
                kotlinx.coroutines.delay(1000)
            }
        }
        return START_NOT_STICKY
    }

    private fun notif(t: String, p: Int): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java).putExtra("tab", "queue"), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this, WorkService.CHANNEL).setSmallIcon(R.drawable.ic_stat).setContentTitle("Torrent (magnet)")
            .setContentText(t).setOngoing(true).setOnlyAlertOnce(true).setContentIntent(open).setProgress(100, p, p == 0).build()
    }

    override fun onTimeout(startId: Int, fgsType: Int) { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() }
    override fun onDestroy() {
        scope.cancel()
        runCatching { wl?.takeIf { it.isHeld }?.release() }; runCatching { wifi?.takeIf { it.isHeld }?.release() }
        super.onDestroy()
    }

    companion object {
        const val ID = 31
        fun iniciar(c: Context) { runCatching { c.startForegroundService(Intent(c, MagnetService::class.java)) } }
        fun parar(c: Context) { runCatching { c.stopService(Intent(c, MagnetService::class.java)) } }
    }
}
