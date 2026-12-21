package br.geracaoai.baixartg.ui

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.automirrored.rounded.Logout
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import br.geracaoai.baixartg.core.*
import br.geracaoai.baixartg.web.WebCookies
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import kotlinx.coroutines.withContext

private val collectScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Default)

/** Leva um link do Navegador para Filtrar ou Varrer tudo (a busca só começa quando o usuário tocar no botão). */
object Handoff { val page = mutableStateOf<String?>(null); val site = mutableStateOf<String?>(null) }

// ---------------- Navegador ----------------

/**
 * WebView único do Navegador, vivo no nível do app (fora da recomposição).
 * Trocar de aba só esconde; não destroi, não recarrega, preserva página, scroll, login e histórico de voltar.
 */
/** Play automático no navegador visível (botão Procurar): só players, nunca links; sem som. */
object TapPlay {
    const val JS = """(function(){try{
  var n=0;
  function q(s){try{return document.querySelectorAll(s)}catch(e){return []}}
  q('video').forEach(function(v){try{v.muted=true;v.playsInline=true;var p=v.play();if(p&&p.catch)p.catch(function(){});n++}catch(e){}});
  var sels=['.vjs-big-play-button','.jw-display-icon-display','.jw-icon-display','.plyr__control--overlaid','.ytp-large-play-button',
    '.mejs__overlay-play','.fp-play','.vp-preview','[data-plyr=play]','.shaka-play-button','.bmpui-ui-hugeplaybacktogglebutton',
    '.media-control-button[data-play]','.vds-play-button','media-play-button','[aria-label="Play"]','[aria-label="Reproduzir"]',
    '[aria-label*="Play" i]','[aria-label*="Reproduzir" i]','[title="Play"]','[title="Reproduzir"]',
    'button[class*="play-" i]','button[class*="-play" i]','button[class*="_play" i]','button[class*="playbutton" i]','[role=button][class*="play-" i]','[role=button][class*="-play" i]'];
  sels.forEach(function(s){q(s).forEach(function(el){try{
    if(el.closest&&el.closest('a[href]'))return;
    var r=el.getBoundingClientRect(); if(r.width<8||r.height<8)return;
    if(/pause|pausar/i.test((el.getAttribute('aria-label')||'')+' '+(el.className||'')))return;
    el.click(); n++;
  }catch(e){}})});
  return n;
}catch(e){return -1}})()"""
}

/**
 * Câmera e envio de arquivo no Navegador: verificações de idade/identidade que VOCÊ faz (selfie, foto do documento)
 * travavam porque o WebView não tinha como abrir a câmera nem o seletor de arquivos.
 * A tela atual registra aqui como pedir isso; o WebView (que sobrevive entre telas) chama por aqui.
 */
object BrowserMedia {
    @Volatile var pickFile: ((android.content.Intent) -> Boolean)? = null
    @Volatile var askCamera: ((android.webkit.PermissionRequest) -> Unit)? = null
    @Volatile var fileCb: android.webkit.ValueCallback<Array<android.net.Uri>>? = null

    /** Mostra/fecha a janela de verificação por cima do site (registrado pela tela do Navegador). */
    @Volatile var showPopup: ((WebView) -> Unit)? = null
    @Volatile var closePopup: (() -> Unit)? = null

    fun isVerifier(url: String): Boolean = try {
        br.geracaoai.baixartg.web.AdBlock.isVerificadorIdade(android.net.Uri.parse(url).host ?: "")
    } catch (_: Exception) { false }

    /** Pedido de câmera de qualquer janela do Navegador: o app pergunta a você antes de liberar. */
    fun onPermission(v: android.view.View, request: android.webkit.PermissionRequest) {
        val wanted = request.resources.any { it == android.webkit.PermissionRequest.RESOURCE_VIDEO_CAPTURE || it == android.webkit.PermissionRequest.RESOURCE_AUDIO_CAPTURE }
        val ask = askCamera
        if (!wanted || ask == null) { try { request.deny() } catch (_: Exception) {}; return }
        v.post { ask(request) }
    }

    /** Pedido de arquivo (foto do documento) de qualquer janela do Navegador: abre o seletor do Android. */
    fun onFile(cb: android.webkit.ValueCallback<Array<android.net.Uri>>, params: android.webkit.WebChromeClient.FileChooserParams): Boolean {
        fileCb?.onReceiveValue(null)
        fileCb = cb
        val pick = pickFile
        val ok = pick != null && try { pick(params.createIntent()) } catch (_: Exception) { false }
        if (!ok) { fileCb = null; cb.onReceiveValue(null) }
        return true
    }

    /** Janela de verificação: JavaScript, cookies, câmera e arquivo; fecha sozinha quando o serviço chama window.close(). */
    @android.annotation.SuppressLint("SetJavaScriptEnabled")
    fun setupPopup(w: WebView) {
        try {
            w.settings.javaScriptEnabled = true
            w.settings.domStorageEnabled = true
            w.settings.mediaPlaybackRequiresUserGesture = false
            w.settings.userAgentString = Net.userAgent
            CookieManager.getInstance().setAcceptThirdPartyCookies(w, true)
        } catch (_: Exception) {}
        w.webChromeClient = object : android.webkit.WebChromeClient() {
            override fun onPermissionRequest(request: android.webkit.PermissionRequest) = onPermission(w, request)
            override fun onShowFileChooser(v: WebView, cb: android.webkit.ValueCallback<Array<android.net.Uri>>, params: FileChooserParams): Boolean = onFile(cb, params)
            override fun onCloseWindow(window: WebView) { closePopup?.invoke() }
        }
    }
}

