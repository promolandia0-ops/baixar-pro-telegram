package br.geracaoai.baixartg.core

import java.net.URI
import java.net.URLDecoder

/**
 * Chaves extras de "mesmo vídeo" (vão para a memória de já enviado, junto com as do [Sent.keysOf]):
 *  - URL limpa: sem parâmetros de rastreio (utm_*, fbclid…) nem de assinatura/validade de CDN (token, expires, sig…);
 *  - id do vídeo no site ("vid:"): YouTube, Vimeo, X, TikTok, Instagram, Facebook, Dailymotion, Reddit e páginas
 *    genéricas /video/123 — o mesmo vídeo aberto por outro endereço (m., www., slug diferente, embed) bate;
 *  - título + duração no mesmo site ("td:"): só com título longo e não genérico e duração conhecida.
 * Tudo puro (sem Android) para ter teste.
 */
object DupKeys {
    /** Parâmetros que nunca identificam o vídeo: rastreio, assinatura/validade de CDN, tempo, qualidade/formato. */
    private val NOISE = setOf(
        // rastreio
        "fbclid", "gclid", "dclid", "msclkid", "yclid", "igshid", "igsh", "mc_cid", "mc_eid", "ref", "ref_src", "ref_url", "referer",
        "referrer", "source", "src", "si", "feature", "share", "shared", "from", "via", "spm", "scm", "_ga", "_gl", "trk", "cmpid", "campaign",
        "s", "t", "ts", "time", "timestamp", "start", "end", "nocache", "cache", "cb", "rnd", "rand", "random", "_", "__",
        // assinatura / validade / sessão
        "token", "tok", "access_token", "auth", "authorization", "sig", "signature", "hash", "hmac", "md5", "sha", "key", "api_key", "apikey",
        "expires", "expire", "expiry", "exp", "e", "st", "validfrom", "validto", "policy", "key-pair-id", "key_pair_id", "awsaccesskeyid",
        "x-amz-signature", "x-amz-security-token", "x-amz-credential", "x-amz-date", "x-amz-expires", "x-amz-signedheaders", "x-amz-algorithm",
        "x-goog-signature", "x-goog-credential", "x-goog-date", "x-goog-expires", "x-goog-signedheaders", "x-goog-algorithm",
        "session", "sessionid", "session_id", "sessid", "sid", "cpn", "client", "clientid", "client_id", "user", "userid", "user_id", "uid", "jwt", "secure", "hdnts", "hdnea", "acl", "nonce", "verify", "ip", "ipbits",
        // qualidade / formato / pedaço
        "quality", "q", "res", "resolution", "format", "fmt", "itag", "mime", "range", "bytestart", "byteend", "br", "bitrate",
        "w", "h", "width", "height", "dl", "download", "autoplay", "muted", "loop", "controls", "rel", "showinfo", "playsinline",
    )

    fun isNoiseParam(name: String): Boolean {
        val n = name.lowercase()
        return n in NOISE || n.startsWith("utm_") || n.startsWith("x-amz-") || n.startsWith("x-goog-") || n.startsWith("pk_") || n.startsWith("mtm_")
    }

    /** Valor que parece assinatura/validade (hexa/base64 longo ou carimbo de tempo), mesmo com outro nome de parâmetro. */
    private val TOKEN_VAL = Regex("""^(?:[A-Za-z0-9+/=_\-.~%]{40,}|[0-9a-fA-F]{24,}|1[5-9]\d{8}|1[5-9]\d{11})$""")

    /**
     * URL normalizada: esquema https, host minúsculo sem www./m., sem porta padrão, sem fragmento, sem barra final,
     * caminho decodificado; da query só ficam os parâmetros que podem identificar o vídeo, em ordem alfabética.
     */
    fun cleanUrl(u: String): String = try {
        val x = URI(u.trim().substringBefore('#').replace(" ", "%20"))
        val host = (x.host ?: "").lowercase().removePrefix("www.").removePrefix("m.").removePrefix("mobile.")
        val port = if (x.port > 0 && x.port != 80 && x.port != 443) ":${x.port}" else ""
        val path = (try { URLDecoder.decode((x.rawPath ?: "").replace("+", "%2B"), "UTF-8") } catch (_: Exception) { x.rawPath ?: "" }).trimEnd('/')
        val q = keptQuery(x.rawQuery ?: "")
        "https://$host$port$path" + (if (q.isEmpty()) "" else "?$q")
    } catch (_: Exception) { u.trim().substringBefore('#') }

