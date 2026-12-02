package br.geracaoai.baixartg.core

import okhttp3.Request
import org.json.JSONObject
import kotlin.math.PI

/**
 * Vídeos do X/Twitter SEM login: usa o endpoint público de incorporação do próprio X (o mesmo que mostra um post
 * dentro de outros sites — e o que sites como o ssstwitter usam). Funciona com posts públicos; posts protegidos ou
 * marcados como sensíveis podem não vir (aí o app segue o caminho normal).
 */
object Twitter {
    private val STATUS = Regex("""https?://(?:www\.|mobile\.)?(?:x|twitter|fxtwitter|vxtwitter|fixupx)\.com/[^/]+/status(?:es)?/(\d+)""", RegexOption.IGNORE_CASE)

    fun idDe(url: String): String? = STATUS.find(url)?.groupValues?.get(1)
    fun ehPost(url: String) = idDe(url) != null

    /** O "token" que o próprio widget de incorporação calcula: ((id / 1e15) * PI).toString(36) sem zeros e ponto. */
    internal fun token(id: String): String = jsBase36((id.toDouble() / 1e15) * PI).replace(Regex("(0+|\\.)"), "")

    /** Number.prototype.toString(36) do JavaScript (mesmo algoritmo do V8: para quando o número já fica identificado). */
    internal fun jsBase36(value: Double): String {
        val dig = "0123456789abcdefghijklmnopqrstuvwxyz"
        var integer = kotlin.math.floor(value); var fraction = value - integer
        var delta = 0.5 * (Math.nextUp(value) - value)
        delta = maxOf(Math.nextUp(0.0), delta)
        val frac = StringBuilder()
        if (fraction >= delta) {
            while (true) {
                fraction *= 36; delta *= 36
                val d = kotlin.math.floor(fraction).toInt()
                frac.append(dig[d]); fraction -= d
                if (fraction > 0.5 || (fraction == 0.5 && (d and 1) == 1)) {
                    if (fraction + delta > 1) {
                        // arredonda para cima, propagando o "vai um"
                        var i = frac.length - 1
                        while (true) {
                            if (i < 0) { integer += 1; break }
                            val c = dig.indexOf(frac[i]) + 1
                            if (c < 36) { frac.setCharAt(i, dig[c]); break }
                            frac.setLength(i); i--
                        }
                        break
                    }
                }
                if (fraction < delta) break
            }
        }
        val ip = java.math.BigDecimal(integer).toBigInteger().toString(36)
        return if (frac.isEmpty()) ip else "$ip.$frac"
    }

    /** Por onde veio (ou por que não veio) — vai para o diagnóstico. */
    @Volatile var ultimoMotivo: String = ""

    /**
     * Vídeos do post (maior qualidade de cada um), tentando 3 fontes públicas em ordem:
     *  1) incorporação oficial do X (cdn.syndication.twimg.com) — não entrega post marcado como sensível;
     *  2) api.fxtwitter.com (FxTwitter, o mesmo tipo de serviço que o ssstwitter usa) — entrega post sensível;
     *  3) api.vxtwitter.com (vxTwitter), reserva.
     * Vazio = nenhuma entregou (post privado/apagado).
     */
    fun videos(url: String): List<Found> {
        val id = idDe(url) ?: return emptyList()
        val motivos = ArrayList<String>()
        for ((nome, fonte) in listOf<Pair<String, (String) -> List<Found>>>("incorporação do X" to ::viaIncorporacao, "FxTwitter" to ::viaFx, "vxTwitter" to ::viaVx)) {
            val r = try { fonte(id) } catch (e: Exception) { motivos += "$nome: ${e.message ?: e.javaClass.simpleName}"; continue }
            if (r.isNotEmpty()) { ultimoMotivo = "X: vídeo via $nome"; return r }
            motivos += "$nome: sem vídeo"
        }
        ultimoMotivo = "X: nenhuma fonte entregou (" + motivos.joinToString("; ") + ")"
        return emptyList()
    }

    private fun json(api: String): JSONObject? = Net.http.newCall(Request.Builder().url(api).header("Accept", "application/json").build()).execute().use { r ->
        if (!r.isSuccessful) throw java.io.IOException("HTTP ${r.code}")
        runCatching { JSONObject(r.body?.string() ?: "") }.getOrNull()
    }

