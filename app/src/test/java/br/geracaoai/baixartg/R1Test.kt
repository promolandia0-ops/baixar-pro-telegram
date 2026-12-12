package br.geracaoai.baixartg

import br.geracaoai.baixartg.core.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** Rodada R1: um teste por erro do conferente (REVISAO.md). */
class R1Test {
    private fun keys(f: Found) = (Sent.keysOf(f) + MediaIdentity.keys(f)).toSet()
    private fun shared(a: Found, b: Found) = keys(a).intersect(keys(b))
    private fun d(u: String, p: String = "https://site.com/post/9") = Found(u, p, "x", Kind.DIRECT)
    private fun pg(u: String) = Found(u, u, "x", Kind.SERVER)
    private fun tmp(n: String) = Files.createTempDirectory(n).toFile()

    // 1 — script com id na query
    @Test fun e1_scriptComId_naoJunta() {
        for ((a, b) in listOf(
            d("https://cdn.site.com/get_video.php?id=1001") to d("https://cdn.site.com/get_video.php?id=1002"),
            pg("https://site.com/watch.php?id=1001") to pg("https://site.com/watch.php?id=1002"),
            pg("https://site.com/view_video.php?viewkey=abc111") to pg("https://site.com/view_video.php?viewkey=abc222"),
            d("https://cdn.site.com/video.mp4?id=1") to d("https://cdn.site.com/video.mp4?id=2"),
        )) {
            assertTrue("${a.url} × ${b.url}: ${shared(a, b)}", shared(a, b).isEmpty())
            assertFalse(MediaIdentity.same(a, b))
        }
        // e o histórico também não confunde
        Sent.init(tmp("r1e1")); Sent.clear()
        Sent.markSent(d("https://cdn.site.com/get_video.php?id=1001"))
        assertFalse(Sent.hasCanonical(d("https://cdn.site.com/get_video.php?id=1002")))
        assertTrue(Sent.hasCanonical(d("https://cdn.site.com/get_video.php?id=1001&token=zz")))
    }

    // 2 — parâmetros ambíguos / hexa longo
    @Test fun e2_parametrosAmbiguos_naoJuntam() {
        for ((a, b) in listOf(
            d("https://cdn.site.com/play?key=abc123") to d("https://cdn.site.com/play?key=zzz999"),
            pg("https://site.com/watch.php?s=12345") to pg("https://site.com/watch.php?s=67890"),
            pg("https://site.com/view?t=12345") to pg("https://site.com/view?t=67890"),
            d("https://cdn.site.com/stream.php?f=0123456789abcdef0123456789abcdef") to d("https://cdn.site.com/stream.php?f=fedcba9876543210fedcba9876543210"),
            Found("https://cdn.site.com/hls/master.m3u8?t=1700000000&s=abc", "https://site.com/video/123", "a", Kind.HLS) to
                Found("https://cdn.site.com/hls/master.m3u8?t=1700000001&s=def", "https://site.com/video/456", "b", Kind.HLS),
            pg("https://site.com/video/720p") to pg("https://other.site.com/video/720p"),
        )) assertTrue("${a.url} × ${b.url}: ${shared(a, b)}", shared(a, b).isEmpty())
        // ruído claro continua saindo (mesmo vídeo junta)
        assertEquals(DupKeys.cleanUrl("https://site.com/watch?v=AbC123&t=30&utm_source=x"), DupKeys.cleanUrl("https://site.com/watch?v=AbC123&s=20"))
        assertEquals("https://x.com/v/a.mp4", DupKeys.cleanUrl("https://x.com/v/a.mp4?wmsAuthSign=c2VydmVyX3RpbWU9MTIvMTEvMjAyNiAxMDozMDowMCBBTQ"))
        assertEquals("https://x.com/p.php?id=5", DupKeys.cleanUrl("https://x.com/p.php?id=5&ts=1712345678&key=abc"))
        val same1 = d("https://cdn.site.com/v/abcdefgh123.mp4?token=1&expires=1700000000", "https://site.com/a")
        val same2 = d("https://cdn.site.com/v/abcdefgh123.mp4?token=2&expires=1700009999", "https://site.com/a")
        assertTrue(MediaIdentity.same(same1, same2))
    }

