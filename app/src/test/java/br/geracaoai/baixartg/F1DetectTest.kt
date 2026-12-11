package br.geracaoai.baixartg

import br.geracaoai.baixartg.core.*
import org.junit.Assert.*
import org.junit.Test

/**
 * Detecção de vídeos na página aberta (agente F1): um teste por padrão, com HTML/m3u8/mpd salvos em resources/f1.
 */
class F1DetectTest {
    private fun fx(name: String): String = javaClass.getResource("/f1/$name")!!.readText()
    private fun scan(page: String, file: String) = PageVideos.scan(page, fx(file))
    private fun urls(page: String, file: String) = scan(page, file).videos.map { it.url }

    @Test fun html5_variosVideos_maiorQualidade_semPreviaDeCard() {
        val v = scan("https://site.example.com/aula/3", "html5_multi.html").videos
        val u = v.map { it.url }
        // 4 vídeos diferentes na mesma página
        assertTrue(u.toString(), "https://media.example.com/aulas/parte1_1080p.mp4" in u)
        assertTrue(u.toString(), "https://site.example.com/aulas/parte2.webm" in u)
        assertTrue(u.toString(), "https://media.example.com/aulas/parte3.mov" in u)
        assertTrue(u.toString(), "https://media.example.com/aulas/parte4.mkv" in u)
        // variantes menores do mesmo <video> não viram itens
        assertFalse(u.toString(), u.any { it.contains("parte1_360p") || it.contains("parte1_720p") })
        // prévia muda em loop dentro do link de outro vídeo não é vídeo desta página
        assertFalse(u.toString(), u.any { it.contains("/hover/") })
        assertEquals(u.toString(), 4, v.size)
    }

    @Test fun sourceComType_semExtensao_viraHlsEDash() {
        val v = scan("https://live.example.com/canal", "hls_typed.html").videos
        val hls = v.firstOrNull { it.url == "https://stream.example.com/play/stream?id=42" }
        assertNotNull(v.toString(), hls); assertEquals(Kind.HLS, hls!!.kind)
        val dash = v.firstOrNull { it.url == "https://stream.example.com/play/dash?id=7" }
        assertNotNull(v.toString(), dash); assertEquals(Kind.SERVER, dash!!.kind)
    }

    @Test fun ogVideo_e_jsonLd() {
        val u = urls("https://www.example.org/filme", "og_jsonld.html")
        assertTrue(u.toString(), "https://cdn.example.org/v/filme-curto.mp4" in u)
        assertTrue(u.toString(), "https://cdn.example.org/hls/making-of/master.m3u8" in u)
    }

    @Test fun jwPlayer_nuvem_relativoAoProtocolo_e_listaDeQualidades() {
        val v = scan("https://jw.example.com/pagina", "jwplayer.html").videos
        val u = v.map { it.url }
        assertTrue(u.toString(), "https://cdn.jwplayer.com/manifests/Xy12Ab34.m3u8" in u)
        assertTrue(u.toString(), "https://cdn.example.net/v/clip2/index.m3u8" in u)
        assertTrue(u.toString(), "https://jw.example.com/media/aula_1080.mp4" in u)
        assertFalse(u.toString(), u.any { it.contains("aula_480") || it.contains("aula_720") })
        assertFalse(u.toString(), u.any { it.contains("/libraries/") })
        assertEquals(Kind.HLS, v.first { it.url.contains("manifests") }.kind)
    }

    @Test fun videoJs_dataSetup_comEntidades_e_typeSemExtensao() {
        val v = scan("https://vjs.example.com/demo", "videojs.html").videos
        val u = v.map { it.url }
        assertTrue(u.toString(), "https://vjs.example.com/x/master.m3u8" in u)
        val api = v.firstOrNull { it.url == "https://vjs.example.com/api/file?id=777" }
        assertNotNull(u.toString(), api); assertEquals(Kind.DIRECT, api!!.kind)
    }

    @Test fun plyr_youtubeVimeo_e_maiorSource() {
        val v = scan("https://plyr.example.com/", "plyr.html").videos
        val u = v.map { it.url }
        assertTrue(u.toString(), "https://www.youtube.com/watch?v=bTqVqk7FSmY" in u)
        assertTrue(u.toString(), "https://vimeo.com/76979871" in u)
        assertTrue(u.toString(), "https://cdn.plyr.io/static/demo/View_From_A_Blue_Moon_Trailer-1080p.mp4" in u)
        assertFalse(u.toString(), u.any { it.contains("-576p") || it.contains("-720p") })
    }

    @Test fun flowplayer_e_clappr() {
        val v = scan("https://players.example.com/x", "flowplayer_clappr.html").videos
        val u = v.map { it.url }
        assertTrue(u.toString(), "https://clappr.example.com/video/clip.m3u8" in u)
        assertTrue(u.toString(), "https://edge.example.org/drive.mp4" in u)
        val hls = v.firstOrNull { it.url == "https://edge.example.org/drive/playlist" }
        assertNotNull(u.toString(), hls); assertEquals(Kind.HLS, hls!!.kind)
    }

