package br.geracaoai.baixartg.core

import br.geracaoai.baixartg.Prefs

import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Dispatchers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.OutputStream
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.coroutineContext

/**
 * Erro de download com o motivo em português. [code] = HTTP que causou (0 = não HTTP).
 * [permanent] = não adianta tentar de novo (DRM, maior que o limite do Telegram).
 * [expired] = o link parou de valer (401/403/404/410, página no lugar do vídeo): precisa reabrir a página e pegar link novo.
 */
open class DlException(msg: String, val code: Int = 0, val permanent: Boolean = false, val expired: Boolean = false) : IOException(msg) {
    companion object {
        /** Códigos que indicam link vencido/assinatura inválida ou origem recusada. */
        fun isExpiredCode(c: Int) = c == 401 || c == 403 || c == 404 || c == 410 || c == 498
        fun http(c: Int, onde: String) = DlException(
            when (c) {
                401, 403 -> "O site recusou o $onde (HTTP $c: link expirado ou sem permissão)"
                404, 410 -> "O $onde não existe mais (HTTP $c: link expirado)"
                429 -> "O site pediu para ir mais devagar (HTTP 429) no $onde"
                in 500..599 -> "O servidor do vídeo deu erro (HTTP $c) no $onde"
                else -> "HTTP $c no $onde"
            }, code = c, expired = isExpiredCode(c))
    }
}

/** Baixa vídeos para o celular. progress(baixado, total ou -1). */
object Downloader {
    @Volatile var lastProbeError: String? = null
    const val DEFAULT_SERVER = "https://baixar-video-ezck.onrender.com"

    private fun req(url: String, referer: String?, headers: Map<String, String> = emptyMap()): Request {
        if (headers.isNotEmpty()) return MseDownloader.buildRequest(url, headers, referer)
        return Request.Builder().url(url).header("Accept", "*/*").apply {
            val ref = if (referer != null && referer != url) referer else try { java.net.URI(url).let { "${it.scheme}://${it.authority}/" } } catch (_: Exception) { null }
            if (ref != null) {
                header("Referer", ref)
                try {
                    val o = java.net.URI(ref)
                    if (o.scheme != null && o.authority != null) header("Origin", "${o.scheme}://${o.authority}")
                } catch (_: Exception) {}
            }
        }.build()
    }

    fun sniffFile(file: File): String = file.inputStream().use { ins ->
        val buf = ByteArray(64)
        val n = ins.read(buf)
        if (n <= 0) "unknown" else Extract.sniffMagic(if (n == buf.size) buf else buf.copyOf(n))
    }

