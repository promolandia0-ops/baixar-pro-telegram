package br.geracaoai.baixartg

import br.geracaoai.baixartg.core.*
import org.junit.Test

/** Conferente: imprime chaves em comum entre vídeos DIFERENTES (cada linha "SHARED" é um possível sumiço por engano). */
class RevProbeTest {
    private fun cmp(tag: String, a: Found, b: Found) {
        val ka = Sent.keysOf(a) + MediaIdentity.keys(a)
        val kb = (Sent.keysOf(b) + MediaIdentity.keys(b)).toSet()
        val s = ka.filter { it in kb }.distinct()
        println("REVPROBE $tag ${if (s.isEmpty()) "OK" else "SHARED $s"} same=${MediaIdentity.same(a, b)}")
    }

    @Test fun probe() {
        cmp("yt-watch", Found("https://www.youtube.com/watch?v=AAAAAAAAAAA", "https://www.youtube.com/watch?v=AAAAAAAAAAA", "x", Kind.SERVER),
            Found("https://www.youtube.com/watch?v=BBBBBBBBBBB", "https://www.youtube.com/watch?v=BBBBBBBBBBB", "x", Kind.SERVER))
        cmp("x-post-2vid", Found("https://video.twimg.com/ext_tw_video/111111111/pu/vid/720x1280/a.mp4", "https://x.com/u/status/999999999", "post", Kind.DIRECT),
            Found("https://video.twimg.com/ext_tw_video/222222222/pu/vid/720x1280/b.mp4", "https://x.com/u/status/999999999", "post", Kind.DIRECT))
        cmp("opaque-hex-param", Found("https://cdn.site.com/stream.php?f=0123456789abcdef0123456789abcdef", "https://site.com/a", "a", Kind.DIRECT),
            Found("https://cdn.site.com/stream.php?f=fedcba9876543210fedcba9876543210", "https://site.com/b", "b", Kind.DIRECT))
        cmp("same-post-title-dur", Found("https://cdn.site.com/v/aaa.mp4", "https://site.com/post/1", "Show completo da banda ao vivo", Kind.DIRECT, extra = "10:00"),
            Found("https://cdn.site.com/v/bbb.mp4", "https://site.com/post/1", "Show completo da banda ao vivo", Kind.DIRECT, extra = "10:00"))
        cmp("hls-generic-tokendir", Found("https://cdn.site.com/hls/master.m3u8?t=1700000000&s=abc", "https://site.com/video/123", "a", Kind.HLS),
            Found("https://cdn.site.com/hls/master.m3u8?t=1700000001&s=def", "https://site.com/video/456", "b", Kind.HLS))
        cmp("yt-page-two-streams", Found("https://rr1.googlevideo.com/videoplayback?id=aaa&itag=22", "https://www.youtube.com/watch?v=AAAAAAAAAAA", "a", Kind.DIRECT),
            Found("https://rr1.googlevideo.com/videoplayback?id=bbb&itag=22", "https://www.youtube.com/watch?v=AAAAAAAAAAA", "b", Kind.DIRECT))
        cmp("video-res-path", Found("https://site.com/video/720p", "https://site.com/video/720p", "a", Kind.SERVER),
            Found("https://other.site.com/video/720p", "https://other.site.com/video/720p", "b", Kind.SERVER))
        cmp("query-key-id", Found("https://cdn.site.com/play?key=abc123", "https://site.com/1", "a", Kind.DIRECT),
            Found("https://cdn.site.com/play?key=zzz999", "https://site.com/2", "b", Kind.DIRECT))
        cmp("query-s-id", Found("https://site.com/watch.php?s=12345", "https://site.com/watch.php?s=12345", "a", Kind.SERVER),
            Found("https://site.com/watch.php?s=67890", "https://site.com/watch.php?s=67890", "b", Kind.SERVER))
        cmp("query-t-id", Found("https://site.com/view?t=12345", "https://site.com/view?t=12345", "a", Kind.SERVER),
            Found("https://site.com/view?t=67890", "https://site.com/view?t=67890", "b", Kind.SERVER))
        // mesmo vídeo (deveria compartilhar)
        cmp("SAME-token-change", Found("https://cdn.site.com/v/abcdefgh123.mp4?token=1&expires=1700000000", "https://site.com/a", "a", Kind.DIRECT),
            Found("https://cdn.site.com/v/abcdefgh123.mp4?token=2&expires=1700009999", "https://site.com/a", "a", Kind.DIRECT))
        cmp("SAME-sess-param", Found("https://cdn.site.com/get?vid=1&pdl=abc", "https://site.com/a", "a", Kind.DIRECT),
            Found("https://cdn.site.com/get?vid=1&pdl=xyz", "https://site.com/a", "a", Kind.DIRECT))
        // chave antiga (histórico gravado pela v1.10.8) ainda reconhece? p: de página com id na query
        val old = "p:" + Sent.norm("https://site.com/watch.php?id=55")
        val nk = Sent.keysOf(Found("https://site.com/watch.php?id=55", "https://site.com/watch.php?id=55", "a", Kind.SERVER))
        println("REVPROBE compat-old-p old=$old new=$nk match=${old in nk}")
        println("REVPROBE caption-import " + Sent.keysFromCaption("titulo\nhttps://www.youtube.com/watch?v=AAAAAAAAAAA"))
        cmp("php-id-direct", Found("https://cdn.site.com/get_video.php?id=1001", "https://site.com/post/9", "a", Kind.DIRECT),
            Found("https://cdn.site.com/get_video.php?id=1002", "https://site.com/post/9", "b", Kind.DIRECT))
        cmp("php-id-page", Found("https://site.com/watch.php?id=1001", "https://site.com/watch.php?id=1001", "a", Kind.SERVER),
            Found("https://site.com/watch.php?id=1002", "https://site.com/watch.php?id=1002", "b", Kind.SERVER))
        cmp("viewkey-page", Found("https://site.com/view_video.php?viewkey=abc111", "https://site.com/view_video.php?viewkey=abc111", "a", Kind.SERVER),
            Found("https://site.com/view_video.php?viewkey=abc222", "https://site.com/view_video.php?viewkey=abc222", "b", Kind.SERVER))
        cmp("mp4-id", Found("https://cdn.site.com/video.mp4?id=1", "https://site.com/p", "a", Kind.DIRECT),
            Found("https://cdn.site.com/video.mp4?id=2", "https://site.com/p", "b", Kind.DIRECT))
    }
}
