package br.geracaoai.baixartg

import br.geracaoai.baixartg.core.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** F3: repetidos não aparecem/não baixam; apagar histórico libera tudo; fotos sempre na resolução máxima. */
class F3DedupPhotoTest {
    @After fun cleanup() {
        Pipeline.resetForTest(); Pipeline.testMode = false
        Sent.onClear = null; Pipeline.onCleared = null
        Sent.clear(); VisualHash.clear(); VideoQuality.clear()
    }

    private fun tmp(n: String): File = Files.createTempDirectory(n).toFile()

    // ---------------- normalização de URL ----------------
    @Test fun cleanUrl_tiraRastreioEAssinatura_mantemId() {
        val a = DupKeys.cleanUrl("http://www.Site.com/watch/?v=AbC123&utm_source=tw&fbclid=XYZ&token=abcdef&expires=1734567890#t=10")
        val b = DupKeys.cleanUrl("https://m.site.com/watch?utm_medium=x&v=AbC123&sig=123")
        assertEquals("https://site.com/watch?v=AbC123", a)
        assertEquals(a, b)
        // parâmetros de id continuam (vídeos diferentes = URLs diferentes), em ordem
        assertEquals("https://cdn.x.com/get.php?file=7&id=2", DupKeys.cleanUrl("https://cdn.x.com/get.php?id=2&file=7&X-Amz-Signature=aa&X-Amz-Date=20240101"))
        assertNotEquals(DupKeys.cleanUrl("https://x.com/p.php?id=1"), DupKeys.cleanUrl("https://x.com/p.php?id=2"))
        // valor que é assinatura (hexa/base64 longo) sai mesmo com nome desconhecido; porta padrão sai
        assertEquals("https://x.com/v/a.mp4", DupKeys.cleanUrl("https://x.com:443/v/a.mp4?wmsAuthSign=c2VydmVyX3RpbWU9MTIvMTEvMjAyNiAxMDo1MDozMCBBTSZoYXNoX3ZhbHVl"))
    }

    @Test fun mediaIdQuery_parametroDesconhecidoNaoJuntaVideosDiferentes() {
        // antes: "media?u=A" e "media?u=B" viravam a mesma chave e o 2º vídeo sumia como repetido
        val a = Found("https://cdn.site.com/media?u=AAA111&token=zz", "https://site.com/p/1", "a", Kind.DIRECT)
        val b = Found("https://cdn.site.com/media?u=BBB222&token=zz", "https://site.com/p/2", "b", Kind.DIRECT)
        assertTrue(Sent.keysOf(a).intersect(Sent.keysOf(b).toSet()).isEmpty())
        assertFalse(MediaIdentity.same(a, b))
        // mesmo vídeo com outra assinatura/validade: continua igual
        val a2 = Found("https://cdn.site.com/media?u=AAA111&token=yy&expires=1800000000", "https://site.com/p/1", "a", Kind.DIRECT)
        assertTrue(MediaIdentity.same(a, a2))
        // ids conhecidos continuam com a mesma chave de antes (compatível com o histórico gravado)
        assertEquals("?id=5", MediaIdentity.mediaIdQuery("https://x.com/?id=5&utm_source=a"))
    }

    // ---------------- id do vídeo no site ----------------
    @Test fun videoId_mesmoVideoEmOutroEndereco() {
        val yt = listOf("https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=42s", "https://youtu.be/dQw4w9WgXcQ?si=abc", "https://m.youtube.com/shorts/dQw4w9WgXcQ", "https://www.youtube-nocookie.com/embed/dQw4w9WgXcQ")
        assertEquals(setOf("vid:youtube:dQw4w9WgXcQ"), yt.map { DupKeys.videoId(it) }.toSet())
        assertEquals("vid:vimeo:76979871", DupKeys.videoId("https://player.vimeo.com/video/76979871?h=abc"))
        assertEquals("vid:x:1790000000000000001", DupKeys.videoId("https://x.com/user/status/1790000000000000001?s=20"))
        assertEquals(DupKeys.videoId("https://www.site.com/video/123456/aula-um"), DupKeys.videoId("https://m.site.com/video/123456"))
        assertNotEquals(DupKeys.videoId("https://site.com/video/123456"), DupKeys.videoId("https://site.com/video/123457"))
        // nada de "id" falso: pasta com ano, nome sem número, arquivo de mídia
        assertNull(DupKeys.videoId("https://site.com/videos/2024/aula"))
        assertNull(DupKeys.videoId("https://site.com/video/aula-de-hoje"))
        assertNull(DupKeys.videoId("https://cdn.site.com/videos/123456/123456_720p.mp4"))
    }

