package br.geracaoai.baixartg

import br.geracaoai.baixartg.core.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Páginas reais baixadas com curl (só roda com F1_LIVE_DIR apontando para a pasta: <id>.html/.m3u8/.mpd + <id>.url).
 * Imprime o que a detecção achou em cada uma.
 */
class F1LiveTest {
    @Test fun paginasReais() {
        val dir = System.getenv("F1_LIVE_DIR")?.let { File(it) }
        assumeTrue(dir != null && dir.isDirectory)
        for (f in dir!!.listFiles()!!.sortedBy { it.name }) {
            val url = File(dir, f.nameWithoutExtension + ".url").takeIf { it.exists() }?.readText()?.trim() ?: continue
            val body = f.readText()
            println("== $url")
            when (f.extension) {
                "html" -> {
                    val s = PageVideos.scan(url, body)
                    s.videos.forEach { println("  vídeo ${it.kind} ${it.url}") }
                    s.frames.forEach { println("  iframe $it") }
                    if (s.videos.isEmpty() && s.frames.isEmpty()) println("  (nada no HTML estático)")
                }
                "m3u8" -> println("  variante escolhida: " + Downloader.pickVariant(url, body)?.let { "${it.height}p ${it.bw} ${it.url}" })
                "mpd" -> { val p = DashParser.parse(url, body); println("  DASH vídeo=${p.videoInit?.url} (${p.videoSegments.size} seg) áudio=${p.audioInit?.url}") }
            }
        }
    }
}
