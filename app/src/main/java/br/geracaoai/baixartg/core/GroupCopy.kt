package br.geracaoai.baixartg.core

import android.content.Context
import br.geracaoai.baixartg.core.GroupCopyLogic.MediaType
import br.geracaoai.baixartg.tg.Td
import br.geracaoai.baixartg.tg.TdException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.drinkless.tdlib.TdApi
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * "Salvar grupo inteiro": copia (encaminhar como cópia, sem "Encaminhado de") todas as mídias de um grupo/canal para UM
 * tópico de um grupo com tópicos. Só usa ForwardMessages(sendCopy = true): se o grupo de origem protege o conteúdo, para
 * e avisa (nunca baixa e reenvia). Nunca apaga nada. Progresso salvo em arquivo: retoma depois de fechar o app/reiniciar
 * sem duplicar, e rodar de novo a mesma origem → mesmo tópico continua de onde parou.
 */
object GroupCopy {
    enum class Phase { IDLE, PREPARING, RUNNING, PAUSED, STOPPED, DONE, PROTECTED, ERROR }

    /** Chat da lista. canTopics = é fórum e esta conta pode criar tópicos; reason explica quando não pode. */
    class ChatRow(val id: Long, val title: String, val kind: String, val isChannel: Boolean, val isForum: Boolean,
                  val canTopics: Boolean, val isProtected: Boolean, val reason: String)

    data class Progress(val srcTitle: String = "", val destTitle: String = "", val topicName: String = "",
                        val copied: Int = 0, val skipped: Int = 0, val failed: Int = 0, val total: Int = 0,
                        val batchNo: Int = 0, val batchTotal: Int = 0, val eta: String = "")

    /** Registro persistente de uma cópia origem → tópico. */
    class CopyJob(val key: String, val src: Long, var srcTitle: String, val dest: Long, var destTitle: String, val topicId: Int, var topicName: String,
              var types: Set<MediaType>, var lastId: Long = 0, var copied: Int = 0, var skipped: Int = 0, var failed: Int = 0,
              var state: String = "new", var inflight: LongArray = LongArray(0), var marker: Long = 0, var batchesDone: Int = 0,
              var updatedAt: Long = System.currentTimeMillis())

    const val MSG_PROTECTED = "Esse grupo não permite salvar/encaminhar o conteúdo."
    const val MSG_NEED_ADMIN = "Esta conta precisa ser administradora do grupo com permissão de gerenciar tópicos."
    const val MSG_NOT_FORUM = "Este grupo não tem tópicos ativados. No Telegram, abra o grupo → Editar → ative \"Tópicos\" (precisa ser administrador) e tente de novo."
    const val MSG_CHANNEL = "Canal não tem tópicos. Escolha um grupo."
    private const val PAUSE_BETWEEN_BATCHES_MS = 2_000L

    val phase = MutableStateFlow(Phase.IDLE)
    val status = MutableStateFlow("")
    val progress = MutableStateFlow(Progress())

    private lateinit var app: Context
    private var file: File? = null
    private val jobs = LinkedHashMap<String, CopyJob>()
    @Volatile private var activeKey: String = ""
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var runJob: Job? = null

    fun init(c: Context) {
        app = c.applicationContext
        file = File(app.filesDir, "grupo_inteiro.json")
        load()
        active()?.let { j ->
            publish(j)
            phase.value = when (j.state) {
                "running" -> Phase.PAUSED   // vai retomar sozinho (resumeIfNeeded)
                "paused" -> Phase.PAUSED; "stopped" -> Phase.STOPPED; "done" -> Phase.DONE
                "protected" -> Phase.PROTECTED; "error" -> Phase.ERROR; else -> Phase.IDLE
            }
            status.value = when (j.state) {
                "running" -> "Retomando…"; "paused" -> "Pausado."; "protected" -> MSG_PROTECTED
                else -> status.value
            }
        }
    }

    /** true enquanto a cópia roda (vira false só depois de gravar o estado final). */
    val busy = MutableStateFlow(false)
    val running get() = busy.value
    fun active(): CopyJob? = synchronized(jobs) { jobs[activeKey] }
    /** Tem cópia que estava rodando quando o app foi fechado. */
    fun hasWork(): Boolean = active()?.state == "running"

