package br.geracaoai.baixartg.core

import java.net.URI
import java.net.URLDecoder

// expressões fixas compiladas uma vez (antes: recompiladas a cada chamada)
private val RX_MEDIAIDENTITY_1 = Regex("""\.(mp4|webm|m3u8|mpd|mov|m4v|mkv|ts)$""", RegexOption.IGNORE_CASE)
private val RX_MEDIAIDENTITY_2 = Regex("[-_.]{2,}")


/**
 * Agrupa URLs do mesmo vídeo (qualidades, tokens de CDN, o mesmo vídeo em duas páginas)
 * e escolhe a maior qualidade.
 */
object MediaIdentity {
    private val HEIGHT = Regex(
        """(?:^|[/_.=-])((?:2160|1440|1080|720|480|360|240|144))p?(?:$|[/_.=-])""",
        RegexOption.IGNORE_CASE,
    )
    private val NAMED = mapOf(
        "2160" to 2160, "1440" to 1440, "1080" to 1080, "720" to 720, "480" to 480,
        "360" to 360, "240" to 240, "144" to 144,
        "4k" to 2160, "uhd" to 2160, "2160p" to 2160,
        "2k" to 1440, "qhd" to 1440,
        "fhd" to 1080, "fullhd" to 1080,
        "hd" to 720, "sd" to 480,
        "high" to 720, "hq" to 720,
        "low" to 360, "lq" to 360,
    )
    private val NAMED_RE = Regex(
        """(?:^|[/_.=-])(4k|uhd|2160p?|1440p?|2k|qhd|1080p?|fhd|fullhd|720p?|hd|480p?|sd|360p?|240p?|144p?|high|hq|low|lq|orig(?:inal)?|best|worst|_q\d+)(?:$|[/_.=-])""",
        RegexOption.IGNORE_CASE,
    )
    private val BITRATE = Regex("""(?:^|[/_.=-])(\d{3,5})k(?:bps)?(?:$|[/_.=-])""", RegexOption.IGNORE_CASE)
    private val QUALITY_STRIP = Regex(
        """[-_./]?(?:2160|1440|1080|720|480|360|240|144)p?|[-_./]?(?:4k|uhd|2k|qhd|fhd|fullhd|\bhd\b|\bsd\b|high|hq|low|lq|original|orig|best|worst|_q\d+)""",
        RegexOption.IGNORE_CASE,
    )
    private val SKIP_QUERY = setOf(
        "signature", "sig", "expires", "expiry", "expire", "token", "hmac", "hash", "auth",
        "policy", "key-pair-id", "key_pair_id", "awsaccesskeyid", "x-amz-signature", "x-amz-security-token",
        "x-amz-credential", "x-amz-date", "x-amz-expires", "x-amz-signedheaders", "awsaccesskeyid",
        "st", "e", "start", "end", "t", "s", "uid", "session", "jwt", "access_key", "key",
        "utm_source", "utm_medium", "utm_campaign", "fbclid", "gclid",
    )
    private val ID_QUERY = setOf(
        "id", "vid", "video", "video_id", "videoid", "v", "docid", "file", "file_id", "fileid",
        "media", "media_id", "mediaid", "mid", "pid", "cid", "clip", "clip_id", "item", "item_id",
        "post", "post_id", "slug", "code", "asset", "asset_id", "episode", "ep",
    )
    private val DIR_QUALITY = Regex(
        """/(?:\d{3,4}p\d{0,2}|[1-8]k|uhd|fhd|qhd|hd|sd|ld|hq|lq|low|mid|med|high|mobile|source|original|orig|\d{3,5}k(?:bps)?)$""",
        RegexOption.IGNORE_CASE,
    )
    private val WEAK_STEMS = setOf(
        "master", "playlist", "index", "manifest", "video", "source", "file", "media",
        "stream", "movie", "clip", "default", "output", "download", "play", "player",
        "watch", "embed", "view", "get", "serve", "load", "fetch", "hls", "dash",
        "proxy", "cdn", "chunklist", "prog_index", "index-v1-a1",
    )
    private val MASTER_NAME = Regex("""(?:^|/)(?:master|playlist|index|manifest|video)(?:_all)?\.m3u8(?:$|\?)""", RegexOption.IGNORE_CASE)

