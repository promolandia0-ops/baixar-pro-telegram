package br.geracaoai.baixartg.ui

import android.Manifest
import android.content.ClipboardManager
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.automirrored.rounded.Logout
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import br.geracaoai.baixartg.BuildConfig
import br.geracaoai.baixartg.Prefs
import br.geracaoai.baixartg.core.*
import br.geracaoai.baixartg.tg.Td
import kotlinx.coroutines.launch
import org.drinkless.tdlib.TdApi
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class Tab(val label: String, val icon: ImageVector) {
    HOME("Início", Icons.Rounded.Home), BROWSER("Navegador", Icons.Rounded.Public),
    SITE("Varrer tudo", Icons.Rounded.TravelExplore), PAGE("Filtrar", Icons.Rounded.FilterAlt),
    QUEUE("Fila", Icons.Rounded.Downloading), HIST("Histórico", Icons.Rounded.History)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainShell(shared: MutableState<String?>, openTab: MutableState<String?>) {
    var tab by rememberSaveable { mutableStateOf(Tab.HOME) }
    var prevTab by rememberSaveable { mutableStateOf(Tab.HOME) }
    var settings by rememberSaveable { mutableStateOf(false) }
    fun goTab(t: Tab) { if (t != tab) { prevTab = tab; tab = t } }
    val homeText = rememberSaveable { mutableStateOf("") }
    LaunchedEffect(Unit) { Jobs.syncTelegram(auto = true) }
    LaunchedEffect(shared.value) { shared.value?.let { homeText.value = it; tab = Tab.HOME; shared.value = null } }
    val phase by Jobs.phase.collectAsState()
    val items by Jobs.items.collectAsState()
    val active = items.count { it.st == St.DOWN || it.st == St.UP }

    var dedupe by rememberSaveable { mutableStateOf(false) }
    // toque na notificação da fila: abre a aba Fila (antes o extra "tab" era ignorado)
    LaunchedEffect(openTab.value) { if (openTab.value == "queue") { settings = false; dedupe = false; goTab(Tab.QUEUE); openTab.value = null } }
    if (dedupe) { BackHandler { dedupe = false }; DedupeScreen { dedupe = false }; return }
    if (settings) { BackHandler { settings = false }; SettingsScreen({ settings = false }) { settings = false; dedupe = true }; return }
    Scaffold(
        topBar = {
            if (tab != Tab.BROWSER) TopAppBar(title = {
                Column { Text(tab.label, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                    Text("Baixar pro Telegram", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) } },
                actions = { IconButton({ dedupe = true }) { Icon(Icons.Rounded.DeleteSweep, "Limpar repetidos") }
                    IconButton({ settings = true }) { Icon(Icons.Rounded.Settings, "Configurações") } },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background))
        },
        bottomBar = {
            Column {
                ActivityBar(phase) { goTab(Tab.QUEUE) }
                NavigationBar {
                    Tab.entries.forEach { t ->
                        NavigationBarItem(selected = tab == t, onClick = { goTab(t) }, label = { Text(t.label, maxLines = 1) },
                            icon = { if (t == Tab.QUEUE && (items.isNotEmpty())) BadgedBox(badge = { Badge { Text(if (active > 0) "$active" else "${items.size}") } }) { Icon(t.icon, null) } else Icon(t.icon, null) })
                    }
                }
            }
        }
    ) { pad ->
        Box(Modifier.fillMaxSize().padding(pad)) {
            // Navegador sempre composto: trocar de aba só esconde, a mesma instância do WebView continua viva
            Box(Modifier.fillMaxSize()) {
                BrowserScreen(visible = tab == Tab.BROWSER, onLeaveTab = { tab = prevTab }) { u, site ->
                    if (site) { Handoff.site.value = u; goTab(Tab.SITE) } else { Handoff.page.value = u; goTab(Tab.PAGE) }
                }
            }
            if (tab != Tab.BROWSER) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    AnimatedContent(tab, transitionSpec = { fadeIn() togetherWith fadeOut() }, label = "tab") { t ->
                        when (t) {
                            Tab.HOME -> HomeTab(homeText) { goTab(Tab.QUEUE) }
                            Tab.BROWSER -> {}
                            Tab.SITE -> SiteTab { goTab(Tab.QUEUE) }
                            Tab.PAGE -> PageTab()
                            Tab.QUEUE -> QueueTab()
                            Tab.HIST -> HistoryTab { goTab(Tab.QUEUE) }
                        }
                    }
                }
            }
        }
    }
}

/** Barra fina acima do menu enquanto algo roda: status + Parar, visível em qualquer aba. */
@Composable
fun ActivityBar(phase: Phase, onOpen: () -> Unit) {
    val status by Jobs.status.collectAsState(); val crawl by Jobs.crawl.collectAsState(); val stopping by Jobs.stopping.collectAsState()
    AnimatedVisibility(phase == Phase.CRAWLING || phase == Phase.RUNNING) {
        Surface(color = MaterialTheme.colorScheme.primaryContainer) {
            Row(Modifier.fillMaxWidth().clickable(onClick = onOpen).padding(start = 16.dp, end = 8.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onPrimaryContainer)
                Spacer(Modifier.width(12.dp))
                Text(if (phase == Phase.CRAWLING) "${crawl.method.ifBlank { "Procurando" }}: ${crawl.pagesDone} páginas • ${crawl.found} mídias" else status.ifBlank { "Baixando e enviando…" },
                    Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onPrimaryContainer)
                TextButton({ Jobs.stop() }, enabled = !stopping) { Icon(Icons.Rounded.Stop, null, Modifier.size(18.dp)); Spacer(Modifier.width(4.dp)); Text(if (stopping) "Parando…" else "Parar") }
            }
        }
    }
}

// ---------------- componentes ----------------

@Composable
fun Section(title: String, sub: String? = null, icon: ImageVector? = null) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(bottom = 4.dp)) {
        if (icon != null) { Surface(shape = CircleShape, color = MaterialTheme.colorScheme.primaryContainer) { Icon(icon, null, Modifier.padding(10.dp).size(22.dp), tint = MaterialTheme.colorScheme.onPrimaryContainer) }; Spacer(Modifier.width(14.dp)) }
        Column { Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            if (sub != null) Text(sub, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
}

@Composable
fun LinkField(value: String, onChange: (String) -> Unit, enabled: Boolean, multi: Boolean = false, label: String = "Link") {
    val ctx = LocalContext.current
    OutlinedTextField(value, onChange, label = { Text(label) }, placeholder = { Text(if (multi) "https://site.com/video1\nhttps://site.com/video2" else "https://exemplo.com") },
        singleLine = !multi, minLines = if (multi) 3 else 1, maxLines = if (multi) 8 else 1, enabled = enabled,
        leadingIcon = { Icon(Icons.Rounded.Link, null) },
        trailingIcon = {
            if (value.isNotEmpty()) IconButton({ onChange("") }, enabled = enabled) { Icon(Icons.Rounded.Close, "Limpar") }
            else IconButton({ ctx.getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.text?.toString()?.let { onChange(it.trim()) } }, enabled = enabled) { Icon(Icons.Rounded.ContentPaste, "Colar") }
        },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), shape = MaterialTheme.shapes.medium, modifier = Modifier.fillMaxWidth())
}

@Composable
fun BigButton(text: String, icon: ImageVector, enabled: Boolean, onClick: () -> Unit) {
    Button(onClick, enabled = enabled, shape = MaterialTheme.shapes.medium, modifier = Modifier.fillMaxWidth().height(54.dp)) {
        Icon(icon, null); Spacer(Modifier.width(10.dp)); Text(text, style = MaterialTheme.typography.titleSmall) }
}

/** Copia o relatório da última busca (sem links/domínios) para colar no chat. */
@Composable
fun DiagButton(always: Boolean = false) {
    val rep by Jobs.diagReport.collectAsState(); val ctx = LocalContext.current
    if (rep.isBlank() && !always) return
    OutlinedButton(onClick = {
        val cm = ctx.getSystemService(ClipboardManager::class.java)
        val full = listOf(rep, BrowserDiag.report(), br.geracaoai.baixartg.core.CrashLog.report()).filter { it.isNotBlank() }.joinToString("\n")
        cm?.setPrimaryClip(android.content.ClipData.newPlainText("diagnóstico", full))
        Toast.makeText(ctx, "Diagnóstico copiado (sem links). Cole no chat.", Toast.LENGTH_SHORT).show()
    }, modifier = Modifier.fillMaxWidth()) { Icon(Icons.Rounded.ContentCopy, null); Spacer(Modifier.width(8.dp)); Text("Copiar diagnóstico") }
}

@Composable
fun InfoCard(text: String, icon: ImageVector = Icons.Rounded.Info, tone: Int = 0) {
    val (bg, fg) = when (tone) { 1 -> MaterialTheme.colorScheme.errorContainer to MaterialTheme.colorScheme.onErrorContainer
        2 -> MaterialTheme.colorScheme.tertiaryContainer to MaterialTheme.colorScheme.onTertiaryContainer
        else -> MaterialTheme.colorScheme.secondaryContainer to MaterialTheme.colorScheme.onSecondaryContainer }
    Surface(color = bg, shape = MaterialTheme.shapes.medium, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) { Icon(icon, null, tint = fg, modifier = Modifier.size(20.dp)); Spacer(Modifier.width(12.dp)); Text(text, color = fg, style = MaterialTheme.typography.bodyMedium) }
    }
}