    /** Cópia já salva desta origem → grupo com tópico de mesmo nome (para avisar que vai continuar). */
    fun saved(src: Long, dest: Long, topicName: String): CopyJob? = synchronized(jobs) {
        jobs.values.filter { it.src == src && it.dest == dest && GroupCopyLogic.sameTopicName(it.topicName, topicName) }.maxByOrNull { it.updatedAt }
    }

    // ---------------- lista de chats ----------------

    suspend fun loadChats(): List<ChatRow> = withContext(Dispatchers.IO) {
        if (!Td.awaitReady(60_000)) throw IllegalStateException("Telegram não conectado")
        val ids = LinkedHashSet<Long>()
        for (list in listOf<TdApi.ChatList>(TdApi.ChatListMain(), TdApi.ChatListArchive())) {
            var n = 0
            while (n++ < 100) {
                try { Td.send(TdApi.LoadChats(list, 200)) } catch (e: TdException) {
                    if (e.code == 404) break   // todos carregados
                    val s = GroupCopyLogic.floodSeconds(e.code, e.message)
                    if (s != null && s < 60) { delay((s + 1) * 1000); continue }
                    break
                }
            }
            try { Td.send(TdApi.GetChats(list, 10_000)).chatIds.forEach { ids += it } } catch (_: TdException) {}
        }
        val out = ArrayList<ChatRow>()
        for (id in ids) {
            val c = try { Td.send(TdApi.GetChat(id)) } catch (_: TdException) { continue }
            val title = c.title.ifBlank { "(sem nome)" }
            when (val t = c.type) {
                is TdApi.ChatTypeSupergroup -> {
                    val sg = try { Td.send(TdApi.GetSupergroup(t.supergroupId)) } catch (_: TdException) { null }
                    val st = sg?.status
                    if (st is TdApi.ChatMemberStatusLeft || st is TdApi.ChatMemberStatusBanned) continue
                    val forum = sg?.isForum == true
                    val can = !t.isChannel && forum && canCreateTopics(st, c.permissions)
                    val kind = when { t.isChannel -> "Canal"; forum -> "Grupo com tópicos"; else -> "Grupo" }
                    val reason = when { t.isChannel -> MSG_CHANNEL; !forum -> MSG_NOT_FORUM; !can -> MSG_NEED_ADMIN; else -> "" }
                    out += ChatRow(c.id, title, kind, t.isChannel, forum, can, c.hasProtectedContent, reason)
                }
                is TdApi.ChatTypeBasicGroup -> {
                    val bg = try { Td.send(TdApi.GetBasicGroup(t.basicGroupId)) } catch (_: TdException) { null }
                    if (bg != null && (!bg.isActive || bg.status is TdApi.ChatMemberStatusLeft || bg.status is TdApi.ChatMemberStatusBanned)) continue
                    out += ChatRow(c.id, title, "Grupo", false, false, false, c.hasProtectedContent, MSG_NOT_FORUM)
                }
                else -> {}
            }
        }
        out
    }

    private fun canCreateTopics(s: TdApi.ChatMemberStatus?, perms: TdApi.ChatPermissions?): Boolean = when (s) {
        is TdApi.ChatMemberStatusCreator -> true
        is TdApi.ChatMemberStatusAdministrator -> s.rights?.canManageTopics == true
        is TdApi.ChatMemberStatusRestricted -> s.permissions?.canCreateTopics == true && perms?.canCreateTopics == true
        is TdApi.ChatMemberStatusMember -> perms?.canCreateTopics == true
        else -> false
    }

    // ---------------- começar / pausar / continuar / parar ----------------

