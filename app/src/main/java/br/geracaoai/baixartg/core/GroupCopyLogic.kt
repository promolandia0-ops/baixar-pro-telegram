package br.geracaoai.baixartg.core

/**
 * Regras puras do "Salvar grupo inteiro" (sem Android/TDLib, testáveis na JVM):
 * filtro de tipos, filtro de retomada, lotes de até 100 sem separar álbuns, espera de flood e erros de "não pode copiar".
 */
object GroupCopyLogic {
    enum class MediaType(val label: String) { PHOTO("Fotos"), VIDEO("Vídeos"), FILE("Arquivos"), AUDIO("Áudios") }

    /** Mensagem compacta da origem: id, álbum (0 = sem álbum) e tipo de mídia. */
    data class Item(val id: Long, val albumId: Long, val type: MediaType)

    const val MAX_BATCH = 100

    /** Padrão: todos os tipos marcados. */
    val ALL_TYPES: Set<MediaType> = MediaType.entries.toSet()

    /** Mensagem entra na cópia? (null = não é mídia: texto, enquete, serviço…) */
    fun wanted(type: MediaType?, selected: Set<MediaType>): Boolean = type != null && type in selected

    /** Retomada: só o que ainda não foi copiado (id maior que o último copiado), sem repetidos, do mais antigo para o mais novo. */
    fun pending(items: List<Item>, lastCopiedId: Long): List<Item> =
        items.asSequence().filter { it.id > lastCopiedId }.distinctBy { it.id }.sortedBy { it.id }.toList()

    /**
     * Lotes de até [max] mensagens, o mais cheios possível. Um álbum (mesmo mediaAlbumId, mensagens seguidas) nunca é
     * dividido entre dois lotes: se não cabe no lote atual, o lote fecha mais curto e o álbum vai inteiro para o próximo.
     * Entrada já ordenada (use [pending]).
     */
    fun batches(items: List<Item>, max: Int = MAX_BATCH): List<List<Item>> {
        require(max > 0)
        // 1) unidades: álbum inteiro (consecutivo) ou mensagem solta
        val units = ArrayList<List<Item>>()
        var cur = ArrayList<Item>()
        for (it in items) {
            if (cur.isNotEmpty() && (it.albumId == 0L || it.albumId != cur.last().albumId)) { units += cur; cur = ArrayList() }
            cur += it
        }
        if (cur.isNotEmpty()) units += cur
        // 2) enche cada lote
        val out = ArrayList<List<Item>>()
        var b = ArrayList<Item>()
        for (u in units) {
            if (u.size > max) {   // álbum maior que o lote (não acontece no Telegram: máx. 10): corta em pedaços
                if (b.isNotEmpty()) { out += b; b = ArrayList() }
                u.chunked(max).forEach { out += it }
                continue
            }
            if (b.size + u.size > max) { out += b; b = ArrayList() }
            b.addAll(u)
        }
        if (b.isNotEmpty()) out += b
        return out
    }

    /** Segundos pedidos pelo Telegram ("Too Many Requests: retry after 7", "FLOOD_WAIT_30"), ou null se não for flood. */
    fun floodSeconds(code: Int, message: String?): Long? {
        val m = Regex("""(?i)(?:retry after|FLOOD_WAIT_|FLOOD_PREMIUM_WAIT_)\s*(\d+)""").find(message ?: "")
        if (m != null) return m.groupValues[1].toLongOrNull() ?: 5L
        return if (code == 429) 5L else null
    }

    /** Erro de conteúdo protegido / proibido de encaminhar ou copiar. */
    fun isCopyForbidden(message: String?): Boolean {
        val s = (message ?: "").lowercase()
        return listOf("can't be forwarded", "can't be copied", "cannot be forwarded", "cannot be copied", "can't forward", "can't copy",
            "chat_forwards_restricted", "forwards_restricted", "protected", "noforwards")
            .any { it in s }
    }

    /**
     * Depois de o app ser fechado no meio de um lote: [outgoingAfterMarker] mensagens nossas apareceram no tópico depois do
     * marcador gravado antes do envio. Retorna quantas mensagens do começo do lote já chegaram (não reenviar).
     */
    fun alreadyDelivered(batchSize: Int, outgoingAfterMarker: Int): Int = outgoingAfterMarker.coerceIn(0, batchSize)

    /** Estimativa de tempo restante em segundos (média do que já foi feito nesta sessão). -1 = sem dados ainda. */
    fun etaSeconds(doneThisSession: Int, elapsedMs: Long, remaining: Int): Long {
        if (doneThisSession <= 0 || elapsedMs <= 0) return -1
        if (remaining <= 0) return 0
        return (elapsedMs.toDouble() / doneThisSession * remaining / 1000.0).toLong()
    }

    fun fmtEta(s: Long): String = when {
        s < 0 -> "calculando…"
        s < 60 -> "menos de 1 min"
        s < 3600 -> "~${(s + 59) / 60} min"
        else -> { val h = s / 3600; val m = (s % 3600) / 60; "~${h} h" + (if (m > 0) " ${m} min" else "") }
    }

    fun fmtN(n: Int): String = "%,d".format(n).replace(',', '.')

    /** Texto do progresso: "Lote 12 de 50 • 1.200 de 5.000". */
    fun progressLine(batchNo: Int, batchTotal: Int, copied: Int, total: Int): String =
        (if (batchTotal > 0) "Lote ${fmtN(batchNo.coerceAtMost(batchTotal))} de ${fmtN(batchTotal)} • " else "") +
            "${fmtN(copied)} de ${if (total > 0) fmtN(total) else "?"}"

    fun typesToString(t: Set<MediaType>): String = t.joinToString(",") { it.name }
    fun typesFromString(s: String?): Set<MediaType> {
        val r = (s ?: "").split(',').mapNotNull { n -> MediaType.entries.firstOrNull { it.name == n.trim() } }.toSet()
        return r.ifEmpty { ALL_TYPES }
    }

    /** Mesmo nome de tópico (ignora maiúsculas e espaços nas pontas). */
    fun sameTopicName(a: String, b: String) = a.trim().equals(b.trim(), ignoreCase = true)

    /** Nome de tópico válido no Telegram (1–128 caracteres). */
    fun topicName(raw: String, fallback: String): String = raw.trim().ifBlank { fallback.trim() }.ifBlank { "Salvos" }.take(128)
}