object BrowserRuntime {
    @Volatile var web: WebView? = null
        private set
    @Volatile private var started = false
    fun adopt(w: WebView) { if (web !== w) web = w }
    fun detach() { web?.let { v -> (v.parent as? ViewGroup)?.removeView(v) } }
    fun onEnter() {
        if (started) return
        started = true
        BrowserDetect.warm()
        val u = br.geracaoai.baixartg.Prefs.browserUrl.ifBlank { br.geracaoai.baixartg.Prefs.lastUrl }
        if (u.startsWith("http")) BrowserDetect.restore(Extract.host(u))
    }
    fun release() {
        try { web?.destroy() } catch (_: Exception) {}
        web = null; started = false
    }
    /** Página aberta agora no navegador visível (lida por threads de rede). */
    @Volatile var pageUrl: String = ""
    @Volatile private var swInstalled = false
    /**
     * Pedidos feitos pelo service worker do site não passam pelo WebViewClient: sites que buscam a lista .m3u8
     * por ele não mostravam vídeo nenhum até o play. Aqui eles entram na mesma detecção do navegador.
     */
    fun installServiceWorkerHook() {
        if (swInstalled) return
        swInstalled = true
        try {
            if (!androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.SERVICE_WORKER_BASIC_USAGE) ||
                !androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.SERVICE_WORKER_SHOULD_INTERCEPT_REQUEST)) return
            androidx.webkit.ServiceWorkerControllerCompat.getInstance().setServiceWorkerClient(object : androidx.webkit.ServiceWorkerClientCompat() {
                override fun shouldInterceptRequest(request: android.webkit.WebResourceRequest): android.webkit.WebResourceResponse? {
                    try {
                        val pg = pageUrl
                        // só atribui à página visível quando não há páginas ocultas abertas (elas também usam service worker)
                        if (!pg.startsWith("http") || !br.geracaoai.baixartg.core.JsRender.browserVisible || br.geracaoai.baixartg.core.JsRender.alive.get() > 0) return null
                        val u = request.url?.toString().orEmpty()
                        if (!u.startsWith("http")) return null
                        val hdrs = request.requestHeaders ?: emptyMap()
                        BrowserDiag.media("sw", u)
                        if (MseCapture.hasSpecialHeaders(hdrs) || Extract.isDash(u) || Extract.isHls(u)) MseCapture.recordRequest(pg, u, request.method ?: "GET", hdrs, source = "browser-sw")
                        if (Extract.mediaKindOf(u) != null && !(Extract.isPhotoUrl(u) && !Extract.isVideoUrl(u)) && !br.geracaoai.baixartg.core.MediaPick.isAdUrl(u)) {
                            BrowserDetect.intercepted(u, pg, "", src = "pedido do service worker do site", ref = hdrs["Referer"])
                            br.geracaoai.baixartg.core.PlayCapture.record(u, pg, hdrs["Referer"] ?: pg)
                        }
                    } catch (_: Throwable) {}
                    return null
                }
            })
        } catch (e: Throwable) { br.geracaoai.baixartg.core.CrashLog.write("service worker: gancho não instalado", e) }
    }
    /** Muda quando o WebView precisa ser recriado (o renderizador caiu). */
    val gen = androidx.compose.runtime.mutableIntStateOf(0)
    /** Página para abrir no WebView recriado. */
    @Volatile var reloadUrl: String? = null
    private val falls = ArrayDeque<Long>()
    /** O renderizador do navegador caiu: descarta o WebView morto e pede um novo. Retorna o aviso para a tela. */
    fun onRendererGone(dead: WebView?, url: String): String {
        if (web === dead || dead == null) web = null
        val now = System.currentTimeMillis()
        falls.addLast(now); while (falls.isNotEmpty() && now - falls.first() > 90_000) falls.removeFirst()
        val again = falls.size < 3 && url.startsWith("http")
        reloadUrl = if (again) url else null
        br.geracaoai.baixartg.core.CrashLog.mark("navegador recriado (${if (again) "recarregando" else "sem recarregar: caiu ${falls.size}x"})")
        gen.intValue++
        return if (again) "A página travou o navegador. Recarreguei sem fechar o app."
        else "Esta página derrubou o navegador ${falls.size} vezes seguidas. Não recarreguei para não travar de novo."
    }
}