    /** Acha (ou cria) o tópico e começa. Retorna null se começou, ou o texto do erro. */
    suspend fun start(src: ChatRow, dest: ChatRow, rawTopic: String, types: Set<MediaType>): String? = withContext(Dispatchers.IO) {
        if (running) return@withContext "Já existe uma cópia em andamento. Pause ou pare antes."
        if (types.isEmpty()) return@withContext "Marque pelo menos um tipo de mídia."
        if (src.id == dest.id) return@withContext "Escolha um grupo de destino diferente do de origem."
        if (src.isProtected) return@withContext MSG_PROTECTED
        if (!dest.canTopics) return@withContext dest.reason.ifBlank { MSG_NEED_ADMIN }
        val name = GroupCopyLogic.topicName(rawTopic, src.title)
        try {
            if (!Td.awaitReady(60_000)) return@withContext "Telegram não conectado."
            val topicId = resolveTopic(src.id, dest.id, name)
            val key = "${src.id}>${dest.id}#$topicId"
            val j = synchronized(jobs) {
                jobs.getOrPut(key) { CopyJob(key, src.id, src.title, dest.id, dest.title, topicId, name, types) }.also {
                    it.srcTitle = src.title; it.destTitle = dest.title; it.topicName = name; it.types = types
                    it.state = "running"; it.updatedAt = System.currentTimeMillis()
                    activeKey = key
                }
            }
            save()
            launch(j)
            null
        } catch (e: CancellationException) { throw e
        } catch (e: Exception) {
            val m = e.message ?: e.toString()
            if (GroupCopyLogic.isCopyForbidden(m)) MSG_PROTECTED
            else if (m.contains("TOPIC", true) || m.contains("rights", true) || m.contains("CHAT_ADMIN_REQUIRED", true)) "$MSG_NEED_ADMIN ($m)"
            else "Não deu para preparar o tópico: $m"
        }
    }

    /** Tópico com o mesmo nome: o desta cópia (salvo), senão um que já existe no grupo, senão cria. */
    private suspend fun resolveTopic(src: Long, dest: Long, name: String): Int {
        saved(src, dest, name)?.let { j ->
            try { val t = call { Td.send(TdApi.GetForumTopic(dest, j.topicId)) }; if (!t.info.isGeneral) return j.topicId } catch (e: CancellationException) { throw e } catch (_: Exception) {}
        }
        try {
            val ft = call { Td.send(TdApi.GetForumTopics(dest, name, 0, 0L, 0, 100)) }
            ft.topics.filter { it.info != null && !it.info.isGeneral && GroupCopyLogic.sameTopicName(it.info.name, name) }
                .sortedBy { if (it.info.isClosed) 1 else 0 }.firstOrNull()?.let { return it.info.forumTopicId }
        } catch (e: CancellationException) { throw e } catch (_: Exception) {}
        return call { Td.send(TdApi.CreateForumTopic(dest, name, false, TdApi.ForumTopicIcon(0x6FB9F0, 0L))) }.forumTopicId
    }

    private fun launch(j: CopyJob) {
        if (running) return
        publish(j)
        phase.value = Phase.PREPARING; status.value = "Começando…"
        busy.value = true
        runJob = scope.launch { try { run(j) } finally { busy.value = false } }
        GroupCopyService.start(app)
    }

    /** Retoma a cópia que estava rodando (app fechado, celular reiniciado). */
    fun resumeIfNeeded() { val j = active() ?: return; if (j.state == "running" && !running) launch(j) }

    fun pause() { val j = active() ?: return; j.state = "paused"; save(); runJob?.cancel(); if (!running) { phase.value = Phase.PAUSED; status.value = "Pausado." } }
    fun stop() { val j = active() ?: return; j.state = "stopped"; save(); runJob?.cancel(); if (!running) { phase.value = Phase.STOPPED; status.value = "Parado." } }
    fun resume() { val j = active() ?: return; if (running) return; j.state = "running"; j.updatedAt = System.currentTimeMillis(); save(); launch(j) }
    /** Volta para a escolha (o registro continua salvo para continuar depois). */
    fun closeView() { if (running) return; activeKey = ""; save(); phase.value = Phase.IDLE; status.value = ""; progress.value = Progress() }

    private fun publish(j: CopyJob, total: Int = progress.value.total, batchTotal: Int = progress.value.batchTotal, eta: String = progress.value.eta) {
        progress.value = Progress(j.srcTitle, j.destTitle, j.topicName, j.copied, j.skipped, j.failed,
            maxOf(total, j.copied + j.skipped + j.failed), (j.batchesDone + 1).coerceAtMost(maxOf(batchTotal, 1)), batchTotal, eta)
    }

    // ---------------- execução ----------------

    private class Protected : Exception(MSG_PROTECTED)