    /**
     * Origem (Referer) que o servidor do vídeo aceita: testa a do pedido original, a que o player usou ao tocar, a página,
     * o endereço do site, a do próprio servidor e nenhuma; fica a primeira que devolve vídeo (não página/erro).
     */
    suspend fun pickReferer(f: Found): String? {
        if (f.kind != Kind.HLS && f.kind != Kind.DIRECT) return null
        val play = try { PlayCapture.bestFor(f)?.takeIf { Trail.key(it.url) == Trail.key(f.url) }?.referer } catch (_: Exception) { null }
        val pageO = Net.originOf(f.page); val urlO = Net.originOf(f.url)
        val cands = listOf(f.ref, play, f.page.ifBlank { null }, pageO, urlO, "").distinct()
        for (r in cands) {
            val res = kotlinx.coroutines.withTimeoutOrNull(10_000) {
                try {
                    val b = Request.Builder().url(f.url).header("Accept", "*/*").header("Range", "bytes=0-4095")
                    if (!r.isNullOrBlank()) { b.header("Referer", r); Net.originOf(r)?.let { b.header("Origin", it.trimEnd('/')) } }
                    Net.fast.newCall(b.build()).await().use { resp ->
                        val head = resp.body?.byteStream()?.use { s -> val buf = ByteArray(4096); val n = s.read(buf); if (n > 0) buf.copyOf(n) else ByteArray(0) } ?: ByteArray(0)
                        resp.code to DetScan.sniff(head, resp.header("Content-Type"))
                    }
                } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; null }
            } ?: continue
            if (res.first in 200..299 && (DetScan.isVideoSniff(res.second) || res.second == "text" && f.kind == Kind.HLS)) {
                if (r != f.ref) Trail.here("origem certa", "o vídeo só abriu com a origem: ${when (r) { "" -> "nenhuma"; f.page -> "a página"; pageO -> "o endereço do site"; urlO -> "o próprio servidor do vídeo"; play -> "a do player (" + Trail.host(r) + ")"; else -> Trail.host(r) }}")
                return r
            }
        }
        return null
    }

    /** [serverFallback] = false quando quem chama já tem a etapa do servidor yt-dlp (a fila): não pergunta duas vezes ao servidor. */
    suspend fun download(f: Found, dir: File, server: String, maxHeight: Int = 0, fast: Boolean = false, serverFallback: Boolean = true, progress: (Long, Long) -> Unit): File {
        val picked = try { pickReferer(f) } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; null }
        val ref = picked?.ifBlank { null } ?: f.ref ?: f.page
        if (f.kind == Kind.MEGA) return Mega.download(f, dir, progress)
        // DASH (.mpd: vídeo e áudio separados): baixa as duas faixas na maior qualidade e junta (antes ia para o leitor de HLS e falhava "Playlist vazia")
        if ((f.kind == Kind.DIRECT || f.kind == Kind.HLS) && Extract.isDash(f.url)) {
            return MseDownloader.downloadDash(CapturedReq(f.url), ref, dir, f.title, maxHeight, progress = progress)
        }
        val raw = if (Bunkr.applies(f)) bunkr(f, dir, progress) else when (f.kind) {
            // sempre o modo rápido (várias conexões); ele mesmo cai para 1 conexão quando o site não aceita partes
            Kind.DIRECT -> try { retry { directFast(f.url, ref, dir, f.title, progress) } } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                if (serverFallback && f.page != f.url && !(e is DlException && e.permanent)) serverOr(e) { viaServer(f.page, dir, server, progress) } else throw e
            }
            Kind.PHOTO -> try { retry { photo(f.url, ref, dir, f.title, progress, pageUrl = f.page) } } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                val fb = PhotoGrab.fallback(f.url) ?: throw e
                photo(fb, ref, dir, f.title, progress, pageUrl = f.page)
            }
            // stream falhou: tenta a página pelo servidor yt-dlp (antes o item falhava direto)
            Kind.HLS -> try { hls(f.url, ref, dir, f.title, progress, maxHeight = maxHeight) } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                if (serverFallback && f.page.isNotBlank() && f.page != f.url && !Extract.isVideoUrl(f.page) && !(e is DlException && e.permanent)) serverOr(e) { viaServer(f.page, dir, server, progress) } else throw e
            }
            Kind.SERVER -> viaServer(f.url, dir, server, progress)
            Kind.MEGA -> Mega.download(f, dir, progress)
            Kind.MSE -> BrowserMseDownloader.download(f, dir, maxHeight, progress)
        }
        if (f.kind == Kind.PHOTO) return raw
        val k = sniffFile(raw)
        if (k == "image" || k == "html") {
            raw.delete()
            val page = f.page.ifBlank { f.url }
            var recovered: File? = null
            if (page.isNotBlank() && (page != f.url || f.kind != Kind.SERVER)) {
                try { recovered = viaServer(page, dir, server, progress) } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                }
            }
            if (recovered != null) {
                val k2 = sniffFile(recovered)
                if (k2 == "image" || k2 == "html") {
                    recovered.delete()
                    throw DlException("O arquivo não é um vídeo (veio ${if (k2 == "image") "uma imagem (capa)" else "uma página"}).")
                }
                return recovered
            }
            throw DlException("O arquivo não é um vídeo (veio ${if (k == "image") "uma imagem (capa)" else "uma página"}).")
        }
        return raw
    }

    /** Tenta o servidor; se ele também falhar, o erro mostrado é o do link (o motivo real), com o do servidor junto. */
    private suspend fun serverOr(first: Exception, f: suspend () -> File): File = try { f() } catch (e2: Exception) {
        if (e2 is kotlinx.coroutines.CancellationException) throw e2
        val m1 = first.message ?: first.javaClass.simpleName
        throw DlException("$m1 • servidor yt-dlp: ${e2.message?.take(80) ?: "falhou"}", code = (first as? DlException)?.code ?: 0, expired = (first as? DlException)?.expired ?: false)
    }

    /** Arquivo vindo de HLS precisa ser remuxado (.ts/fMP4 -> MP4) sem recodificar. Áudio separado fica em "<arquivo>.audio". */
    fun isHlsOutput(f: File) = f.name.contains(".hls.")
    fun audioOf(f: File) = File(f.path + ".audio")

    /** Bunkr: resolve a página /f/ (ou assina a URL do CDN) e baixa com Referer do site; 3 tentativas com token novo. */
    suspend fun bunkr(f: Found, dir: File, progress: (Long, Long) -> Unit): File {
        var last: Exception? = null
        for (attempt in 1..3) {
            try {
                val m = when {
                    Bunkr.isBunkrPage(f.url) -> Bunkr.resolve(f.url)
                    Bunkr.isCdn(f.url) && (attempt == 1 || !Bunkr.isBunkrPage(f.page)) -> Bunkr.Media(Bunkr.sign(f.url, referer = f.page), Bunkr.origin(f.page), f.title)
                    else -> Bunkr.resolve(f.page)
                }
                return direct(m.url, m.referer, dir, m.title.ifBlank { f.title }, progress)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                last = e; kotlinx.coroutines.delay(1500L * attempt)
            }
        }
        throw last ?: DlException("Bunkr: falhou")
    }

    fun safe(t: String) = t.replace(Regex("""\.(mp4|webm|mov|mkv|m4v|ts|m3u8|mpd|jpe?g|png|webp|gif|avif|bmp)$""", RegexOption.IGNORE_CASE), "").replace(Regex("""[^\p{L}\p{N}\-_. ]+"""), "").trim().take(60).ifBlank { "arquivo" }

    private fun extOf(url: String, ct: String?): String {
        val e = Regex("""\.(mp4|webm|mov|m4v|mkv|jpe?g|png|webp|gif|avif|bmp)(?:$|[?#/])""", RegexOption.IGNORE_CASE).find(url)?.groupValues?.get(1)?.lowercase()
        val ext = e?.let { if (it == "jpeg") "jpg" else it }
        if (ext != null) return ext
        val c = (ct ?: "").lowercase()
        return when {
            c.contains("jpeg") || c.contains("jpg") -> "jpg"
            c.contains("png") -> "png"
            c.contains("webp") -> "webp"
            c.contains("gif") -> "gif"
            c.contains("avif") -> "avif"
            c.contains("webm") -> "webm"
            c.contains("quicktime") -> "mov"
            else -> "mp4"
        }
    }

    /** HEAD ou GET Range 0-0 para descobrir o Content-Type de URLs de player/API sem extensão. */
    suspend fun sniffType(url: String, referer: String? = null): String? {
        return try {
            val r0 = req(url, referer)
            val head = Net.http.newCall(r0.newBuilder().head().build()).await().use { r ->
                val ct = r.header("Content-Type")
                if ((r.isSuccessful || r.code == 405 || r.code == 403) && !ct.isNullOrBlank() && !ct.contains("text/html", true)) ct else null
            }
            if (head != null) return head
            Net.http.newCall(r0.newBuilder().header("Range", "bytes=0-0").build()).await().use { r ->
                val ct = r.header("Content-Type")
                if ((r.isSuccessful || r.code == 206) && !ct.isNullOrBlank() && !ct.contains("text/html", true)) ct else null
            }
        } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; null }
    }

    /** Foto: bytes originais, com cookies/UA do navegador e Referer da página; confere pelo conteúdo que é imagem e acerta a extensão. */
    suspend fun photo(url: String, referer: String?, dir: File, title: String, progress: (Long, Long) -> Unit, pageUrl: String = ""): File {
        val resolved = PhotoResolve.resolveAndFetch(
            url = url,
            pageUrl = pageUrl,
            referer = referer,
            fetchHtml = { u, ref -> PageResolver.fetch(u, ref) },
            fetchBytes = { u, ref -> fetchPhotoBytes(u, ref) }
        )
        if (resolved != null) {
            val out = File(dir, safe(title) + "_" + System.nanoTime() + "." + resolved.ext)
            kotlinx.coroutines.withContext(Dispatchers.IO) { out.writeBytes(resolved.bytes) }
            progress(resolved.bytes.size.toLong(), resolved.bytes.size.toLong())
            return out
        }
        val first = photoOnce(url, referer, dir, title, progress)
        val long = photoLongSide(first)
        if (long in 1 until 400) {
            val alts = (PhotoGrab.upgradeVariants(url) + listOfNotNull(PhotoGrab.fallback(url))).distinct().filter { it != url }
            for (alt in alts) {
                try {
                    val second = photoOnce(alt, referer, dir, title, progress)
                    if (photoLongSide(second) > long) { first.delete(); return second }
                    second.delete()
                } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) { first.delete(); throw e } }
            }
        }
        return first
    }
    private suspend fun fetchPhotoBytes(url: String, referer: String?): ByteArray? = kotlinx.coroutines.withContext(Dispatchers.IO) {
        val rq = req(url, referer).newBuilder().header("Accept", "image/avif,image/webp,image/apng,image/*,*/*;q=0.8").build()
        try {
            Net.http.newCall(rq).await().use { r ->
                if (!r.isSuccessful) return@withContext null
                val ct = r.header("Content-Type").orEmpty()
                if (ct.contains("text/html", true)) return@withContext null
                val bytes = r.body?.bytes() ?: return@withContext null
                if (PhotoGrab.imageExt(bytes) == null) null else bytes
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            null
        }
    }
    fun photoLongSide(file: File): Int = try {
        val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeFile(file.absolutePath, o)
        maxOf(o.outWidth, o.outHeight).coerceAtLeast(0)
    } catch (_: Exception) { 0 }
    private suspend fun photoOnce(url: String, referer: String?, dir: File, title: String, progress: (Long, Long) -> Unit): File {
        val rq = req(url, referer).newBuilder().header("Accept", "image/avif,image/webp,image/apng,image/*,*/*;q=0.8").build()
        Net.http.newCall(rq).await().use { r ->
            if (!r.isSuccessful) throw DlException("HTTP ${r.code} ao baixar a foto")
            val tmp = File(dir, safe(title) + "_" + System.nanoTime() + ".part")
            save(r, tmp, progress)
            val head = tmp.inputStream().use { val b = ByteArray(32); val n = it.read(b); if (n <= 0) ByteArray(0) else b.copyOf(n) }
            val ext = PhotoGrab.imageExt(head)
            if (ext == null) { val k = Extract.sniffMagic(head); tmp.delete(); throw DlException(if (k == "html") "O link devolveu uma página, não uma foto" else "O arquivo não é uma imagem") }
            val out = File(dir, tmp.name.removeSuffix(".part") + "." + ext)
            if (!tmp.renameTo(out)) { tmp.copyTo(out, true); tmp.delete() }
            return out
        }
    }

    /** Origens a tentar quando o servidor recusa (401/403): a informada, o endereço do site dela, a do próprio servidor. */
    internal fun refererCandidates(url: String, referer: String?): List<String?> =
        listOf(referer, referer?.let { Net.originOf(it) }, Net.originOf(url)).filter { !it.isNullOrBlank() }.distinct().ifEmpty { listOf(null) }

    /**
     * Arquivo inteiro numa conexão. Se o servidor recusar (401/403) tenta outras origens; se a conexão cair no meio,
     * continua de onde parou (Range bytes=N-) em vez de começar do zero. Content-Type errado (text/html num MP4)
     * não derruba: quem decide é o começo do arquivo.
     */
    suspend fun direct(url: String, referer: String?, dir: File, title: String, progress: (Long, Long) -> Unit): File {
        var lastErr: DlException? = null
        for (ref in refererCandidates(url, referer)) {
            val r = Net.http.newCall(req(url, ref)).await()
            Trail.here("arquivo direto", "HTTP ${r.code} • ${r.header("Content-Type") ?: "?"} • ${Trail.host(url)} • origem ${Trail.host(ref).ifBlank { "nenhuma" }}")
            if (!r.isSuccessful) {
                r.close()
                lastErr = DlException.http(r.code, "vídeo")
                if (r.code == 401 || r.code == 403) continue   // outra origem pode abrir
                throw lastErr
            }
            val ct = r.header("Content-Type")
            val head = try { r.peekBody(64).bytes() } catch (_: Exception) { ByteArray(0) }
            val kind = if (head.isEmpty()) "unknown" else Extract.sniffMagic(head)
            if (kind == "html" || (kind != "video" && ct != null && ct.contains("text/html", true))) {
                r.close()
                throw DlException("O link devolveu uma página, não um vídeo (link expirado ou bloqueado)", expired = true)
            }
            try { checkSize(r.body?.contentLength() ?: -1L) } catch (e: DlException) { r.close(); throw e }
            val out = File(dir, safe(title) + "_" + System.nanoTime() + "." + extOf(url, ct))
            saveResumable(r, out, url, ref, progress)
            return out
        }
        throw lastErr ?: DlException("Falha ao baixar")
    }

    /** Grava a resposta; se cair no meio e o servidor aceitar Range, pede só o que falta (até 6 vezes). */
    private suspend fun saveResumable(first: Response, out: File, url: String, ref: String?, progress: (Long, Long) -> Unit) {
        val total = first.body?.contentLength()?.takeIf { it > 0 && first.header("Content-Encoding").isNullOrBlank() } ?: -1L
        var got = 0L
        var resp: Response? = first
        var resumes = 0
        try {
            val os = out.outputStream()
            try {
                var lastMsg = ""
                while (true) {
                    val r = resp
                    if (r == null) {
                        // caiu no meio: pede só o que falta
                        if (++resumes > 6) throw DlException("Download incompleto: $lastMsg")
                        kotlinx.coroutines.delay(800L * resumes)
                        val rq = req(url, ref).newBuilder().header("Range", "bytes=$got-").header("Accept-Encoding", "identity").build()
                        val nr = try { Net.http.newCall(rq).await() } catch (e2: IOException) { lastMsg = e2.message ?: "sem conexão"; null } ?: continue
                        if (nr.code != 206 || MseDownloader.parseContentRange(nr.header("Content-Range"))?.start != got) {
                            nr.close(); throw DlException("Download incompleto e o servidor não deixa continuar de onde parou (HTTP ${nr.code})")
                        }
                        Trail.here("arquivo direto", "conexão caiu em ${got / 1024} KB; continuando de onde parou ($resumes/6)")
                        resp = nr; continue
                    }
                    try {
                        r.use { rr -> got = copy(rr.body?.byteStream() ?: throw DlException("Resposta vazia"), os, got, total, progress) { got = it } }
                        resp = null
                        if (total <= 0 || got >= total) break
                        lastMsg = "conexão fechou antes do fim (${got / 1024} de ${total / 1024} KB)"
                    } catch (e: IOException) {
                        resp = null
                        coroutineContext.ensureActive()
                        if (e is DlException) throw e
                        if (total <= 0 || got <= 0) throw DlException("Download incompleto: ${e.message ?: "conexão caiu"}")
                        lastMsg = e.message ?: "conexão caiu"
                    }
                }
            } finally { os.close() }
        } catch (e: Throwable) { resp?.close(); out.delete(); throw e }
        if (got == 0L) { out.delete(); throw DlException("Arquivo vazio") }
        if (total > 0 && got < total) { out.delete(); throw DlException("Download incompleto") }
    }

    /**
     * Como o 1DM: com suporte a Range, até 16 conexões ao mesmo tempo no mesmo arquivo, em pedaços de 4 MB que cada
     * conexão vai pegando de uma fila (a mais rápida pega mais), gravados direto na posição certa.
     * Sem Range ou arquivo pequeno (< 4 MB): download normal.
     */
    suspend fun directFast(url: String, referer: String?, dir: File, title: String, progress: (Long, Long) -> Unit): File {
        val probeReq = req(url, referer).newBuilder().header("Range", "bytes=0-0").build()
        val info = try {
            Net.http.newCall(probeReq).await().use { r ->
                val ct = r.header("Content-Type")
                val total = r.header("Content-Range")?.substringAfter('/')?.trim()?.toLongOrNull() ?: -1L
                if (r.code == 206 && total > 0 && !(ct?.contains("text/html", true) ?: false)) total to ct else null
            }
        } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; null }
        if (info != null) checkSize(info.first)
        if (info == null || info.first < 4L * 1024 * 1024) return direct(url, referer, dir, title, progress)
        val (total, ct) = info
        val out = File(dir, safe(title) + "_" + System.nanoTime() + "." + extOf(url, ct))
        val pedaco = 4L * 1024 * 1024
        val n = (total + pedaco - 1) / pedaco
        val prox = java.util.concurrent.atomic.AtomicLong(0)
        val got = java.util.concurrent.atomic.AtomicLong(0)
        val last = java.util.concurrent.atomic.AtomicLong(0)
        try {
            java.io.RandomAccessFile(out, "rw").use { raf ->
                raf.setLength(total)
                val ch = raf.channel
                coroutineScope {
                    (0 until minOf(16L, n).toInt()).map {
                        async(Dispatchers.IO) {
                            while (true) {
                                val k = prox.getAndIncrement(); if (k >= n) break
                                val from = k * pedaco; val to = minOf(total, from + pedaco) - 1
                                var pos = from
                                retry(6) {
                                    if (pos > to) return@retry
                                    val rq = req(url, referer).newBuilder().header("Range", "bytes=$pos-$to").header("Accept-Encoding", "identity").build()
                                    Net.http.newCall(rq).await().use { r ->
                                        // 200 = servidor ignorou o Range e mandaria o arquivo inteiro: não serve para partes
                                        if (r.code != 206) throw DlException("Servidor recusou download em partes (HTTP ${r.code})")
                                        val cr = MseDownloader.parseContentRange(r.header("Content-Range"))
                                        if (cr != null && cr.start != pos) throw DlException("Servidor devolveu a parte errada (pedi $pos, veio ${cr.start})")
                                        val ins = r.body?.byteStream() ?: throw DlException("Resposta vazia")
                                        val buf = ByteArray(256 * 1024)
                                        while (pos <= to) {
                                            coroutineContext.ensureActive()
                                            val q = ins.read(buf, 0, minOf(buf.size.toLong(), to - pos + 1).toInt()); if (q < 0) break
                                            val bb = java.nio.ByteBuffer.wrap(buf, 0, q); var w = pos
                                            while (bb.hasRemaining()) w += ch.write(bb, w)
                                            pos += q
                                            val g = got.addAndGet(q.toLong())
                                            val now = System.currentTimeMillis()
                                            val l = last.get()
                                            if (now - l > 300 && last.compareAndSet(l, now)) progress(g, total)
                                        }
                                        if (pos <= to) throw DlException("Download incompleto")
                                    }
                                }
                            }
                        }
                    }.forEach { it.await() }
                }
            }
        } catch (e: Throwable) {
            out.delete()
            if (e is kotlinx.coroutines.CancellationException) throw e
            Trail.here("arquivo direto", "download em partes falhou (${e.message?.take(80)}); baixando numa conexão só")
            return direct(url, referer, dir, title, progress)   // qualquer problema com partes: modo normal
        }
        progress(total, total)
        return out
    }

    /**
     * Limite de tamanho do envio (Telegram: 2 GB, 4 GB com Premium). Definido pela fila; 0 = sem limite (testes).
     * Conferido ANTES de baixar quando o servidor informa o tamanho: não gasta 2 GB de internet à toa.
     */
    @Volatile var sizeLimit: () -> Long = { 0L }
    fun checkSize(bytes: Long) {
        val lim = try { sizeLimit() } catch (_: Exception) { 0L }
        if (lim > 0 && bytes > lim) throw DlException("Vídeo de ${bytes / (1024 * 1024)} MB: maior que o limite do Telegram (${lim / (1024 * 1024)} MB)", permanent = true)
    }

    private suspend fun save(r: Response, out: File, progress: (Long, Long) -> Unit, startAt: Long = 0, total: Long = -1) {
        val body = r.body ?: throw DlException("Resposta vazia")
        val len = if (total > 0) total else body.contentLength()
        var got = startAt
        try {
            out.outputStream().use { os -> got = copy(body.byteStream(), os, got, len, progress) }
        } catch (e: Throwable) { out.delete(); throw e }
        if (got - startAt == 0L) { out.delete(); throw DlException("Arquivo vazio") }
        if (len > 0 && got < len) { out.delete(); throw DlException("Download incompleto") }
    }

    /** [written] recebe o total gravado a cada bloco: se a conexão cair no meio, quem chama sabe de onde continuar. */
    private suspend fun copy(ins: java.io.InputStream, os: OutputStream, start: Long, len: Long, progress: (Long, Long) -> Unit, written: ((Long) -> Unit)? = null): Long {
        val buf = ByteArray(256 * 1024); var got = start; var last = 0L
        while (true) {
            coroutineContext.ensureActive()
            val n = ins.read(buf); if (n < 0) break
            os.write(buf, 0, n); got += n; written?.invoke(got)
            val now = System.currentTimeMillis(); if (now - last > 300) { last = now; progress(got, len) }
        }
        progress(got, len); return got
    }

    /** Usa o backend baixar-video (yt-dlp + fallback HTML/KVS). */
    suspend fun viaServer(pageUrl: String, dir: File, server: String, progress: (Long, Long) -> Unit): File {
        val base = server.trimEnd('/')
        val json = "application/json".toMediaType()
        val body = session(JSONObject().put("url", pageUrl).put("mode", "video"), pageUrl).toString().toRequestBody(json)
        val r = Net.slow.newCall(Request.Builder().url("$base/api/download").post(body).build()).await()
        r.use {
            val ct = r.header("Content-Type") ?: ""
            if (ct.contains("application/json")) {
                val j = JSONObject(r.body?.string() ?: "{}")
                if (!j.optBoolean("ok")) throw DlException(j.optString("error", "Servidor não conseguiu").take(200))
                val title = j.optString("title", "video")
                Trail.here("servidor yt-dlp", "reconheceu (${j.optString("extractor").ifBlank { "?" }}) • entrega: ${j.optString("method")} • origem enviada ${Trail.host(RefererHints.get(pageUrl) ?: pageUrl)}")
                return when (j.optString("method")) {
                    "redirect" -> j.getString("url").let { u ->
                        if (u.contains(".m3u8", true)) hls(u, pageUrl, dir, title, progress)
                        else directFast(u, pageUrl, dir, title, progress)   // link que o servidor achou: baixa no celular com várias conexões
                    }
                    "proxy" -> {
                        val pb = session(JSONObject().put("page_url", pageUrl), pageUrl).toString().toRequestBody(json)
                        Net.slow.newCall(Request.Builder().url("$base/api/proxy").post(pb).build()).await().use { p ->
                            if (!p.isSuccessful) throw DlException("Servidor: " + (p.body?.string()?.let { s -> try { JSONObject(s).optString("error") } catch (_: Exception) { s } } ?: "HTTP ${p.code}").take(200))
                            val out = File(dir, safe(title) + "_" + System.nanoTime() + ".mp4"); save(p, out, progress); out
                        }
                    }
                    else -> throw DlException("Resposta inesperada do servidor")
                }
            }
            if (!r.isSuccessful) throw DlException("Servidor HTTP ${r.code}")
            val name = Regex("""filename="?([^";]+)""").find(r.header("Content-Disposition") ?: "")?.groupValues?.get(1) ?: "video.mp4"
            val out = File(dir, safe(name.substringBeforeLast('.')) + "_" + System.nanoTime() + "." + name.substringAfterLast('.', "mp4"))
            save(r, out, progress); return out
        }
    }

    /** Playlist + endereço FINAL (depois de redirecionamentos): os pedaços relativos são resolvidos contra ele. */
    internal suspend fun textAt(url: String, referer: String?, headers: Map<String, String> = emptyMap()): Pair<String, String> =
        Net.http.newCall(req(url, referer, headers)).await().use { r ->
            if (!r.isSuccessful) throw DlException.http(r.code, "lista do vídeo (playlist)")
            val body = r.body?.string().orEmpty()
            val t = body.trimStart('\uFEFF', ' ', '\n', '\r', '\t')
            if (!t.startsWith("#EXTM3U") && !t.startsWith("#EXT")) {
                val looksHtml = t.startsWith("<") || t.contains("<html", true)
                throw DlException(if (looksHtml) "A lista do vídeo veio como página (link expirado ou bloqueado)" else "A lista do vídeo (HLS) veio vazia ou inválida", expired = looksHtml)
            }
            r.request.url.toString() to body
        }
    private suspend fun text(url: String, referer: String?, headers: Map<String, String> = emptyMap()): String = textAt(url, referer, headers).second
    private suspend fun bytes(url: String, referer: String?, headers: Map<String, String> = emptyMap()): ByteArray = bytesRange(url, referer, headers, null)

    /**
     * Pedaço (inteiro ou só [range], de EXT-X-BYTERANGE). Se o servidor ignorar o Range e devolver 200 com o
     * arquivo todo, recorta a parte pedida (antes gravava o arquivo inteiro a cada pedaço).
     */
    internal suspend fun bytesRange(url: String, referer: String?, headers: Map<String, String>, range: LongRange?, what: String = "pedaço do vídeo"): ByteArray {
        var rq = req(url, referer, headers)
        if (range != null) rq = rq.newBuilder().header("Range", "bytes=${range.first}-${range.last}").header("Accept-Encoding", "identity").build()
        return Net.http.newCall(rq).await().use { r ->
            if (!r.isSuccessful) throw DlException.http(r.code, what)
            val b = r.body?.bytes() ?: throw DlException("Resposta vazia no $what")
            when {
                range == null -> b
                r.code == 206 -> b
                // 200: veio tudo; recorta
                b.size.toLong() > range.last -> b.copyOfRange(range.first.toInt(), range.last.toInt() + 1)
                else -> throw DlException("Servidor não aceitou pedir só uma parte do $what (HTTP ${r.code})")
            }
        }
    }

    class Variant(val url: String, val bw: Long, val pixels: Long, val audio: String?, val height: Int = 0)

    /** Escolhe a maior qualidade (resolução, depois bitrate). maxHeight > 0 limita a altura (ajuste "Qualidade"). */
    fun pickVariant(plUrl: String, pl: String, maxHeight: Int = 0): Variant? = rankVariants(plUrl, pl, maxHeight).firstOrNull()

    /** Todas as qualidades da maior para a menor (dentro do limite de altura, se houver): se a melhor falhar, tenta a seguinte. */
    fun rankVariants(plUrl: String, pl: String, maxHeight: Int = 0): List<Variant> {
        val all = allVariants(plUrl, pl).sortedWith(compareByDescending<Variant> { it.pixels }.thenByDescending { it.bw })
        if (maxHeight > 0) { val ok = all.filter { it.height in 1..maxHeight }; if (ok.isNotEmpty()) return ok + (all - ok.toSet()).reversed() }
        return all
    }
    private fun allVariants(plUrl: String, pl: String): List<Variant> {
        val lines = pl.lines(); val out = ArrayList<Variant>()
        for (i in lines.indices) if (lines[i].startsWith("#EXT-X-STREAM-INF")) {
            val l = lines[i]
            val bw = Regex("""[^-]BANDWIDTH=(\d+)""").find(",$l")?.groupValues?.get(1)?.toLong() ?: 0
            val res = Regex("""RESOLUTION=(\d+)x(\d+)""").find(l)
            val px = res?.let { it.groupValues[1].toLong() * it.groupValues[2].toLong() } ?: 0
            val ht = res?.groupValues?.get(2)?.toInt() ?: 0
            val au = Regex("""AUDIO="([^"]+)"""").find(l)?.groupValues?.get(1)
            val u = lines.drop(i + 1).firstOrNull { it.isNotBlank() && !it.startsWith("#") }?.trim() ?: continue
            out += Variant(Extract.abs(plUrl, u) ?: continue, bw, px, au, ht)
        }
        return out
    }

    /** Faixa de áudio separada (EXT-X-MEDIA TYPE=AUDIO com URI) do grupo da variante. */
    fun audioRendition(plUrl: String, pl: String, group: String?): String? {
        if (group == null) return null
        val media = pl.lines().filter { it.startsWith("#EXT-X-MEDIA:") && it.contains("TYPE=AUDIO") && it.contains("GROUP-ID=\"$group\"") && it.contains("URI=") }
        val pick = media.firstOrNull { it.contains("DEFAULT=YES") } ?: media.firstOrNull() ?: return null
        return Regex("""URI="([^"]+)"""").find(pick)?.groupValues?.get(1)?.let { Extract.abs(plUrl, it) }
    }

    /** HLS: maior qualidade, segmentos em paralelo (ordem preservada), AES-128, EXT-X-MAP e EXT-X-BYTERANGE. Sem recodificar. */
    suspend fun hls(url: String, referer: String?, dir: File, title: String, progress: (Long, Long) -> Unit, parallel: Int = 16, maxHeight: Int = 0, headers: Map<String, String> = emptyMap()): File {
        var (plUrl, pl) = textAt(url, referer, headers)
        // link de uma qualidade só (o player começou em 360p): procura a lista principal e baixa a maior
        if (maxHeight == 0 && headers.isEmpty() && !pl.contains("#EXT-X-STREAM-INF")) try {
            QualityBoost.masterFor(url, referer, pl)?.let { (m, h) ->
                val got = textAt(m, referer, headers)
                Trail.here("qualidade máxima", "o link era de uma qualidade só (${QualityUp.heightIn(url).takeIf { it > 0 }?.let { "${it}p" } ?: "?"}); achei a lista principal até ${h}p")
                plUrl = got.first; pl = got.second
            }
        } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e }
        var audioUrl: String? = null
        if (pl.contains("#EXT-X-STREAM-INF")) {
            val ranked = rankVariants(plUrl, pl, maxHeight)
            if (ranked.isEmpty()) throw DlException("Lista HLS sem qualidades")
            val master = plUrl; val masterPl = pl
            var lastErr: Exception? = null
            var chosen: Variant? = null
            for (v in ranked.take(4)) {
                try {
                    val got = textAt(v.url, referer, headers)
                    plUrl = got.first; pl = got.second; chosen = v; break
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    lastErr = e
                    Trail.here("HLS: qualidade", "${if (v.height > 0) "${v.height}p" else "qualidade"} não abriu (${e.message?.take(60)}); tentando a próxima")
                }
            }
            val v = chosen ?: throw (lastErr ?: DlException("Nenhuma qualidade da lista HLS abriu"))
            audioUrl = audioRendition(master, masterPl, v.audio)
            Trail.here("HLS: qualidade", "lista com ${ranked.size} qualidade(s) → escolhida ${if (v.height > 0) "${v.height}p" else "a maior"}${if (audioUrl != null) " + áudio separado" else ""}")
        }
        val base = File(dir, safe(title) + "_" + System.nanoTime())
        val video = media(plUrl, pl, referer, base.path + ".hls", parallel, progress, headers)
        if (audioUrl != null) {
            val (aUrl, aPl) = textAt(audioUrl, referer, headers)
            val a = media(aUrl, aPl, referer, base.path + ".a.hls", parallel, { _, _ -> }, headers)
            if (!a.renameTo(audioOf(video))) { a.copyTo(audioOf(video), true); a.delete() }
        }
        return video
    }

    private class Seg(val url: String, val key: String?, val iv: ByteArray?, val seq: Long, val range: LongRange? = null)

    /** "n@o" ou "n" (continua do fim do anterior) → faixa de bytes. */
    internal fun parseByteRange(v: String, prevEnd: Long): LongRange? {
        val n = v.substringBefore('@').trim().toLongOrNull() ?: return null
        val o = if (v.contains('@')) v.substringAfter('@').trim().toLongOrNull() ?: return null else prevEnd
        return if (n <= 0) null else o until o + n
    }

    /** Chave AES: URL http(s) ou data:...;base64,... (alguns players embutem a chave na lista). */
    private fun dataKey(uri: String): ByteArray? {
        if (!uri.startsWith("data:", true)) return null
        val payload = uri.substringAfter(',', "")
        return try {
            if (uri.substringBefore(',').contains(";base64", true)) java.util.Base64.getDecoder().decode(payload)
            else if (payload.matches(Regex("(?i)(0x)?[0-9a-f]{32}"))) payload.removePrefix("0x").removePrefix("0X").chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            else java.net.URLDecoder.decode(payload, "ISO-8859-1").toByteArray(Charsets.ISO_8859_1)
        } catch (_: Exception) { null }
    }

    private suspend fun media(plUrl: String, pl: String, referer: String?, outBase: String, parallel: Int, progress: (Long, Long) -> Unit, headers: Map<String, String> = emptyMap()): File = coroutineScope {
        if (Regex("""METHOD=SAMPLE-AES""").containsMatchIn(pl)) throw DlException("Vídeo protegido (DRM): não dá para baixar", permanent = true)
        val segs = ArrayList<Seg>(); var key: String? = null; var iv: ByteArray? = null; var seq = 0L
        var mapUrl: String? = null; var mapRange: LongRange? = null
        var pendingRange: String? = null; var lastEnd = 0L; var lastUrl: String? = null
        val inlineKeys = HashMap<String, ByteArray>()
        for (l in pl.lines().map { it.trim() }) when {
            l.startsWith("#EXT-X-MEDIA-SEQUENCE:") -> seq = l.substringAfter(':').trim().toLongOrNull() ?: 0
            l.startsWith("#EXT-X-MAP:") -> {
                mapUrl = Regex("""URI="([^"]+)"""").find(l)?.groupValues?.get(1)?.let { Extract.abs(plUrl, it) }
                mapRange = Regex("""BYTERANGE="([^"]+)"""").find(l)?.groupValues?.get(1)?.let { parseByteRange(it, 0) }
            }
            l.startsWith("#EXT-X-BYTERANGE:") -> pendingRange = l.substringAfter(':').trim()
            l.startsWith("#EXT-X-KEY:") -> {
                val m = Regex("""METHOD=([A-Z0-9-]+)""").find(l)?.groupValues?.get(1)
                if (m == null || m == "NONE") { key = null; iv = null } else {
                    val fmt = Regex("""KEYFORMAT="([^"]+)"""").find(l)?.groupValues?.get(1)
                    if (m != "AES-128" || (fmt != null && fmt != "identity")) throw DlException("Vídeo protegido (DRM $m): não dá para baixar", permanent = true)
                    val uri = Regex("""URI="([^"]+)"""").find(l)?.groupValues?.get(1) ?: throw DlException("Lista HLS criptografada sem endereço da chave")
                    val dk = dataKey(uri)
                    key = if (dk != null) { inlineKeys[uri] = dk; uri } else Extract.abs(plUrl, uri)
                        ?: throw DlException("Chave AES-128 com endereço que não consigo abrir (${uri.substringBefore(':')}:)", permanent = true)
                    iv = Regex("""IV=0[xX]([0-9a-fA-F]+)""").find(l)?.groupValues?.get(1)?.padStart(32, '0')?.takeLast(32)?.chunked(2)?.map { it.toInt(16).toByte() }?.toByteArray()
                }
            }
            l.isNotEmpty() && !l.startsWith("#") -> {
                val u = Extract.abs(plUrl, l) ?: l
                val rg = pendingRange?.let { parseByteRange(it, if (u == lastUrl) lastEnd else 0) }
                pendingRange = null
                if (rg != null) { lastEnd = rg.last + 1; lastUrl = u }
                segs += Seg(u, key, iv, seq, rg); seq++
            }
        }
        if (segs.isEmpty()) throw DlException("Lista HLS sem pedaços (vazia)")
        Trail.here("HLS: pedaços", "${segs.size} pedaço(s)${if (mapUrl != null) " fMP4" else " TS"}${if (segs.any { it.range != null }) " por faixa de bytes" else ""}${if (segs.any { it.key != null }) " com criptografia AES-128 (chave baixada com a mesma origem)" else ""} • de ${Trail.host(segs.first().url)} • origem ${Trail.host(referer).ifBlank { "nenhuma" }}")
        val keys = HashMap<String, ByteArray>(inlineKeys)
        segs.mapNotNull { it.key }.distinct().filter { it !in keys }.forEach { keys[it] = retry { bytesRange(it, referer, headers, null, "chave AES-128") } }
        keys.values.forEach { k -> if (k.size != 16) throw DlException("A chave AES-128 veio errada (${k.size} bytes em vez de 16): link expirado ou bloqueado", expired = true) }
        val out = File(outBase + if (mapUrl != null) ".mp4" else ".ts")
        try {
            out.outputStream().buffered(1 shl 20).use { os ->
                mapUrl?.let { os.write(retry { bytesRange(it, referer, headers, mapRange, "início do vídeo (EXT-X-MAP)") }) }
                var total = 0L; var n = 0
                // janela deslizante: até `parallel` segmentos em voo, gravados na ordem (com freio de memória global)
                val window = ArrayDeque<kotlinx.coroutines.Deferred<ByteArray>>()
                val it = segs.iterator()
                var held = 0
                suspend fun launchNext() { if (it.hasNext()) { MemGate.acquire(held); held++; val s = it.next(); window += async(Dispatchers.IO) { fetchSeg(s, keys, referer, headers) } } }
                try {
                    repeat(parallel.coerceAtLeast(1)) { launchNext() }
                    while (window.isNotEmpty()) {
                        coroutineContext.ensureActive()
                        var data: ByteArray? = window.removeFirst().await()
                        os.write(data!!); total += data.size; n++
                        data = null; MemGate.release(); held--
                        launchNext()
                        progress(total, total / n * segs.size)
                    }
                } finally {
                    window.forEach { d -> d.cancel() }
                    repeat(held) { MemGate.release() }; held = 0
                }
            }
        } catch (e: Throwable) { out.delete(); throw e }
        out
    }

    private suspend fun fetchSeg(s: Seg, keys: Map<String, ByteArray>, referer: String?, headers: Map<String, String> = emptyMap()): ByteArray {
        var data = retry { bytesRange(s.url, referer, headers, s.range) }
        if (s.key != null) {
            val k = keys[s.key]!!
            val ivb = s.iv ?: ByteArray(16).also { b -> var v = s.seq; for (j in 15 downTo 8) { b[j] = (v and 0xff).toByte(); v = v shr 8 } }
            data = try {
                Cipher.getInstance("AES/CBC/PKCS5Padding").apply { init(Cipher.DECRYPT_MODE, SecretKeySpec(k, "AES"), IvParameterSpec(ivb)) }.doFinal(data)
            } catch (e: java.security.GeneralSecurityException) {
                throw DlException("Não consegui decifrar o pedaço #${s.seq} (chave AES errada ou pedaço corrompido)")
            }
        }
        return data
    }

    private suspend fun <T> retry(n: Int = 3, f: suspend () -> T): T {
        var last: Exception? = null
        repeat(n) { try { return f() } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            if (e is DlException && e.permanent) throw e
            last = e; kotlinx.coroutines.delay(1000) } }
        throw last!!
    }

    /** Envia a sessão do navegador ao servidor (cookies/UA/Referer). No X junta cookies de x.com e twitter.com. */
    fun session(j: JSONObject, pageUrl: String): JSONObject {
        val urls = LinkedHashSet<String>()
        urls += pageUrl
        val host = try { java.net.URI(pageUrl).host?.lowercase()?.removePrefix("www.") } catch (_: Exception) { null }
        if (host == "x.com" || host == "twitter.com" || host?.endsWith(".x.com") == true || host?.endsWith(".twitter.com") == true) {
            urls += listOf("https://x.com/", "https://www.x.com/", "https://twitter.com/", "https://www.twitter.com/", "https://mobile.twitter.com/")
        }
        val cookies = urls.mapNotNull { u -> try { Net.cookies?.cookieFor(u)?.trim()?.ifBlank { null } } catch (_: Exception) { null } }.distinct()
        if (cookies.isNotEmpty()) j.put("cookies", cookies.joinToString("; "))
        if (Prefs.quality == 0) j.put("quality", "best")
        // detetive: alguns players (Vimeo privado, Panda…) só abrem com a página da aula como origem
        return j.put("user_agent", Net.userAgent).put("referer", RefererHints.get(pageUrl) ?: Net.originOf(pageUrl) ?: pageUrl)
    }

    @Volatile private var warmedAt = 0L
    /** Acorda o servidor do Render (plano grátis dorme): GET simples com timeout longo, no máx. 1x a cada 5 min. */
    suspend fun warmUp(server: String = DEFAULT_SERVER) {
        val now = System.currentTimeMillis()
        if (now - warmedAt < 300_000) return
        warmedAt = now
        try { Net.slow.newCall(Request.Builder().url(server.trimEnd('/') + "/").build()).await().use { } } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            warmedAt = 0L
        }
    }

    /** Pergunta ao servidor se ele (yt-dlp) acha vídeo na página. Retorna o título ou null. */
    suspend fun probe(server: String, pageUrl: String, client: okhttp3.OkHttpClient = Net.slow): String? {
        val body = session(JSONObject().put("url", pageUrl), pageUrl).toString().toRequestBody("application/json".toMediaType())
        return try {
            client.newCall(Request.Builder().url(server.trimEnd('/') + "/api/info").post(body).build()).await().use { r ->
                val raw = r.body?.string() ?: ""
                val j = try { JSONObject(raw) } catch (_: Exception) {
                    if (!r.isSuccessful) lastProbeError = "Servidor yt-dlp: HTTP ${r.code}"
                    return null
                }
                if (!j.optBoolean("ok")) {
                    val err = j.optString("error").ifBlank { "Servidor não conseguiu ler o link (HTTP ${r.code})" }
                    lastProbeError = err.take(200)
                    return null
                }
                val ex = j.optString("extractor")
                if (ex.equals("generic", true)) {
                    val u = j.optString("url")
                    val ext = j.optString("ext").lowercase()
                    val formats = j.optJSONArray("formats")
                    val hasVideo = Extract.isVideoUrl(u) || ext in setOf("mp4", "webm", "m3u8", "mpd", "mkv", "mov", "m4v") ||
                        (formats != null && formats.length() > 0)
                    if (!hasVideo) return null
                }
                lastProbeError = null
                return j.optString("title", pageUrl).ifBlank { pageUrl }
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            lastProbeError = (e.message ?: "Falha ao falar com o servidor yt-dlp").take(200)
            null
        }
    }

    /** Tamanho do arquivo antes de baixar (HEAD, ou GET Range 0-0). -1 = desconhecido (HLS/servidor/sem cabeçalho). */
    suspend fun sizeOf(f: Found): Long {
        if ((f.kind != Kind.DIRECT && f.kind != Kind.PHOTO) || Bunkr.applies(f)) return -1
        val ref = f.ref ?: f.page
        return try {
            val r0 = req(f.url, ref)
            val h = Net.http.newCall(r0.newBuilder().head().build()).await().use { r ->
                val ct = r.header("Content-Type") ?: ""
                if (r.isSuccessful && !ct.contains("text/html", true)) r.header("Content-Length")?.toLongOrNull() ?: -1 else -1 }
            if (h > 0) h else Net.http.newCall(r0.newBuilder().header("Range", "bytes=0-0").build()).await().use { r ->
                r.header("Content-Range")?.substringAfter('/')?.toLongOrNull() ?: -1 }
        } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; -1 }
    }
}