@SuppressLint("SetJavaScriptEnabled")
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BrowserScreen(visible: Boolean = true, onLeaveTab: () -> Unit = {}, onUse: (url: String, site: Boolean) -> Unit) {
    var web by remember { mutableStateOf(BrowserRuntime.web) }
    val initialAddr = remember { BrowserRuntime.web?.url?.takeIf { it.isNotBlank() } ?: br.geracaoai.baixartg.Prefs.browserUrl.ifBlank { br.geracaoai.baixartg.Prefs.lastUrl }.ifBlank { "https://" } }
    var addrField by remember { mutableStateOf(TextFieldValue(initialAddr, TextRange(initialAddr.length))) }
    var addrFocused by remember { mutableStateOf(false) }
    var current by remember { mutableStateOf(BrowserRuntime.web?.url.orEmpty()) }
    val focusManager = LocalFocusManager.current
    fun syncAddress(u: String) {
        if (u.isBlank() || addrFocused) return
        if (addrField.text != u) addrField = TextFieldValue(u, TextRange(u.length))
    }
    var progress by remember { mutableIntStateOf(0) }
    var canBack by remember { mutableStateOf(BrowserRuntime.web?.canGoBack() == true) }; var canFwd by remember { mutableStateOf(BrowserRuntime.web?.canGoForward() == true) }
    var ask by remember { mutableStateOf(false) }
    // --- câmera / arquivo para verificações feitas por você no site ---
    var camReq by remember { mutableStateOf<android.webkit.PermissionRequest?>(null) }
    val filePicker = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()) { res ->
        val cb = BrowserMedia.fileCb; BrowserMedia.fileCb = null
        cb?.onReceiveValue(android.webkit.WebChromeClient.FileChooserParams.parseResult(res.resultCode, res.data))
    }
    val camPerm = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions()) { res ->
        val req = camReq; camReq = null
        if (req != null) {
            val ok = res.values.all { it }
            try { if (ok) req.grant(req.resources.filter { it == android.webkit.PermissionRequest.RESOURCE_VIDEO_CAPTURE || it == android.webkit.PermissionRequest.RESOURCE_AUDIO_CAPTURE }.toTypedArray()) else req.deny() } catch (_: Exception) {}
        }
    }
    var camAsk by remember { mutableStateOf<android.webkit.PermissionRequest?>(null) }
    var popup by remember { mutableStateOf<WebView?>(null) }
    fun closePopupNow() {
        val p = popup ?: return
        popup = null
        try { (p.parent as? ViewGroup)?.removeView(p); p.stopLoading(); p.destroy() } catch (_: Exception) {}
        // volta para o site já verificado (ele recebe o resultado pela janela mãe; recarregar garante a sessão nova)
        CookieManager.getInstance().flush()
    }
    DisposableEffect(Unit) {
        BrowserMedia.pickFile = { i -> try { filePicker.launch(i); true } catch (_: Exception) { false } }
        BrowserMedia.askCamera = { req -> camAsk = req }
        BrowserMedia.showPopup = { w -> popup = w }
        BrowserMedia.closePopup = { closePopupNow() }
        onDispose { BrowserMedia.pickFile = null; BrowserMedia.askCamera = null; BrowserMedia.showPopup = null; BrowserMedia.closePopup = null }
    }
    popup?.let { pw ->
        androidx.compose.ui.window.Dialog(onDismissRequest = { closePopupNow() },
            properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false)) {
            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                Column(Modifier.fillMaxSize()) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Rounded.VerifiedUser, null); Spacer(Modifier.width(8.dp))
                        Text("Verificação do site", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                        IconButton({ closePopupNow() }) { Icon(Icons.Rounded.Close, "Fechar") }
                    }
                    AndroidView(factory = { (pw.parent as? ViewGroup)?.removeView(pw); pw.layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT); pw },
                        modifier = Modifier.fillMaxSize())
                }
            }
        }
    }
    var analyze by remember { mutableStateOf(false) }
    var doctor by remember { mutableStateOf(false) }
    var doctorExample by remember { mutableStateOf<br.geracaoai.baixartg.core.HistEntry?>(null) }
    // depois de 10 s numa página sem vídeo, oferece o "Diagnosticar e corrigir"
    var offerDoctor by remember { mutableStateOf(false) }
    LaunchedEffect(current) { offerDoctor = false; if (current.startsWith("http")) { kotlinx.coroutines.delay(10_000); offerDoctor = true } }
    BackHandler(enabled = visible) {
        when (BrowserNav.onBack(web?.canGoBack() == true)) {
            BrowserNav.BackAction.WEBVIEW -> web?.goBack()
            BrowserNav.BackAction.PREVIOUS_TAB -> onLeaveTab()
        }
    }
    fun go(t: String) {
        val u = BrowserAddress.toLoadUrl(t)
        focusManager.clearFocus()
        addrFocused = false
        if (u.isNotEmpty()) {
            addrField = TextFieldValue(u, TextRange(u.length))
            web?.loadUrl(u)
        } else if (current.startsWith("http")) {
            addrField = TextFieldValue(current, TextRange(current.length))
        }
    }
    fun savePanel() { val v = BrowserDetect.list.toList(); val p = BrowserDetect.photos.toList(); val h = BrowserDetect.loadedHostSet()
        kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch { BrowserStore.savePanel(v, p, h) } }
    DisposableEffect(visible) {
        JsRender.browserVisible = visible
        if (visible) BrowserRuntime.onEnter()
        onDispose {
            JsRender.browserVisible = false
            savePanel()
            try { CookieManager.getInstance().flush() } catch (_: Exception) {}
            // não destroi o WebView: ele vive em BrowserRuntime e é só reanexado na próxima vez
        }
    }
    // grava a lista do painel no disco quando muda (sobrevive a fechar/atualizar o app)
    LaunchedEffect(Unit) {
        var sig = 0
        while (true) {
            kotlinx.coroutines.delay(4_000)
            val n = BrowserDetect.list.fold(BrowserDetect.list.size) { a, d -> 31 * a + (d.key.hashCode() xor (if (d.sel) 1 else 0) xor (d.state shl 2) xor d.f.url.hashCode()) } + BrowserDetect.photos.size * 7
            if (n != sig) { sig = n; savePanel() }
        }
    }
    // trilha: teclado abrindo/fechando no navegador (ajuda a achar quedas ao digitar em formulários)
    val imeIns = WindowInsets.ime; val dens = androidx.compose.ui.platform.LocalDensity.current
    val imeOpen by remember(imeIns, dens) { derivedStateOf { imeIns.getBottom(dens) > 0 } }
    LaunchedEffect(imeOpen) { if (visible) br.geracaoai.baixartg.core.CrashLog.mark(if (imeOpen) "navegador: teclado aberto" else "navegador: teclado fechado") }
    var showSites by remember { mutableStateOf(false) }
    val ctx = androidx.compose.ui.platform.LocalContext.current
    var sheet by remember { mutableStateOf(false) }
    val handler = remember { android.os.Handler(android.os.Looper.getMainLooper()) }
    // ao sair da tela (Configurações, Limpar repetidos) as leituras agendadas param; antes seguiam por até 5 min
    // em paralelo com as da tela nova, presas ao WebView antigo
    DisposableEffect(handler) { onDispose { handler.removeCallbacksAndMessages(null) } }
    // Coleta: no máximo 1 por vez e no máximo a cada ~1,2 s (antes: a cada rolagem + a cada 2,5 s, sem esperar a anterior
    // terminar, rodando o script de vídeo e o de foto juntos). JSON lido fora da thread da tela.
    val collectState = remember { object { var busy = false; var lastAt = 0L; var photoTurn = 0; var photoAt = 0L; var epoch = -1 } }
    val htmlState = remember { object { var at = 0L; var busy = false } }
    // HTML montado da página (só quando mudou de tamanho; no máximo a cada 4 s): players que ainda não pediram o vídeo,
    // og:video, JSON-LD, configs de player e iframes. Roda sozinho depois de abrir a página (junto da leitura de pedidos)
    // e no Procurar. Antes o navegador só via o <video> com endereço e os pedidos de rede: vários vídeos ficavam de fora.
    fun scanHtmlNow(v: WebView, page: String, force: Boolean) {
        if (BrowserDetect.mode.intValue == 1 || !page.startsWith("http")) return
        val now = System.currentTimeMillis()
        val gap = if (now - BrowserDetect.pageAt.longValue < 60_000) 4_000L else 10_000L
        if (!force && (now - htmlState.at < gap || (htmlState.busy && now - htmlState.at < 15_000))) return
        htmlState.at = now; htmlState.busy = true
        if (force) v.evaluateJavascript("window.__bptHtmlN=-1") { }
        v.evaluateJavascript(br.geracaoai.baixartg.core.PageVideos.JS_HTML) { hraw ->
            htmlState.busy = false
            collectScope.launch {
                val h = br.geracaoai.baixartg.core.PageVideos.decodeJsString(hraw)
                if (h.isNotBlank()) BrowserDetect.scanHtml(page, h)
            }
        }
    }
    val collect = remember { Runnable {
        val v = web ?: return@Runnable
        val page = v.url ?: return@Runnable
        if (!page.startsWith("http")) return@Runnable
        val now = System.currentTimeMillis()
        if (collectState.busy && now - collectState.lastAt < 10_000) return@Runnable
        collectState.busy = true; collectState.lastAt = now
        // só o que mudou desde a última vez (nada, se a página não mudou)
        val full = BrowserDetect.fullCollect.also { if (it) BrowserDetect.fullCollect = false }
        v.evaluateJavascript("(function(){try{var r=window.__bptReqLog||[];window.__bptReqLog=[];var m=window.__bptMseActive?1:0;var t=window.__bptMseTracks||[];return JSON.stringify({m:m,r:r,t:t})}catch(e){return '{}'}})()") { mraw ->
            collectScope.launch {
                try {
                    val ms = try { (org.json.JSONTokener(mraw ?: "").nextValue() as? String) } catch (_: Exception) { null } ?: mraw ?: "{}"
                    val mo = org.json.JSONObject(ms)
                    if (mo.optInt("m") == 1) MseCapture.recordMse(page, "sb_vis", "video/mp4")
                    mo.optJSONArray("t")?.let { ta -> for (i in 0 until ta.length()) { val to = ta.optJSONObject(i) ?: continue; MseCapture.recordMse(page, to.optString("id"), to.optString("mime")) } }
                    mo.optJSONArray("r")?.let { MseCapture.ingestJsReqLog(page, it.toString()) }
                } catch (_: Exception) {}
            }
        }
        // HTML montado (só quando mudou; no máximo a cada 4 s): players que ainda não pediram o vídeo, og:video,
        // JSON-LD, configs de player e iframes. Antes o navegador só via o <video> com endereço e os pedidos de rede.
        scanHtmlNow(v, page, full)
        v.evaluateJavascript(if (full) JsScripts.COLLECT else JsScripts.COLLECT_INC) { raw ->
            BrowserDiag.timed(System.currentTimeMillis() - now)
            collectScope.launch {
                val c = JsScripts.parseCollected(raw)
                withContext(kotlinx.coroutines.Dispatchers.Main) {
                    c?.takeIf { !it.same }?.let { BrowserDetect.onCollectedAsync(page, it) }
                    collectState.busy = false
                }
            }
        }
    } }
    // Fotos: corrida PRÓPRIA, independente da coleta de vídeos (antes só rodava no fim da coleta de vídeos e, se aquela
    // resposta atrasasse ou se perdesse, o script de fotos nunca rodava: "<img> na página=-1"). Prazo de 8 s por resposta.
    val photoState = remember { object { var busy = false; var at = 0L; var epoch = -1 } }
    val photoRun = remember { Runnable {
        val v = web ?: return@Runnable
        val page = v.url ?: return@Runnable
        if (!page.startsWith("http") || !BrowserDetect.photosOn.value) return@Runnable
        val now = System.currentTimeMillis()
        if (photoState.busy && now - photoState.at < 8_000) return@Runnable
        photoState.busy = true; photoState.at = now
        BrowserDiag.photoCalls++
        // v1.9.5: coletor simples (PhotoGrab): devolve as fotos visíveis; o app só tira lixo e repetidos
        v.evaluateJavascript(PhotoGrab.JS) { praw ->
            collectScope.launch {
                try {
                    BrowserDiag.photoReplies++
                    val r = PhotoGrab.parse(praw)
                    if (r.err.isNotBlank()) { BrowserDiag.photoErrs++; BrowserDiag.lastPhotoErr = r.err }
                    if (r.ok && !r.same) {
                        BrowserDiag.lastImgs = r.imgs; BrowserDiag.lastRaw = r.raw; BrowserDiag.lastCands = r.cands.size
                        r.rejects.forEach { (k, x) -> BrowserDiag.rej(k, x) }
                        withContext(kotlinx.coroutines.Dispatchers.Main) {
                            try { BrowserDetect.onGrab(page, r.cands) } catch (e: Throwable) { BrowserDiag.lastPhotoErr = "app: " + e.javaClass.simpleName + " " + (e.message ?: "").take(120) }
                        }
                    }
                } catch (e: Throwable) { BrowserDiag.lastPhotoErr = "app: " + e.javaClass.simpleName + " " + (e.message ?: "").take(120) }
                finally { withContext(kotlinx.coroutines.NonCancellable + kotlinx.coroutines.Dispatchers.Main) { photoState.busy = false } }
            }
        }
    } }
    // Lista de vídeos que o player pede por fetch/XHR (anotada pelo gancho na página, inclusive quando quem responde é o
    // service worker). Antes só era lida no "Procurar": a página mostrava 0 vídeos até o play. Agora é lida sozinha,
    // a cada 2,5 s, por até 5 min depois de abrir a página. Barato: só devolve o que é novo.
    val netPoll = remember { object : Runnable {
        var left = 0
        override fun run() {
            val v = web ?: return
            val page = v.url ?: return
            if (!page.startsWith("http") || left <= 0) return
            left--
            v.evaluateJavascript("(function(){try{var n=window.__bptNet||[];var i=window.__bptNetRd||0;window.__bptNetRd=n.length;var c=window.__bptNetCt||[];var j=window.__bptNetCtRd||0;window.__bptNetCtRd=c.length;var vs=[],seen=window.__bptVsSeen=window.__bptVsSeen||{};var el=document.querySelectorAll('video,video source,audio source');for(var k=0;k<el.length&&k<40;k++){var s=el[k].currentSrc||el[k].src||'';if(/^https?:/i.test(s)&&!seen[s]){seen[s]=1;vs.push(s)}}return JSON.stringify({n:n.slice(i).concat(vs),c:c.slice(j),h:window.__bptMseHook?1:0,m:window.__bptMseActive?1:0,v:document.getElementsByTagName('video').length})}catch(e){return '{}'}})()") { raw ->
                try {
                    val js = org.json.JSONTokener(raw ?: "").nextValue() as? String ?: "{}"
                    val o = org.json.JSONObject(js)
                    if (o.optInt("h") == 0) BrowserDiag.inc("gancho da página ausente")
                    if (o.optInt("m") == 1) BrowserDiag.inc("player usa MediaSource")
                    BrowserDiag.videoTags = o.optInt("v", BrowserDiag.videoTags)
                    val arr = o.optJSONArray("n") ?: org.json.JSONArray()
                    for (i in 0 until arr.length()) {
                        val u = arr.optString(i)
                        if (!u.startsWith("http")) continue
                        BrowserDiag.media("página", u)
                        if (!br.geracaoai.baixartg.core.MediaPick.isAdUrl(u)) BrowserDetect.intercepted(u, page, v.title ?: "", src = "lido na página (lista de pedidos do player / <video>)")
                    }
                    // listas sem ".m3u8"/".mpd" no endereço, reconhecidas pelo Content-Type da resposta
                    val ct = o.optJSONArray("c") ?: org.json.JSONArray()
                    for (i in 0 until ct.length()) {
                        val e = ct.optJSONObject(i) ?: continue
                        val u = e.optString("u"); val t = e.optString("t")
                        if (!u.startsWith("http")) continue
                        BrowserDiag.media("página", u, t)
                        val k = if (t.contains("mpegurl", true)) Kind.HLS else if (t.contains("dash", true)) Kind.SERVER else null
                        if (k != null && !br.geracaoai.baixartg.core.MediaPick.isAdUrl(u)) BrowserDetect.intercepted(u, page, v.title ?: "", k, src = "pedido reconhecido pelo tipo da resposta (Content-Type)")
                    }
                } catch (_: Exception) {}
            }
            try { scanHtmlNow(v, page, false) } catch (_: Exception) {}
            if (left > 0) handler.postDelayed(this, 2_500)
        }
    } }
    // a cada 2,5 s por até 5 min na mesma página (aulas e players que só carregam depois de um clique)
    fun startNetPoll() { handler.removeCallbacks(netPoll); netPoll.left = 120; handler.postDelayed(netPoll, 1_500) }
    fun scheduleCollect(delayMs: Long = 1_200) { handler.removeCallbacks(collect); handler.postDelayed(collect, delayMs)
        if (BrowserDetect.photosOn.value) { handler.removeCallbacks(photoRun); handler.postDelayed(photoRun, delayMs + 300) } }
    // detetive sozinho: página sem vídeo por 12 s → investiga em silêncio (sem clicar em nada nem sair da página)
    LaunchedEffect(current) {
        if (!current.startsWith("http")) return@LaunchedEffect
        kotlinx.coroutines.delay(12_000)
        val w = web ?: return@LaunchedEffect
        if (BrowserDetect.mode.intValue == 1 && !BrowserDetect.photosOn.value) return@LaunchedEffect
        if (doctor || (BrowserDetect.list.count { !it.sent } > 0 && !BrowserDetect.photosOn.value)) return@LaunchedEffect
        try { Detective.runQuiet(w, Detective.Hooks(tapPlay = {}, collect = { BrowserDetect.fullCollect = true; scheduleCollect(0) })) } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            br.geracaoai.baixartg.core.CrashLog.write("detetive automático", e)
        }
    }
    val detStatus by Detective.quietStatus
    val mode by BrowserDetect.mode
    val detected by remember { derivedStateOf { if (BrowserDetect.mode.intValue == 1) 0 else BrowserDetect.list.count { !it.sent } } }
    val marked by remember { derivedStateOf { BrowserDetect.list.count { it.sel && !it.sent } } }
    val phN by remember { derivedStateOf { BrowserDetect.photos.size } }
    val pendingN by BrowserDetect.pending
    val photoBusy by BrowserDetect.photoBusy
    val pageAt by BrowserDetect.pageAt
    val loadAllOn by BrowserLoadMore.running
    val loadAllPg by BrowserLoadMore.pageNum
    val working = (if (mode == 1) 0 else pendingN) + (if (mode != 0) photoBusy else 0)
    val searching = detected == 0 && phN == 0 && working > 0 && (pageAt == 0L || System.currentTimeMillis() - pageAt < 25_000)
    var moreMenu by remember { mutableStateOf(false) }

    Scaffold(topBar = {
        Column(Modifier.statusBarsPadding().padding(top = 4.dp)) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton({ web?.goBack() }, Modifier.size(36.dp), enabled = canBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Voltar", Modifier.size(20.dp)) }
                IconButton({ web?.goForward() }, Modifier.size(36.dp), enabled = canFwd) { Icon(Icons.AutoMirrored.Rounded.ArrowForward, "Avançar", Modifier.size(20.dp)) }
                IconButton({ web?.reload() }, Modifier.size(36.dp)) { Icon(Icons.Rounded.Refresh, "Recarregar", Modifier.size(20.dp)) }
                OutlinedTextField(
                    value = addrField,
                    onValueChange = { addrField = it },
                    modifier = Modifier.weight(1f).padding(horizontal = 4.dp).onFocusChanged { fs ->
                        val nowF = fs.isFocused
                        if (nowF && !addrFocused) {
                            addrFocused = true
                            addrField = addrField.copy(selection = TextRange(0, addrField.text.length))
                        } else if (!nowF && addrFocused) {
                            addrFocused = false
                            if (current.startsWith("http")) addrField = TextFieldValue(current, TextRange(current.length))
                        }
                    },
                    singleLine = true,
                    shape = MaterialTheme.shapes.extraLarge,
                    leadingIcon = { Icon(if (current.startsWith("https")) Icons.Rounded.Lock else Icons.Rounded.Public, null, Modifier.size(16.dp)) },
                    trailingIcon = {
                        if (addrField.text.isNotEmpty()) {
                            IconButton({ addrField = TextFieldValue("", TextRange(0)) }, Modifier.size(28.dp)) {
                                Icon(Icons.Rounded.Close, "Limpar", Modifier.size(16.dp))
                            }
                        }
                    },
                    placeholder = { Text("Endereço ou pesquisa", maxLines = 1) },
                    textStyle = MaterialTheme.typography.bodySmall,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
                    keyboardActions = KeyboardActions(onGo = { go(addrField.text) }),
                )
                IconButton({ BrowserStore.toggleFav(current, web?.title ?: "") }, Modifier.size(36.dp), enabled = current.startsWith("http")) {
                    Icon(if (BrowserStore.isFav(current)) Icons.Rounded.Star else Icons.Rounded.StarBorder, "Favorito", Modifier.size(20.dp))
                }
                IconButton({ showSites = true }, Modifier.size(36.dp)) { Icon(Icons.Rounded.History, "Recentes", Modifier.size(20.dp)) }
            }
            if (progress in 1..99) LinearProgressIndicator({ progress / 100f }, Modifier.fillMaxWidth().padding(top = 4.dp)) else Spacer(Modifier.height(4.dp))
        }
    }, bottomBar = {
        Surface(tonalElevation = 2.dp) {
            Column(
                Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                val countLabel = when {
                    loadAllOn -> if (loadAllPg > 1) "pág $loadAllPg • $detected" else "$detected vídeos…"
                    mode == 1 -> "$phN fotos"
                    BrowserDetect.term.value.isNotBlank() && detected > 0 -> "$marked/$detected vídeos"
                    detected > 0 -> "$detected vídeo${if (detected == 1) "" else "s"}" + (if (pendingN > 0) " (+$pendingN)" else "")
                    mode == 2 && phN > 0 -> "$phN fotos"
                    searching -> "Procurando…"
                    detStatus.isNotBlank() -> detStatus
                    else -> "0 vídeos"
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    FilledTonalButton(
                        onClick = { sheet = true },
                        modifier = Modifier.weight(1f).height(38.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                    ) {
                        if (searching || loadAllOn || pendingN > 0 || detStatus.isNotBlank()) {
                            CircularProgressIndicator(Modifier.size(13.dp), strokeWidth = 2.dp)
                        } else {
                            Icon(Icons.Rounded.VideoLibrary, null, Modifier.size(16.dp))
                        }
                        Spacer(Modifier.width(5.dp))
                        Text(countLabel, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelMedium)
                    }
                    Box {
                        IconButton({ moreMenu = true }, Modifier.size(38.dp)) {
                            Icon(Icons.Rounded.MoreVert, "Mais opções", Modifier.size(20.dp))
                        }
                        DropdownMenu(moreMenu, { moreMenu = false }) {
                            DropdownMenuItem(
                                text = { Text("Detetive: achar vídeos e fotos") },
                                leadingIcon = { Icon(Icons.Rounded.Build, null) },
                                enabled = current.startsWith("http"),
                                onClick = { moreMenu = false; doctorExample = null; doctor = true },
                            )

                            DropdownMenuItem(
                                text = { Text("Analisar este site") },
                                leadingIcon = { Icon(Icons.Rounded.BugReport, null) },
                                enabled = current.startsWith("http"),
                                onClick = { moreMenu = false; analyze = true },
                            )
                            // "Usar" e "Carregar tudo" já são botões fixos na barra de baixo (não repetidos aqui)
                            DropdownMenuItem(
                                text = { Text("Sobre cookies (sessão)") },
                                leadingIcon = { Icon(Icons.Rounded.Lock, null) },
                                onClick = {
                                    moreMenu = false
                                    android.widget.Toast.makeText(ctx, "O app usa só os cookies desta sessão; sua senha nunca é lida nem guardada.", android.widget.Toast.LENGTH_LONG).show()
                                },
                            )
                        }
                    }
                }
                if (offerDoctor && detected == 0 && !searching && mode != 1 && !doctor) {
                    TextButton({ doctor = true }, Modifier.fillMaxWidth().height(30.dp), contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)) {
                        Icon(Icons.Rounded.Build, null, Modifier.size(14.dp)); Spacer(Modifier.width(6.dp))
                        Text("Nenhum vídeo? Chamar o detetive", style = MaterialTheme.typography.labelMedium)
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    OutlinedButton(
                        onClick = {
                            // procura de novo na página inteira (e não só no que mudou desde a última vez)
                            BrowserDetect.fullCollect = true
                            scheduleCollect(0)
                            // dá play (sem som) nos players da página, como se você tocasse no play: o player pede o vídeo
                            // e ele entra na lista. Repete 2x porque alguns players só montam o <video> depois do 1º toque.
                            web?.let { w ->
                                w.evaluateJavascript(TapPlay.JS) { }
                                handler.postDelayed({ try { w.evaluateJavascript(TapPlay.JS) { } } catch (_: Exception) {} }, 1_800)
                            }
                            startNetPoll()
                            handler.postDelayed({ BrowserDetect.fullCollect = true; scheduleCollect(0) }, 4_000)
                        },
                        modifier = Modifier.weight(1f).height(38.dp),
                        enabled = current.startsWith("http"),
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                    ) {
                        Icon(Icons.Rounded.Search, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Procurar", maxLines = 1, style = MaterialTheme.typography.labelMedium)
                    }
                    OutlinedButton(
                        onClick = { if (loadAllOn) BrowserLoadMore.stop() else BrowserLoadMore.start(web) },
                        modifier = Modifier.weight(1f).height(38.dp),
                        enabled = current.startsWith("http") || loadAllOn,
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                    ) {
                        Icon(if (loadAllOn) Icons.Rounded.Stop else Icons.Rounded.UnfoldMore, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(if (loadAllOn) "Parar" else "Carregar tudo", maxLines = 1, style = MaterialTheme.typography.labelMedium)
                    }
                    FilledTonalButton(
                        onClick = { ask = true },
                        modifier = Modifier.weight(1f).height(38.dp),
                        enabled = current.startsWith("http"),
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                    ) {
                        Icon(Icons.Rounded.Download, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Usar", maxLines = 1, style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }
    }) { pad ->
        val gen by BrowserRuntime.gen
        key(gen) { AndroidView(factory = { c ->
            val existing = BrowserRuntime.web
            if (existing != null) {
                (existing.parent as? ViewGroup)?.removeView(existing)
                web = existing
                existing
            } else WebView(c).apply {
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            settings.javaScriptEnabled = true; settings.domStorageEnabled = true; settings.databaseEnabled = true
            settings.loadWithOverviewMode = true; settings.useWideViewPort = true; settings.setSupportMultipleWindows(true)
            settings.userAgentString = Net.userAgent
            // sem offscreenPreRaster: rasterizar a página inteira fora da tela gastava muita memória e derrubava o renderizador
            settings.cacheMode = android.webkit.WebSettings.LOAD_DEFAULT
            try { settings.setNeedInitialFocus(false) } catch (_: Exception) {}
            CookieManager.getInstance().setAcceptCookie(true); CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
            if (androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.DOCUMENT_START_SCRIPT)) {
                try { androidx.webkit.WebViewCompat.addDocumentStartJavaScript(this, MseHookScript.SCRIPT, setOf("*")) } catch (_: Exception) {}
            }
            webViewClient = object : WebViewClient() {
                override fun onRenderProcessGone(view: WebView?, detail: android.webkit.RenderProcessGoneDetail?): Boolean {
                    if (web === view) web = null
                    val pg = current
                    return br.geracaoai.baixartg.core.CrashLog.rendererGone("navegador", view, detail) {
                        val msg = BrowserRuntime.onRendererGone(view, pg)
                        android.widget.Toast.makeText(ctx, msg, android.widget.Toast.LENGTH_LONG).show()
                    }
                }
                override fun shouldOverrideUrlLoading(v: WebView, request: android.webkit.WebResourceRequest): Boolean {
                    if (!request.isForMainFrame) return false
                    return br.geracaoai.baixartg.web.AdBlock.blockNavigation(request.url.toString(), v.url ?: current, request.hasGesture(), request.isRedirect)
                }
                override fun onPageStarted(v: WebView, url: String, favicon: Bitmap?) {
                    BrowserRuntime.pageUrl = url
                    startNetPoll()
                    br.geracaoai.baixartg.core.CrashLog.mark("navegador: abrindo ${br.geracaoai.baixartg.core.CrashLog.siteTag(url)}")
                    if (url != current) { BrowserDetect.newPage(); br.geracaoai.baixartg.core.DetBridge.newPage() }
                    v.evaluateJavascript(MseHookScript.SCRIPT) { }
                    if (br.geracaoai.baixartg.web.AdBlock.enabled) v.evaluateJavascript(br.geracaoai.baixartg.web.AdBlock.COSMETIC_JS) { }
                    current = url; syncAddress(url); canBack = v.canGoBack(); canFwd = v.canGoForward()
                }
                override fun onPageFinished(v: WebView, url: String) {
                    br.geracaoai.baixartg.core.CrashLog.mark("navegador: carregou ${br.geracaoai.baixartg.core.CrashLog.siteTag(url)}")
                    if (url.startsWith("http")) { br.geracaoai.baixartg.Prefs.browserUrl = url; BrowserStore.visit(url, v.title ?: ""); BrowserDetect.restore(Extract.host(url)) }
                    current = url; syncAddress(url); canBack = v.canGoBack(); canFwd = v.canGoForward(); WebCookies.remember(url)
                    if (br.geracaoai.baixartg.web.AdBlock.enabled) v.evaluateJavascript(br.geracaoai.baixartg.web.AdBlock.COSMETIC_JS) { }
                    v.evaluateJavascript(MseHookScript.SCRIPT) { }
                }
                override fun shouldInterceptRequest(v: WebView, request: android.webkit.WebResourceRequest): android.webkit.WebResourceResponse? {
                    val u = request.url?.toString().orEmpty()
                    if (br.geracaoai.baixartg.web.AdBlock.shouldBlock(u, current, request.isForMainFrame)) return br.geracaoai.baixartg.web.AdBlock.empty()
                    val hdrs = request.requestHeaders ?: emptyMap()
                    val pg = current
                    if (u.startsWith("http")) BrowserDiag.media("webview", u)
                    if (u.startsWith("http") && pg.startsWith("http") && (MseCapture.hasSpecialHeaders(hdrs) || Extract.isDash(u) || Extract.isHls(u) || Extract.isSegmentUrl(u) || hdrs.keys.any { it.equals("Range", true) })) {
                        MseCapture.recordRequest(pg, u, request.method ?: "GET", hdrs, source = "browser-tab")
                    }
                    if (u.startsWith("http") && Extract.mediaKindOf(u) != null && !(Extract.isPhotoUrl(u) && !Extract.isVideoUrl(u))) {
                        if (!br.geracaoai.baixartg.core.MediaPick.isAdUrl(u)) {
                            BrowserDetect.intercepted(u, pg, "", src = "o player pediu o vídeo pela rede do navegador (origem ${br.geracaoai.baixartg.core.Trail.host(hdrs["Referer"] ?: pg)})", ref = hdrs["Referer"])
                            val ref = hdrs["Referer"] ?: pg
                            br.geracaoai.baixartg.core.PlayCapture.record(u, pg, ref)
                        }
                    }
                    return super.shouldInterceptRequest(v, request)
                }
                override fun doUpdateVisitedHistory(v: WebView, url: String, isReload: Boolean) { if (url != BrowserRuntime.pageUrl) { BrowserRuntime.pageUrl = url; startNetPoll() }; current = url; syncAddress(url); canBack = v.canGoBack(); canFwd = v.canGoForward() }
            }
            // true: a janela nova chega ao onCreateWindow (que barra anúncio e só deixa viver a de verificação de idade).
            // Com false o WebView barrava antes, e o AgeVerif caía na aba e dava "Parent window not found".
            settings.setSupportMultipleWindows(true); settings.javaScriptCanOpenWindowsAutomatically = true
            webChromeClient = object : WebChromeClient() {
                override fun onProgressChanged(v: WebView, p: Int) { progress = p; if (p in 30..90 && br.geracaoai.baixartg.web.AdBlock.enabled) v.evaluateJavascript(br.geracaoai.baixartg.web.AdBlock.COSMETIC_JS) { } }
                /** O site pediu a câmera (ex.: selfie da verificação): o app pergunta a você antes de liberar. */
                override fun onPermissionRequest(request: android.webkit.PermissionRequest) {
                    val wanted = request.resources.any { it == android.webkit.PermissionRequest.RESOURCE_VIDEO_CAPTURE || it == android.webkit.PermissionRequest.RESOURCE_AUDIO_CAPTURE }
                    val ask = BrowserMedia.askCamera
                    if (!wanted || ask == null) { try { request.deny() } catch (_: Exception) {}; return }
                    post { ask(request) }
                }
                override fun onPermissionRequestCanceled(request: android.webkit.PermissionRequest) { }
                /** O site pediu um arquivo (ex.: foto do documento): abre o seletor do Android. */
                override fun onShowFileChooser(v: WebView, cb: android.webkit.ValueCallback<Array<android.net.Uri>>, params: FileChooserParams): Boolean {
                    BrowserMedia.fileCb?.onReceiveValue(null)
                    BrowserMedia.fileCb = cb
                    val pick = BrowserMedia.pickFile
                    val ok = pick != null && try { pick(params.createIntent()) } catch (_: Exception) { false }
                    if (!ok) { BrowserMedia.fileCb = null; cb.onReceiveValue(null) }
                    return true
                }
                /** target=_blank / window.open após toque: abre na MESMA aba. Sem toque do usuário: pop-up bloqueado. */
                override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: android.os.Message?): Boolean {
                    // Pop-up sem toque: antes era barrado direto. Serviços de verificação (AgeVerif etc.) abrem a janela
                    // um instante DEPOIS do toque (preparam a sessão antes), então chegavam aqui "sem toque" e eram barrados.
                    // Agora a janela é criada mesmo assim, mas só sobrevive se for de verificação; anúncio continua barrado.
                    val noGesture = !isUserGesture && br.geracaoai.baixartg.web.AdBlock.enabled
                    val href = if (noGesture) null else view.hitTestResult?.extra?.takeIf { it.startsWith("http", true) && view.hitTestResult?.type in setOf(WebView.HitTestResult.SRC_ANCHOR_TYPE, WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE) }
                    // link comum com target=_blank: abre na mesma aba (como antes); verificação de idade precisa de janela de verdade
                    if (href != null && !BrowserMedia.isVerifier(href)) { view.loadUrl(href); return false }
                    val tr = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                    val tmp = WebView(view.context)
                    // configurado ANTES de nascer: JS/armazenamento/cookies valem já no 1º documento da verificação
                    try {
                        tmp.settings.javaScriptEnabled = true; tmp.settings.domStorageEnabled = true
                        tmp.settings.mediaPlaybackRequiresUserGesture = false; tmp.settings.userAgentString = Net.userAgent
                        CookieManager.getInstance().setAcceptThirdPartyCookies(tmp, true)
                    } catch (_: Exception) {}
                    var tmpGone = false
                    var asPopup = false
                    fun dropTmp() { if (tmpGone || asPopup) return; tmpGone = true; try { tmp.stopLoading(); tmp.destroy() } catch (_: Exception) {} }
                    tmp.webViewClient = object : WebViewClient() {
                        override fun onRenderProcessGone(view: WebView?, detail: android.webkit.RenderProcessGoneDetail?): Boolean =
                            br.geracaoai.baixartg.core.CrashLog.rendererGone("auxiliar", view, detail)
                        private var done = false
                        /** true = a janela auxiliar não deve navegar (o endereço foi para a aba principal). */
                        fun take(u: String?): Boolean {
                            if (asPopup) return false
                            if (done || u == null) return true
                            if (!u.startsWith("http", true)) return true
                            // AgeVerif, Yoti etc. conversam com a página do site pela "janela mãe" (window.opener):
                            // abrir na mesma aba dava "Parent window not found". Aqui vira uma janela por cima do site.
                            if (BrowserMedia.isVerifier(u) && BrowserMedia.showPopup != null) {
                                asPopup = true; done = true
                                BrowserMedia.setupPopup(tmp)
                                BrowserMedia.showPopup?.invoke(tmp)
                                return false
                            }
                            done = true
                            // sem toque e não é verificação: é pop-up de anúncio — descarta (não abre em lugar nenhum)
                            if (!noGesture) view.loadUrl(u)
                            tmp.post { dropTmp() }
                            return true
                        }
                        override fun shouldOverrideUrlLoading(w: WebView, r: android.webkit.WebResourceRequest): Boolean = take(r.url?.toString())
                        override fun onPageStarted(w: WebView, url: String?, favicon: Bitmap?) { take(url) }
                    }
                    tr.webView = tmp; resultMsg.sendToTarget()
                    // janela que nunca navega (about:blank, script bloqueado) não pode ficar viva para sempre
                    view.postDelayed({ dropTmp() }, 20_000)
                    return true
                }
            }
            web = this
            BrowserRuntime.adopt(this)
            BrowserRuntime.installServiceWorkerHook()
            // detetive: agente em todos os quadros (inclusive players de outro site) + canal de volta para o app
            br.geracaoai.baixartg.core.DetBridge.install(this)
            br.geracaoai.baixartg.core.DetBridge.onMedia = { u, fr, via -> BrowserDetect.fromAgentMedia(u, fr, via) }
            br.geracaoai.baixartg.core.DetBridge.onNet = { u, fr, b -> BrowserDetect.fromAgentNet(u, fr, b) }
            val start = BrowserRuntime.reloadUrl.also { BrowserRuntime.reloadUrl = null } ?: initialAddr.takeIf { gen == 0 }
            if (start != null && start.length > 8) loadUrl(start)
        }
        }, update = { w ->
            web = w
            w.visibility = if (visible) android.view.View.VISIBLE else android.view.View.INVISIBLE
            val u = w.url.orEmpty()
            if (u.isNotBlank()) { current = u; syncAddress(u) }
            canBack = w.canGoBack(); canFwd = w.canGoForward()
        }, onRelease = { BrowserRuntime.detach() }, modifier = Modifier.fillMaxSize().padding(pad)) }
    }
    if (sheet) BrowserVideosSheet({ sheet = false }, { msg -> android.widget.Toast.makeText(ctx, msg, android.widget.Toast.LENGTH_SHORT).show() }, onLoadAll = { BrowserLoadMore.start(web) }) { term ->
        val v = web; val page = v?.url
        if (v != null && page != null && page.startsWith("http")) {
            v.evaluateJavascript("(function(){try{return document.documentElement.outerHTML}catch(e){return ''}})()") { raw ->
                val html = try { org.json.JSONTokener(raw ?: "").nextValue() as? String } catch (_: Exception) { null }
                siteSearchUrl(page, html, term)?.let { u -> sheet = false; v.loadUrl(u) }
            }
        }
    }
    if (showSites) AlertDialog(onDismissRequest = { showSites = false }, icon = { Icon(Icons.Rounded.History, null) },
        title = { Text("Recentes e favoritos") },
        text = {
            androidx.compose.foundation.lazy.LazyColumn(Modifier.heightIn(max = 480.dp)) {
                if (BrowserStore.favorites.isNotEmpty()) item { Text("Favoritos", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(vertical = 6.dp)) }
                items(BrowserStore.favorites.toList(), key = { "f" + it.url }) { s -> SiteRow(s, Icons.Rounded.Star, { showSites = false; addrFocused = false; syncAddress(s.url); web?.loadUrl(s.url) }, { BrowserStore.removeFav(s.url) }) }
                item { Text("Recentes (segure para remover)", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(vertical = 6.dp)) }
                if (BrowserStore.recents.isEmpty()) item { Text("Nenhum site visitado ainda.", style = MaterialTheme.typography.bodySmall) }
                items(BrowserStore.recents.toList(), key = { "r" + it.url }) { s -> SiteRow(s, Icons.Rounded.History, { showSites = false; addrFocused = false; syncAddress(s.url); web?.loadUrl(s.url) }, { BrowserStore.removeRecent(s.url) }) }
            }
        },
        confirmButton = { TextButton({ showSites = false }) { Text("Fechar") } })
    if (ask) AlertDialog(onDismissRequest = { ask = false }, icon = { Icon(Icons.Rounded.Download, null) },
        title = { Text("Usar esta página") }, text = { Text(current, maxLines = 3, overflow = TextOverflow.Ellipsis) },
        confirmButton = { TextButton({ ask = false; CookieManager.getInstance().flush(); onUse(current, false) }) { Text("Filtrar") } },
        dismissButton = { TextButton({ ask = false; CookieManager.getInstance().flush(); onUse(current, true) }) { Text("Varrer tudo") } })
    if (analyze) SiteAnalyzeDialog(current, web) { analyze = false }
    camAsk?.let { req ->
        val host = try { java.net.URI(req.origin?.toString() ?: "").host ?: "este site" } catch (_: Exception) { "este site" }
        AlertDialog(onDismissRequest = { try { req.deny() } catch (_: Exception) {}; camAsk = null }, icon = { Icon(Icons.Rounded.CameraAlt, null) },
            title = { Text("Liberar a câmera?") },
            text = { Text("$host quer usar a câmera (por exemplo, para a selfie da verificação). Só libere se foi você que começou a verificação.") },
            confirmButton = { TextButton({
                camAsk = null; camReq = req
                val perms = buildList {
                    if (req.resources.contains(android.webkit.PermissionRequest.RESOURCE_VIDEO_CAPTURE)) add(android.Manifest.permission.CAMERA)
                    if (req.resources.contains(android.webkit.PermissionRequest.RESOURCE_AUDIO_CAPTURE)) add(android.Manifest.permission.RECORD_AUDIO)
                }.toTypedArray()
                camPerm.launch(perms)
            }) { Text("Permitir") } },
            dismissButton = { TextButton({ try { req.deny() } catch (_: Exception) {}; camAsk = null }) { Text("Negar") } })
    }
    if (doctor) VideoDoctorDialog(web, current,
        tapPlay = { web?.evaluateJavascript(TapPlay.JS) { }; startNetPoll() },
        collect = { BrowserDetect.fullCollect = true; scheduleCollect(0) }, example = doctorExample) { doctor = false; doctorExample = null }
}

// ---------------- Contas logadas (Configurações) ----------------

@Composable
fun LoggedAccountsGroup() {
    var list by remember { mutableStateOf(WebCookies.domains()) }
    SettingsGroup("Contas logadas", Icons.Rounded.ManageAccounts) {
        Text("Sites em que você entrou pelo Navegador do app. Os downloads usam essa sessão (cookies).", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (list.isEmpty()) Text("Nenhuma conta logada.", style = MaterialTheme.typography.bodyMedium)
        list.forEach { d -> Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.Public, null, Modifier.size(18.dp)); Spacer(Modifier.width(10.dp))
            Text(d, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            TextButton({ WebCookies.logout(d); list = WebCookies.domains() }) { Text("Sair") }
        } }
        OutlinedButton({ WebCookies.clearAll { list = emptyList() }; list = emptyList() }, Modifier.fillMaxWidth(), enabled = list.isNotEmpty(), shape = MaterialTheme.shapes.medium,
            colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Icon(Icons.Rounded.DeleteSweep, null); Spacer(Modifier.width(8.dp)); Text("Sair de todas") }
    }
}

/**
 * "Qual IA gerou?": lê os metadados de uma foto/vídeo do celular, sem internet, e mostra só TEXTO
 * (a imagem nunca aparece nem é enviada). Dá para copiar e mandar para quem quiser analisar.
 */
@Composable
fun MetadataGroup() {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    var report by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val pick = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        busy = true; report = ""
        scope.launch {
            report = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                try {
                    val cr = ctx.contentResolver
                    val size = try { cr.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L } catch (_: Exception) { -1L }
                    // arquivo grande (vídeo): começo + fim, onde ficam os metadados; o resto é só imagem/som
                    val bytes = cr.openInputStream(uri)?.use { ins ->
                        if (size in 1..(64L shl 20)) ins.readBytes()
                        else {
                            val head = ByteArray(32 shl 20).let { b -> val n = ins.readNBytesCompat(b); b.copyOf(n) }
                            if (size > (48L shl 20)) { try { ins.skip(size - head.size - (16L shl 20)) } catch (_: Exception) {} }
                            head + ByteArray(16 shl 20).let { b -> val n = ins.readNBytesCompat(b); b.copyOf(n) }
                        }
                    } ?: ByteArray(0)
                    if (bytes.isEmpty()) "Não consegui abrir o arquivo."
                    else br.geracaoai.baixartg.core.MetaRead.report(br.geracaoai.baixartg.core.MetaRead.read(bytes))
                } catch (e: Exception) { "Não consegui ler: ${e.javaClass.simpleName}" }
            }
            busy = false
        }
    }
    SettingsGroup("Qual IA gerou? (metadados)", Icons.Rounded.ManageSearch) {
        Text("Escolha uma foto ou vídeo ORIGINAL (de preferência o arquivo baixado do site, sem editar). O app lê os metadados aqui no celular, sem internet, e mostra só texto: a imagem não aparece e não é enviada.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Button({ pick.launch(arrayOf("image/*", "video/*")) }, Modifier.fillMaxWidth(), enabled = !busy, shape = MaterialTheme.shapes.medium) {
            if (busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp) else Icon(Icons.Rounded.ManageSearch, null)
            Spacer(Modifier.width(8.dp)); Text(if (busy) "Lendo…" else "Escolher foto ou vídeo")
        }
        if (report.isNotBlank()) {
            Surface(color = MaterialTheme.colorScheme.surfaceContainerLow, shape = MaterialTheme.shapes.medium, modifier = Modifier.fillMaxWidth()) {
                Text(report, Modifier.padding(12.dp).heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                    style = MaterialTheme.typography.bodySmall, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace)
            }
            OutlinedButton({
                ctx.getSystemService(android.content.ClipboardManager::class.java)?.setPrimaryClip(android.content.ClipData.newPlainText("metadados", report))
                android.widget.Toast.makeText(ctx, "Copiado (só o texto, sem a imagem).", android.widget.Toast.LENGTH_SHORT).show()
            }, Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium) { Icon(Icons.Rounded.ContentCopy, null); Spacer(Modifier.width(8.dp)); Text("Copiar resultado") }
        }
    }
}

/** Lê até encher [b] (InputStream.readNBytes só existe a partir do Android 13). */
private fun java.io.InputStream.readNBytesCompat(b: ByteArray): Int {
    var n = 0
    while (n < b.size) { val r = read(b, n, b.size - n); if (r < 0) break; n += r }
    return n
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun SiteRow(s: BrowserStore.Site, icon: androidx.compose.ui.graphics.vector.ImageVector, onOpen: () -> Unit, onRemove: () -> Unit) {
    var confirm by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().combinedClickable(onClick = onOpen, onLongClick = { confirm = true }).padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, Modifier.size(18.dp)); Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(s.title.ifBlank { Extract.host(s.url) }, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
            Text(s.url, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (confirm) TextButton({ confirm = false; onRemove() }) { Text("Remover") }
    }
}