    private suspend fun run(j: CopyJob) {
        try {
            status.value = "Conectando ao Telegram…"
            if (!Td.awaitReady(120_000)) throw IllegalStateException("Telegram não conectado")
            val srcChat = call { Td.send(TdApi.GetChat(j.src)) }
            if (srcChat.hasProtectedContent) throw Protected()
            try { call { Td.send(TdApi.GetForumTopic(j.dest, j.topicId)) } } catch (e: TdException) {
                throw IllegalStateException("O tópico \"${j.topicName}\" não foi encontrado no grupo de destino (${e.message}).")
            }

            // app fechado no meio de um lote: confere no tópico o que já chegou (não duplica)
            if (j.inflight.isNotEmpty()) {
                status.value = "Conferindo o último lote…"
                val h = call { Td.send(TdApi.GetForumTopicHistory(j.dest, j.topicId, 0L, 0, 100)) }
                val n = h.messages.count { it != null && it.isOutgoing && it.id > j.marker && it.sendingState !is TdApi.MessageSendingStateFailed }
                val d = GroupCopyLogic.alreadyDelivered(j.inflight.size, n)
                if (d > 0) { j.copied += d; j.lastId = maxOf(j.lastId, j.inflight[d - 1]); if (d == j.inflight.size) j.batchesDone++ }
                j.inflight = LongArray(0); save()
            }

            // lê o histórico (do mais novo até o último já copiado)
            val est = estimate(j)
            publish(j, total = j.copied + j.skipped + j.failed + est)
            val found = ArrayList<GroupCopyLogic.Item>()
            var from = 0L; var empty = 0; var read = 0
            scan@ while (true) {
                currentCoroutineContext().ensureActive()
                val r = call { Td.send(TdApi.GetChatHistory(j.src, from, 0, 100, false)) }
                val msgs = r.messages.filterNotNull().filter { from == 0L || it.id < from }
                if (msgs.isEmpty()) { if (++empty >= 3) break; delay(800); continue }
                empty = 0
                for (m in msgs) {
                    if (m.id <= j.lastId) break@scan
                    read++
                    val t = typeOf(m.content)
                    if (t != null && GroupCopyLogic.wanted(t, j.types)) found += GroupCopyLogic.Item(m.id, m.mediaAlbumId, t)
                }
                from = msgs.last().id
                status.value = "Lendo o grupo: ${GroupCopyLogic.fmtN(read)} mensagens • ${GroupCopyLogic.fmtN(found.size)} mídias novas"
            }

            val pend = GroupCopyLogic.pending(found, j.lastId)
            val bs = GroupCopyLogic.batches(pend)
            val total = j.copied + j.skipped + j.failed + pend.size
            val batchTotal = j.batchesDone + bs.size
            publish(j, total, batchTotal, "")
            phase.value = Phase.RUNNING
            val t0 = System.currentTimeMillis(); var sessionDone = 0
            for (b in bs) {
                currentCoroutineContext().ensureActive()
                status.value = "Enviando o lote ${GroupCopyLogic.fmtN(j.batchesDone + 1)} (${b.size} mídias)…"
                val (ok, skip, fail) = copyBatch(j, b)
                j.copied += ok; j.skipped += skip; j.failed += fail
                j.lastId = maxOf(j.lastId, b.last().id); j.inflight = LongArray(0); j.batchesDone++; j.updatedAt = System.currentTimeMillis()
                save()
                sessionDone += b.size
                val eta = GroupCopyLogic.fmtEta(GroupCopyLogic.etaSeconds(sessionDone, System.currentTimeMillis() - t0, pend.size - sessionDone))
                publish(j, total, batchTotal, eta)
                delay(PAUSE_BETWEEN_BATCHES_MS)
            }
            j.state = "done"; j.updatedAt = System.currentTimeMillis(); save()
            publish(j, total, batchTotal, "")
            phase.value = Phase.DONE
            status.value = summary(j)
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                save()
                when (j.state) {
                    "stopped" -> { phase.value = Phase.STOPPED; status.value = "Parado. " + summary(j) }
                    else -> { if (j.state == "running") j.state = "paused"; save(); phase.value = Phase.PAUSED; status.value = "Pausado. ${GroupCopyLogic.fmtN(j.copied)} copiados até agora." }
                }
            }
            throw e
        } catch (e: Protected) {
            j.state = "protected"; j.inflight = LongArray(0); save()
            phase.value = Phase.PROTECTED; status.value = MSG_PROTECTED
        } catch (e: Exception) {
            val m = e.message ?: e.toString()
            if (GroupCopyLogic.isCopyForbidden(m)) { j.state = "protected"; j.inflight = LongArray(0); save(); phase.value = Phase.PROTECTED; status.value = MSG_PROTECTED }
            else { j.state = "error"; save(); phase.value = Phase.ERROR; status.value = "Erro: $m. Toque em Continuar para tentar de novo (continua de onde parou)." }
        }
    }

    fun summary(j: CopyJob): String = "${GroupCopyLogic.fmtN(j.copied)} copiados para o tópico \"${j.topicName}\"" +
        (if (j.skipped > 0) " • ${GroupCopyLogic.fmtN(j.skipped)} pulados (o Telegram não deixou copiar)" else "") +
        (if (j.failed > 0) " • ${GroupCopyLogic.fmtN(j.failed)} falharam" else "") + "."

    /** Envia um lote (até 100, álbuns inteiros) e espera o Telegram confirmar cada cópia. Retorna (copiados, pulados, falhas). */
    private suspend fun copyBatch(j: CopyJob, b: List<GroupCopyLogic.Item>): Triple<Int, Int, Int> {
        val ids = b.map { it.id }.toLongArray()
        // marcador antes de enviar: se o app for fechado no meio, dá para saber o que já chegou ao tópico
        j.marker = call { Td.send(TdApi.GetForumTopicHistory(j.dest, j.topicId, 0L, 0, 1)) }.messages.filterNotNull().maxOfOrNull { it.id } ?: 0L
        j.inflight = ids; save()

        var ok = 0; var skipped = 0; var failed = 0
        val r = forward(j, ids)
        val sent = r.messages.toList()
        if (sent.all { it == null }) {
            // nada pôde ser copiado: conteúdo protegido? (senão são mídias que o Telegram não deixa copiar: pula)
            val chat = call { Td.send(TdApi.GetChat(j.src)) }
            if (chat.hasProtectedContent) throw Protected()
            val props = try { call { Td.send(TdApi.GetMessageProperties(j.src, ids[0])) } } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
            if (props != null && props.hasProtectedContentByOtherUser) throw Protected()
            return Triple(0, b.size, 0)
        }
        skipped += sent.count { it == null }
        var waiting = ArrayList<Long>()
        for (m in sent) { if (m == null) continue; if (m.sendingState == null) ok++ else waiting += m.id }
        var rounds = 0
        while (waiting.isNotEmpty()) {
            val retry = ArrayList<Long>(); var wait = 0L
            for (tid in waiting) {
                val sr = withTimeoutOrNull(10 * 60_000L) { Td.awaitSend(tid) }
                if (sr == null || sr.message != null) { ok++; continue }   // sem resposta em 10 min: conta como enviado (não duplica)
                val err = sr.error
                if (GroupCopyLogic.isCopyForbidden(err?.message)) throw Protected()
                val fs = GroupCopyLogic.floodSeconds(err?.code ?: 0, err?.message)
                if (fs != null && sr.failedId != 0L && rounds < 30) { retry += sr.failedId; wait = maxOf(wait, fs) } else failed++
            }
            waiting = ArrayList()
            if (retry.isEmpty()) break
            rounds++
            waitFlood(wait)
            // reenvia só as que falharam por flood (as outras do lote já chegaram)
            val rr = try { call { Td.send(TdApi.ResendMessages(j.dest, retry.toLongArray(), null, 0L)) } } catch (e: CancellationException) { throw e } catch (e: Exception) {
                if (GroupCopyLogic.isCopyForbidden(e.message)) throw Protected()
                failed += retry.size; null
            }
            if (rr != null) for (m in rr.messages) { if (m == null) failed++ else if (m.sendingState == null) ok++ else waiting += m.id }
        }
        return Triple(ok, skipped, failed)
    }

    private suspend fun forward(j: CopyJob, ids: LongArray): TdApi.Messages {
        var tries = 0; var other = 0
        while (true) {
            try {
                val opts = TdApi.MessageSendOptions().apply { disableNotification = true }
                return Td.send(TdApi.ForwardMessages(j.dest, TdApi.MessageTopicForum(j.topicId), j.src, ids, opts, true, false))
            } catch (e: TdException) {
                if (GroupCopyLogic.isCopyForbidden(e.message)) throw Protected()
                val s = GroupCopyLogic.floodSeconds(e.code, e.message)
                if (s != null && tries < 50) { waitFlood(s); tries++; continue }
                if (e.code >= 500 && other < 3) { other++; delay(5_000); continue }
                throw e
            }
        }
    }

    private suspend fun waitFlood(s: Long) {
        val prev = status.value
        var left = s + 1
        while (left > 0) { status.value = "Telegram pediu pausa: aguardando ${left}s…"; val step = minOf(left, 5L); delay(step * 1000); left -= step }
        status.value = prev
    }

    /** Repete depois de FLOOD_WAIT ("retry after N"). */
    private suspend fun <T> call(block: suspend () -> T): T {
        var tries = 0
        while (true) {
            try { return block() } catch (e: TdException) {
                val s = GroupCopyLogic.floodSeconds(e.code, e.message)
                if (s != null && tries < 30) { waitFlood(s); tries++; continue }
                throw e
            }
        }
    }

    private suspend fun estimate(j: CopyJob): Int {
        val fs = ArrayList<TdApi.SearchMessagesFilter>()
        if (MediaType.PHOTO in j.types) fs += TdApi.SearchMessagesFilterPhoto()
        if (MediaType.VIDEO in j.types) { fs += TdApi.SearchMessagesFilterVideo(); fs += TdApi.SearchMessagesFilterAnimation(); fs += TdApi.SearchMessagesFilterVideoNote() }
        if (MediaType.FILE in j.types) fs += TdApi.SearchMessagesFilterDocument()
        if (MediaType.AUDIO in j.types) { fs += TdApi.SearchMessagesFilterAudio(); fs += TdApi.SearchMessagesFilterVoiceNote() }
        var n = 0
        for (f in fs) n += try { Td.send(TdApi.GetChatMessageCount(j.src, null, f, false)).count } catch (_: TdException) { 0 }
        return n
    }

    fun typeOf(c: TdApi.MessageContent?): MediaType? = when (c) {
        is TdApi.MessagePhoto -> MediaType.PHOTO
        is TdApi.MessageVideo, is TdApi.MessageAnimation, is TdApi.MessageVideoNote -> MediaType.VIDEO
        is TdApi.MessageDocument -> MediaType.FILE
        is TdApi.MessageAudio, is TdApi.MessageVoiceNote -> MediaType.AUDIO
        else -> null
    }

    // ---------------- arquivo ----------------

    private fun load() {
        val f = file ?: return
        if (!f.exists()) return
        try {
            val o = JSONObject(f.readText())
            activeKey = o.optString("active", "")
            val a = o.optJSONArray("jobs") ?: JSONArray()
            synchronized(jobs) {
                jobs.clear()
                for (i in 0 until a.length()) {
                    val x = a.getJSONObject(i)
                    val inf = x.optJSONArray("inflight")
                    val j = CopyJob(x.getString("key"), x.getLong("src"), x.optString("srcTitle"), x.getLong("dest"), x.optString("destTitle"),
                        x.getInt("topicId"), x.optString("topicName"), GroupCopyLogic.typesFromString(x.optString("types")),
                        x.optLong("lastId"), x.optInt("copied"), x.optInt("skipped"), x.optInt("failed"), x.optString("state", "new"),
                        if (inf == null) LongArray(0) else LongArray(inf.length()) { inf.getLong(it) }, x.optLong("marker"),
                        x.optInt("batchesDone"), x.optLong("updatedAt"))
                    jobs[j.key] = j
                }
            }
        } catch (e: Exception) { try { CrashLog.write("salvar grupo: arquivo de progresso ilegível", e) } catch (_: Throwable) {} }
    }

    @Synchronized private fun save() {
        val f = file ?: return
        try {
            val a = JSONArray()
            synchronized(jobs) {
                for (j in jobs.values) a.put(JSONObject().put("key", j.key).put("src", j.src).put("srcTitle", j.srcTitle).put("dest", j.dest)
                    .put("destTitle", j.destTitle).put("topicId", j.topicId).put("topicName", j.topicName).put("types", GroupCopyLogic.typesToString(j.types))
                    .put("lastId", j.lastId).put("copied", j.copied).put("skipped", j.skipped).put("failed", j.failed).put("state", j.state)
                    .put("inflight", JSONArray(j.inflight.toList())).put("marker", j.marker).put("batchesDone", j.batchesDone).put("updatedAt", j.updatedAt))
            }
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.writeText(JSONObject().put("active", activeKey).put("jobs", a).toString())
            if (!tmp.renameTo(f)) { f.writeText(tmp.readText()); tmp.delete() }
        } catch (_: Exception) {}
    }
}
