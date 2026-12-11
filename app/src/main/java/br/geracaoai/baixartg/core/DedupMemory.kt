package br.geracaoai.baixartg.core

/**
 * TUDO o que o app usa para decidir "este vídeo/foto já foi baixado/enviado (repetido)" — e o único jeito de apagar.
 * O botão "Apagar histórico" chama [clearAll]: depois dele os vídeos voltam a aparecer e podem ser baixados de novo.
 *
 *  - [Sent]: memória de já enviado (sent_keys.txt) e de já pedido (queued_keys.txt) — URL, URL limpa, mídia canônica,
 *    nome do arquivo, id do vídeo no site, título+duração, hash do arquivo, chaves de foto;
 *  - [VisualHash]: impressões da imagem dos vídeos enviados;
 *  - [VideoQuality]: duração+tamanho+resolução dos enviados (repetido pelo arquivo);
 *  - [History]: a lista visível do Histórico;
 *  - [Pipeline]: itens enviados/pulados da fila (também contam como "já enviado" ao esconder);
 *  - memória em RAM do navegador (via [Sent.onClear] → BrowserDetect.clearDedupMemory).
 * Antes eram três botões diferentes e nenhum limpava tudo (a duração ficava; e a sincronização automática com o
 * Telegram reimportava tudo ao abrir o app de novo, então os vídeos continuavam escondidos).
 */
object DedupMemory {
    fun clearAll() {
        try { History.clear() } catch (_: Throwable) {}
        try { VisualHash.clear() } catch (_: Throwable) {}
        try { VideoQuality.clear() } catch (_: Throwable) {}
        try { Pipeline.forgetFinished() } catch (_: Throwable) {}
        // não reimportar sozinho das Mensagens Salvas (o botão "Sincronizar" continua lá, se você quiser)
        try { br.geracaoai.baixartg.Prefs.synced = true } catch (_: Throwable) {}
        Sent.clear()   // por último: avisa o navegador (onClear) com tudo já limpo
    }
}