    // 3 — último recurso nunca troca por outro vídeo
    @Test fun e3_refreshNuncaAceitaOutroVideo() {
        val pedido = Found("https://cdn.site.com/v/video-dois.mp4", "https://site.com/post/1", "B", Kind.DIRECT)
        val outro = Found("https://cdn.site.com/v/video-um.mp4", "https://site.com/post/1", "A", Kind.DIRECT)
        val novoLink = Found("https://cdn.site.com/v/video-dois.mp4?token=new", "https://site.com/post/1", "B", Kind.DIRECT)
        assertFalse(Pipeline.refreshAccepts(pedido, outro))
        assertTrue(Pipeline.refreshAccepts(pedido, novoLink))
        // item que é a própria página (servidor) pode trocar de link
        assertTrue(Pipeline.refreshAccepts(Found("https://site.com/v/9", "https://site.com/v/9", "x", Kind.SERVER), outro))
        // e o código não chama mais o modo não estrito
        val src = File("src/main/java/br/geracaoai/baixartg/core/Pipeline.kt").readText()
        assertFalse(src.contains("strict = false"))
    }

    // 4 — prazo do servidor coerente com a leitura do cliente
    @Test fun e4_prazoDoServidor() {
        assertTrue(Pipeline.firstByteLimit("server") > Net.SLOW_READ_S * 1000L)
        assertTrue(Pipeline.firstByteLimit("server") >= (Net.SLOW_CONNECT_S + Net.SLOW_READ_S) * 1000L)
    }

    // 5 e 8 — memória da página: qualidade maior volta a ser buscada; iframe que falhou é relido
    @Test fun e5_e8_memoriaDaPagina() {
        val m = PageMemory()
        assertTrue(m.boostOnce("a")); assertFalse(m.boostOnce("a"))
        m.newPage(); assertTrue(m.boostOnce("a"))
        m.boostOnce("b"); m.clear(); assertTrue(m.boostOnce("b"))
        assertTrue(m.frameStart("f")); assertFalse(m.frameStart("f"))   // já sendo buscado
        m.frameDone("f", ok = false); assertTrue(m.frameStart("f"))      // falhou: relê
        m.frameDone("f", ok = true); assertFalse(m.frameStart("f"))      // leu: não busca de novo
        m.clear(); assertTrue(m.frameStart("f"))                          // apagar histórico: relê
    }

    // 6 — título + duração não junta; e pulado por marca fraca não vira "já enviado"
    @Test fun e6_tituloDuracao_naoJunta() {
        val a = Found("https://cdn.site.com/v/aaa.mp4", "https://site.com/post/1", "Show completo da banda ao vivo", Kind.DIRECT, extra = "10:00")
        val b = Found("https://cdn.site.com/v/bbb.mp4", "https://site.com/post/1", "Show completo da banda ao vivo", Kind.DIRECT, extra = "10:00")
        assertTrue(shared(a, b).toString(), shared(a, b).isEmpty())
        assertTrue(Sent.keysOf(a).none { it.startsWith("td:") })
        val src = File("src/main/java/br/geracaoai/baixartg/core/Pipeline.kt").readText()
        assertFalse(src.contains("titleDurProbe"))
        assertTrue(Pipeline.isStrongDupKey("h:123:abc")); assertTrue(Pipeline.isStrongDupKey("vid:youtube:x"))
        assertFalse(Pipeline.isStrongDupKey("s:aula-final")); assertFalse(Pipeline.isStrongDupKey("td:x|y|1")); assertFalse(Pipeline.isStrongDupKey("c:cdn/x"))
    }

