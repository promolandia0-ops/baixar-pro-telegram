package br.geracaoai.baixartg.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import br.geracaoai.baixartg.core.GroupCopy
import br.geracaoai.baixartg.core.GroupCopyLogic
import br.geracaoai.baixartg.core.GroupCopyLogic.MediaType
import kotlinx.coroutines.launch

/** "Salvar grupo inteiro": 1) De onde salvar  2) Para onde mandar  3) Tópico e tipos  → progresso. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GroupCopyScreen(onClose: () -> Unit) {
    val phase by GroupCopy.phase.collectAsState()
    var step by remember { mutableIntStateOf(if (GroupCopy.active() != null && phase != GroupCopy.Phase.IDLE) 3 else 0) }
    var chats by remember { mutableStateOf<List<GroupCopy.ChatRow>?>(null) }
    var loadErr by remember { mutableStateOf("") }
    var reload by remember { mutableIntStateOf(0) }
    var src by remember { mutableStateOf<GroupCopy.ChatRow?>(null) }
    var dest by remember { mutableStateOf<GroupCopy.ChatRow?>(null) }
    var explain by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(phase) { if (phase != GroupCopy.Phase.IDLE && GroupCopy.active() != null) step = 3 }
    LaunchedEffect(reload) {
        if (chats != null && reload == 0) return@LaunchedEffect
        loadErr = ""; chats = null
        chats = try { GroupCopy.loadChats() } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; loadErr = e.message ?: e.toString(); emptyList() }
    }
    val back: () -> Unit = { if (step in 1..2) { step = step - 1 } else onClose() }
    BackHandler { back() }
    val title = when (step) { 0 -> "De onde salvar"; 1 -> "Para onde mandar"; 2 -> "Tópico e tipos"; else -> "Salvar grupo inteiro" }
    Scaffold(topBar = { TopAppBar(title = { Column { Text(title, fontWeight = FontWeight.SemiBold)
            if (step < 3) Text("Salvar grupo inteiro • passo ${step + 1} de 3", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) } },
        navigationIcon = { IconButton(back) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Voltar") } },
        colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background)) }) { pad ->
        Column(Modifier.fillMaxSize().padding(pad).imePadding().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            when (step) {
                0 -> {
                    Text("Escolha o grupo ou canal que tem as fotos e vídeos. Tudo será copiado para um tópico de um grupo seu (sem \"Encaminhado de\"). Nada é apagado.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    ChatPicker(chats, loadErr, { reload++ }, rows = { it }, dest = false) { c ->
                        if (c.isProtected) explain = GroupCopy.MSG_PROTECTED else { src = c; step = 1 }
                    }
                }
                1 -> {
                    Text("Escolha o grupo que vai receber. Só dá para mandar para grupo com tópicos onde esta conta pode criar tópicos (marcados com ✓).",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    ChatPicker(chats, loadErr, { reload++ }, rows = { l -> l.filter { !it.isChannel }.sortedByDescending { it.canTopics } }, dest = true) { c ->
                        when {
                            c.id == src?.id -> explain = "Escolha um grupo diferente do de origem."
                            !c.canTopics -> explain = "Não dá para criar o tópico em \"${c.title}\".\n\n" + c.reason
                            else -> { dest = c; step = 2 }
                        }
                    }
                }
                2 -> { val s = src; val d = dest; if (s == null || d == null) step = 0 else OptionsStep(s, d) { step = 3 } }
                else -> ProgressStep { GroupCopy.closeView(); src = null; dest = null; step = 0 }
            }
        }
    }
    explain?.let { msg ->
        AlertDialog({ explain = null }, confirmButton = { TextButton({ explain = null }) { Text("Entendi") } },
            icon = { Icon(Icons.Rounded.Info, null) }, title = { Text("Não dá para usar este") }, text = { Text(msg) })
    }
}

@Composable
private fun ColumnScope.ChatPicker(chats: List<GroupCopy.ChatRow>?, err: String, retry: () -> Unit, rows: (List<GroupCopy.ChatRow>) -> List<GroupCopy.ChatRow>,
                                   dest: Boolean, onPick: (GroupCopy.ChatRow) -> Unit) {
    var q by remember { mutableStateOf("") }
    OutlinedTextField(q, { q = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Buscar pelo nome") },
        leadingIcon = { Icon(Icons.Rounded.Search, null) }, shape = MaterialTheme.shapes.medium,
        trailingIcon = { if (q.isNotEmpty()) IconButton({ q = "" }) { Icon(Icons.Rounded.Close, "Limpar") } })
    if (chats == null) {
        Row(verticalAlignment = Alignment.CenterVertically) { CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp); Spacer(Modifier.width(10.dp)); Text("Carregando seus grupos…") }
        return
    }
    if (err.isNotBlank()) { InfoCard("Não deu para carregar os grupos: $err", Icons.Rounded.ErrorOutline, 1); OutlinedButton(retry, Modifier.fillMaxWidth()) { Text("Tentar de novo") } }
    val list = remember(chats, q) { rows(chats).filter { q.isBlank() || it.title.contains(q.trim(), ignoreCase = true) } }
    if (list.isEmpty() && err.isBlank()) Text(if (q.isBlank()) "Nenhum grupo encontrado nesta conta." else "Nenhum grupo com esse nome.", style = MaterialTheme.typography.bodyMedium)
    LazyColumn(Modifier.fillMaxWidth().weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp), contentPadding = PaddingValues(bottom = 16.dp)) {
        items(list, key = { it.id }) { c ->
            val cs = MaterialTheme.colorScheme
            Surface(color = cs.surfaceContainerLow, shape = MaterialTheme.shapes.medium, modifier = Modifier.fillMaxWidth().clickable { onPick(c) }) {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(if (c.isChannel) Icons.Rounded.Campaign else if (c.isForum) Icons.Rounded.Forum else Icons.Rounded.Groups, null, tint = cs.primary)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(c.title, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge)
                        val (sub, color) = when {
                            !dest && c.isProtected -> "${c.kind} • protegido: não permite salvar" to cs.error
                            !dest -> c.kind to cs.onSurfaceVariant
                            c.canTopics -> "✓ ${c.kind} • pode criar tópicos" to cs.primary
                            c.isForum -> "${c.kind} • sem permissão para criar tópicos" to cs.error
                            else -> "${c.kind} • sem tópicos" to cs.onSurfaceVariant
                        }
                        Text(sub, style = MaterialTheme.typography.bodySmall, color = color)
                    }
                    if (dest && !c.canTopics) Icon(Icons.Rounded.Block, null, tint = cs.onSurfaceVariant)
                    if (!dest && c.isProtected) Icon(Icons.Rounded.Lock, null, tint = cs.error)
                }
            }
        }
    }
}

@Composable
private fun OptionsStep(src: GroupCopy.ChatRow, dest: GroupCopy.ChatRow, onStarted: () -> Unit) {
    var topic by remember(src.id) { mutableStateOf(src.title.take(128)) }
    var types by remember { mutableStateOf(GroupCopyLogic.ALL_TYPES) }
    var busy by remember { mutableStateOf(false) }
    var err by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    val saved = remember(topic, src.id, dest.id) { GroupCopy.saved(src.id, dest.id, GroupCopyLogic.topicName(topic, src.title)) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        InfoCard("De: ${src.title}\nPara: ${dest.title}", Icons.Rounded.Forum)
        OutlinedTextField(topic, { topic = it.take(128) }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Nome do tópico") }, shape = MaterialTheme.shapes.medium,
            supportingText = { Text("Tudo vai para este único tópico. Se já existir um tópico com esse nome, ele é usado; senão é criado.") })
        Text("O que copiar", style = MaterialTheme.typography.titleSmall)
        val opts = listOf(Triple(MediaType.PHOTO, "Fotos", Icons.Rounded.Image), Triple(MediaType.VIDEO, "Vídeos (e GIFs)", Icons.Rounded.Movie),
            Triple(MediaType.FILE, "Arquivos", Icons.Rounded.Description), Triple(MediaType.AUDIO, "Áudios", Icons.Rounded.MusicNote))
        opts.chunked(2).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                row.forEach { (t, l, ic) ->
                    FilterChip(t in types, { types = if (t in types) types - t else types + t }, label = { Text(l) }, leadingIcon = { Icon(ic, null) })
                }
            }
        }
        if (saved != null && saved.copied + saved.skipped + saved.failed > 0)
            InfoCard("Já foram copiados ${GroupCopyLogic.fmtN(saved.copied)} deste grupo para o tópico \"${saved.topicName}\". Vai continuar de onde parou (só o que falta, sem repetir).", Icons.Rounded.History, 2)
        Text("Copia como mensagem nova (sem \"Encaminhado de\"), com as legendas, em lotes de 100, sem notificar o grupo. Álbuns ficam juntos. Continua com a tela apagada e depois de fechar o app. Nada é apagado.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (err.isNotBlank()) InfoCard(err, Icons.Rounded.ErrorOutline, 1)
        Button({
            busy = true; err = ""
            scope.launch {
                val e = GroupCopy.start(src, dest, topic, types)
                busy = false
                if (e == null) onStarted() else err = e
            }
        }, Modifier.fillMaxWidth().height(54.dp), enabled = !busy && types.isNotEmpty(), shape = MaterialTheme.shapes.medium) {
            if (busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp) else Icon(Icons.Rounded.CopyAll, null)
            Spacer(Modifier.width(10.dp)); Text("Salvar tudo no tópico", style = MaterialTheme.typography.titleSmall)
        }
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun ProgressStep(onNew: () -> Unit) {
    val phase by GroupCopy.phase.collectAsState()
    val p by GroupCopy.progress.collectAsState()
    val status by GroupCopy.status.collectAsState()
    val busy by GroupCopy.busy.collectAsState()
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        InfoCard("De: ${p.srcTitle}\nPara: ${p.destTitle}\nTópico: ${p.topicName}", Icons.Rounded.Forum)
        val doneN = p.copied + p.skipped + p.failed
        when (phase) {
            GroupCopy.Phase.PREPARING -> LinearProgressIndicator(Modifier.fillMaxWidth())
            else -> LinearProgressIndicator({ if (p.total > 0) (doneN.toFloat() / p.total).coerceIn(0f, 1f) else 0f }, Modifier.fillMaxWidth())
        }
        Text("Copiados ${GroupCopyLogic.fmtN(p.copied)} de ~${GroupCopyLogic.fmtN(p.total)}", style = MaterialTheme.typography.titleMedium)
        if (p.batchTotal > 0) Text(GroupCopyLogic.progressLine(p.batchNo, p.batchTotal, p.copied, p.total), style = MaterialTheme.typography.bodyMedium)
        if (phase == GroupCopy.Phase.RUNNING && p.eta.isNotBlank()) Text("Tempo restante: ${p.eta}", style = MaterialTheme.typography.bodyMedium)
        if (p.skipped > 0 || p.failed > 0) Text((if (p.skipped > 0) "${GroupCopyLogic.fmtN(p.skipped)} pulados (o Telegram não deixou copiar) " else "") +
            (if (p.failed > 0) "• ${GroupCopyLogic.fmtN(p.failed)} falharam" else ""), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        when (phase) {
            GroupCopy.Phase.PROTECTED -> InfoCard(GroupCopy.MSG_PROTECTED, Icons.Rounded.Lock, 1)
            GroupCopy.Phase.ERROR -> InfoCard(status, Icons.Rounded.ErrorOutline, 1)
            GroupCopy.Phase.DONE -> InfoCard("Pronto! $status", Icons.Rounded.CheckCircle, 2)
            else -> if (status.isNotBlank()) Text(status, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        when (phase) {
            GroupCopy.Phase.PREPARING, GroupCopy.Phase.RUNNING -> {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton({ GroupCopy.pause() }, Modifier.weight(1f)) { Icon(Icons.Rounded.Pause, null); Spacer(Modifier.width(6.dp)); Text("Pausar") }
                    OutlinedButton({ GroupCopy.stop() }, Modifier.weight(1f)) { Icon(Icons.Rounded.Stop, null); Spacer(Modifier.width(6.dp)); Text("Parar") }
                }
                Text("Continua em segundo plano (com a tela apagada). Pode sair desta tela.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            GroupCopy.Phase.PAUSED, GroupCopy.Phase.ERROR -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button({ GroupCopy.resume() }, Modifier.weight(1f), enabled = !busy) { Icon(Icons.Rounded.PlayArrow, null); Spacer(Modifier.width(6.dp)); Text("Continuar") }
                OutlinedButton({ GroupCopy.stop() }, Modifier.weight(1f), enabled = !busy) { Icon(Icons.Rounded.Stop, null); Spacer(Modifier.width(6.dp)); Text("Parar") }
            }
            GroupCopy.Phase.STOPPED -> {
                Text("Parado. ${GroupCopy.active()?.let { GroupCopy.summary(it) } ?: ""} O progresso fica salvo: rodando de novo para o mesmo tópico, continua de onde parou.", style = MaterialTheme.typography.bodyMedium)
                Button({ GroupCopy.resume() }, Modifier.fillMaxWidth(), enabled = !busy) { Icon(Icons.Rounded.PlayArrow, null); Spacer(Modifier.width(6.dp)); Text("Continuar") }
                OutlinedButton(onNew, Modifier.fillMaxWidth(), enabled = !busy) { Text("Salvar outro grupo") }
            }
            GroupCopy.Phase.DONE -> {
                OutlinedButton({ GroupCopy.resume() }, Modifier.fillMaxWidth(), enabled = !busy) { Icon(Icons.Rounded.Refresh, null); Spacer(Modifier.width(6.dp)); Text("Copiar o que chegou depois") }
                Button(onNew, Modifier.fillMaxWidth(), enabled = !busy) { Text("Salvar outro grupo") }
            }
            GroupCopy.Phase.PROTECTED -> Button(onNew, Modifier.fillMaxWidth(), enabled = !busy) { Text("Escolher outro grupo") }
            GroupCopy.Phase.IDLE -> Button(onNew, Modifier.fillMaxWidth()) { Text("Começar") }
        }
        Spacer(Modifier.height(16.dp))
    }
}