@Composable
fun ScanProgress() {
    val crawl by Jobs.crawl.collectAsState()
    OutlinedCard(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium) { Column(Modifier.padding(16.dp)) {
        Text(crawl.method.ifBlank { "Procurando…" }, style = MaterialTheme.typography.titleSmall)
        Spacer(Modifier.height(10.dp))
        val tot = (crawl.pagesDone + crawl.queued).coerceAtLeast(1)
        LinearProgressIndicator(progress = { crawl.pagesDone.toFloat() / tot }, Modifier.fillMaxWidth().height(6.dp), strokeCap = androidx.compose.ui.graphics.StrokeCap.Round)
        Spacer(Modifier.height(10.dp))
        Row { Stat("${crawl.pagesDone}", "páginas lidas", Modifier.weight(1f)); Stat("${crawl.queued}", "na fila", Modifier.weight(1f)); Stat("${crawl.found}", "mídias", Modifier.weight(1f)) }
        if (crawl.cards > 0 || crawl.searchPages > 0 || crawl.failed > 0) {
            Spacer(Modifier.height(8.dp))
            Text(
                listOfNotNull(
                    crawl.searchPages.takeIf { it > 0 }?.let { "$it págs. de busca" },
                    crawl.cards.takeIf { it > 0 }?.let { "$it cards" },
                    crawl.resolved.takeIf { it > 0 }?.let { "$it resolvidos" },
                    crawl.failed.takeIf { it > 0 }?.let { "$it sem stream" },
                ).joinToString(" • "),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Spacer(Modifier.height(6.dp))
        Text(crawl.detail.ifBlank { crawl.current }, style = MaterialTheme.typography.bodySmall, maxLines = 3, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
    } }
}

@Composable
fun Stat(v: String, l: String, m: Modifier) = Column(m) { Text(v, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold); Text(l, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }

private val listPad = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 24.dp)

// ---------------- Início ----------------

@Composable
fun HomeTab(text: MutableState<String>, goQueue: () -> Unit) {
    val phase by Jobs.phase.collectAsState(); val busy = phase == Phase.CRAWLING || phase == Phase.RUNNING
    val magnets = remember(text.value) { br.geracaoai.baixartg.core.Magnet.achar(text.value) }
    val links = remember(text.value) { Jobs.parseLinks(text.value.replace(Regex("""magnet:\?[^\s"'<>]+""", RegexOption.IGNORE_CASE), " ")) }
    val ctxHome = androidx.compose.ui.platform.LocalContext.current
    LazyColumn(Modifier.fillMaxSize(), contentPadding = listPad, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        // Atalho só para o X/Twitter: cola o link do post e baixa o vídeo direto (sem login)
        item {
            var xLink by rememberSaveable { mutableStateOf("") }
            val ehX = br.geracaoai.baixartg.core.Twitter.ehPost(xLink.trim())
            OutlinedCard(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Vídeos do X (Twitter)", style = MaterialTheme.typography.titleSmall)
                    OutlinedTextField(xLink, { xLink = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Link do post do X") },
                        placeholder = { Text("https://x.com/usuario/status/…") })
                    if (xLink.isNotBlank() && !ehX) Text("Cole o link de um post (tem /status/ no endereço).", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    Button({ Jobs.startScan(listOf(xLink.trim()), Jobs.Mode.LINKS, true); xLink = ""; goQueue() }, Modifier.fillMaxWidth(), enabled = ehX && !busy) {
                        Icon(Icons.Rounded.Download, null); Spacer(Modifier.width(8.dp)); Text("Baixar do X")
                    }
                    Text("Sem login: pega o vídeo do post na maior qualidade (inclusive post marcado como sensível) e manda pro Telegram.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        if (magnets.isNotEmpty()) item {
            BigButton(if (magnets.size > 1) "Baixar ${magnets.size} torrents (magnet)" else "Baixar torrent (magnet)", Icons.Rounded.Download, true) {
                magnets.forEach { br.geracaoai.baixartg.core.Magnet.adicionar(ctxHome, it) }
                text.value = text.value.replace(Regex("""magnet:\?[^\s"'<>]+""", RegexOption.IGNORE_CASE), "").trim()
                goQueue()
            }
            Spacer(Modifier.height(6.dp))
            Text("Baixa os vídeos do torrent no celular, manda pro Telegram e apaga do celular. A velocidade depende de quantas pessoas têm o arquivo (seeds).",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        item { Section("Baixar vídeos", "Cole um ou vários links (um por linha). Qualidade original, sem compressão. Se o link for uma listagem de vídeos, o app abre cada card e pega o vídeo (nunca a capa). Só vídeos — fotos não entram.", Icons.Rounded.Download) }
        item { LinkField(text.value, { text.value = it }, !busy, multi = true, label = "Links dos vídeos ou páginas") }
        item {
            BigButton(if (links.size > 1) "Baixar ${links.size} links" else "Baixar", Icons.Rounded.Download, !busy && links.isNotEmpty()) {
                Jobs.startScan(links, Jobs.Mode.LINKS, Prefs.autoSend); goQueue() }
            Spacer(Modifier.height(6.dp))
            Text(if (Prefs.autoSend) "Os vídeos encontrados vão direto para as suas Mensagens Salvas." else "Envio automático desligado: confira a lista na Fila e toque em “Baixar e enviar”.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (busy) item { InfoCard("Há uma tarefa em andamento. Acompanhe na aba Fila.", Icons.Rounded.HourglassTop) }
        item { Spacer(Modifier.height(4.dp)); HowTo() }
    }
}

@Composable
fun HowTo() {
    OutlinedCard(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium) { Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("Como funciona", style = MaterialTheme.typography.titleSmall)
        Tip(Icons.Rounded.Download, "Início", "baixa os vídeos dos links colados; se for listagem, abre cada card e pega o vídeo real.")
        Tip(Icons.Rounded.TravelExplore, "Varrer tudo", "com um nome tenta a busca do site, senão varre o domínio; mostra só os vídeos que batem no título para você confirmar.")
        Tip(Icons.Rounded.FilterAlt, "Filtrar", "pega os vídeos desta página; se for uma listagem, abre cada vídeo e baixa o vídeo (não a miniatura).")
        Tip(Icons.Rounded.Public, "Navegador", "entre na sua conta do site; os downloads usam essa sessão.")
        Tip(Icons.Rounded.Cloud, "MEGA", "cole um link público do MEGA no Início e os vídeos vão para o Telegram.")
        Tip(Icons.Rounded.Lock, "Segundo plano", "pode bloquear a tela; “Parar” interrompe na hora.")
    } }
}
@Composable fun Tip(i: ImageVector, t: String, d: String) = Row(verticalAlignment = Alignment.Top) {
    Icon(i, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary); Spacer(Modifier.width(10.dp))
    Text(buildString { append(t); append(": "); append(d) }, style = MaterialTheme.typography.bodyMedium) }

// ---------------- Varrer tudo ----------------

@Composable
fun SiteTab(goQueue: () -> Unit) {
    val phase by Jobs.phase.collectAsState(); val mode by Jobs.mode.collectAsState(); val status by Jobs.status.collectAsState(); val items by Jobs.items.collectAsState()
    val busy = phase == Phase.CRAWLING || phase == Phase.RUNNING
    var url by rememberSaveable { mutableStateOf(Prefs.lastUrl) }
    var name by rememberSaveable { mutableStateOf("") }
    LaunchedEffect(Handoff.site.value) { Handoff.site.value?.let { url = it; Handoff.site.value = null } }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = listPad, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        item { Section("Varrer o site inteiro", "Cole o link do site e, embaixo, o nome ou título do vídeo (ex.: parte do título). Com um nome, o app tenta primeiro a busca do próprio site e só faz a varredura completa se a busca não achar nada. A lista aparece para você confirmar antes de enviar.", Icons.Rounded.TravelExplore) }
        item { LinkField(url, { url = it }, !busy, label = "Link do site") }
        item {
            OutlinedTextField(name, { name = it }, label = { Text("Nome ou título") }, placeholder = { Text("ex.: parte do título ou do nome") }, singleLine = true,
                enabled = !busy, leadingIcon = { Icon(Icons.Rounded.Search, null) }, shape = MaterialTheme.shapes.medium,
                trailingIcon = { if (name.isNotEmpty()) IconButton({ name = "" }, enabled = !busy) { Icon(Icons.Rounded.Close, "Limpar") } },
                modifier = Modifier.fillMaxWidth())
            Spacer(Modifier.height(4.dp))
            Text("Com um nome, o app usa a busca do site e inclui todos os resultados (não só os que repetem o nome no texto ao lado). Na varredura completa, a palavra inteira é obrigatória (“vídeo” não traz “vídeos”). Nada é enviado até você conferir a lista.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(8.dp))
            Text("Só vídeos. Capas e miniaturas dos players nunca entram.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(8.dp))
            PhotosToggle(!busy)
        }
        item {
            BigButton("Buscar", Icons.Rounded.Search, !busy && url.isNotBlank() && name.isNotBlank()) { Jobs.startScan(listOf(url), Jobs.Mode.SITE, false, name) }
            Spacer(Modifier.height(8.dp))
            FilledTonalButton({ Jobs.startScan(listOf(url), Jobs.Mode.SITE, true, "") }, enabled = !busy && url.isNotBlank(), modifier = Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium) {
                Icon(Icons.Rounded.TravelExplore, null); Spacer(Modifier.width(8.dp)); Text("Varrer o site inteiro")
            }
            Spacer(Modifier.height(6.dp))
            Text("Limite: até ${Prefs.maxPages} páginas, profundidade ${Prefs.depth}, só o mesmo domínio (mude em Configurações).", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (mode == Jobs.Mode.SITE) {
            if (phase == Phase.CRAWLING) item { ScanProgress() }
            if (status.isNotBlank() && phase != Phase.CRAWLING) { item { InfoCard(status) }; item { DiagButton() } }
            val onlyPhotos = BrowserDetect.mode.intValue == 1
            if (items.isNotEmpty()) {
                if (phase != Phase.CRAWLING && !onlyPhotos) item {
                    val sel = items.count { it.sel && it.st != St.DONE && it.f.kind != Kind.PHOTO }
                    val named = name.isNotBlank()
                    BigButton(
                        if (sel == 0) "Tudo enviado ✓" else if (named) "Baixar e enviar ($sel)" else "Baixar todos ($sel)",
                        Icons.AutoMirrored.Rounded.Send, sel > 0 && (phase == Phase.LIST || phase == Phase.IDLE)
                    ) {
                        if (!named) Jobs.selectAll(true)
                        Jobs.sendVideos(); goQueue()
                    }
                    Spacer(Modifier.height(8.dp))
                    FilledTonalButton(goQueue, Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium) { Icon(Icons.Rounded.Downloading, null); Spacer(Modifier.width(8.dp)); Text("Ver na Fila") }
                    Spacer(Modifier.height(8.dp))
                }
                // enviados / na fila somem daqui (acompanhe na Fila); só fica o que ainda não foi mandado
                val open = if (onlyPhotos) emptyList() else items.filter { it.f.kind != Kind.PHOTO && !it.sent && it.st != St.DONE && it.st !in setOf(St.DOWN, St.READY, St.UP) && !(phase == Phase.RUNNING && it.sel) }
                val gone = if (onlyPhotos) 0 else items.count { it.f.kind != Kind.PHOTO } - open.size
                if (gone > 0) item { Text("$gone vídeo(s) já enviados ou na fila — veja na Fila.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                items(open.take(400), key = { it.id }) { it -> ItemRow(it, phase == Phase.LIST || phase == Phase.IDLE) }
                if (open.size > 400) item { Text("Mostrando 400 de ${open.size}. Abra a Fila para o restante.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                photosSection(phase)
            }
        }
    }
}

// ---------------- Filtrar ----------------

@Composable
fun PageTab() {
    val phase by Jobs.phase.collectAsState(); val mode by Jobs.mode.collectAsState(); val status by Jobs.status.collectAsState()
    val busy = phase == Phase.CRAWLING || phase == Phase.RUNNING
    var url by rememberSaveable { mutableStateOf("") }
    LaunchedEffect(Handoff.page.value) { Handoff.page.value?.let { url = it; Handoff.page.value = null } }
    val query = rememberSaveable { mutableStateOf("") }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = listPad, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item { Section("Só os vídeos desta página", "Cole o link de uma página ou de uma listagem. Se for uma grade de vídeos, o app abre cada card e pega o vídeo real — nunca a capa. Se for a página de um único vídeo, tenta o HTML, o servidor yt-dlp e o player na WebView. Só vídeos.", Icons.Rounded.FilterAlt) }
        item { LinkField(url, { url = it }, !busy, label = "Link da página") }
        item { PhotosToggle(!busy) }
        item { BigButton("Buscar vídeos desta página", Icons.Rounded.Search, !busy && url.isNotBlank()) { Jobs.startScan(listOf(url), Jobs.Mode.PAGE, false) } }
        if (mode == Jobs.Mode.PAGE) {
            if (phase == Phase.CRAWLING) item { ScanProgress() }
            if (status.isNotBlank() && phase != Phase.CRAWLING) { item { InfoCard(status) }; item { DiagButton() } }
            if (BrowserDetect.mode.intValue != 1) itemsPanel(query, showSend = true, videosOnly = true)
            photosSection(phase)
        }
    }
}

@Composable
fun PhotosToggle(enabled: Boolean) {
    val mm by BrowserDetect.mode
    Column {
        Text("O que baixar", style = MaterialTheme.typography.bodyLarge)
        MediaModeSelector(mm) { if (enabled) BrowserDetect.setMode(it) }
        Text("Fotos = fotos de verdade postadas na página (ex.: diagramas). Nunca capas ou miniaturas de vídeo.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Seção "Fotos" (separada dos vídeos): marcar todos, desmarcar e baixar só as fotos. */
fun LazyListScope.photosSection(phase: Phase) {
    item(key = "photos") {
        val items by Jobs.items.collectAsState()
        val ph = items.filter { it.f.kind == Kind.PHOTO && !it.sent && it.st != St.DONE && it.st !in setOf(St.DOWN, St.READY, St.UP) && !(phase == Phase.RUNNING && it.sel) }
        if (ph.isEmpty()) return@item
        val editable = phase == Phase.LIST || phase == Phase.IDLE
        val sel = ph.count { it.sel }
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            HorizontalDivider()
            Text("Fotos (${ph.size}) • $sel marcadas", style = MaterialTheme.typography.titleMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton({ Jobs.selectPhotos(true) }, enabled = editable && sel < ph.size, modifier = Modifier.weight(1f)) { Text("Marcar todos", maxLines = 1) }
                OutlinedButton({ Jobs.selectPhotos(false) }, enabled = editable && sel > 0, modifier = Modifier.weight(1f)) { Text("Desmarcar todos", maxLines = 1) }
            }
            Button({ Jobs.sendPhotos() }, Modifier.fillMaxWidth(), enabled = editable && sel > 0) { Icon(Icons.Rounded.Download, null); Spacer(Modifier.width(8.dp)); Text("Baixar marcados ($sel)") }
            ph.take(300).forEach { key("ph" + it.id) { ItemRow(it, editable) } }
        }
    }
}

// ---------------- Fila ----------------

@Composable
fun QueueTab() {
    val items by Jobs.items.collectAsState(); val phase by Jobs.phase.collectAsState(); val status by Jobs.status.collectAsState()
    val query = rememberSaveable { mutableStateOf("") }
    val pItems by Pipeline.items.collectAsState()
    val pFilter = rememberSaveable { mutableStateOf(0) }
    val mJobs by br.geracaoai.baixartg.core.Magnet.jobs.collectAsState()
    LazyColumn(Modifier.fillMaxSize(), contentPadding = listPad, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (mJobs.isNotEmpty()) {
            item(key = "mag-head") {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Torrents (magnet)", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                    TextButton({ br.geracaoai.baixartg.core.Magnet.limparFeitos() }) { Text("Limpar concluídos") }
                }
            }
            items(mJobs, key = { "mag" + it.id }) { j -> MagnetRow(j) }
        }
        if (pItems.isNotEmpty()) pipelinePanel(pItems, pFilter)
        if (items.isEmpty()) {
            if (pItems.isEmpty()) item { if (phase == Phase.CRAWLING) ScanProgress() else EmptyState(Icons.Rounded.Downloading, "Fila vazia", "Cole um link em Início, Varrer tudo ou Filtrar.") }
        } else {
            item { QueueSummary(items, phase) }
            if (phase == Phase.CRAWLING) item { ScanProgress() }
            if (status.isNotBlank() && phase == Phase.LIST) { item { InfoCard(status) }; item { DiagButton() } }
            itemsPanel(query, showSend = true)
        }
    }
}

/** Fila de envio do Navegador (persistente, em segundo plano). */
private fun pipeGroup(st: Pipeline.PS) = when (st) {
    Pipeline.PS.RESOLVING, Pipeline.PS.DOWN, Pipeline.PS.UP -> 1
    Pipeline.PS.WAIT, Pipeline.PS.READY -> 2
    Pipeline.PS.DONE -> 3
    Pipeline.PS.FAIL -> 4
    Pipeline.PS.SKIP -> 7
    Pipeline.PS.ANALYZE, Pipeline.PS.ANALYZING -> 8
    Pipeline.PS.CANCEL -> 9
}

private fun isPhotoItem(t: Pipeline.PItem) = t.photo || t.f?.kind == Kind.PHOTO

fun LazyListScope.pipelinePanel(l: List<Pipeline.PItem>, filter: MutableState<Int>) {
    item(key = "pipe-head") {
        val paused by Pipeline.paused.collectAsState(); val running by Pipeline.running.collectAsState()
        val done = l.count { it.st == Pipeline.PS.DONE }; val fail = l.count { it.st == Pipeline.PS.FAIL }
        val waiting = l.count { it.st == Pipeline.PS.WAIT || it.st == Pipeline.PS.READY }
        val resolving = l.count { it.st == Pipeline.PS.RESOLVING }
        val downs = l.count { it.st == Pipeline.PS.DOWN }; val ups = l.count { it.st == Pipeline.PS.UP }
        val analyzing = l.count { it.st == Pipeline.PS.ANALYZE || it.st == Pipeline.PS.ANALYZING }
        val skip = l.count { it.st == Pipeline.PS.SKIP }; val cancel = l.count { it.st == Pipeline.PS.CANCEL }
        val activeNow = resolving + downs + ups
        val active = l.any { !Pipeline.isFinal(it.st) }
        val nPhotos = l.count { isPhotoItem(it) }; val nVideos = l.size - nPhotos
        var confirm by remember { mutableStateOf(false) }
        var clearWhich by remember { mutableStateOf("") }
        ElevatedCard(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium) { Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Fila de envio do Navegador", style = MaterialTheme.typography.titleMedium)
            Row { Stat("$done", "enviados", Modifier.weight(1f)); Stat("${waiting + activeNow}", "ativos/fila", Modifier.weight(1f)); Stat("${fail + analyzing}", "falharam", Modifier.weight(1f))
                if (skip > 0) Stat("$skip", "pulados", Modifier.weight(1f).clickable { filter.value = 7 }) }
            if (skip > 0) Text("Pulados = baixados mas não enviados: parecem um vídeo já enviado, ou estão abaixo da qualidade mínima (Ajustes). Toque em \"pulados\" pra ver o motivo; \"Enviar os pulados mesmo assim\" ignora as duas regras.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text("$nVideos vídeo${if (nVideos == 1) "" else "s"} • $nPhotos foto${if (nPhotos == 1) "" else "s"}", style = MaterialTheme.typography.bodyMedium)
            LinearProgressIndicator(progress = { if (l.isEmpty()) 0f else (done + fail + skip + cancel).toFloat() / l.size }, Modifier.fillMaxWidth().height(6.dp), strokeCap = androidx.compose.ui.graphics.StrokeCap.Round)
            Text("$done de ${l.size} enviados" +
                (if (resolving > 0) " • abrindo $resolving" else "") +
                (if (downs > 0) " • baixando $downs" else "") +
                (if (ups > 0) " • enviando $ups" else "") +
                (if (waiting > 0) " • $waiting na fila" else "") +
                (if (analyzing > 0) " • $analyzing em análise" else "") +
                (if (fail > 0) " • $fail falharam" else "") +
                (if (skip > 0) " • $skip pulados" else "") +
                (if (cancel > 0) " • $cancel cancelados" else "") +
                (if (paused) " • PAUSADO" else if (running) " • ativo" else ""),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (paused) Button({ Pipeline.resume() }, Modifier.weight(1f), enabled = active) { Text("Retomar") }
                else FilledTonalButton({ Pipeline.pause() }, Modifier.weight(1f), enabled = active) { Text("Pausar") }
                OutlinedButton({ confirm = true }, Modifier.weight(1f), enabled = active) { Text("Cancelar tudo", maxLines = 1) }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (fail + analyzing > 0) FilledTonalButton({ Pipeline.retryFailed() }, Modifier.weight(1f)) { Text("Reenviar falhas", maxLines = 1) }
                OutlinedButton({ clearWhich = "menu" }, Modifier.weight(1f)) { Text("Limpar", maxLines = 1) }
            }
            if (skip > 0) {
                FilledTonalButton({ Pipeline.forceSendAllSkipped() }, Modifier.fillMaxWidth()) { Text("Enviar os pulados mesmo assim", maxLines = 1) }
            }
        } }
        if (confirm) AlertDialog(onDismissRequest = { confirm = false }, title = { Text("Cancelar tudo?") },
            text = { Text("Os vídeos que ainda não foram enviados saem da fila e voltam a aparecer no navegador.") },
            confirmButton = { TextButton({ confirm = false; Pipeline.cancelAll() }) { Text("Cancelar tudo") } },
            dismissButton = { TextButton({ confirm = false }) { Text("Voltar") } })
        if (clearWhich.isNotEmpty()) ClearQueueDialog(clearWhich, l, { clearWhich = it }, { clearWhich = "" })
    }
    // contagem por grupo numa passada só (rápido com milhares de itens)
    val cnt = IntArray(10); for (t in l) { cnt[pipeGroup(t.st)]++; if (isPhotoItem(t)) cnt[6]++ else cnt[5]++ }
    cnt[0] = l.size
    item(key = "pipe-chips") { PipeChips(filter, cnt) }
    val f = filter.value
    val shown = if (f == 0) {
        // Todos: o que está andando primeiro, depois a ordem da fila
        val a = ArrayList<Pipeline.PItem>(l.size); l.filterTo(a) { pipeGroup(it.st) == 1 }; l.filterTo(a) { pipeGroup(it.st) != 1 }; a
    } else if (f == 5) l.filter { !isPhotoItem(it) } else if (f == 6) l.filter { isPhotoItem(it) } else l.filter { pipeGroup(it.st) == f }
    if (shown.isEmpty()) item(key = "pipe-empty") { Text("Nada aqui.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    // Falhas: o diagnóstico de cada uma aparece na tela, pronto para copiar (sem nomes nem links)
    if (f == 4 && shown.isNotEmpty()) item(key = "fail-diag") { FailDiagPanel(shown) }
    else items(shown, key = { "pq" + it.id }, contentType = { "pipe" }) { t -> PipeRow(t) }
}

@Composable
private fun FailDiagPanel(items: List<Pipeline.PItem>) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val todo = remember(items.map { it.id }) { items.take(20) }
    val reports = remember(todo.map { it.id }) { mutableStateMapOf<Long, String>() }
    var left by remember(todo.map { it.id }) { mutableStateOf(todo.size) }
    LaunchedEffect(todo.map { it.id }) {
        val gate = kotlinx.coroutines.sync.Semaphore(3)
        kotlinx.coroutines.coroutineScope {
            todo.forEachIndexed { i, t ->
                launch {
                    gate.acquire()
                    try {
                        reports[t.id] = "analisando (testando o link agora)…"
                        reports[t.id] = try { FailDoctor.diagnose(t, i + 1) } catch (e: Exception) {
                            if (e is kotlinx.coroutines.CancellationException) throw e
                            "— falha ${i + 1} —\nnão consegui analisar: ${e.javaClass.simpleName}"
                        }
                    } finally { gate.release(); left-- }
                }
            }
        }
    }
    val cs = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Diagnóstico de cada falha", style = MaterialTheme.typography.titleSmall)
                Text(if (left > 0) "Testando agora… faltam $left" else "Pronto. Sem nomes nem links (sites viram códigos).", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
            }
            if (left > 0) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            TextButton({ copy(ctx, todo.joinToString("\n\n") { reports[it.id] ?: "" }, "${todo.size} diagnóstico(s) copiado(s). Cole no chat.") }) { Text("Copiar todos") }
        }
        if (items.size > todo.size) Text("Mostrando as ${todo.size} falhas mais recentes de ${items.size}.", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
        todo.forEach { t ->
            Surface(color = cs.surfaceContainerLow, shape = MaterialTheme.shapes.medium, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    Text(reports[t.id] ?: "esperando para analisar…", style = MaterialTheme.typography.bodySmall, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace)
                    Row {
                        TextButton({ copy(ctx, reports[t.id] ?: "", "Diagnóstico copiado. Cole no chat.") }) { Text("Copiar") }
                        TextButton({ Pipeline.retry(t.id) }) { Text("Reenviar") }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PipeChips(filter: MutableState<Int>, cnt: IntArray) {
    val names = listOf("Todos", "Em andamento", "Na fila", "Enviados", "Falhas", "Vídeos", "Fotos", "Pulados", "Em análise", "Cancelados")
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        names.forEachIndexed { i, n ->
            FilterChip(selected = filter.value == i, onClick = { filter.value = i }, label = { Text("$n (${cnt[i]})", maxLines = 1) })
        }
    }
}

private fun speedTxt(b: Long): String = if (b <= 0) "" else if (b >= 1 shl 20) " (%.1f MB/s)".format(b / 1048576.0) else " (%.0f KB/s)".format(b / 1024.0)

@Composable
fun PipeRow(t: Pipeline.PItem) {
    val cs = MaterialTheme.colorScheme
    Surface(color = cs.surfaceContainerLow, shape = MaterialTheme.shapes.medium, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(t.title.ifBlank { t.page }, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                val pct = (t.prog * 100).toInt().coerceIn(0, 100)
                Text(when (t.st) {
                    Pipeline.PS.WAIT -> "aguardando" + (if (t.msg.isNotBlank()) " • " + t.msg else "")
                    Pipeline.PS.RESOLVING -> "abrindo página…" + (if (t.msg.isNotBlank()) " • " + t.msg else "")
                    Pipeline.PS.READY -> "aguardando (vídeo já encontrado)" + (if (t.msg.isNotBlank()) " • " + t.msg else "")
                    Pipeline.PS.DOWN -> if (t.prog >= 1f) (t.msg.ifBlank { "baixado, esperando envio" }) else "baixando " + (if (t.prog > 0f) "$pct%" else "") + speedTxt(t.speed) + (if (t.msg.isNotBlank()) " • " + t.msg else "")
                    Pipeline.PS.UP -> if (t.msg.startsWith("Esperando")) t.msg else "enviando $pct%" + speedTxt(t.speed)
                    Pipeline.PS.DONE -> "enviado" + (if (t.msg.isNotBlank()) " • " + t.msg else "")
                    Pipeline.PS.FAIL -> "falhou: " + t.msg.ifBlank { "erro" }
                    Pipeline.PS.SKIP -> (if (t.msg.startsWith("qualidade")) "qualidade baixa (não enviado) • " else "repetido (não enviado) • ") + t.msg
                    Pipeline.PS.ANALYZE, Pipeline.PS.ANALYZING -> "em análise: " + t.msg.ifBlank { "tentando de outro jeito" }
                    Pipeline.PS.CANCEL -> "cancelado" + (if (t.msg.isNotBlank() && t.msg != "cancelado") " • " + t.msg else "")
                }, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall,
                    color = when (t.st) { Pipeline.PS.FAIL, Pipeline.PS.ANALYZE, Pipeline.PS.ANALYZING -> cs.error; Pipeline.PS.DONE -> cs.primary; Pipeline.PS.CANCEL -> cs.onSurfaceVariant; else -> cs.onSurfaceVariant })
                if ((t.st == Pipeline.PS.DOWN || t.st == Pipeline.PS.UP) && t.prog > 0f) {
                    Spacer(Modifier.height(4.dp)); LinearProgressIndicator(progress = { t.prog }, Modifier.fillMaxWidth())
                } else if (t.st == Pipeline.PS.RESOLVING || t.st == Pipeline.PS.ANALYZING || ((t.st == Pipeline.PS.DOWN || t.st == Pipeline.PS.UP) && t.prog <= 0f)) {
                    Spacer(Modifier.height(4.dp)); LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            }
            if (t.st == Pipeline.PS.FAIL || t.st == Pipeline.PS.ANALYZE) TextButton({ Pipeline.retry(t.id) }) { Text("Reenviar") }
            if (t.st == Pipeline.PS.SKIP) TextButton({ Pipeline.forceSend(t.id) }) { Text("Enviar mesmo assim") }
            if (t.st == Pipeline.PS.CANCEL) TextButton({ Pipeline.retry(t.id) }) { Text("Reenviar") }
            if (t.st in setOf(Pipeline.PS.WAIT, Pipeline.PS.READY, Pipeline.PS.RESOLVING, Pipeline.PS.DOWN, Pipeline.PS.UP, Pipeline.PS.ANALYZE, Pipeline.PS.ANALYZING))
                TextButton({ Pipeline.cancel(t.id) }) { Text("Cancelar") }
        }
    }
}

@Composable
private fun ClearQueueDialog(which: String, l: List<Pipeline.PItem>, setWhich: (String) -> Unit, close: () -> Unit) {
    val failN = l.count { it.st == Pipeline.PS.FAIL || it.st == Pipeline.PS.ANALYZE }
    val queueN = l.count { it.st in setOf(Pipeline.PS.WAIT, Pipeline.PS.READY, Pipeline.PS.RESOLVING, Pipeline.PS.DOWN, Pipeline.PS.UP) }
    val doneN = l.count { it.st == Pipeline.PS.DONE }
    val histN = History.list.value.size
    if (which == "menu") {
        AlertDialog(onDismissRequest = close, title = { Text("Limpar") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Cada botão pede confirmação. O que falhou volta a aparecer no navegador. O histórico e a memória de “já enviado” são coisas diferentes.")
                    OutlinedButton({ setWhich("falhas") }, Modifier.fillMaxWidth(), enabled = failN > 0) { Text("Apagar falhas ($failN)", maxLines = 1) }
                    OutlinedButton({ setWhich("fila") }, Modifier.fillMaxWidth(), enabled = queueN > 0) { Text("Apagar fila ($queueN)", maxLines = 1) }
                    OutlinedButton({ setWhich("enviados") }, Modifier.fillMaxWidth(), enabled = doneN > 0) { Text("Apagar baixados/enviados ($doneN)", maxLines = 1) }
                    OutlinedButton({ setWhich("historico") }, Modifier.fillMaxWidth(), enabled = histN > 0) { Text("Apagar histórico ($histN)", maxLines = 1) }
                    Button({ setWhich("tudo") }, Modifier.fillMaxWidth(), colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)) { Text("Apagar tudo") }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(close) { Text("Fechar") } })
        return
    }
    val (title, body, act) = when (which) {
        "falhas" -> Triple("Apagar falhas?", "Saiem da fila as falhas e o que está em análise. Voltam a aparecer no navegador para baixar de novo.", { Pipeline.clearFailed() })
        "fila" -> Triple("Apagar fila?", "Sai o que ainda não foi enviado (incluindo o que está baixando). O que já foi enviado e o histórico ficam.", { Pipeline.clearQueue() })
        "enviados" -> Triple("Apagar baixados/enviados?", "Tira da fila só os que já foram enviados. O histórico e a memória de “já enviado” continuam (eles não voltam a aparecer no navegador).", { Pipeline.clearDone() })
        "historico" -> Triple("Apagar histórico?", "Apaga a lista do Histórico (os envios feitos). A memória de “já enviado” — que esconde no navegador o que já foi mandado — é outra coisa: você escolhe abaixo.", { })
        "tudo" -> Triple("Apagar tudo?", "Limpa a fila inteira (falhas, pendentes e enviados) e a lista do Histórico. A memória de “já enviado” você escolhe abaixo.", { })
        else -> Triple("", "", { })
    }
    var alsoMem by remember(which) { mutableStateOf(which == "tudo") }
    AlertDialog(onDismissRequest = close, title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(body)
                if (which == "historico" || which == "tudo") {
                    SwitchRow("Também apagar a memória de já enviado", "Se ligar, os itens já mandados voltam a aparecer no navegador para baixar de novo.", alsoMem) { alsoMem = it }
                }
            }
        },
        confirmButton = { TextButton({
            when (which) {
                "historico" -> { Jobs.clearHistoryList(); if (alsoMem) Jobs.clearSentMemory() }
                "tudo" -> { Pipeline.clearAll(alsoSentMemory = alsoMem); if (alsoMem) Jobs.clearSentMemory() }
                else -> act()
            }
            close()
        }) { Text("Apagar") } },
        dismissButton = { TextButton(close) { Text("Cancelar") } })
}

@Composable
fun QueueSummary(items: List<Item>, phase: Phase) {

    val sel = items.filter { it.sel || it.st != St.WAIT }
    val done = sel.count { it.st == St.DONE }; val err = sel.count { it.st == St.ERR }
    val prog = if (sel.isEmpty()) 0f else sel.sumOf { (when (it.st) { St.DONE, St.ERR -> 1f; St.DOWN -> it.prog * 0.5f; St.READY -> 0.5f; St.UP -> 0.5f + it.prog * 0.5f; else -> 0f }).toDouble() }.toFloat() / sel.size
    ElevatedCard(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium) { Column(Modifier.padding(16.dp)) {
        Row { Stat("${items.size}", "na lista", Modifier.weight(1f)); Stat("$done", "enviados", Modifier.weight(1f)); Stat("$err", "com erro", Modifier.weight(1f)) }
        if (phase == Phase.RUNNING) { Spacer(Modifier.height(12.dp)); LinearProgressIndicator(progress = { prog }, Modifier.fillMaxWidth().height(6.dp), strokeCap = androidx.compose.ui.graphics.StrokeCap.Round) }
    } }
}

@Composable
fun EmptyState(icon: ImageVector, title: String, sub: String) {
    Column(Modifier.fillMaxWidth().padding(top = 64.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Surface(shape = CircleShape, color = MaterialTheme.colorScheme.surfaceContainerHigh) { Icon(icon, null, Modifier.padding(20.dp).size(36.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant) }
        Spacer(Modifier.height(16.dp)); Text(title, style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(4.dp)); Text(sub, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Lista de vídeos com seleção em massa, filtro por nome e envio. Usada na Fila e no Filtrar. */
fun LazyListScope.itemsPanel(query: MutableState<String>, showSend: Boolean, videosOnly: Boolean = false) {
    item(key = "tools") { SelectionTools(query, showSend) }
    item(key = "list") { ItemsList(query.value, videosOnly) }
}

@Composable
fun SelectionTools(query: MutableState<String>, showSend: Boolean) {
    val ctx = LocalContext.current
    val items by Jobs.items.collectAsState(); val phase by Jobs.phase.collectAsState()
    if (items.isEmpty()) return
    val editable = phase == Phase.LIST || phase == Phase.IDLE
    val sel = items.count { it.sel }; val sentN = items.count { it.sent }
    val selBytes = items.filter { it.sel && it.total > 0 }.sumOf { it.total }; val unknown = items.count { it.sel && it.total <= 0 }
    val qWords = remember(query.value) { NameFilter.words(query.value) }
    val shown = remember(items, qWords) { if (qWords.isEmpty()) items else items.filter { NameFilter.matches(it.f, qWords) } }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("$sel de ${items.size} marcados" + (if (sentN > 0) " • $sentN já enviados" else "") + (if (selBytes > 0) " • ${fmtBytes(selBytes)}" + (if (unknown > 0) " + $unknown sem tamanho" else "") else ""),
            style = MaterialTheme.typography.titleSmall)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val p = PaddingValues(horizontal = 8.dp)
            FilledTonalButton({ Jobs.markNext(100) }, enabled = editable && sel < items.size, contentPadding = p, modifier = Modifier.weight(1f)) { Text("Marcar 100", maxLines = 1) }
            FilledTonalButton({ Jobs.selectAll(true) }, enabled = editable && sel < items.size, contentPadding = p, modifier = Modifier.weight(1f)) { Text("Marcar todos", maxLines = 1) }
            OutlinedButton({ Jobs.selectAll(false) }, enabled = editable && sel > 0, contentPadding = p, modifier = Modifier.weight(1f)) { Text("Desmarcar", maxLines = 1) }
        }
        OutlinedTextField(query.value, { query.value = it }, label = { Text("Filtrar por nome") }, placeholder = { Text("ex.: Aline Faria") }, singleLine = true,
            leadingIcon = { Icon(Icons.Rounded.Search, null) }, shape = MaterialTheme.shapes.medium,
            trailingIcon = { if (query.value.isNotEmpty()) IconButton({ query.value = "" }) { Icon(Icons.Rounded.Close, "Limpar filtro") } }, modifier = Modifier.fillMaxWidth())
        if (qWords.isNotEmpty()) {
            val ids = shown.map { it.id }.toSet()
            Text("${shown.size} encontrados • ${shown.count { it.sel }} marcados", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val p = PaddingValues(horizontal = 8.dp)
                Button({ Jobs.onlySel(ids) }, enabled = editable && shown.isNotEmpty(), contentPadding = p, modifier = Modifier.weight(1f)) { Text("Marcar só esses", maxLines = 1) }
                FilledTonalButton({ Jobs.setSel(ids, true) }, enabled = editable && shown.any { !it.sel }, contentPadding = p, modifier = Modifier.weight(1f)) { Text("Marcar +", maxLines = 1) }
                OutlinedButton({ Jobs.setSel(ids, false) }, enabled = editable && shown.any { it.sel }, contentPadding = p, modifier = Modifier.weight(1f)) { Text("Desmarcar esses", maxLines = 1) }
            }
        }
        if (showSend && editable) {
            val pend = items.count { it.sel && it.st != St.DONE }
            BigButton(if (pend == 0) "Tudo enviado ✓" else "Baixar e enviar $pend", Icons.AutoMirrored.Rounded.Send, pend > 0) { Jobs.startTransfer() }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton({ copy(ctx, items.joinToString("\n") { linkOf(it.f) }, "${items.size} links copiados") }) { Icon(Icons.Rounded.ContentCopy, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Copiar links") }
            Spacer(Modifier.weight(1f))
            if (editable) TextButton({ Jobs.clear() }) { Icon(Icons.Rounded.DeleteSweep, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Limpar lista") }
        }
    }
}

/** Lista renderizada dentro de um item (até 400 de cada vez para manter fluido; filtro por nome restringe). */
@Composable
fun ItemsList(q: String, videosOnly: Boolean = false) {
    val all by Jobs.items.collectAsState(); val phase by Jobs.phase.collectAsState()
    val items = remember(all, videosOnly) { if (videosOnly) all.filter { it.f.kind != Kind.PHOTO && !it.sent && it.st != St.DONE } else all }
    val qWords = remember(q) { NameFilter.words(q) }
    val shown = remember(items, qWords) { if (qWords.isEmpty()) items else items.filter { NameFilter.matches(it.f, qWords) } }
    var limit by remember { mutableIntStateOf(200) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        shown.take(limit).forEach { key(it.id) { ItemRow(it, phase == Phase.LIST || phase == Phase.IDLE) } }
        if (shown.size > limit) OutlinedButton({ limit += 200 }, Modifier.fillMaxWidth()) { Text("Mostrar mais (${shown.size - limit} restantes)") }
    }
}

@Composable
fun ItemRow(it: Item, editable: Boolean) {
    val ctx = LocalContext.current
    val cs = MaterialTheme.colorScheme
    Surface(color = cs.surfaceContainerLow, shape = MaterialTheme.shapes.medium, tonalElevation = 1.dp, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.clickable(enabled = editable) { Jobs.toggle(it.id) }.padding(start = 4.dp, end = 4.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Checkbox(it.sel, { _ -> Jobs.toggle(it.id) }, enabled = editable)
            Column(Modifier.weight(1f)) {
                Text(it.f.title, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                Text(it.f.page.ifBlank { it.f.url }, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                Spacer(Modifier.height(4.dp))
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Chip(it.f.typeLabel, if (it.f.kind == Kind.PHOTO) cs.tertiaryContainer else cs.secondaryContainer, if (it.f.kind == Kind.PHOTO) cs.onTertiaryContainer else cs.onSecondaryContainer)
                    if (it.sent) Chip("Já enviado", cs.tertiaryContainer, cs.onTertiaryContainer)
                    if (it.st == St.WAIT) Chip(if (it.total > 0) fmtBytes(it.total) else "Tamanho ?", cs.secondaryContainer, cs.onSecondaryContainer)
                    val (txt, color) = when (it.st) {
                        St.WAIT -> it.f.label to cs.onSurfaceVariant
                        St.DOWN -> (it.msg.ifBlank { "Baixando " + (if (it.total > 0) "${(it.prog * 100).toInt()}% de ${fmtBytes(it.total)}" else fmtBytes(it.bytes)) + (if (it.speed > 0) " • ${fmtBytes(it.speed)}/s" else "") }) to cs.primary
                        St.READY -> "Baixado (${fmtBytes(it.total)}) • aguardando envio" to cs.primary
                        St.UP -> "Enviando pro Telegram ${(it.prog * 100).toInt()}%" to cs.primary
                        St.DONE -> "Enviado para Mensagens Salvas" to cs.tertiary
                        St.ERR -> "Erro: ${it.msg}" to cs.error
                        St.STOPPED -> "Parado" to cs.error
                    }
                    Text(txt, style = MaterialTheme.typography.labelMedium, color = color, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                if (it.st == St.DOWN || it.st == St.UP) LinearProgressIndicator(progress = { it.prog }, Modifier.fillMaxWidth().padding(top = 6.dp).height(4.dp), strokeCap = androidx.compose.ui.graphics.StrokeCap.Round)
            }
            when (it.st) {
                St.DONE -> Icon(Icons.Rounded.CheckCircle, "Enviado", Modifier.padding(12.dp), tint = cs.tertiary)
                St.ERR -> Icon(Icons.Rounded.ErrorOutline, "Erro", Modifier.padding(12.dp), tint = cs.error)
                else -> IconButton({ copy(ctx, linkOf(it.f), "Link copiado") }) { Icon(Icons.Rounded.ContentCopy, "Copiar link", tint = cs.onSurfaceVariant) }
            }
        }
    }
}

@Composable
fun Chip(t: String, bg: androidx.compose.ui.graphics.Color, fg: androidx.compose.ui.graphics.Color) =
    Surface(color = bg, shape = MaterialTheme.shapes.small) { Text(t, style = MaterialTheme.typography.labelSmall, color = fg, modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)) }

// ---------------- Histórico ----------------

@Composable
fun HistoryTab(goQueue: () -> Unit) {
    val ctx = LocalContext.current
    val hist by History.list.collectAsState(); val phase by Jobs.phase.collectAsState(); val sync by Jobs.syncStatus.collectAsState()
    val busy = phase == Phase.CRAWLING || phase == Phase.RUNNING
    val df = remember { SimpleDateFormat("dd/MM/yyyy HH:mm", Locale("pt", "BR")) }
    var confirm by remember { mutableStateOf(false) }
    var alsoMem by remember { mutableStateOf(false) }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = listPad, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("${hist.size} envios no histórico", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                TextButton({ Jobs.syncTelegram() }) { Icon(Icons.Rounded.Sync, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Sincronizar") }
            }
            Text("Esta lista é o histórico dos envios. A memória de “já enviado” (que esconde no navegador o que já foi mandado) é outra coisa, e você escolhe se apaga junto.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (sync.isNotBlank()) Text(sync, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (hist.isEmpty()) item { EmptyState(Icons.Rounded.History, "Nenhum envio ainda", "Os vídeos enviados ao Telegram aparecem aqui.") }
        // chave com a posição: dois envios do mesmo link no mesmo milissegundo (ex.: arquivo antigo do histórico
        // copiado) davam chave repetida, e chave repetida em LazyColumn fecha o app
        itemsIndexed(hist.take(500), key = { i, it -> "$i|" + it.time + it.f.url }) { _, h ->
            Surface(color = MaterialTheme.colorScheme.surfaceContainerLow, shape = MaterialTheme.shapes.medium, tonalElevation = 1.dp, modifier = Modifier.fillMaxWidth()) {
                Row(Modifier.padding(start = 16.dp, end = 4.dp, top = 10.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(h.f.title, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                        Text(df.format(Date(h.time)) + (if (h.size > 0) " • ${fmtBytes(h.size)}" else ""), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    IconButton({ copy(ctx, linkOf(h.f), "Link copiado") }) { Icon(Icons.Rounded.ContentCopy, "Copiar link", tint = MaterialTheme.colorScheme.onSurfaceVariant) }
                    FilledTonalIconButton({ if (Jobs.resend(h.f)) { Toast.makeText(ctx, "Reenviando…", Toast.LENGTH_SHORT).show(); goQueue() } else Toast.makeText(ctx, "Aguarde a tarefa atual terminar", Toast.LENGTH_SHORT).show() }, enabled = !busy) {
                        Icon(Icons.AutoMirrored.Rounded.Send, "Reenviar pro Telegram") }
                }
            }
        }
        if (hist.isNotEmpty()) item { TextButton({ confirm = true }, Modifier.fillMaxWidth()) { Text("Apagar histórico inteiro", color = MaterialTheme.colorScheme.error) } }
    }
    if (confirm) AlertDialog({ confirm = false; alsoMem = false }, confirmButton = { TextButton({ Jobs.clearHistoryList(); if (alsoMem) Jobs.clearSentMemory(); confirm = false; alsoMem = false }) { Text("Apagar") } },
        dismissButton = { TextButton({ confirm = false; alsoMem = false }) { Text("Cancelar") } }, title = { Text("Apagar histórico?") },
        text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Apaga de vez a lista do Histórico (não fica guardada em outro lugar).")
            SwitchRow("Também apagar a memória de já enviado", "Se ligar, o que já foi mandado volta a aparecer no navegador. Se não ligar, eles continuam escondidos como já enviados.", alsoMem) { alsoMem = it }
        } })
}

// ---------------- Configurações ----------------

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(onClose: () -> Unit, onDedupe: () -> Unit = {}) {
    var depth by remember { mutableFloatStateOf(Prefs.depth.toFloat()) }
    var pages by remember { mutableStateOf(Prefs.maxPages.toString()) }
    var loadAllPages by remember { mutableStateOf(Prefs.loadAllMaxPages.toString()) }
    var probe by remember { mutableStateOf(Prefs.probe) }
    var server by remember { mutableStateOf(Prefs.server) }
    var pd by remember { mutableFloatStateOf(Prefs.parDown.toFloat()) }
    var pu by remember { mutableFloatStateOf(Prefs.parUp.toFloat()) }
    var token by remember { mutableStateOf(Prefs.botToken) }
    var showTok by remember { mutableStateOf(false) }
    var quality by remember { mutableIntStateOf(Prefs.quality) }
    var auto by remember { mutableStateOf(Prefs.autoSend) }
    var test by remember { mutableStateOf("") }; var testing by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    fun save() { Prefs.depth = depth.toInt(); Prefs.maxPages = pages.toIntOrNull()?.coerceIn(1, 5000) ?: 500; Prefs.loadAllMaxPages = loadAllPages.toIntOrNull()?.coerceIn(1, 100) ?: 20; Prefs.probe = probe; Prefs.parDown = pd.toInt(); Prefs.parUp = pu.toInt()
        Prefs.server = server.trim().ifBlank { Downloader.DEFAULT_SERVER }; Prefs.botToken = token.trim(); Prefs.quality = quality; Prefs.autoSend = auto }
    DisposableEffect(Unit) { onDispose { save() } }
    Scaffold(topBar = { TopAppBar(title = { Text("Configurações", fontWeight = FontWeight.SemiBold) }, navigationIcon = { IconButton(onClose) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Voltar") } },
        colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background)) }) { pad ->
        Column(Modifier.fillMaxSize().padding(pad).imePadding().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            SettingsGroup("Telegram", Icons.AutoMirrored.Rounded.Send) {
                OutlinedTextField(token, { token = it.trim() }, label = { Text("Token do bot (opcional)") }, singleLine = true, shape = MaterialTheme.shapes.medium,
                    visualTransformation = if (showTok) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = { IconButton({ showTok = !showTok }) { Icon(if (showTok) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility, "Mostrar") } }, modifier = Modifier.fillMaxWidth())
                Text("Os vídeos são enviados pela sua conta para as Mensagens Salvas (sem limite de 50 MB do bot). O token só é verificado no teste.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                SwitchRow("Envio automático", "Depois de encontrar, já baixa e envia (links colados no Início).", auto) { auto = it }
                var visOn by remember { mutableStateOf(Prefs.visualDedupe) }
                var hdOnly by remember { mutableStateOf(Prefs.minHeight > 0) }
                SwitchRow("Só vídeos de 720p ou mais", "Vídeo abaixo de 720p não é enviado (confere a resolução real do arquivo). O app sempre procura a maior qualidade, mesmo com o player em 360p.", hdOnly) { hdOnly = it; Prefs.minHeight = if (it) 720 else 0 }
                SwitchRow("Detectar repetidos pela imagem", "Antes de enviar, compara vários momentos do vídeo com os já enviados. Bem rigoroso: na dúvida, envia. Os pulados ficam na Fila com \"Enviar mesmo assim\".", visOn) { visOn = it; Prefs.visualDedupe = it }
                var hiOn by remember { mutableStateOf(Prefs.replaceHigher) }
                SwitchRow("Substituir por qualidade maior", "Se o repetido tiver resolução maior que o já enviado, envia mesmo assim (o antigo continua lá).", hiOn) { hiOn = it; Prefs.replaceHigher = it }
                var capOn by remember { mutableStateOf(Prefs.sendCaption) }
                SwitchRow("Enviar legenda (título/link)", "Desligado: vai só o vídeo/foto, sem título, link ou texto.", capOn) { capOn = it; Prefs.sendCaption = it }
                Text("Fotos vão sempre como imagem no Telegram (nunca figurinha nem arquivo). Vídeos vão sempre como vídeo, para assistir direto.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                FilledTonalButton({ save(); testing = true; test = ""; scope.launch { test = Jobs.testConnection(); testing = false } }, enabled = !testing, modifier = Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium) {
                    if (testing) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp) else Icon(Icons.Rounded.NetworkCheck, null); Spacer(Modifier.width(8.dp)); Text("Testar conexão") }
                if (test.isNotBlank()) InfoCard(test, if (test.contains("✗")) Icons.Rounded.ErrorOutline else Icons.Rounded.CheckCircle, if (test.contains("✗")) 1 else 2)
            }
            SettingsGroup("Qualidade", Icons.Rounded.HighQuality) {
                val opts = listOf(0 to "Original (máxima)", 1080 to "Até 1080p", 720 to "Até 720p", 480 to "Até 480p")
                opts.forEach { (v, l) -> Row(Modifier.fillMaxWidth().clickable { quality = v }, verticalAlignment = Alignment.CenterVertically) { RadioButton(quality == v, { quality = v }); Text(l) } }
                Text("Nunca há compressão: o arquivo é enviado exatamente como baixado. O limite só escolhe a versão em sites que oferecem várias (HLS).", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            SettingsGroup("Varredura", Icons.Rounded.TravelExplore) {
                Text("Profundidade dos links: ${depth.toInt()}")
                Slider(depth, { depth = it }, valueRange = 0f..20f, steps = 19)
                OutlinedTextField(pages, { pages = it.filter(Char::isDigit) }, label = { Text("Máximo de páginas") }, singleLine = true, shape = MaterialTheme.shapes.medium, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth())
                OutlinedTextField(loadAllPages, { loadAllPages = it.filter(Char::isDigit) }, label = { Text("Limite de páginas ao Carregar tudo") }, singleLine = true, shape = MaterialTheme.shapes.medium, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth())
                SwitchRow("Usar servidor (yt-dlp) em todas as páginas", "Acha vídeos de players difíceis. Mais lento.", probe) { probe = it }
                var strong by remember { mutableStateOf(Prefs.strongBlock) }
                SwitchRow("Bloqueador forte", "No Navegador: bloqueia anúncios, pop-ups e redirecionamentos. Nunca bloqueia os vídeos.", strong) { strong = it; Prefs.strongBlock = it; br.geracaoai.baixartg.web.AdBlock.enabled = it }
            }
            SettingsGroup("Desempenho", Icons.Rounded.Speed) {
                Text("Downloads ao mesmo tempo: ${pd.toInt()}")
                Slider(pd, { pd = it }, valueRange = 1f..10f, steps = 8)
                Text("Envios ao Telegram ao mesmo tempo: ${pu.toInt()}")
                Slider(pu, { pu = it }, valueRange = 1f..5f, steps = 3)
                Text("O padrão agora é 10 downloads e 5 envios. Conta restrita? Deixe envios em 1.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedTextField(server, { server = it }, label = { Text("Servidor yt-dlp") }, singleLine = true, shape = MaterialTheme.shapes.medium, modifier = Modifier.fillMaxWidth())
            }
            SettingsGroup("Limpar repetidos", Icons.Rounded.DeleteSweep) {
                Text("Acha vídeos repetidos nas Mensagens Salvas e apaga as cópias, mantendo a mais recente. Só apaga depois de você confirmar.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Button(onDedupe, Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium) { Icon(Icons.Rounded.DeleteSweep, null); Spacer(Modifier.width(8.dp)); Text("Limpar repetidos das Mensagens Salvas") }
            }
            LoggedAccountsGroup()
            SettingsGroup("Histórico", Icons.Rounded.History) {
                val sync by Jobs.syncStatus.collectAsState()
                var keysN by remember { mutableIntStateOf(Sent.size) }
                val histN = History.list.collectAsState().value.size
                var confirmH by remember { mutableStateOf("") }
                var alsoMem by remember { mutableStateOf(false) }
                Text("A lista do Histórico (aba Histórico, $histN itens) mostra o que foi enviado. A memória de já enviado ($keysN chaves) é o que esconde esses itens no navegador. São coisas diferentes.")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton({ Jobs.syncTelegram() }, Modifier.weight(1f)) { Icon(Icons.Rounded.Sync, null); Spacer(Modifier.width(6.dp)); Text("Sincronizar", maxLines = 1) }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton({ confirmH = "list" }, Modifier.weight(1f), enabled = histN > 0) { Text("Apagar histórico", maxLines = 1) }
                    OutlinedButton({ confirmH = "mem" }, Modifier.weight(1f), enabled = keysN > 0) { Text("Apagar já enviado", maxLines = 1) }
                }
                if (sync.isNotBlank()) { Text(sync, style = MaterialTheme.typography.bodySmall); LaunchedEffect(sync) { keysN = Sent.size } }
                if (confirmH == "list") AlertDialog({ confirmH = ""; alsoMem = false }, confirmButton = { TextButton({ Jobs.clearHistoryList(); if (alsoMem) { Jobs.clearSentMemory(); keysN = Sent.size }; confirmH = "" }) { Text("Apagar") } },
                    dismissButton = { TextButton({ confirmH = ""; alsoMem = false }) { Text("Cancelar") } }, title = { Text("Apagar histórico?") },
                    text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { Text("Apaga de vez a lista do Histórico."); SwitchRow("Também apagar a memória de já enviado", "Se ligar, o que já foi mandado volta a aparecer no navegador.", alsoMem) { alsoMem = it } } })
                if (confirmH == "mem") AlertDialog({ confirmH = "" }, confirmButton = { TextButton({ Jobs.clearSentMemory(); keysN = Sent.size; confirmH = "" }) { Text("Apagar") } },
                    dismissButton = { TextButton({ confirmH = "" }) { Text("Cancelar") } }, title = { Text("Apagar memória de já enviado?") },
                    text = { Text("Os itens já mandados voltam a aparecer no navegador. A lista do Histórico continua.") })
            }
            OutlinedButton({ scope.launch { try { Td.send(TdApi.LogOut()) } catch (_: Exception) {} }; onClose() }, Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium,
                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Icon(Icons.AutoMirrored.Rounded.Logout, null); Spacer(Modifier.width(8.dp)); Text("Sair do Telegram") }
            Text("Versão ${BuildConfig.VERSION_NAME}", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.align(Alignment.CenterHorizontally))
        }
    }
}

@Composable
fun SettingsGroup(title: String, icon: ImageVector, content: @Composable ColumnScope.() -> Unit) {
    ElevatedCard(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, colors = CardDefaults.elevatedCardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) { Icon(icon, null, tint = MaterialTheme.colorScheme.primary); Spacer(Modifier.width(10.dp)); Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold) }
            content()
        }
    }
}

@Composable
fun SwitchRow(t: String, d: String, v: Boolean, on: (Boolean) -> Unit) = Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
    Column(Modifier.weight(1f)) { Text(t, style = MaterialTheme.typography.bodyLarge); Text(d, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    Spacer(Modifier.width(12.dp)); Switch(v, on)
}


@Composable
private fun MagnetRow(j: br.geracaoai.baixartg.core.Magnet.Tarefa) {
    val cs = MaterialTheme.colorScheme
    Surface(color = cs.surfaceContainerLow, shape = MaterialTheme.shapes.medium, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            Text(j.nome, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
            val linha = when (j.fase) {
                br.geracaoai.baixartg.core.Magnet.Fase.METADADOS -> j.msg.ifBlank { "Lendo o magnet…" }
                br.geracaoai.baixartg.core.Magnet.Fase.BAIXANDO -> "${(j.prog * 100).toInt()}% • ${br.geracaoai.baixartg.core.Magnet.fmt(j.baixado)} de ${br.geracaoai.baixartg.core.Magnet.fmt(j.total)} • ${br.geracaoai.baixartg.core.Magnet.fmt(j.velocidade)}/s • ${j.seeds} seeds, ${j.peers} conexões"
                br.geracaoai.baixartg.core.Magnet.Fase.ENVIANDO -> j.msg.ifBlank { "Enviando pro Telegram…" }
                br.geracaoai.baixartg.core.Magnet.Fase.PRONTO -> "✓ " + j.msg
                br.geracaoai.baixartg.core.Magnet.Fase.ERRO -> "falhou: " + j.msg
                br.geracaoai.baixartg.core.Magnet.Fase.PARADO -> j.msg
            }
            Text(linha, style = MaterialTheme.typography.bodySmall, color = if (j.fase == br.geracaoai.baixartg.core.Magnet.Fase.ERRO) cs.error else cs.onSurfaceVariant)
            if (j.fase == br.geracaoai.baixartg.core.Magnet.Fase.BAIXANDO) { Spacer(Modifier.height(4.dp)); LinearProgressIndicator(progress = { j.prog }, Modifier.fillMaxWidth()) }
            else if (j.fase == br.geracaoai.baixartg.core.Magnet.Fase.METADADOS || j.fase == br.geracaoai.baixartg.core.Magnet.Fase.ENVIANDO) { Spacer(Modifier.height(4.dp)); LinearProgressIndicator(Modifier.fillMaxWidth()) }
            if (j.fase == br.geracaoai.baixartg.core.Magnet.Fase.METADADOS || j.fase == br.geracaoai.baixartg.core.Magnet.Fase.BAIXANDO) TextButton({ br.geracaoai.baixartg.core.Magnet.parar(j.id) }) { Text("Parar") }
        }
    }
}
