package br.geracaoai.baixartg.core

import java.io.ByteArrayInputStream
import java.util.zip.InflaterInputStream

/**
 * Lê os "documentos escondidos" (metadados) de uma foto ou vídeo, SEM internet, e diz se aparece alguma
 * pista de qual IA gerou: textos do PNG (Stable Diffusion/A1111, ComfyUI...), XMP (CreatorTool, DigitalSourceType
 * de mídia gerada por IA), etiqueta C2PA (Content Credentials: gerador e ações), campos de software e nomes
 * conhecidos de geradores no próprio arquivo. Só devolve TEXTO; a imagem nunca é mostrada nem enviada.
 */
object MetaRead {
    data class Result(val kind: String, val lines: List<String>, val verdict: List<String>)

    private val GENERATORS = listOf(
        "Stable Diffusion", "stable-diffusion", "SDXL", "ComfyUI", "AUTOMATIC1111", "Fooocus", "InvokeAI", "Forge",
        "FLUX", "Flux.1", "flux1", "Black Forest Labs", "Midjourney", "DALL-E", "DALL·E", "OpenAI", "ChatGPT", "GPT-4o", "gpt-image",
        "Adobe Firefly", "Firefly", "Imagen", "Gemini", "Google AI", "Nano Banana", "Veo", "Sora", "Runway", "Kling", "Hailuo", "MiniMax",
        "Wan2", "Wan 2", "Pika", "Luma", "Dream Machine", "Ideogram", "Leonardo", "NovelAI", "Qwen-Image", "Qwen Image", "HiDream",
        "Seedream", "Seedance", "ByteDance", "Hunyuan", "CogVideo", "LTX-Video", "Recraft", "Krea", "Playground", "Bing Image Creator",
        "Microsoft Designer", "Meta AI", "Imagine with Meta", "Grok", "Aurora", "xAI", "Nightmare", "Local Dream",
    )
    private val AI_SOURCE = Regex("(?i)trainedAlgorithmicMedia|compositeWithTrainedAlgorithmicMedia|algorithmicMedia")