    private fun titulo(nome: String, texto: String, id: String) =
        listOf(if (nome.isNotBlank()) "@$nome" else "", texto.replace(Regex("""https?://t\.co/\S+"""), "").trim().take(120)).filter { it.isNotBlank() }.joinToString(" — ").ifBlank { "Vídeo do X $id" }

    private fun achado(u: String, id: String, t: String, n: Int, de: Int, texto: String): Found {
        val h = Regex("""/(\d+)x(\d+)/""").find(u)?.groupValues?.let { minOf(it[1].toInt(), it[2].toInt()).takeIf { x -> x > 0 } } ?: 0
        return Found(u, "https://x.com/i/status/$id", if (de > 1) "$t ($n)" else t, Kind.DIRECT, ref = "https://x.com/", extra = texto, quality = h)
    }

    private fun viaIncorporacao(id: String): List<Found> {
        val j = json("https://cdn.syndication.twimg.com/tweet-result?id=$id&lang=pt&token=${token(id)}") ?: return emptyList()
        val out = ArrayList<Found>()
        fun ler(t: JSONObject) {
            val texto = t.optString("text")
            val tt = titulo(t.optJSONObject("user")?.optString("screen_name").orEmpty(), texto, id)
            val mds = t.optJSONArray("mediaDetails") ?: return
            val urls = ArrayList<String>()
            for (i in 0 until mds.length()) {
                val m = mds.optJSONObject(i) ?: continue
                if (m.optString("type") !in setOf("video", "animated_gif")) continue
                val vs = m.optJSONObject("video_info")?.optJSONArray("variants") ?: continue
                var melhor: String? = null; var br = -1
                for (k in 0 until vs.length()) { val v = vs.optJSONObject(k) ?: continue; if (!v.optString("content_type").contains("mp4")) continue; val b = v.optInt("bitrate", 0); if (b > br) { br = b; melhor = v.optString("url") } }
                melhor?.takeIf { it.startsWith("http") }?.let { urls += it }
            }
            urls.forEachIndexed { i, u -> out += achado(u, id, tt, i + 1, urls.size, texto) }
        }
        ler(j)
        if (out.isEmpty()) j.optJSONObject("quoted_tweet")?.let { ler(it) }
        return out
    }

    private fun viaFx(id: String): List<Found> {
        val t = json("https://api.fxtwitter.com/status/$id")?.optJSONObject("tweet") ?: return emptyList()
        val texto = t.optString("text")
        val tt = titulo(t.optJSONObject("author")?.optString("screen_name").orEmpty(), texto, id)
        val vids = t.optJSONObject("media")?.optJSONArray("videos") ?: return emptyList()
        val urls = ArrayList<String>()
        for (i in 0 until vids.length()) {
            val v = vids.optJSONObject(i) ?: continue
            var melhor = v.optString("url"); var br = -1
            v.optJSONArray("variants")?.let { vs -> for (k in 0 until vs.length()) { val x = vs.optJSONObject(k) ?: continue; if (!x.optString("content_type").contains("mp4")) continue; val b = x.optInt("bitrate", 0); if (b > br) { br = b; melhor = x.optString("url") } } }
            if (melhor.startsWith("http")) urls += melhor
        }
        return urls.mapIndexed { i, u -> achado(u, id, tt, i + 1, urls.size, texto) }
    }

    private fun viaVx(id: String): List<Found> {
        val j = json("https://api.vxtwitter.com/Twitter/status/$id") ?: return emptyList()
        val texto = j.optString("text")
        val tt = titulo(j.optString("user_screen_name"), texto, id)
        val urls = ArrayList<String>()
        j.optJSONArray("media_extended")?.let { m -> for (i in 0 until m.length()) { val x = m.optJSONObject(i) ?: continue; if (x.optString("type") in setOf("video", "gif")) x.optString("url").takeIf { it.startsWith("http") }?.let { urls += it } } }
        if (urls.isEmpty()) j.optJSONArray("mediaURLs")?.let { m -> for (i in 0 until m.length()) m.optString(i).takeIf { it.contains(".mp4") }?.let { urls += it } }
        return urls.mapIndexed { i, u -> achado(u, id, tt, i + 1, urls.size, texto) }
    }
}
