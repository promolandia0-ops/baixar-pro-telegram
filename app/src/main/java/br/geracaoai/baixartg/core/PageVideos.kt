package br.geracaoai.baixartg.core

/**
 * Vídeos hospedados na página ABERTA no navegador, lidos do HTML já montado pelo JavaScript (o mesmo que você vê):
 * <video>/<source> (inclusive com type="application/x-mpegURL" sem extensão), og:video, JSON-LD, configs de player
 * (JW Player, Video.js data-setup, Plyr, Flowplayer, Clappr, KVS), links em base64 e iframes/embeds.
 *
 * Antes o navegador só via o <video> que já tinha endereço (o script de coleta) e os pedidos de rede: players que só
 * pedem o vídeo depois do play (JW/KVS/Flowplayer com preload=none, vários players na mesma página) ficavam de fora.
 * Só lê texto; não faz rede. Quem chama decide o que fazer com cada achado.
 */
object PageVideos {
    data class Scan(val videos: List<Found>, val frames: List<String>)

    /** Lê o HTML montado: devolve os vídeos (sem fotos) e os iframes que valem abrir (sem anúncio). */
    fun scan(pageUrl: String, html: String): Scan {
        if (html.isBlank() || !pageUrl.startsWith("http")) return Scan(emptyList(), emptyList())
        val r = Extract.parse(pageUrl, html)
        val vids = r.videos.filter { it.kind != Kind.PHOTO && !MediaPick.isAdUrl(it.url) }
        val frames = r.frames.filter { it.startsWith("http") && !MediaPick.isAdUrl(it) && !Extract.YTDLP_HOSTS.containsMatchIn(it) }
        return Scan(vids, frames)
    }

    /** Vídeos de dentro de um iframe/embed (de qualquer domínio), atribuídos à página aberta; o Referer é o próprio iframe. */
    fun scanFrame(frameUrl: String, html: String, pageUrl: String, pageTitle: String): List<Found> =
        Extract.parseFrame(frameUrl, html, pageUrl, pageTitle).filter { it.kind != Kind.PHOTO && !MediaPick.isAdUrl(it.url) }

    /**
     * Vídeo abaixo da qualidade mínima (ajuste "Só vídeos de 720p ou mais"): devolve o aviso para a lista; null = normal.
     * Antes (desde a 1.9.29/1.9.30) esse vídeo nem aparecia: numa página com vários vídeos de 480p o app mostrava 0 ou 1.
     * Agora aparece desmarcado, com o aviso, e dá para baixar mesmo assim.
     */
    fun lowQualityBadge(quality: Int, minHeight: Int, kind: Kind): String? {
        if (minHeight <= 0 || quality !in 1 until minHeight) return null
        if (kind != Kind.HLS && kind != Kind.DIRECT) return null
        return "${quality}p (abaixo de ${minHeight}p)"
    }

    /** HTML montado da página (só quando mudou de tamanho desde a última leitura; "" = igual). Até 3 MB. */
    const val JS_HTML = "(function(){try{var h=document.documentElement.outerHTML;var n=h.length;" +
        "if(window.__bptHtmlN===n)return '';window.__bptHtmlN=n;return n>3000000?h.slice(0,3000000):h}catch(e){return ''}})()"

    /** Resposta do evaluateJavascript (texto JSON entre aspas) → HTML. */
    fun decodeJsString(raw: String?): String {
        if (raw.isNullOrBlank() || raw == "null") return ""
        return try { org.json.JSONTokener(raw).nextValue() as? String ?: "" } catch (_: Exception) { "" }
    }
}