    /** Parâmetros que sobram (identificadores), "nome=valor" com nome minúsculo, em ordem. */
    fun keptQuery(rawQuery: String): String =
        rawQuery.split('&').mapNotNull { part ->
            if (part.isBlank()) return@mapNotNull null
            val n = part.substringBefore('=').lowercase()
            val v = part.substringAfter('=', "")
            if (n.isBlank() || isNoiseParam(n) || v.isBlank()) null
            else if (TOKEN_VAL.matches(v) && !isIdName(n)) null
            else "$n=$v"
        }.sorted().joinToString("&")

    private val ID_NAMES = setOf("id", "v", "vid", "video", "video_id", "videoid", "viewkey", "file", "file_id", "fileid", "media", "media_id", "mediaid", "mid", "clip", "clip_id", "item", "item_id", "post", "post_id", "slug", "code", "asset", "asset_id", "episode", "ep", "docid", "p")
    private fun isIdName(n: String) = n in ID_NAMES

    // ---------------- id do vídeo no site ----------------
    private val YT = Regex("""(?:youtube\.com/(?:watch\?(?:.*&)?v=|shorts/|embed/|live/|v/)|youtu\.be/|youtube-nocookie\.com/embed/)([A-Za-z0-9_-]{11})""", RegexOption.IGNORE_CASE)
    private val VIMEO = Regex("""vimeo\.com/(?:video/|channels/[^/]+/|groups/[^/]+/videos/|showcase/\d+/video/)?(\d{5,})""", RegexOption.IGNORE_CASE)
    private val X_STATUS = Regex("""(?<![a-z0-9-])(?:twitter|x|fxtwitter|vxtwitter|fixupx)\.com/[^/?#]+/status(?:es)?/(\d{6,})""", RegexOption.IGNORE_CASE)
    private val X_MEDIA = Regex("""video\.twimg\.com/(?:ext_tw_video|amplify_video|tweet_video)/(\d{6,})""", RegexOption.IGNORE_CASE)
    private val TIKTOK = Regex("""tiktok\.com/(?:@[^/]+/video/|v/|embed/(?:v2/)?)(\d{8,})""", RegexOption.IGNORE_CASE)
    private val INSTA = Regex("""instagram\.com/(?:[^/?#]+/)?(?:p|reel|reels|tv)/([A-Za-z0-9_-]{5,})""", RegexOption.IGNORE_CASE)
    private val FB = Regex("""(?:facebook\.com|fb\.watch)/(?:[^?#]*/videos/(?:[^/?#]+/)?|watch/?\?(?:.*&)?v=|reel/|video\.php\?(?:.*&)?v=)(\d{6,})""", RegexOption.IGNORE_CASE)
    private val DM = Regex("""(?:dailymotion\.com/(?:video|embed/video)/|dai\.ly/)([a-z0-9]{5,})""", RegexOption.IGNORE_CASE)
    private val REDDIT = Regex("""reddit\.com/r/[^/]+/comments/([a-z0-9]{4,})""", RegexOption.IGNORE_CASE)
    private val KNOWN = listOf("youtube" to YT, "vimeo" to VIMEO, "x" to X_STATUS, "twimg" to X_MEDIA, "tiktok" to TIKTOK, "instagram" to INSTA,
        "facebook" to FB, "dailymotion" to DM, "reddit" to REDDIT)

    /** Página genérica de UM vídeo: /video/123, /videos/123-slug, /watch/abc1234, /embed/abc1234, /v/abc1234. */
    private val GENERIC_PAGE = Regex("""^/(?:[a-z]{2}(?:-[a-z]{2})?/)?(?:video|videos|watch|embed|v|e|clip|clips|movie|movies|play|player)/([A-Za-z0-9]{3,40})(?:[-_/][^?#]*)?$""", RegexOption.IGNORE_CASE)
    private val GENERIC_Q = Regex("""(?:^|&)(viewkey|video_id|videoid|vid)=([A-Za-z0-9_-]{4,40})(?:&|$)""", RegexOption.IGNORE_CASE)

    /** Sites em que a página é sempre de UM vídeo só (post do X/Instagram/Facebook/Reddit pode ter vários). */
    private val SINGLE = setOf("youtube", "vimeo", "tiktok", "dailymotion")

    /** Id do vídeo de um site conhecido (o mesmo vídeo em qualquer endereço do site). singleOnly: só sites de 1 vídeo por página. */
    fun knownSiteId(u: String, singleOnly: Boolean = false): String? {
        for ((site, re) in KNOWN) if (!singleOnly || site in SINGLE) re.find(u)?.let { return "vid:$site:" + it.groupValues[1].let { id -> if (site == "dailymotion" || site == "reddit") id.lowercase() else id } }
        return null
    }