    fun read(bytes: ByteArray, name: String = ""): Result {
        val lines = ArrayList<String>()
        val verdict = LinkedHashSet<String>()
        val kind = when {
            bytes.size > 8 && bytes[0] == 0x89.toByte() && bytes[1] == 'P'.code.toByte() && bytes[2] == 'N'.code.toByte() -> "PNG"
            bytes.size > 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() -> "JPEG"
            bytes.size > 12 && String(bytes, 0, 4, Charsets.ISO_8859_1) == "RIFF" && String(bytes, 8, 4, Charsets.ISO_8859_1) == "WEBP" -> "WEBP"
            bytes.size > 12 && String(bytes, 4, 4, Charsets.ISO_8859_1) == "ftyp" -> {
                val brand = String(bytes, 8, 4, Charsets.ISO_8859_1)
                if (brand.startsWith("avif") || brand.startsWith("heic") || brand.startsWith("mif1")) "HEIF/AVIF" else "MP4/MOV"
            }
            else -> "desconhecido"
        }
        lines += "tipo do arquivo: $kind • ${bytes.size / 1024} KB"

        // 1) PNG: blocos de texto (tEXt / zTXt / iTXt) e C2PA (caBX)
        if (kind == "PNG") for ((key, value) in pngTexts(bytes)) {
            lines += "PNG texto \"$key\": ${clip(value, 1500)}"
            when (key.lowercase()) {
                "parameters" -> {
                    verdict += "Stable Diffusion (AUTOMATIC1111/Forge): o arquivo traz o pedido e as configurações"
                    Regex("Model: ([^,\\n]+)").find(value)?.let { verdict += "modelo: ${it.groupValues[1].trim()}" }
                    Regex("Model hash: ([0-9a-fA-F]+)").find(value)?.let { lines += "  hash do modelo: ${it.groupValues[1]}" }
                }
                "prompt", "workflow" -> {
                    verdict += "ComfyUI: o arquivo traz o fluxo usado"
                    Regex("\"(?:ckpt_name|unet_name|model_name|clip_name\\d?|vae_name|lora_name)\"\\s*:\\s*\"([^\"]+)\"").findAll(value)
                        .map { it.groupValues[1] }.distinct().take(12).forEach { verdict += "arquivo de modelo no fluxo: $it" }
                }
                "software", "generator", "source", "creator", "author", "comment", "description", "title" ->
                    nameHits(value).forEach { verdict += "$it (campo \"$key\")" }
            }
        }

        // 2) XMP (qualquer formato): CreatorTool, DigitalSourceType, histórico de software
        xmp(bytes)?.let { x ->
            val tool = Regex("(?:xmp:CreatorTool|CreatorTool)\\s*[=>]\\s*\"?([^\"<]{2,120})").find(x)?.groupValues?.get(1)?.trim()
            val src = Regex("DigitalSourceType\\s*[=>]\\s*\"?([^\"<\\s]{4,200})").find(x)?.groupValues?.get(1)
            val agents = Regex("softwareAgent\\s*[=>]\\s*\"?([^\"<]{2,120})").findAll(x).map { it.groupValues[1].trim() }.distinct().take(6).toList()
            lines += "XMP: ${x.length} caracteres" + (tool?.let { " • CreatorTool: $it" } ?: "") + (src?.let { " • DigitalSourceType: ${it.substringAfterLast('/')}" } ?: "")
            if (agents.isNotEmpty()) lines += "XMP softwareAgent: ${agents.joinToString(" | ")}"
            if (src != null && AI_SOURCE.containsMatchIn(src)) verdict += "XMP marca como mídia GERADA POR IA (${src.substringAfterLast('/')})"
            (listOfNotNull(tool) + agents).forEach { s -> nameHits(s).forEach { verdict += "$it (XMP)" } }
        }

        // 3) C2PA / Content Credentials: textos legíveis do manifesto (gerador, ações)
        c2pa(bytes)?.let { strs ->
            lines += "C2PA (Content Credentials): encontrado"
            val gen = strs.filter { Regex("(?i)generator|softwareAgent|claim_generator").containsMatchIn(it) || nameHits(it).isNotEmpty() }
            strs.filter { it.length in 4..120 }.take(60).let { if (it.isNotEmpty()) lines += "C2PA textos: ${it.joinToString(" | ")}" }
            if (strs.any { AI_SOURCE.containsMatchIn(it) }) verdict += "C2PA marca como mídia GERADA POR IA"
            // quem assinou a etiqueta: o texto que vem logo depois de claim_generator / name do softwareAgent
            strs.withIndex().filter { (_, v) -> v.contains("claim_generator", true) || v.equals("softwareAgent", true) }
                .mapNotNull { (i, _) -> strs.getOrNull(i + 1)?.takeIf { it.length in 3..120 && !it.contains("c2pa.", true) } }
                .distinct().take(3).forEach { verdict += "etiqueta C2PA assinada por: $it" }
            (gen + strs).flatMap { nameHits(it) }.distinct().forEach { verdict += "$it (etiqueta C2PA)" }
        }

        // 4) EXIF / campos de vídeo: textos legíveis com nome de software
        val exifish = printable(bytes, 0, minOf(bytes.size, 256 * 1024), 6) + printable(bytes, maxOf(0, bytes.size - 256 * 1024), bytes.size, 6)
        val sw = exifish.filter { Regex("(?i)software|encoder|creator|generat|made with|created by|powered by").containsMatchIn(it) }.distinct().take(10)
        if (sw.isNotEmpty()) lines += "outros campos de software: ${sw.joinToString(" | ") { clip(it, 160) }}"

        // 5) Nomes de geradores conhecidos em qualquer parte do começo/fim do arquivo
        val hits = exifish.flatMap { nameHits(it) }.distinct()
        if (hits.isNotEmpty()) {
            lines += "nomes de geradores achados no arquivo: ${hits.joinToString(", ")}"
            if (verdict.none { v -> hits.any { v.startsWith(it) } }) hits.forEach { verdict += "$it (nome achado dentro do arquivo; confirme)" }
        }

        if (verdict.isEmpty()) verdict += "nenhuma pista de IA no arquivo (o site pode ter apagado os metadados, ou ele foi convertido/compactado)"
        return Result(kind, lines, verdict.toList())
    }

    fun report(r: Result, name: String = ""): String = buildString {
        appendLine("=== METADADOS DO ARQUIVO (lidos no celular, sem internet) ===")
        r.lines.forEach { appendLine(it) }
        appendLine()
        appendLine("PISTAS DE QUAL IA GEROU:")
        r.verdict.forEach { appendLine("- $it") }
    }.trimEnd()