    // markDupSkipped: pulado por duração+tamanho (marca fraca) fica SKIP mas NÃO é gravado como já enviado
    @Test fun e6_puladoFraco_naoGravaComoEnviado() = runBlocking {
        val dir = tmp("r1pipe"); Sent.init(dir); Sent.clear(); VideoQuality.init(dir); VideoQuality.clear()
        Pipeline.resetForTest(); Pipeline.testMode = true
        // arquivo "conferido" igual a um já enviado só pela duração+tamanho+resolução
        Pipeline.testDownload = { t, dd -> File(dd, "x_${t.id}.mp4").apply { writeBytes(ByteArray(10)) } }
        Pipeline.testUpload = { _, _ -> }
        val a = Found("https://cdn.site.com/get_video.php?id=1", "https://site.com/p", "A", Kind.DIRECT)
        val b = Found("https://cdn.site.com/get_video.php?id=2", "https://site.com/p", "B", Kind.DIRECT)
        Sent.markSent(a)
        Pipeline.add(listOf(Pipeline.In(b.page, "B", "", emptyList(), b, uniq = "b")))
        val end = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < end && Pipeline.items.value.none { Pipeline.isFinal(it.st) }) delay(20)
        // id diferente: não é pulado como "já enviado"
        assertNotEquals(Pipeline.PS.SKIP, Pipeline.items.value.single().st)

