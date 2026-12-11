package br.geracaoai.baixartg

import br.geracaoai.baixartg.core.DlException
import br.geracaoai.baixartg.core.Downloader
import br.geracaoai.baixartg.core.Found
import br.geracaoai.baixartg.core.Kind
import br.geracaoai.baixartg.core.Pipeline
import br.geracaoai.baixartg.testhttp.HttpExchange
import br.geracaoai.baixartg.testhttp.HttpServer
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Download que falhava "às vezes": servidor HTTP local de verdade (com.sun.net.httpserver) simulando
 * 403 sem Referer, servidor sem Range, HLS com pedaços relativos + AES-128, redirecionamento, BYTERANGE,
 * conexão caindo no meio, limite de tamanho e etapa sem resposta.
 */
class DownloadFixTest {
    private lateinit var srv: HttpServer
    private lateinit var base: String
    private lateinit var dir: File
    private val routes = HashMap<String, (HttpExchange) -> Unit>()

    @Before fun up() {
        srv = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 64)
        srv.createContext("/") { ex ->
            try {
                val h = routes[ex.requestURI.path] ?: { e -> send(e, 404, "nada".toByteArray(), "text/plain") }
                h(ex)
            } catch (_: Exception) { } finally { try { ex.close() } catch (_: Exception) {} }
        }
        srv.executor = java.util.concurrent.Executors.newFixedThreadPool(32)
        srv.start()
        base = "http://127.0.0.1:${srv.address.port}"
        dir = File(System.getProperty("java.io.tmpdir"), "dlfix-" + System.nanoTime()).apply { mkdirs() }
        Downloader.sizeLimit = { 0L }
    }

    @After fun down() { srv.stop(0); dir.deleteRecursively(); Downloader.sizeLimit = { 0L } }

    private fun send(ex: HttpExchange, code: Int, body: ByteArray, ct: String = "application/octet-stream", extra: Map<String, String> = emptyMap()) {
        ex.responseHeaders.add("Content-Type", ct)
        extra.forEach { (k, v) -> ex.responseHeaders.add(k, v) }
        ex.sendResponseHeaders(code, if (body.isEmpty()) -1 else body.size.toLong())
        if (body.isNotEmpty()) ex.responseBody.use { it.write(body) }
    }

    /** Responde com suporte a Range (206) quando pedido. */
    private fun sendRanged(ex: HttpExchange, body: ByteArray, ct: String = "video/mp4") {
        val rg = ex.requestHeaders.getFirst("Range")
        val m = rg?.let { Regex("""bytes=(\d+)-(\d*)""").find(it) }
        if (m == null) { send(ex, 200, body, ct, mapOf("Accept-Ranges" to "bytes")); return }
        val s = m.groupValues[1].toInt(); val e = (m.groupValues[2].toIntOrNull() ?: (body.size - 1)).coerceAtMost(body.size - 1)
        send(ex, 206, body.copyOfRange(s, e + 1), ct, mapOf("Content-Range" to "bytes $s-$e/${body.size}", "Accept-Ranges" to "bytes"))
    }

    /** Bytes que parecem MP4 (ftyp no começo) para passar na conferência de conteúdo. */
    private fun fakeMp4(size: Int): ByteArray {
        val b = ByteArray(size) { (it * 31 + 7).toByte() }
        val head = byteArrayOf(0, 0, 0, 0x18, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(), 'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte())
        head.copyInto(b)
        return b
    }

    private fun aes(plain: ByteArray, key: ByteArray, iv: ByteArray) =
        Cipher.getInstance("AES/CBC/PKCS5Padding").apply { init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv)) }.doFinal(plain)

    private fun ivFromSeq(seq: Long) = ByteArray(16).also { b -> var v = seq; for (j in 15 downTo 8) { b[j] = (v and 0xff).toByte(); v = v shr 8 } }

    // ---------------------------------------------------------------- 403 sem Referer

    @Test fun forbiddenWithoutRefererThenOkWithReferer() = runBlocking {
        val video = fakeMp4(300_000)
        val page = "$base/pagina/video-1"
        val seen = java.util.Collections.synchronizedList(ArrayList<String?>())
        routes["/media/v.mp4"] = { ex ->
            val ref = ex.requestHeaders.getFirst("Referer"); seen += ref
            if (ref != page) send(ex, 403, "<html>proibido</html>".toByteArray(), "text/html") else sendRanged(ex, video)
        }
        // sem a página como origem: 403 com motivo claro e marcado como "link expirado/recusado"
        try {
            Downloader.direct("$base/media/v.mp4", null, dir, "t") { _, _ -> }
            fail("devia dar 403")
        } catch (e: DlException) {
            assertEquals(403, e.code)
            assertTrue(e.expired)
            assertTrue(e.message!!, e.message!!.contains("recusou"))
        }
        // com Referer da página: baixa inteiro
        val f1 = Downloader.direct("$base/media/v.mp4", page, dir, "t") { _, _ -> }
        assertArrayEquals(video, f1.readBytes())
        // pelo caminho completo (item sem ref): descobre sozinho que a origem certa é a página
        val f2 = Downloader.download(Found("$base/media/v.mp4", page, "Video 1", Kind.DIRECT), dir, "http://127.0.0.1:1", serverFallback = false) { _, _ -> }
        assertArrayEquals(video, f2.readBytes())
        assertTrue(seen.contains(page))
    }

    @Test fun refererFallbackInsideDirect() = runBlocking {
        // servidor aceita só a ORIGEM do site (não a página inteira): direct tenta a página, recebe 403 e tenta a origem
        val video = fakeMp4(50_000)
        routes["/m.mp4"] = { ex -> if (ex.requestHeaders.getFirst("Referer") == "$base/") sendRanged(ex, video) else send(ex, 403, ByteArray(0)) }
        val f = Downloader.direct("$base/m.mp4", "$base/pagina/x?y=1", dir, "t") { _, _ -> }
        assertArrayEquals(video, f.readBytes())
    }

    // ---------------------------------------------------------------- Range não suportado

    @Test fun rangeNotSupportedFallsBackToSingleConnection() = runBlocking {
        val video = fakeMp4(6 * 1024 * 1024 + 123)   // > 4 MB: tentaria em partes
        val hits = AtomicInteger()
        routes["/norange.mp4"] = { ex -> hits.incrementAndGet(); send(ex, 200, video, "video/mp4") }   // ignora Range, sempre 200
        val f = Downloader.directFast("$base/norange.mp4", "$base/", dir, "nr") { _, _ -> }
        assertArrayEquals(video, f.readBytes())
    }

    @Test fun rangeOnProbeButNotOnChunksStillDownloads() = runBlocking {
        val video = fakeMp4(9 * 1024 * 1024)
        routes["/half.mp4"] = { ex ->
            val rg = ex.requestHeaders.getFirst("Range")
            if (rg == "bytes=0-0") sendRanged(ex, video)       // diz que aceita partes...
            else send(ex, 200, video, "video/mp4")              // ...mas manda tudo nos pedaços
        }
        val f = Downloader.directFast("$base/half.mp4", "$base/", dir, "half") { _, _ -> }
        assertArrayEquals(video, f.readBytes())
    }

    @Test fun parallelRangesWhenSupported() = runBlocking {
        val video = fakeMp4(10 * 1024 * 1024 + 77)
        val ranged = AtomicInteger()
        routes["/ok.mp4"] = { ex -> if (ex.requestHeaders.getFirst("Range") != null) ranged.incrementAndGet(); sendRanged(ex, video) }
        val f = Downloader.directFast("$base/ok.mp4", "$base/", dir, "ok") { _, _ -> }
        assertArrayEquals(video, f.readBytes())
        assertTrue("devia usar várias partes", ranged.get() >= 3)
    }

    @Test fun wrongContentTypeButRealVideoIsAccepted() = runBlocking {
        val video = fakeMp4(20_000)
        routes["/ct.mp4"] = { ex -> send(ex, 200, video, "text/html") }
        val f = Downloader.direct("$base/ct.mp4", "$base/", dir, "ct") { _, _ -> }
        assertArrayEquals(video, f.readBytes())
        // e uma página de verdade continua sendo recusada (link vencido)
        routes["/page.mp4"] = { ex -> send(ex, 200, "<!DOCTYPE html><html><body>expirou</body></html>".toByteArray(), "text/html") }
        try { Downloader.direct("$base/page.mp4", "$base/", dir, "p") { _, _ -> }; fail() } catch (e: DlException) { assertTrue(e.expired) }
    }

    @Test fun connectionDropResumesWithRange() = runBlocking {
        val video = fakeMp4(2_000_000)
        val first = AtomicInteger()
        routes["/drop.mp4"] = { ex ->
            val rg = ex.requestHeaders.getFirst("Range")
            if (rg == null && first.getAndIncrement() == 0) {
                // promete tudo e corta na metade
                ex.responseHeaders.add("Content-Type", "video/mp4"); ex.responseHeaders.add("Accept-Ranges", "bytes")
                ex.sendResponseHeaders(200, video.size.toLong())
                ex.responseBody.write(video, 0, 700_000); ex.responseBody.flush()
                throw java.io.IOException("corta")   // fecha a conexão sem terminar
            } else sendRanged(ex, video)
        }
        val f = Downloader.direct("$base/drop.mp4", "$base/", dir, "drop") { _, _ -> }
        assertArrayEquals(video, f.readBytes())
    }

    // ---------------------------------------------------------------- HLS

    @Test fun hlsRelativeSegmentsAes128PicksHighestQuality() = runBlocking {
        val key = ByteArray(16) { (it * 7 + 3).toByte() }
        val plains = (0 until 5).map { i -> ByteArray(188 * 40) { b -> (i * 13 + b).toByte() }.also { it[0] = 0x47 } }
        val explicitIv = ByteArray(16) { (0xA0 + it).toByte() }
        val ivHex = explicitIv.joinToString("") { "%02x".format(it) }
        // pedaços 0-1 com IV explícito; 2-4 sem IV (usa o número de sequência, começando em 10)
        val enc = plains.mapIndexed { i, p -> aes(p, key, if (i < 2) explicitIv else ivFromSeq(10L + i)) }
        val keyHits = AtomicInteger()
        routes["/hls/key.bin"] = { ex -> keyHits.incrementAndGet(); if (ex.requestHeaders.getFirst("Referer") == null) send(ex, 403, ByteArray(0)) else send(ex, 200, key) }
        routes["/hls/master.m3u8"] = { ex -> send(ex, 200, """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360
            v360/index.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=5000000,RESOLUTION=1920x1080
            v1080/index.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=2500000,AVERAGE-BANDWIDTH=2000000,RESOLUTION=1280x720
            v720/index.m3u8
        """.trimIndent().toByteArray(), "application/vnd.apple.mpegurl") }
        routes["/hls/v360/index.m3u8"] = { ex -> send(ex, 200, "#EXTM3U\n#EXTINF:4,\nlow.ts\n#EXT-X-ENDLIST\n".toByteArray()) }
        routes["/hls/v1080/index.m3u8"] = { ex -> send(ex, 200, buildString {
            append("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:4\n#EXT-X-MEDIA-SEQUENCE:10\n")
            append("#EXT-X-KEY:METHOD=AES-128,URI=\"../key.bin\",IV=0x$ivHex\n")
            append("#EXTINF:4,\nseg0.ts\n#EXTINF:4,\nsub/seg1.ts\n")
            append("#EXT-X-KEY:METHOD=AES-128,URI=\"../key.bin\"\n")
            append("#EXTINF:4,\n/hls/v1080/seg2.ts\n#EXTINF:4,\n$base/hls/v1080/seg3.ts\n#EXTINF:4,\nseg4.ts?tok=abc\n#EXT-X-ENDLIST\n")
        }.toByteArray()) }
        routes["/hls/v1080/seg0.ts"] = { ex -> send(ex, 200, enc[0]) }
        routes["/hls/v1080/sub/seg1.ts"] = { ex -> send(ex, 200, enc[1]) }
        routes["/hls/v1080/seg2.ts"] = { ex -> send(ex, 200, enc[2]) }
        routes["/hls/v1080/seg3.ts"] = { ex -> send(ex, 200, enc[3]) }
        routes["/hls/v1080/seg4.ts"] = { ex -> if (ex.requestURI.query == "tok=abc") send(ex, 200, enc[4]) else send(ex, 403, ByteArray(0)) }
        val out = Downloader.hls("$base/hls/master.m3u8", "$base/pagina", dir, "aes", { _, _ -> })
        val expected = plains.fold(ByteArray(0)) { a, b -> a + b }
        assertArrayEquals(expected, out.readBytes())
        assertEquals("chave baixada uma vez só", 1, keyHits.get())
        assertTrue(Downloader.isHlsOutput(out))
    }

    @Test fun hlsBestVariantBrokenFallsBackToNext() = runBlocking {
        routes["/b/master.m3u8"] = { ex -> send(ex, 200, "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=9000000,RESOLUTION=1920x1080\nhi.m3u8\n#EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720\nmid.m3u8\n".toByteArray()) }
        routes["/b/hi.m3u8"] = { ex -> send(ex, 403, ByteArray(0)) }
        routes["/b/mid.m3u8"] = { ex -> send(ex, 200, "#EXTM3U\n#EXTINF:2,\na.ts\n#EXT-X-ENDLIST\n".toByteArray()) }
        routes["/b/a.ts"] = { ex -> send(ex, 200, byteArrayOf(0x47, 1, 2, 3)) }
        val out = Downloader.hls("$base/b/master.m3u8", "$base/", dir, "fb", { _, _ -> })
        assertArrayEquals(byteArrayOf(0x47, 1, 2, 3), out.readBytes())
    }

    @Test fun hlsAfterRedirectResolvesRelativeAgainstFinalUrl() = runBlocking {
        routes["/r/play.m3u8"] = { ex -> send(ex, 302, ByteArray(0), extra = mapOf("Location" to "$base/cdn/x/y/play.m3u8?sig=1")) }
        routes["/cdn/x/y/play.m3u8"] = { ex -> send(ex, 200, "#EXTM3U\n#EXTINF:2,\ns0.ts\n#EXTINF:2,\ns1.ts\n#EXT-X-ENDLIST\n".toByteArray()) }
        routes["/cdn/x/y/s0.ts"] = { ex -> send(ex, 200, byteArrayOf(0x47, 0)) }
        routes["/cdn/x/y/s1.ts"] = { ex -> send(ex, 200, byteArrayOf(0x47, 1)) }
        // os mesmos nomes NÃO existem em /r/ (antes resolvia contra o endereço antigo e dava 404)
        val out = Downloader.hls("$base/r/play.m3u8", "$base/", dir, "redir", { _, _ -> })
        assertArrayEquals(byteArrayOf(0x47, 0, 0x47, 1), out.readBytes())
    }

    @Test fun directRedirectIsFollowed() = runBlocking {
        val video = fakeMp4(40_000)
        routes["/go"] = { ex -> send(ex, 301, ByteArray(0), extra = mapOf("Location" to "/real/file.mp4")) }
        routes["/real/file.mp4"] = { ex -> sendRanged(ex, video) }
        val f = Downloader.directFast("$base/go", "$base/", dir, "go") { _, _ -> }
        assertArrayEquals(video, f.readBytes())
    }

    @Test fun hlsByteRangeWithAndWithoutServerRangeSupport() = runBlocking {
        val blob = ByteArray(3000) { (it % 251).toByte() }
        for (ignore in listOf(false, true)) {
            routes["/br/all.ts"] = { ex -> if (ignore) send(ex, 200, blob) else sendRanged(ex, blob, "video/mp2t") }
            routes["/br/init.mp4"] = { ex -> if (ignore) send(ex, 200, blob) else sendRanged(ex, blob) }
            routes["/br/pl.m3u8"] = { ex -> send(ex, 200, """
                #EXTM3U
                #EXT-X-MAP:URI="init.mp4",BYTERANGE="100@0"
                #EXTINF:2,
                #EXT-X-BYTERANGE:500@100
                all.ts
                #EXTINF:2,
                #EXT-X-BYTERANGE:700
                all.ts
                #EXTINF:2,
                #EXT-X-BYTERANGE:200@2500
                all.ts
                #EXT-X-ENDLIST
            """.trimIndent().toByteArray()) }
            val out = Downloader.hls("$base/br/pl.m3u8", "$base/", dir, "br$ignore", { _, _ -> })
            val exp = blob.copyOfRange(0, 100) + blob.copyOfRange(100, 600) + blob.copyOfRange(600, 1300) + blob.copyOfRange(2500, 2700)
            assertArrayEquals("ignoreRange=$ignore", exp, out.readBytes())
        }
    }

    @Test fun hlsAesWithInlineDataKeyAndBadKey() = runBlocking {
        val key = ByteArray(16) { (it + 1).toByte() }
        val plain = ByteArray(1000) { it.toByte() }
        routes["/k/s.ts"] = { ex -> send(ex, 200, aes(plain, key, ivFromSeq(0))) }
        val b64 = java.util.Base64.getEncoder().encodeToString(key)
        routes["/k/a.m3u8"] = { ex -> send(ex, 200, "#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"data:text/plain;base64,$b64\"\n#EXTINF:2,\ns.ts\n#EXT-X-ENDLIST\n".toByteArray()) }
        assertArrayEquals(plain, Downloader.hls("$base/k/a.m3u8", "$base/", dir, "dk", { _, _ -> }).readBytes())
        // chave que veio como página: erro claro (antes gravava lixo criptografado ou estourava sem motivo)
        routes["/k/key"] = { ex -> send(ex, 200, "<html>login</html>".toByteArray(), "text/html") }
        routes["/k/b.m3u8"] = { ex -> send(ex, 200, "#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"key\"\n#EXTINF:2,\ns.ts\n#EXT-X-ENDLIST\n".toByteArray()) }
        try { Downloader.hls("$base/k/b.m3u8", "$base/", dir, "bk", { _, _ -> }); fail() } catch (e: DlException) {
            assertTrue(e.message!!, e.message!!.contains("chave AES-128 veio errada"))
        }
        // DRM: permanente (não fica tentando)
        routes["/k/drm.m3u8"] = { ex -> send(ex, 200, "#EXTM3U\n#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"skd://x\",KEYFORMAT=\"com.apple.streamingkeydelivery\"\n#EXTINF:2,\ns.ts\n".toByteArray()) }
        try { Downloader.hls("$base/k/drm.m3u8", "$base/", dir, "drm", { _, _ -> }); fail() } catch (e: DlException) { assertTrue(e.permanent) }
    }

    @Test fun hlsPlaylistThatIsHtmlIsExpired() = runBlocking {
        routes["/x/pl.m3u8"] = { ex -> send(ex, 200, "<html><body>Sessão expirada</body></html>".toByteArray(), "text/html") }
        try { Downloader.hls("$base/x/pl.m3u8", "$base/", dir, "x", { _, _ -> }); fail() } catch (e: DlException) {
            assertTrue(e.expired); assertTrue(e.message!!, e.message!!.contains("página"))
        }
        routes["/x/gone.m3u8"] = { ex -> send(ex, 410, ByteArray(0)) }
        try { Downloader.hls("$base/x/gone.m3u8", "$base/", dir, "x", { _, _ -> }); fail() } catch (e: DlException) { assertEquals(410, e.code); assertTrue(e.expired) }
    }

    // ---------------------------------------------------------------- limite, etapa muda, motivos

    @Test fun sizeLimitCheckedBeforeDownloading() = runBlocking {
        val video = fakeMp4(5 * 1024 * 1024)
        val bodyBytes = AtomicInteger()
        routes["/big.mp4"] = { ex -> if (ex.requestHeaders.getFirst("Range") == null) bodyBytes.incrementAndGet(); sendRanged(ex, video) }
        Downloader.sizeLimit = { 1024L * 1024 }
        try { Downloader.directFast("$base/big.mp4", "$base/", dir, "big") { _, _ -> }; fail() } catch (e: DlException) {
            assertTrue(e.permanent); assertTrue(e.message!!, e.message!!.contains("limite do Telegram"))
        }
        assertEquals("não baixou o arquivo inteiro", 0, bodyBytes.get())
    }

    @Test fun stepWithoutFirstByteGivesUpWithReason() = runBlocking {
        val t0 = System.currentTimeMillis()
        try {
            Pipeline.firstByteWatch(1_500, { false }) { delay(60_000); "nunca" }
            fail()
        } catch (e: DlException) { assertTrue(e.message!!, e.message!!.contains("Sem resposta")) }
        assertTrue(System.currentTimeMillis() - t0 < 10_000)
        // com bytes chegando, não corta
        var got = false
        val r = Pipeline.firstByteWatch(500, { got }) { got = true; delay(1_500); "ok" }
        assertEquals("ok", r)
        // erro de dentro passa com a mensagem original
        try { Pipeline.firstByteWatch(5_000, { false }) { throw DlException("HTTP 403 x", code = 403, expired = true) }; fail() } catch (e: DlException) { assertEquals(403, e.code) }
    }

    @Test fun explainGivesClearReasons() {
        assertTrue(Pipeline.explain(java.net.UnknownHostException("x")).contains("Sem internet"))
        assertTrue(Pipeline.explain(java.net.SocketTimeoutException()).contains("tempo esgotado"))
        assertTrue(DlException.http(403, "vídeo").message!!.contains("expirado"))
        assertTrue(DlException.http(410, "vídeo").expired)
        assertTrue(!DlException.http(500, "vídeo").expired)
        assertEquals(0 until 500L, Downloader.parseByteRange("500@0", 99))
        assertEquals(600 until 1300L, Downloader.parseByteRange("700", 600))
    }
}