    // ---------- PNG ----------
    fun pngTexts(b: ByteArray): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        var p = 8
        while (p + 8 <= b.size) {
            val len = ((b[p].toInt() and 0xFF) shl 24) or ((b[p + 1].toInt() and 0xFF) shl 16) or ((b[p + 2].toInt() and 0xFF) shl 8) or (b[p + 3].toInt() and 0xFF)
            if (len < 0 || p + 12 + len > b.size) break
            val type = String(b, p + 4, 4, Charsets.ISO_8859_1)
            val d = p + 8
            try {
                when (type) {
                    "tEXt" -> { val z = idx0(b, d, d + len); if (z > d) out += String(b, d, z - d, Charsets.ISO_8859_1) to String(b, z + 1, d + len - z - 1, Charsets.ISO_8859_1) }
                    "zTXt" -> { val z = idx0(b, d, d + len); if (z > d) out += String(b, d, z - d, Charsets.ISO_8859_1) to inflate(b, z + 2, d + len) }
                    "iTXt" -> {
                        val z = idx0(b, d, d + len); if (z > d) {
                            val key = String(b, d, z - d, Charsets.ISO_8859_1)
                            val comp = b[z + 1].toInt() != 0
                            var q = idx0(b, z + 3, d + len); q = idx0(b, q + 1, d + len)
                            val text = if (comp) inflate(b, q + 1, d + len) else String(b, q + 1, d + len - q - 1, Charsets.UTF_8)
                            out += key to text
                        }
                    }
                }
            } catch (_: Exception) {}
            if (type == "IEND") break
            p += 12 + len
        }
        return out
    }

    private fun idx0(b: ByteArray, from: Int, to: Int): Int { for (i in from until minOf(to, b.size)) if (b[i].toInt() == 0) return i; return -1 }
    private fun inflate(b: ByteArray, from: Int, to: Int): String =
        InflaterInputStream(ByteArrayInputStream(b, from, to - from)).use { String(it.readBytes(), Charsets.UTF_8) }

    // ---------- XMP ----------
    fun xmp(b: ByteArray): String? {
        val s = String(b, Charsets.ISO_8859_1)
        val i = s.indexOf("<x:xmpmeta").takeIf { it >= 0 } ?: s.indexOf("<rdf:RDF").takeIf { it >= 0 } ?: return null
        val j = s.indexOf("</x:xmpmeta>", i).let { if (it < 0) s.indexOf("</rdf:RDF>", i) else it }
        if (j < 0) return null
        return String(b, i, minOf(j + 12, b.size) - i, Charsets.UTF_8)
    }

    // ---------- C2PA ----------
    fun c2pa(b: ByteArray): List<String>? {
        val s = String(b, Charsets.ISO_8859_1)
        val i = listOf(s.indexOf("c2pa"), s.indexOf("jumb"), s.indexOf("caBX")).filter { it >= 0 }.minOrNull() ?: return null
        if (!s.contains("c2pa")) return null
        val end = minOf(b.size, i + 400_000)
        return printable(b, i, end, 4).distinct()
    }

    // ---------- util ----------
    fun printable(b: ByteArray, from: Int, to: Int, min: Int): List<String> {
        val out = ArrayList<String>(); val sb = StringBuilder()
        for (k in from until to) {
            val c = b[k].toInt() and 0xFF
            if (c in 32..126) sb.append(c.toChar()) else { if (sb.length >= min) out += sb.toString(); sb.setLength(0) }
            if (out.size > 20000) break
        }
        if (sb.length >= min) out += sb.toString()
        return out
    }

    fun nameHits(s: String): List<String> {
        val hits = GENERATORS.filter { g ->
            val i = s.indexOf(g, ignoreCase = true)
            // nomes curtos (Veo, Sora, Grok, Luma, Krea, Pika...) só como palavra inteira
            i >= 0 && (g.length > 5 || Regex("(?i)(^|[^a-z])" + Regex.escape(g) + "([^a-z]|$)").containsMatchIn(s))
        }
        // "Firefly" some quando "Adobe Firefly" já foi achado
        return hits.filter { h -> hits.none { o -> o != h && o.contains(h, ignoreCase = true) } }
    }

    private fun clip(s: String, n: Int) = s.replace(Regex("\\s+"), " ").let { if (it.length > n) it.take(n) + "…" else it }
}