    /** Domínio do site (último par de rótulos; 3 quando é .com.br/.co.uk etc.). */
    fun siteOf(u: String): String {
        val h = try { (URI(u.trim()).host ?: "").lowercase() } catch (_: Exception) { "" }.removePrefix("www.")
        val p = h.split('.').filter { it.isNotBlank() }
        if (p.size <= 2) return h
        val two = p.takeLast(2)
        return if (two[0].length <= 3 && two[1].length == 2 || two[0] in setOf("com", "net", "org", "gov", "edu", "co")) p.takeLast(3).joinToString(".") else two.joinToString(".")
    }

    /**
     * Id do vídeo para uma URL que é PÁGINA (não arquivo de mídia). Arquivos .mp4/.m3u8 ficam de fora do padrão genérico:
     * pastas com data (/videos/202312/…) dariam o mesmo "id" a vídeos diferentes.
     */
    fun videoId(u: String): String? {
        knownSiteId(u)?.let { return it }
        if (Extract.isVideoUrl(u) || Extract.isHls(u) || Extract.isDash(u) || Extract.isPhotoUrl(u)) return null
        val x = try { URI(u.trim().substringBefore('#').replace(" ", "%20")) } catch (_: Exception) { return null }
        val site = siteOf(u).ifBlank { return null }
        GENERIC_PAGE.find(x.rawPath ?: "")?.let { m ->
            val id = m.groupValues[1]
            // id precisa ter número (ou ser misto e longo): "/video/aula" não é id
            if (id.any(Char::isDigit) && (id.length >= 3) && !(id.length == 4 && id.all(Char::isDigit) && id.startsWith("20"))) return "vid:$site:" + id.lowercase()
        }
        GENERIC_Q.find(x.rawQuery ?: "")?.let { return "vid:$site:" + it.groupValues[2].lowercase() }
        return null
    }

    // ---------------- título + duração ----------------
    private val DUR = Regex("""(?:^|[\s(\[|•·-])(?:(\d{1,2}):)?([0-5]?\d):([0-5]\d)(?=$|[\s)\]|•·-])""")

    /** Duração escrita no card ("12:34", "1:02:03"), em segundos; null se não houver ou se for ambígua (duas diferentes). */
    fun durationFromText(t: String): Int? {
        val all = DUR.findAll(t).map { m ->
            val h = m.groupValues[1].toIntOrNull() ?: 0
            h * 3600 + m.groupValues[2].toInt() * 60 + m.groupValues[3].toInt()
        }.filter { it >= 5 }.distinct().toList()
        return all.singleOrNull()
    }

    private val NON_WORD = Regex("""[^\p{L}\p{N}]+""")
    /** Título bom para identificar: longo, com 2+ palavras, sem a duração e sem ser genérico. */
    fun titleNorm(title: String): String? {
        val t = NameFilter.norm(title.replace(DUR, " ")).replace(NON_WORD, " ").trim()
        if (t.length < 12 || t.split(' ').count { it.length >= 2 } < 2) return null
        if (TitleFix.isJunk(title)) return null
        return t
    }

    /** Chave "td:" (mesmo site + mesmo título + mesma duração em segundos). */
    fun titleDurKey(siteUrl: String, title: String, durSec: Int): String? {
        if (durSec < 5) return null
        val site = siteOf(siteUrl).ifBlank { return null }
        val t = titleNorm(title) ?: return null
        return "td:$site|$t|$durSec"
    }

    /** Chaves para conferir com tolerância de ±1 s. */
    fun titleDurProbe(siteUrl: String, title: String, durSec: Int): List<String> =
        (durSec - 1..durSec + 1).mapNotNull { titleDurKey(siteUrl, title, it) }

    /** Todas as chaves extras de um vídeo (não foto). Página só conta quando é de site conhecido ou é o próprio item. */
    fun keysFor(f: Found): List<String> {
        if (f.kind == Kind.PHOTO) return emptyList()
        val out = LinkedHashSet<String>()
        if (f.url.startsWith("http")) out += "n:" + cleanUrl(f.url)
        videoId(f.url)?.let { out += it }
        if (f.page.isNotBlank() && f.page != f.url) knownSiteId(f.page, singleOnly = true)?.let { out += it }
        val dur = durationFromText(f.extra) ?: durationFromText(f.title)
        if (dur != null) titleDurKey(f.page.ifBlank { f.url }, f.title, dur)?.let { out += it }
        return out.toList()
    }
}