    @Test fun mesmoVideoOutraUrl_jaEnviado_naoAparece() {
        val dir = tmp("f3_sent"); Sent.init(dir); Sent.clear()
        val sent = Found("https://www.youtube.com/watch?v=dQw4w9WgXcQ", "https://www.youtube.com/watch?v=dQw4w9WgXcQ", "Aula de Kotlin parte 1", Kind.SERVER)
        Sent.markSent(sent)
        // o mesmo vídeo pelo link curto, com rastreio
        val again = Found("https://youtu.be/dQw4w9WgXcQ?si=XYZ&utm_source=whats", "https://youtu.be/dQw4w9WgXcQ?si=XYZ", "Aula", Kind.SERVER)
        assertTrue(Sent.isSent(again))
        assertEquals(BrowserHide.Reason.SENT, Pipeline.hideReason(again, Sent.keysOf(again)))
        // mídia do player tocando na página do mesmo vídeo (HLS com assinatura) também
        val hls = Found("https://manifest.googlevideo.com/api/manifest/hls_variant/expire/1/id/abc/file/index.m3u8?sig=1", "https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=5", "x", Kind.HLS)
        assertTrue(Sent.isSent(hls))
        // outro vídeo do mesmo site não
        val other = Found("https://www.youtube.com/watch?v=aaaaaaaaaaa", "https://www.youtube.com/watch?v=aaaaaaaaaaa", "Aula de Kotlin parte 2", Kind.SERVER)
        assertFalse(Sent.isSent(other))
        assertEquals(BrowserHide.Reason.NONE, Pipeline.hideReason(other, Sent.keysOf(other)))
    }

    @Test fun doisVideosNoMesmoPostDoX_naoViramRepetidos() {
        val page = "https://x.com/u/status/1790000000000000001"
        val a = Found("https://video.twimg.com/ext_tw_video/111111111/pu/vid/1280x720/aaaa.mp4", page, "post", Kind.DIRECT)
        val b = Found("https://video.twimg.com/ext_tw_video/222222222/pu/vid/1280x720/bbbb.mp4", page, "post", Kind.DIRECT)
        assertTrue(Sent.keysOf(a).intersect(Sent.keysOf(b).toSet()).isEmpty())
    }

    // ---------------- título + duração ----------------
    @Test fun tituloMaisDuracao() {
        assertEquals(754, DupKeys.durationFromText("Aula 3 • 12:34 • 2 mil views"))
        assertEquals(3723, DupKeys.durationFromText("1:02:03"))
        assertNull(DupKeys.durationFromText("12:34 e 10:00"))   // ambígua
        val k = DupKeys.titleDurKey("https://www.site.com/v/1", "Revisão completa de anatomia", 754)
        assertEquals("td:site.com|revisao completa de anatomia|754", k)
        assertTrue(k in DupKeys.titleDurProbe("https://m.site.com/v/9", "Revisão completa de Anatomia!", 755))
        assertFalse(k in DupKeys.titleDurProbe("https://site.com/v/9", "Revisão completa de anatomia", 760))
        assertFalse(k in DupKeys.titleDurProbe("https://outro.com/v/9", "Revisão completa de anatomia", 754))
        // título curto/genérico não identifica nada
        assertNull(DupKeys.titleDurKey("https://site.com", "Vídeo", 754))
        assertNull(DupKeys.titleDurKey("https://site.com", "Revisão completa", 2))
        // R1 (erro 6): título+duração NÃO vira mais marca de identidade (juntava vídeos diferentes de uma série)
        val f = Found("https://cdn.site.com/a/x.mp4", "https://site.com/v/1", "Revisão completa de anatomia", Kind.DIRECT, extra = "Revisão completa de anatomia 12:34")
        assertFalse(k in Sent.keysOf(f))
    }