    fun qualityOf(url: String, extra: String = ""): Int {
        val blob = "$extra $url"
        HEIGHT.findAll(blob).mapNotNull { it.groupValues[1].toIntOrNull() }.maxOrNull()?.let { if (it in 144..2160) return it }
        NAMED_RE.findAll(blob).mapNotNull { NAMED[it.groupValues[1].lowercase()] }.maxOrNull()?.let { return it }
        return 0
    }

    fun qualityLabel(q: Int): String = when {
        q <= 0 -> ""
        q >= 2160 -> "2160p"
        else -> "${q}p"
    }

    fun isLikelyMaster(url: String): Boolean {
        if (!Extract.isHls(url) && !Extract.isDash(url)) return false
        return qualityOf(url) == 0 && (MASTER_NAME.containsMatchIn(url) || Extract.isDash(url))
    }

    /** Pontuação: master HLS/DASH na frente; depois altura; bitrate no path; tipo (HLS/DASH > mp4). */
    fun score(f: Found, length: Long = -1): Long {
        var s = 0L
        if (isLikelyMaster(f.url) || (f.kind == Kind.HLS && qualityOf(f.url) == 0) || (f.kind == Kind.SERVER && Extract.isDash(f.url))) s += 3_000_000_000L
        val q = if (f.quality > 0) f.quality else qualityOf(f.url, f.extra + " " + f.title)
        s += q * 1_000_000L
        BITRATE.find(f.url)?.groupValues?.get(1)?.toLongOrNull()?.let { s += it }
        if (length > 0) s += (length / 1024).coerceAtMost(500_000)
        when (f.kind) {
            Kind.HLS, Kind.SERVER -> s += 1_000
            // mesma qualidade em MP4 e WebM/OGG: fica o MP4 (toca em qualquer lugar e no Telegram)
            Kind.DIRECT -> s += if (f.url.substringBefore('#').substringBefore('?').trimEnd('/').endsWith(".mp4", true)) 150 else 100
            else -> {}
        }
        return s
    }

    fun isBetter(a: Found, b: Found, sizeA: Long = -1, sizeB: Long = -1): Boolean = score(a, sizeA) > score(b, sizeB)

    fun withQuality(f: Found): Found {
        val q = f.quality.takeIf { it > 0 } ?: qualityOf(f.url, f.extra + " " + f.title)
        return if (q != f.quality) f.copy(quality = q) else f
    }

    fun canonicalPage(url: String): String = Sent.norm(url)

    fun canonicalMedia(url: String): String {
        val base = stripQueryNoParams(url)
        val stripped = stripQuality(base)
        // volta ao comportamento da v1.9.7; só preserva query identificadora (id, vid, etc.) se o arquivo for genérico
        val iq = mediaIdQuery(url)
        return if (iq.isNotEmpty()) stripped + iq else stripped
    }

    fun fileStem(url: String): String {
        val path = try {
            val raw = URI(url.trim().substringBefore('#')).rawPath ?: url
            try { URLDecoder.decode(raw, "UTF-8") } catch (_: Exception) { raw }
        } catch (_: Exception) { url.substringBefore('?').substringBefore('#') }
        // "…/12345_720p.mp4/" (KVS e outros terminam com barra): o nome é o último pedaço não vazio
        val file = path.trimEnd('/').substringAfterLast('/').substringBefore('?')
        val noExt = file.replace(RX_MEDIAIDENTITY_1, "")
        return stripQuality(noExt).trim('-', '_', '.').lowercase()
    }

    fun usefulStem(stem: String): Boolean = stem.length >= 3 && stem !in WEAK_STEMS

