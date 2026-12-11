package br.geracaoai.baixartg.core

/**
 * Memórias "já fiz isto nesta página" do navegador, com as regras de limpeza num lugar só (e com teste):
 * - [boosts]: busca de qualidade maior de um vídeo (1 por vídeo, ZERADA a cada página nova e ao apagar o histórico;
 *   antes nunca era limpa e o vídeo de qualidade baixa aparecia uma vez só por sessão do app);
 * - [frames]: iframes/embeds lidos; só conta como lido depois de buscar COM sucesso (o que falhou é relido).
 */
class PageMemory {
    private val boostSet = java.util.Collections.synchronizedSet(HashSet<String>())
    private val framesDone = java.util.Collections.synchronizedSet(HashSet<String>())
    private val framesBusy = java.util.Collections.synchronizedSet(HashSet<String>())

    /** true = primeira vez (pode buscar a versão maior). */
    fun boostOnce(key: String): Boolean = boostSet.add(key)
    fun markBoosted(key: String) { boostSet.add(key) }

    /** true = este iframe deve ser buscado agora (não foi lido com sucesso e não está sendo buscado). */
    fun frameStart(key: String): Boolean = key !in framesDone && framesBusy.add(key)
    /** Fim da busca do iframe: ok=false deixa para reler na próxima leitura da página. */
    fun frameDone(key: String, ok: Boolean) { framesBusy.remove(key); if (ok) framesDone.add(key) }

    /** Página nova: zera as buscas de qualidade (os iframes já lidos são por página e ficam). */
    fun newPage() { boostSet.clear() }
    /** Apagar histórico / reset: zera tudo. */
    fun clear() { boostSet.clear(); framesDone.clear(); framesBusy.clear() }
}