    // ---------------- não baixa repetido ----------------
    @Test fun repetidoNaFila_ehPulado_eMarcado() = runBlocking {
        val dir = tmp("f3_pipe"); Sent.init(dir); Sent.clear()
        Pipeline.resetForTest(); Pipeline.testMode = true
        var downloads = 0
        Pipeline.testDownload = { t, d -> downloads++; File(d, "x_${t.id}.mp4").apply { writeBytes(byteArrayOf(1)) } }
        Pipeline.testUpload = { _, _ -> }
        Sent.markSent(Found("https://cdn.site.com/v/aula.mp4", "https://site.com/video/9911", "Aula", Kind.DIRECT))
        // o mesmo arquivo com outra assinatura de CDN
        val again = Found("https://cdn.site.com/v/aula.mp4?token=abc&expires=1800000000", "https://site.com/video/9911?utm_source=x", "Aula", Kind.DIRECT)
        Pipeline.add(listOf(Pipeline.In(again.page, "Aula", "", emptyList(), again, uniq = "again")))
        val end = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < end && Pipeline.items.value.none { Pipeline.isFinal(it.st) }) delay(20)
        assertEquals(Pipeline.PS.SKIP, Pipeline.items.value.single().st)
        assertEquals(0, downloads)
        assertTrue(Sent.isSent(again))
    }

    // ---------------- apagar histórico ----------------
    @Test fun apagarHistorico_limpaTudoQueADeduplicacaoUsa() {
        val dir = tmp("f3_clear")
        Sent.init(dir); History.init(dir); VideoQuality.init(dir); Sent.clear()
        val f = Found("https://cdn.site.com/v/aula-final.mp4", "https://site.com/video/5544", "Revisão completa de anatomia", Kind.DIRECT)
        Sent.markSent(f, listOf("h:123:abcdef", DupKeys.titleDurKey(f.page, f.title, 754)!!))
        Sent.markQueued(Sent.keysOf(f))
        Sent.markPhotoSent(listOf(PhotoGrab.key("https://img.site.com/a.jpg")))
        History.add(f, 1000)
        VideoQuality.markSent("site.com", 754_000, f.title, 1_000_000, 1280, 720)
        assertNotNull(VideoQuality.repeatOf("site.com", 754_000, 1_000_000, 1280, 720))
        assertEquals(BrowserHide.Reason.SENT, Pipeline.hideReason(f, Sent.keysOf(f)))
        var browserCleared = false
        Sent.onClear = { browserCleared = true }

        DedupMemory.clearAll()

        assertTrue(browserCleared)
        assertEquals(0, Sent.size)
        assertFalse(Sent.isSent(f)); assertFalse(Sent.hasCanonical(f)); assertFalse(Sent.isQueued(Sent.keysOf(f)))
        assertFalse(Sent.has("h:123:abcdef"))
        assertFalse(Sent.anySent(listOf(PhotoGrab.key("https://img.site.com/a.jpg"))))
        assertTrue(History.list.value.isEmpty())
        assertNull(VideoQuality.repeatOf("site.com", 754_000, 1_000_000, 1280, 720))
        assertEquals(BrowserHide.Reason.NONE, Pipeline.hideReason(f, Sent.keysOf(f)))
        // arquivos em disco também (não volta ao reabrir o app)
        Sent.init(dir); History.init(dir); VideoQuality.init(dir)
        assertEquals(0, Sent.size); assertTrue(History.list.value.isEmpty())
        assertNull(VideoQuality.repeatOf("site.com", 754_000, 1_000_000, 1280, 720))
    }

    @Test fun apagarHistorico_tiraEnviadosDaFila() = runBlocking {
        val dir = tmp("f3_done"); Sent.init(dir); Sent.clear()
        Pipeline.resetForTest(); Pipeline.testMode = true
        Pipeline.testDownload = { t, d -> File(d, "d_${t.id}.mp4").apply { writeBytes(byteArrayOf(7)) } }
        Pipeline.testUpload = { _, _ -> }
        val f = Found("https://cdn.site.com/v/done.mp4", "https://site.com/video/777", "Done", Kind.DIRECT)
        Pipeline.add(listOf(Pipeline.In(f.page, "Done", "", emptyList(), f, uniq = "done")))
        val end = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < end && Pipeline.items.value.none { it.st == Pipeline.PS.DONE }) delay(20)
        val done = Pipeline.items.value.single()
        assertEquals(Pipeline.PS.DONE, done.st)
        assertTrue(BrowserHide.shouldHide(Pipeline.hideReason(f, Pipeline.identityKeys(done))))
        DedupMemory.clearAll()
        assertTrue(Pipeline.items.value.isEmpty())
        assertEquals(BrowserHide.Reason.NONE, Pipeline.hideReason(f, Sent.keysOf(f)))
    }

    // ---------------- fotos: resolução máxima ----------------
    @Test fun cdnOriginais() {
        fun first(u: String) = PhotoGrab.cdnOriginals(u).firstOrNull()
        assertEquals("https://res.cloudinary.com/demo/image/upload/v1/foto.jpg", first("https://res.cloudinary.com/demo/image/upload/c_fill,w_320,h_200/q_auto/v1/foto.jpg"))
        assertEquals("https://lh3.googleusercontent.com/abc=s0", first("https://lh3.googleusercontent.com/abc=w320-h200-c"))
        assertEquals("https://1.bp.blogspot.com/x/s0/foto.jpg", first("https://1.bp.blogspot.com/x/s320/foto.jpg"))
        assertEquals("https://cdn.shopify.com/s/files/1/prod.jpg", first("https://cdn.shopify.com/s/files/1/prod_300x300.jpg?v=12"))
        assertEquals("https://64.media.tumblr.com/a/tumblr_x_1280.jpg", first("https://64.media.tumblr.com/a/tumblr_x_250.jpg"))
        assertEquals("https://live.staticflickr.com/1/2_ab_b.jpg", first("https://live.staticflickr.com/1/2_ab_m.jpg"))
        assertEquals("https://i.pinimg.com/originals/aa/bb/c.jpg", first("https://i.pinimg.com/236x/aa/bb/c.jpg"))
        assertEquals("https://i.redd.it/abc.jpg", first("https://preview.redd.it/abc.jpg?width=320&auto=webp&s=x"))
        assertEquals("https://cdn.site.com/img/foto.jpg", first("https://cdn.site.com/img/w_320/foto.jpg"))
        assertEquals("https://cdn.site.com/img/foto.jpg", first("https://cdn.site.com/img/320x240/foto.jpg"))
        assertEquals("https://cdn.site.com/img/foto.jpg", first("https://cdn.site.com/img/thumb_foto.jpg"))
        assertEquals("https://site.com/uploads/foto.jpg", first("https://site.com/_next/image?url=%2Fuploads%2Ffoto.jpg&w=640&q=75"))
        // foto normal: nada a trocar
        assertTrue(PhotoGrab.cdnOriginals("https://site.com/uploads/foto.jpg").isEmpty())
        // e entram nas variações que o download compara pelos bytes
        assertTrue("https://cdn.site.com/img/foto.jpg" in PhotoGrab.upgradeVariants("https://cdn.site.com/img/w_320/foto.jpg"))
        assertTrue("https://site.com/wp-content/uploads/foto.jpg" in PhotoGrab.upgradeVariants("https://site.com/wp-content/uploads/foto-300x200.jpg"))
    }

    @Test fun bestExisting_confereComHead() = runBlocking {
        val asked = ArrayList<String>()
        fun probe(ok: Set<String>, missing: Set<String> = emptySet()): suspend (String) -> PhotoGrab.Probe = { u ->
            asked += u; if (u in ok) PhotoGrab.Probe.OK else if (u in missing) PhotoGrab.Probe.MISSING else PhotoGrab.Probe.UNKNOWN }
        // original do CDN existe → troca
        val thumb = "https://res.cloudinary.com/d/image/upload/w_320/v1/a.jpg"
        assertEquals("https://res.cloudinary.com/d/image/upload/v1/a.jpg",
            PhotoGrab.bestExisting(thumb, thumb, probe(setOf("https://res.cloudinary.com/d/image/upload/v1/a.jpg"))))
        // original não existe → fica a da página (nunca fica sem foto)
        assertEquals(thumb, PhotoGrab.bestExisting(thumb, thumb, probe(emptySet(), setOf("https://res.cloudinary.com/d/image/upload/v1/a.jpg"))))
        // endereço "melhorado" às cegas (sem -300x200) não existe → volta para a imagem mostrada
        assertEquals("https://site.com/f-300x200.jpg", PhotoGrab.bestExisting("https://site.com/f.jpg", "https://site.com/f-300x200.jpg", probe(emptySet(), setOf("https://site.com/f.jpg"))))
        // não deu para saber (403/rede): mantém o endereço grande escolhido
        assertEquals("https://site.com/f.jpg", PhotoGrab.bestExisting("https://site.com/f.jpg", "https://site.com/f-300x200.jpg", probe(emptySet())))
    }

    @Test fun maiorFotoDaPagina() {
        val html = """<html><head><meta property="og:image" content="https://s.com/og.jpg"></head><body>
            <a href="https://s.com/full/foto1.jpg"><img src="https://s.com/t/foto1_thumb.jpg" width="150" height="100"></a>
            <img src="https://s.com/p2-small.jpg" srcset="https://s.com/p2-400.jpg 400w, https://s.com/p2-2000.jpg 2000w, https://s.com/p2-800.jpg 800w">
            <img src="data:image/gif;base64,R0lGOD" data-full="https://s.com/p3-full.jpg" data-src="https://s.com/p3.jpg">
            </body></html>"""
        val c = PhotoResolve.extractViewerCandidates("https://s.com/post/1", html)
        // link <a href> para a imagem cheia, maior do srcset e data-full vêm antes das miniaturas
        val iFull = c.indexOf("https://s.com/full/foto1.jpg"); val iThumb = c.indexOf("https://s.com/t/foto1_thumb.jpg")
        assertTrue(iFull >= 0 && (iThumb < 0 || iFull < iThumb))
        assertTrue(c.indexOf("https://s.com/p2-2000.jpg") in 0 until c.indexOf("https://s.com/p2-small.jpg").let { if (it < 0) Int.MAX_VALUE else it })
        assertFalse("https://s.com/p2-400.jpg" in c)
        assertTrue(c.indexOf("https://s.com/p3-full.jpg") in 0 until c.indexOf("https://s.com/p3.jpg"))
        assertTrue("https://s.com/og.jpg" in c)
        // estático (busca/varredura): maior do srcset e data-full
        val ps = Photos.fromHtml("https://s.com/post/1", html).map { it.url }
        assertTrue("https://s.com/p2-2000.jpg" in ps)
        assertTrue("https://s.com/full/foto1.jpg" in ps)
        assertTrue("https://s.com/p3-full.jpg" in ps)
    }

    @Test fun pickBest_ficaComAMaior() {
        fun lp(u: String, w: Int, h: Int) = PhotoResolve.LoadedPhoto(u, ByteArray(10), "jpg", w, h)
        val best = PhotoResolve.pickBest(listOf(lp("t.jpg", 320, 213), lp("o.jpg", 4000, 2667), lp("m.jpg", 1024, 683)))
        assertEquals("o.jpg", best!!.url)
    }
}