    private val MEDIA_FILE = Regex("""\.(?:mp4|webm|m3u8|mpd|mov|m4v|mkv|ts|flv|avi|3gp|ogv|ogg)$""", RegexOption.IGNORE_CASE)
    /**
     * O nome do arquivo identifica o vídeo? Só quando é um ARQUIVO de mídia (…/aula-3.mp4) com nome próprio; aí a query
     * é assinatura/validade. Script (get_video.php, watch.php, view_video.php, /play) ou nome genérico (video.mp4): quem
     * diz qual é o vídeo é a query (id=, viewkey=, key=…). Antes "get_video.php?id=1" e "?id=2" viravam o mesmo vídeo.
     */
    fun fileIdentifies(url: String): Boolean {
        val path = try { URI(url.trim().substringBefore('#').replace(" ", "%20")).rawPath ?: "" } catch (_: Exception) { url.substringBefore('?') }
        val file = path.trimEnd('/').substringAfterLast('/')
        return MEDIA_FILE.containsMatchIn(file) && usefulStem(fileStem(url))
    }

    private val ID_SEG = Regex("""^(?=[A-Za-z0-9_-]*\d)[A-Za-z0-9_-]{6,64}$""")
    private val DIR_ID = Regex("""^(?=[A-Za-z0-9_-]*\d)[A-Za-z0-9_-]{3,64}$""")
    private val GENERIC_MANIFEST = Regex("""(?i)^(?:index|master|playlist|manifest|video|stream|chunklist|prog_index|main)(?:_[a-z0-9]+)?\.(?:m3u8|mpd)$""")
    private val QUALITY_SEG = Regex("""(?i)^(?:\d{3,4}p\d{0,2}|[1-8]k|\d{3,5}k(?:bps)?|\d{3,4}x\d{3,4}|hd|sd|fhd|uhd|low|high|mobile|source|original)$""")
    private fun segments(url: String): List<String> {
        val raw = try { URI(url.trim().substringBefore('#').replace(" ", "%20")).rawPath ?: "" } catch (_: Exception) { url.substringBefore('?') }
        return raw.split('/').filter { it.isNotBlank() }
    }
    /** Último pedaço sem extensão com cara de id (/stream/abcdef123456, /files/abcd1234efgh, /media/8f3a2b1c9d77). */
    fun noExtIdPath(url: String): Boolean {
        val last = segments(url).lastOrNull() ?: return false
        return '.' !in last && ID_SEG.matches(last) && !QUALITY_SEG.matches(last)
    }
    /** Lista HLS/DASH de nome genérico dentro de uma pasta com id (…/abc123/index.m3u8, …/v/9981/master.m3u8). */
    private fun manifestInIdDir(url: String): Boolean {
        val seg = segments(url)
        if (seg.isEmpty() || !GENERIC_MANIFEST.matches(seg.last())) return false
        return seg.dropLast(1).asReversed().filterNot { QUALITY_SEG.matches(it) }.take(2).any { DIR_ID.matches(it) && !(it.length == 4 && it.startsWith("20") && it.all(Char::isDigit)) }
    }
    /**
     * O CAMINHO já diz qual é o vídeo: arquivo com nome próprio, pasta com id antes de index/master.m3u8, ou último pedaço
     * com cara de id. Aí a query (fora parâmetro de id) é sessão/assinatura e não entra na identidade.
     */
    fun pathIdentifies(url: String): Boolean = fileIdentifies(url) || noExtIdPath(url) || manifestInIdDir(url)

    fun mediaDir(url: String): String {
        var d = stripQueryNoParams(url).substringBeforeLast('/')
        while (DIR_QUALITY.containsMatchIn(d)) {
            val next = DIR_QUALITY.replace(d, "")
            if (next.isBlank() || '/' !in next) break
            d = next
        }
        return d
    }

    /** Parâmetros que identificam o vídeo ("?a=1&b=2" ou ""), pela regra de [DupKeys.keptQuery]. */
    fun mediaIdQuery(url: String): String {
        val q = url.substringBefore('#').substringAfter('?', "")
        if (q.isBlank()) return ""
        val k = DupKeys.keptQuery(q, pathIdentifies(url)).lowercase()
        return if (k.isEmpty()) "" else "?$k"
    }