    @Test fun kvs_embaralhado_desembaralhadoComLicense() {
        val want = fx("kvs_expected.txt").lines().filter { it.isNotBlank() }
        assertEquals(want[0], TubePatterns.kvsRealUrl(
            "function/0/https://kvs.example.com/get_file/1/01fc3b48c470f27261abe9d8a6595d3e/12000/12345/12345.mp4/", "\$603123712345678"))
        val u = urls("https://kvs.example.com/videos/12345/aula/", "kvs.html")
        // 480p e 720p do mesmo vídeo: fica o 720p, já desembaralhado
        assertTrue(u.toString(), want[1] in u)
        assertFalse(u.toString(), u.any { it.contains("function/") || it.contains("01fc3b48") })
        assertFalse(u.toString(), want[0] in u)
    }

    @Test fun base64_escondido() {
        val u = urls("https://b64.example.com/v", "base64.html")
        assertTrue(u.toString(), "https://hidden.example.com/v/escondido-1080p.mp4" in u)
    }

    @Test fun iframes_deOutrosDominios_semAnuncio() {
        val s = scan("https://emb.example.com/post/1", "frames.html")
        // YouTube vira vídeo (servidor); os outros iframes de player são abertos à parte; anúncio fica de fora
        assertTrue(s.videos.toString(), s.videos.any { it.url == "https://www.youtube.com/embed/dQw4w9WgXcQ" && it.kind == Kind.SERVER })
        assertTrue(s.frames.toString(), "https://player.example-host.com/embed/abc123" in s.frames)
        assertTrue(s.frames.toString(), "https://emb.example.com/player/local/55" in s.frames)
        assertFalse(s.frames.toString(), s.frames.any { it.contains("doubleclick") })
        val inner = PageVideos.scanFrame("https://player.example-host.com/embed/abc123", fx("frame_inner.html"), "https://emb.example.com/post/1", "Embeds")
        val hls = inner.firstOrNull { it.url == "https://player.example-host.com/hls/abc123/master.m3u8" }
        assertNotNull(inner.toString(), hls)
        assertEquals("https://emb.example.com/post/1", hls!!.page)
        assertEquals("https://player.example-host.com/embed/abc123", hls.ref)
    }

    @Test fun hlsMaster_escolheMaiorResolucaoEBitrate() {
        val v = Downloader.pickVariant("https://cdn.example.com/v/master.m3u8", fx("master.m3u8"))!!
        assertEquals("https://cdn.example.com/v/1080p_hi/index.m3u8", v.url)
        assertEquals(1080, v.height)
    }

    @Test fun dash_melhorVideoEMelhorAudio() {
        val plan = DashParser.parse("https://cdn.example.com/d/manifest.mpd", fx("manifest.mpd"))
        assertTrue(plan.videoInit.toString(), plan.videoInit!!.url.endsWith("/d/v1080/init.mp4"))
        assertTrue(plan.audioInit.toString(), plan.audioInit!!.url.endsWith("/d/a192/init.mp4"))
        assertEquals(5, plan.videoSegments.size)
    }

    @Test fun qualidadeBaixa_apareceComAviso() {
        // regressão 1.9.29/1.9.30: abaixo de 720p o vídeo sumia da lista; agora só ganha aviso
        assertEquals("480p (abaixo de 720p)", PageVideos.lowQualityBadge(480, 720, Kind.DIRECT))
        assertEquals("360p (abaixo de 720p)", PageVideos.lowQualityBadge(360, 720, Kind.HLS))
        assertNull(PageVideos.lowQualityBadge(0, 720, Kind.DIRECT))      // qualidade desconhecida: normal
        assertNull(PageVideos.lowQualityBadge(1080, 720, Kind.DIRECT))
        assertNull(PageVideos.lowQualityBadge(480, 0, Kind.DIRECT))      // ajuste desligado
        assertNull(PageVideos.lowQualityBadge(480, 720, Kind.SERVER))
    }

    @Test fun mesmoArquivoGenerico_idsDiferentes_saoVideosDiferentes() {
        val a = Found("https://s.example.com/hls/video.m3u8?id=1&token=abc", "https://s.example.com/p", "", Kind.DIRECT)
        val b = Found("https://s.example.com/hls/video.m3u8?id=2&token=abc", "https://s.example.com/p", "", Kind.DIRECT)
        assertFalse(MediaIdentity.same(a, b))
        assertNotEquals(MediaIdentity.mediaIdQuery(a.url), MediaIdentity.mediaIdQuery(b.url))
    }

    @Test fun decodeJsString() {
        assertEquals("<html>a\"b</html>", PageVideos.decodeJsString("\"<html>a\\\"b</html>\""))
        assertEquals("", PageVideos.decodeJsString("null"))
        assertEquals("", PageVideos.decodeJsString("\"\""))
    }
}