        // pulado só por marca FRACA (mesmo nome de arquivo em outro servidor): fica SKIP, mas não vira "já enviado"
        Pipeline.resetForTest(); Pipeline.testMode = true; Sent.clear()
        Pipeline.testDownload = { t, dd -> File(dd, "x_${t.id}.mp4").apply { writeBytes(ByteArray(10)) } }
        Pipeline.testUpload = { _, _ -> }
        Sent.markPhotoSent(listOf("s:aulafinal123"))
        val c = Found("https://cdn2.other.com/x/aulafinal123.mp4", "https://other.com/p", "C", Kind.DIRECT)
        Pipeline.add(listOf(Pipeline.In(c.page, "C", "", emptyList(), c, uniq = "c")))
        val end2 = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < end2 && Pipeline.items.value.none { Pipeline.isFinal(it.st) }) delay(20)
        assertEquals(Pipeline.PS.SKIP, Pipeline.items.value.single().st)
        assertFalse(Sent.keysOf(c).filter { Pipeline.isStrongDupKey(it) }.any { Sent.has(it) })
    }

    // 7 — compatibilidade: legenda gera chaves no formato novo; preferência antiga
    @Test fun e7_compatibilidade() {
        val page = "https://site.com/watch.php?id=55"
        val nk = Sent.keysOf(Found(page, page, "a", Kind.SERVER))
        val ck = Sent.keysFromCaption("titulo\n$page")
        assertTrue("$ck × $nk", ck.any { it in nk })
        assertTrue(ck.contains("p:site.com/watch.php?id=55"))
        // vídeo pelo script com id: a legenda dá a mesma chave v: do envio
        val v = "https://cdn.site.com/get_video.php?id=7"
        assertTrue(Sent.keysFromCaption("t\nhttps://site.com/p\n$v").any { it in Sent.keysOf(d(v, "https://site.com/p")) })
        // sem query: formato antigo == novo
        assertTrue(Sent.keysFromCaption("t\nhttps://site.com/video/9").contains("p:site.com/video/9"))
        assertEquals(0, Prefs.migrateMinHeight(720))
        assertEquals(0, Prefs.migrateMinHeight(null))
        assertEquals(0, Prefs.migrateMinHeight(0))
        assertEquals(1080, Prefs.migrateMinHeight(1080))
        assertEquals(480, Prefs.migrateMinHeight(480))
    }

    // 9 — prévia muda só com evidência forte
    @Test fun e9_previaSoComEvidencia() {
        val gif = """<html><body><a href="/gallery/abc"><video autoplay muted loop playsinline src="https://i.site.com/abc.mp4"></video></a></body></html>"""
        assertTrue(PageVideos.scan("https://site.com/", gif).videos.any { it.url == "https://i.site.com/abc.mp4" })
        val card = """<html><body><a href="/watch/1"><img src="/t/1.jpg"><video muted loop src="https://cdn.site.com/clip1.mp4"></video></a>
            <a href="/watch/2"><video class="hover-preview" muted loop src="https://cdn.site.com/clip2.mp4"></video></a>
            <video controls src="https://cdn.site.com/principal.mp4"></video></body></html>"""
        val u = PageVideos.scan("https://site.com/", card).videos.map { it.url }
        assertTrue(u.toString(), "https://cdn.site.com/principal.mp4" in u)
        assertFalse(u.toString(), "https://cdn.site.com/clip1.mp4" in u)
        assertFalse(u.toString(), "https://cdn.site.com/clip2.mp4" in u)
    }

    // R2-1 — o MESMO vídeo com assinatura/sessão nova continua sendo o mesmo (e os diferentes continuam separados)
    @Test fun r2_mesmoVideo_outraSessao() {
        val pg = "https://site.com/video/123"
        fun h(u: String) = Found(u, pg, "t", if (u.contains(".m3u8")) Kind.HLS else Kind.DIRECT)
        for ((a, b) in listOf(
            "https://cdn.site.com/hls/abc123/index.m3u8?st=XyZ12aa&e=1700000000" to "https://cdn.site.com/hls/abc123/index.m3u8?st=Q9w8bb&e=1700009999",
            "https://cdn.site.com/v/9981/master.m3u8?h=0123456789abcdef0123456789abcdef&e=1700000000" to "https://cdn.site.com/v/9981/master.m3u8?h=fedcba9876543210fedcba9876543210&e=1700005000",
            "https://cdn.site.com/stream/abcdef123456?h=0123456789abcdef0123456789abcdef" to "https://cdn.site.com/stream/abcdef123456?h=fedcba9876543210fedcba9876543210",
            "https://cdn.site.com/media/8f3a2b1c9d77?ttl=1700000000&cdn=2" to "https://cdn.site.com/media/8f3a2b1c9d77?ttl=1700001234&cdn=3",
            "https://cdn.site.com/files/abcd1234efgh?__gda__=1700000000_0123456789abcdef0123456789abcdef" to "https://cdn.site.com/files/abcd1234efgh?__gda__=1700000999_fedcba9876543210fedcba9876543210",
            "https://cdn.site.com/v/aula-tres-completa.mp4?verify=1700000000-abc&s=1" to "https://cdn.site.com/v/aula-tres-completa.mp4?verify=1700000099-def&s=2",
            "https://site.com/get_file/3/0123456789abcdef0123456789abcdef/12000/12345/12345.mp4/?rnd=1700000000" to "https://site.com/get_file/3/fedcba9876543210fedcba9876543210/12000/12345/12345.mp4/?rnd=1700000500",
            "https://rr3.googlevideo.com/videoplayback?expire=1700000000&ei=aaa&id=o-ABC&itag=22&mn=sn-a&sig=xx" to "https://rr5.googlevideo.com/videoplayback?expire=1700009999&ei=bbb&id=o-ABC&itag=22&mn=sn-b&sig=zz",
        )) assertTrue("$a × $b", MediaIdentity.same(h(a), h(b)))
        // histórico: enviado com um token, reconhecido com outro
        Sent.init(tmp("r2")); Sent.clear()
        Sent.markSent(h("https://cdn.site.com/hls/abc123/index.m3u8?st=XyZ12aa&e=1700000000"))
        assertTrue(Sent.hasCanonical(h("https://cdn.site.com/hls/abc123/index.m3u8?st=Q9w8bb&e=1700009999")))
        assertFalse(Sent.hasCanonical(h("https://cdn.site.com/hls/abc999/index.m3u8?st=Q9w8bb&e=1700009999")))
        // diferentes continuam separados
        for ((a, b) in listOf(
            "https://cdn.site.com/player.php?src=clip77&token=abc" to "https://cdn.site.com/player.php?src=clip88&token=abc",
            "https://cdn.site.com/stream/aaaa1111" to "https://cdn.site.com/stream/bbbb2222",
        )) assertFalse("$a × $b", MediaIdentity.same(h(a), h(b)))
    }
}