    fun keys(f: Found): List<String> {
        val out = LinkedHashSet<String>()
        val pq = if (f.kind == Kind.PHOTO) PageKey.idQuery(f.url) else mediaIdQuery(f.url)
        val media = if (f.kind == Kind.PHOTO) {
            val base = stripQuery(f.url)
            val stripped = stripQuality(base)
            if (pq.isNotEmpty() && '?' !in stripped) stripped + pq else stripped
        } else canonicalMedia(f.url)
        if (media.isNotBlank()) out += if ('?' in media) "m:$media" else "m:$media$pq"
        val page = canonicalPage(f.page)
        val rawStem = fileStem(f.url)
        val byFile = fileIdentifies(f.url) || noExtIdPath(f.url)
        if (page.isNotBlank() && byFile) out += "ps:$page|$rawStem"
        if (byFile && rawStem.length >= 8) out += "s:$rawStem"
        if ((Extract.isHls(f.url) || Extract.isDash(f.url)) && !usefulStem(rawStem)) {
            val dir = mediaDir(f.url)
            if (dir.length >= 8 && '/' in dir) {
                if (pq.isEmpty()) out += "d:$dir"
                else out += "hd:$dir$pq"
            }
        }
        return out.toList()
    }

    fun same(a: Found, b: Found): Boolean {
        if (a.kind == Kind.PHOTO || b.kind == Kind.PHOTO) return canonicalMedia(a.url) == canonicalMedia(b.url) && a.url.isNotBlank()
        val ka = keys(a).toSet()
        return ka.isNotEmpty() && keys(b).any { it in ka }
    }

    fun collapse(list: List<Found>, sizes: Map<String, Long> = emptyMap()): List<Found> {
        val groups = ArrayList<ArrayList<Found>>()
        for (f0 in list) {
            val f = withQuality(f0)
            val g = groups.firstOrNull { slot -> slot.any { same(it, f) } }
            if (g != null) g += f else groups += arrayListOf(f)
        }
        return groups.map { slot ->
            slot.maxWithOrNull { a, b ->
                score(a, sizes[a.url] ?: -1).compareTo(score(b, sizes[b.url] ?: -1))
            }!!
        }
    }

    /** KVS: /get_file/<n>/<hash da sessão>/… — o hash muda a cada visita; o resto do caminho é o vídeo. */
    private val KVS_HASH = Regex("""(?i)/get_file/\d+/[0-9a-f]{32}/""")
    private fun stripQueryNoParams(url: String): String = KVS_HASH.replace(stripQueryNoParams0(url), "/get_file/")
    private fun stripQueryNoParams0(url: String): String = try {
        val x = URI(url.trim().substringBefore('#').replace(" ", "%20"))
        // servidor do googlevideo (rr3---sn-….googlevideo.com) muda a cada visita; o vídeo é o id= da query
        val host = (x.host ?: "").lowercase().removePrefix("www.").removePrefix("m.").let { if (it.endsWith(".googlevideo.com")) "googlevideo.com" else it }
        val path = (try { URLDecoder.decode(x.rawPath ?: "", "UTF-8") } catch (_: Exception) { x.rawPath ?: "" }).trimEnd('/')
        host + path.lowercase()
    } catch (_: Exception) {
        Sent.norm(url)
    }

    private fun stripQuery(url: String): String = try {
        val x = URI(url.trim().substringBefore('#').replace(" ", "%20"))
        val host = (x.host ?: "").lowercase().removePrefix("www.").removePrefix("m.")
        val path = (try { URLDecoder.decode(x.rawPath ?: "", "UTF-8") } catch (_: Exception) { x.rawPath ?: "" }).trimEnd('/')
        val kept = (x.query ?: "").split('&').mapNotNull {
            val i = it.indexOf('=')
            val n = (if (i < 0) it else it.substring(0, i)).lowercase()
            if (n.isBlank() || n in SKIP_QUERY) null else it
        }
        val q = if (kept.isEmpty()) "" else "?" + kept.joinToString("&")
        host + path.lowercase() + q
    } catch (_: Exception) {
        Sent.norm(url)
    }

    private fun stripQuality(s: String): String {
        var t = s
        t = HEIGHT.replace(t, "-")
        t = NAMED_RE.replace(t, "-")
        t = t.replace(RX_MEDIAIDENTITY_2, "-").trim('-', '_', '.')
        return t
    }
}
