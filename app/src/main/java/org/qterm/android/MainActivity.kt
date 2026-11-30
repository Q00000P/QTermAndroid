package org.qterm.android

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.fragment.app.FragmentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.Lan
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.qterm.android.ssh.TermRegistry
import org.qterm.android.ssh.TermState
import android.widget.Toast
import org.qterm.android.sync.GDriveAuth
import org.qterm.android.sync.SyncEngine
import org.qterm.android.editor.EditorRegistry
import org.qterm.android.ui.AboutSheet
import org.qterm.android.ui.EditorScreen
import org.qterm.android.ui.FilesScreen
import org.qterm.android.ui.GitCommandsSheet
import org.qterm.android.ui.SessionEditorSheet
import org.qterm.android.ui.CmdHistorySheet
import org.qterm.android.ui.SyncSheet
import org.qterm.android.ui.TerminalScreen
import org.qterm.android.vault.*
import org.qterm.android.xui.XuiCenter
import org.qterm.android.xui.XuiScreen
import org.qterm.android.qdash.QDJobScreen
import org.qterm.android.qdash.QDJobs
import org.qterm.android.qdash.QDashBio
import org.qterm.android.qdash.QDashCenter
import org.qterm.android.qdash.QDashPortalScreen
import org.qterm.android.qdash.QDashScreen

class MainActivity : FragmentActivity() {
    override fun onResume() {
        super.onResume()
        QDashBio.attach(this)
    }

    override fun onStop() {
        super.onStop()
        // ушли в фон — при возврате QDash снова спросит отпечаток
        org.qterm.android.qdash.QDashGate.unlocked = false
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        VaultRepo.init(applicationContext)
        SyncEngine.init(applicationContext)
        XuiCenter.init(applicationContext)
        org.qterm.android.update.UpdateCenter.init(applicationContext)
        QDashCenter.init(applicationContext)
        QDashBio.attach(this)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Root()
            }
        }
    }
}

@Composable
fun Root() {
    var activeId by rememberSaveable { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        VaultRepo.loadIfNeeded()
        if (VaultRepo.data?.syncConfig?.enabled == true) SyncEngine.launchSync()
    }

    // уведомление foreground-сервиса (Android 13+ требует runtime-разрешение)
    val ctx = LocalContext.current
    val notifPerm = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { }
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= 33) {
            notifPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    // foreground-сервис живёт, пока есть открытые сессии
    LaunchedEffect(TermRegistry.version) {
        TermService.update(ctx, TermRegistry.all().size)
    }

    val v = VaultRepo.data
    if (v == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        return
    }

    @Suppress("UNUSED_EXPRESSION")
    TermRegistry.version // подписка на изменения реестра

    var showFiles by rememberSaveable { mutableStateOf(false) }
    var editorOpen by rememberSaveable { mutableStateOf(false) }
    var xuiOpen by rememberSaveable { mutableStateOf(false) }

    // «Нода из выделения» из терминала → экран «Ноды 3x-ui»
    LaunchedEffect(XuiCenter.nodeAddRequest) {
        if (XuiCenter.nodeAddRequest != null) xuiOpen = true
    }
    // «Обновления» отправили команду в SSH-терминал — показать его
    LaunchedEffect(XuiCenter.openTerminalRequest) {
        XuiCenter.openTerminalRequest?.let { id ->
            XuiCenter.openTerminalRequest = null
            if (TermRegistry.isOpen(id)) {
                activeId = id
                showFiles = false
                xuiOpen = false
            }
        }
    }

    // редактор поверх всего; вкладки живут в EditorRegistry, «назад» только прячет
    if (editorOpen && EditorRegistry.docs.isNotEmpty()) {
        EditorScreen(onClose = { editorOpen = false })
        return
    }

    // QDash: портал внизу (его страницы живут, пока открыты), поверх — служебный экран, поверх — вкладка задачи
    val qdJob = if (QDashCenter.jobOpen) QDJobs.active ?: QDJobs.tabs.lastOrNull() else null
    if (QDashCenter.jobOpen && qdJob == null) QDashCenter.jobOpen = false
    val qdPortal = QDashCenter.portalOpen && QDashCenter.portalTabs.isNotEmpty()
    if (qdPortal || QDashCenter.screenOpen || qdJob != null) {
        Box(Modifier.fillMaxSize()) {
            if (qdPortal) {
                QDashPortalScreen(onBack = { QDashCenter.portalOpen = false },
                    covered = QDashCenter.screenOpen || qdJob != null)
            }
            if (QDashCenter.screenOpen && qdJob == null) QDashScreen(onBack = { QDashCenter.screenOpen = false })
            if (qdJob != null) QDJobScreen(qdJob, onBack = { QDashCenter.jobOpen = false })
        }
        return
    }

    if (xuiOpen) {
        XuiScreen(onBack = { xuiOpen = false })
        return
    }

    val active = activeId?.let { TermRegistry.get(it) }
    if (active != null && showFiles) {
        FilesScreen(
            open = active,
            onBack = { showFiles = false },
            onOpenEditor = { editorOpen = true },
        )
    } else if (active != null) {
        TerminalScreen(
            open = active,
            onSwitch = { activeId = it },
            onList = { activeId = null; showFiles = false },
            onDisconnect = {
                TermRegistry.close(active.session.id)
                activeId = null
                showFiles = false
            },
            onFiles = { showFiles = true },
            onXui = { xuiOpen = true },
        )
    } else {
        HostsScreen(
            vault = v,
            onOpen = { s ->
                TermRegistry.openFor(s, v)
                activeId = s.id
            },
            onOpenEditor = {
                if (EditorRegistry.docs.isEmpty()) EditorRegistry.newScratch()
                editorOpen = true
            },
            onXui = { xuiOpen = true },
            onQDash = { QDashCenter.openQDash() },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun HostsScreen(
    vault: VaultData,
    onOpen: (Session) -> Unit,
    onOpenEditor: () -> Unit,
    onXui: () -> Unit,
    onQDash: () -> Unit,
) {
    val context = LocalContext.current

    fun bindSafUri(uri: Uri?) {
        if (uri == null) {
            Toast.makeText(context, "Файл не выбран", Toast.LENGTH_SHORT).show()
            return
        }
        // постоянное право на чтение/запись — переживает ребут
        runCatching {
            context.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        }
        val cfg = (VaultRepo.data?.syncConfig ?: SyncConfig()).copy(
            backend = "saf",
            safUri = uri.toString(),
        )
        VaultRepo.setSyncConfig(cfg)
        Toast.makeText(context, "Файл синка привязан", Toast.LENGTH_SHORT).show()
    }

    val safCreateLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream"),
    ) { uri -> bindSafUri(uri) }

    val safOpenLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri -> bindSafUri(uri) }

    // OAuth Google Drive: результат Custom Tab → обмен кода → refresh token в вейлт
    val gAuthLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { res ->
        GDriveAuth.handleResult(context, res.data) { r ->
            r.fold(
                onSuccess = { rt ->
                    val cfg = (VaultRepo.data?.syncConfig ?: SyncConfig()).copy(
                        backend = "gdrive",
                        gRefreshToken = rt,
                    )
                    VaultRepo.setSyncConfig(cfg)
                    Toast.makeText(context, "Google Drive подключён", Toast.LENGTH_SHORT).show()
                },
                onFailure = { e ->
                    Toast.makeText(context, "Google: ${e.message}", Toast.LENGTH_LONG).show()
                },
            )
        }
    }
    var pendingUri by remember { mutableStateOf<Uri?>(null) }
    var busy by remember { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var searchOn by rememberSaveable { mutableStateOf(false) }
    var menuFor by remember { mutableStateOf<Session?>(null) }
    var syncSheet by remember { mutableStateOf(false) }
    var cmdHistorySheet by remember { mutableStateOf(false) }
    var gitSheet by remember { mutableStateOf(false) }
    var keysSheet by remember { mutableStateOf(0) }
    var aboutSheet by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<Session?>(null) }
    var editingIsNew by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf<Session?>(null) }
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    // «Взять настройки TLS с хаба»: идёт запрос / отчёт по нодам
    var tlsBusy by remember { mutableStateOf(false) }
    var tlsReport by remember { mutableStateOf<String?>(null) }

    fun pullTls(targets: List<Session>) {
        val hc = QDashCenter.activeClient()
        if (hc == null) {
            tlsReport = "Нет хаба QDash с ключом этого устройства — заведи хаб в QDash."
            return
        }
        val (hub, client) = hc
        tlsBusy = true
        scope.launch {
            val text = try {
                "Хаб «${hub.display}», нод: ${targets.size}\n\n" +
                    org.qterm.android.qdash.QDashTls.pull(client, targets).joinToString("\n")
            } catch (e: kotlinx.coroutines.CancellationException) {
                tlsBusy = false
                throw e
            } catch (e: Exception) {
                "✗ хаб «${hub.display}»: ${e.message ?: e}"
            }
            tlsBusy = false
            tlsReport = text
        }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) pendingUri = uri
    }

    fun runImport(uri: Uri, password: String) {
        pendingUri = null
        busy = true
        scope.launch {
            val result = withContext(Dispatchers.Default) {
                runCatching {
                    val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        ?: error("Не удалось прочитать файл")
                    VaultRepo.importFile(bytes, password)
                }
            }
            busy = false
            result.fold(
                onSuccess = { st ->
                    snackbar.showSnackbar(
                        "Нод +${st.sessions} (обновлено ${st.updatedSessions}), " +
                            "ключей +${st.keys}, сниппетов +${st.snippets}, " +
                            "Git +${st.gitCommands}, секретов +${st.secrets}",
                    )
                },
                onFailure = { e -> snackbar.showSnackbar(e.message ?: "Ошибка импорта") },
            )
        }
    }

    // сортировка нод: режим — свой на этом телефоне, ручной порядок — общий (синк, "nodes.order")
    var sortMode by remember { mutableStateOf(NodeSort.loadMode(context)) }
    var sortDesc by remember { mutableStateOf(NodeSort.loadDesc(context)) }
    // кнопка режима: другой режим — по возрастанию, тот же — сменить направление
    fun tapSort(m: NodeSortMode) {
        if (m == sortMode) {
            if (m != NodeSortMode.manual) sortDesc = !sortDesc
        } else {
            sortMode = m
            sortDesc = false
        }
        NodeSort.saveMode(context, sortMode)
        NodeSort.saveDesc(context, sortDesc)
    }
    val sortedAll = NodeSort.sort(
        vault.sessions.filter { it.deleted != true },
        sortMode,
        NodeSort.decodeOrder(vault.secrets[NodeSort.SECRET_KEY]),
        sortDesc,
    )
    val visible = sortedAll.filter {
        query.isBlank() ||
            it.name.contains(query, true) ||
            it.host.contains(query, true) ||
            it.username.contains(query, true)
    }

    /**
     * Ручной порядок: сдвинуть ноду (delta ±1) или в край (Int.MIN_VALUE / Int.MAX_VALUE). Основа — то, что
     * сейчас на экране: в режиме IP/Дата/Подпись первый же сдвиг делает текущую сортировку ручным порядком
     * и включает «Вручную».
     */
    fun moveNode(id: String, delta: Int) {
        val ids = sortedAll.map { it.id }.toMutableList()
        val from = ids.indexOfFirst { it.equals(id, ignoreCase = true) }
        if (from < 0) return
        val to = when (delta) {
            Int.MIN_VALUE -> 0
            Int.MAX_VALUE -> ids.lastIndex
            else -> (from + delta).coerceIn(0, ids.lastIndex)
        }
        if (to == from) return
        val prev = ids.toList()
        ids.add(to, ids.removeAt(from))
        VaultRepo.saveNodeOrder(ids, "меню", prev)
        if (sortMode != NodeSortMode.manual) {
            sortMode = NodeSortMode.manual
            NodeSort.saveMode(context, sortMode)
        }
    }

    // новая нода — список докручивается к ней (где бы она ни встала по сортировке)
    val listState = rememberLazyListState()
    var scrollTo by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(scrollTo, visible.size) {
        val id = scrollTo ?: return@LaunchedEffect
        val i = visible.indexOfFirst { it.id.equals(id, ignoreCase = true) }
        if (i >= 0) {
            listState.animateScrollToItem(i + if (query.isBlank()) 2 else 1) // сверху плитки и кнопки сортировки
            scrollTo = null
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                title = {
                    if (searchOn) {
                        OutlinedTextField(
                            value = query,
                            onValueChange = { query = it },
                            singleLine = true,
                            placeholder = { Text("Поиск") },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        Text("Хосты — ${visible.size}")
                    }
                },
                actions = {
                    IconButton(onClick = {
                        if (searchOn) query = ""
                        searchOn = !searchOn
                    }) {
                        Icon(
                            if (searchOn) Icons.Default.Close else Icons.Default.Search,
                            contentDescription = "Поиск",
                        )
                    }
                    var overflow by remember { mutableStateOf(false) }
                    Box {
                        IconButton(onClick = { overflow = true }) {
                            Icon(Icons.Default.MoreVert, contentDescription = "Меню")
                        }
                        DropdownMenu(expanded = overflow, onDismissRequest = { overflow = false }) {
                            DropdownMenuItem(
                                text = { Text("Импорт .qtvault") },
                                onClick = { overflow = false; picker.launch(arrayOf("*/*")) },
                            )
                            DropdownMenuItem(
                                text = { Text("Ноды 3x-ui и AWG…") },
                                onClick = { overflow = false; onXui() },
                            )
                            DropdownMenuItem(
                                text = { Text("QDash — хаб сети…") },
                                onClick = { overflow = false; onQDash() },
                            )
                            DropdownMenuItem(
                                text = { Text("Нода из выделения (3x-ui / AWG)") },
                                onClick = { overflow = false; XuiCenter.requestNodeAdd(XuiCenter.clipboardText()) },
                            )
                            DropdownMenuItem(
                                // массово: все ноды (или найденные поиском)
                                text = { Text(if (query.isBlank()) "Взять настройки TLS с хаба — все ноды" else "Взять настройки TLS с хаба — найденные (${visible.size})") },
                                enabled = visible.isNotEmpty() && !tlsBusy,
                                onClick = { overflow = false; pullTls(visible) },
                            )
                            DropdownMenuItem(
                                text = { Text("Синхронизация…") },
                                onClick = { overflow = false; syncSheet = true },
                            )
                            DropdownMenuItem(
                                text = { Text("Журнал и словарь…") },
                                onClick = { overflow = false; cmdHistorySheet = true },
                            )
                            DropdownMenuItem(
                                text = { Text("Команды Git…") },
                                onClick = { overflow = false; gitSheet = true },
                            )
                            DropdownMenuItem(
                                text = { Text("Ключи SSH…") },
                                onClick = { overflow = false; keysSheet = 1 },
                            )
                            DropdownMenuItem(
                                text = { Text("Ключи API…") },
                                onClick = { overflow = false; keysSheet = 2 },
                            )
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        if (EditorRegistry.docs.isEmpty()) "Редактор (скрапбук)"
                                        else "Редактор — вкладок ${EditorRegistry.docs.size}",
                                    )
                                },
                                onClick = { overflow = false; onOpenEditor() },
                            )
                            DropdownMenuItem(
                                text = { Text("Закрыть все сессии") },
                                enabled = TermRegistry.all().isNotEmpty(),
                                onClick = { overflow = false; TermRegistry.closeAll() },
                            )
                            DropdownMenuItem(
                                text = { Text("О приложении") },
                                onClick = { overflow = false; aboutSheet = true },
                            )
                        }
                    }
                },
            )
        },
        floatingActionButton = {
            FloatingActionButton(onClick = {
                editing = Session(name = "", host = "", username = "root")
                editingIsNew = true
            }) { Icon(Icons.Default.Add, contentDescription = "Новая нода") }
        },
    ) { pad ->
        when {
            busy -> Box(Modifier.fillMaxSize().padding(pad), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator()
                    Spacer(Modifier.height(12.dp))
                    Text("Расшифровка (PBKDF2 300k)…", style = MaterialTheme.typography.bodySmall)
                }
            }
            visible.isEmpty() && query.isBlank() ->
                Box(Modifier.fillMaxSize().padding(pad), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("Вейлт пуст", style = MaterialTheme.typography.titleMedium)
                        Spacer(Modifier.height(16.dp))
                        Button(onClick = { picker.launch(arrayOf("*/*")) }) {
                            Text("Импортировать .qtvault")
                        }
                    }
                }
            else -> LazyColumn(
                Modifier.fillMaxSize().padding(pad),
                state = listState,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                // плитки как в сайдбаре мака / шапке винды: 3x-ui · QDash · Синк
                if (query.isBlank()) item(key = "__tiles") {
                    HomeTiles(onXui = onXui, onQDash = onQDash, onSync = { syncSheet = true })
                }
                // сортировка — кнопки-заголовки как в таблице: нажал — отсортировано, ещё раз — в обратную сторону
                item(key = "__sort") {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        NodeSortMode.entries.forEach { m ->
                            SortChip(m, active = m == sortMode, desc = sortDesc) { tapSort(m) }
                        }
                    }
                }
                items(visible, key = { it.id }) { s ->
                    HostCard(
                        s = s,
                        onClick = { onOpen(s) },
                        onLongClick = { menuFor = s },
                    )
                }
                item { Spacer(Modifier.height(72.dp)) } // под FAB
            }
        }
    }

    // long-press меню ноды
    menuFor?.let { s ->
        ModalBottomSheet(onDismissRequest = { menuFor = null }) {
            Column(Modifier.navigationBarsPadding()) {
                ListItem(
                    headlineContent = { Text(s.name, fontWeight = FontWeight.Bold) },
                    supportingContent = { Text("${s.username}@${s.host}:${s.port}") },
                )
                HorizontalDivider()
                SheetAction("Подключить") { menuFor = null; onOpen(s) }
                SheetAction("Правка…") {
                    menuFor = null
                    editing = s
                    editingIsNew = false
                }
                if (TermRegistry.isOpen(s.id)) {
                    SheetAction("Отключить") { menuFor = null; TermRegistry.close(s.id) }
                }
                run {
                    // ручной порядок: шторка не закрывается — можно жать несколько раз
                    val at = sortedAll.indexOfFirst { it.id.equals(s.id, ignoreCase = true) }
                    Text(
                        if (sortMode == NodeSortMode.manual) "Порядок: ${at + 1} из ${sortedAll.size}"
                        else "Порядок: ${at + 1} из ${sortedAll.size} — сдвиг сделает текущую сортировку ручной",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    )
                    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
                        TextButton(onClick = { moveNode(s.id, Int.MIN_VALUE) }, enabled = at > 0) { Text("В начало") }
                        TextButton(onClick = { moveNode(s.id, -1) }, enabled = at > 0) { Text("Выше") }
                        TextButton(onClick = { moveNode(s.id, 1) }, enabled = at < sortedAll.lastIndex) { Text("Ниже") }
                        TextButton(onClick = { moveNode(s.id, Int.MAX_VALUE) }, enabled = at < sortedAll.lastIndex) { Text("В конец") }
                    }
                    HorizontalDivider()
                }
                SheetAction("Взять настройки TLS с хаба") { menuFor = null; pullTls(listOf(s)) }
                if (VaultRepo.hasPassword(s.id)) {
                    SheetAction("Забыть пароль") {
                        menuFor = null
                        VaultRepo.forgetPassword(s.id)
                        scope.launch { snackbar.showSnackbar("Пароль «${s.name}» удалён из вейлта") }
                    }
                }
                if (s.keyID != null) {
                    SheetAction("Отвязать ключ") {
                        menuFor = null
                        VaultRepo.unlinkKey(s.id)
                        scope.launch { snackbar.showSnackbar("Ключ отвязан — вход по паролю") }
                    }
                }
                if (s.extra.containsKey("hostkey")) {
                    SheetAction("Сбросить доверие (ключ хоста)") {
                        menuFor = null
                        VaultRepo.resetHostKey(s.id)
                        scope.launch { snackbar.showSnackbar("Доверие сброшено — при подключении ключ сохранится заново") }
                    }
                }
                SheetAction("Удалить…", color = MaterialTheme.colorScheme.error) {
                    menuFor = null
                    confirmDelete = s
                }
                Spacer(Modifier.height(16.dp))
            }
        }
    }

    // редактор
    editing?.let { s ->
        SessionEditorSheet(
            original = s,
            isNew = editingIsNew,
            vault = vault,
            hasStoredPassword = vault.secrets.containsKey("${s.id}.password"),
            onSave = { updated, newPw ->
                VaultRepo.upsertSession(updated, newPw)
                if (editingIsNew) scrollTo = updated.id
                editing = null
                if (TermRegistry.isOpen(updated.id)) {
                    scope.launch { snackbar.showSnackbar("Параметры соединения применятся при переподключении") }
                }
            },
            onDismiss = { editing = null },
        )
    }

    // подтверждение удаления
    confirmDelete?.let { s ->
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text("Удалить «${s.name}»?") },
            text = { Text("Нода и её пароль будут удалены из вейлта этого устройства.") },
            confirmButton = {
                TextButton(onClick = {
                    if (TermRegistry.isOpen(s.id)) TermRegistry.close(s.id)
                    VaultRepo.deleteSession(s.id)
                    confirmDelete = null
                }) { Text("Удалить", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("Отмена") } },
        )
    }

    if (tlsBusy) {
        AlertDialog(
            onDismissRequest = {},
            title = { Text("TLS с хаба") },
            text = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(24.dp))
                    Spacer(Modifier.width(12.dp))
                    Text("Запрашиваю список серверов хаба…")
                }
            },
            confirmButton = {},
        )
        // хаб может спросить код 2FA — диалоги XuiCenter нужны и здесь
        org.qterm.android.xui.XuiDialogHost()
    }
    tlsReport?.let { r ->
        AlertDialog(
            onDismissRequest = { tlsReport = null },
            title = { Text("Настройки TLS с хаба") },
            text = {
                SelectionContainer {
                    Text(r, modifier = Modifier.verticalScroll(rememberScrollState()))
                }
            },
            confirmButton = { TextButton(onClick = { tlsReport = null }) { Text("OK") } },
        )
    }

    if (cmdHistorySheet) {
        CmdHistorySheet(onDismiss = { cmdHistorySheet = false })
    }

    if (gitSheet) {
        GitCommandsSheet(onInsert = null, onDismiss = { gitSheet = false })
    }

    // «Ключи SSH…» (1) / «Ключи API…» (2)
    when (keysSheet) {
        1 -> org.qterm.android.ui.KeysSheet(onDismiss = { keysSheet = 0 })
        2 -> org.qterm.android.ui.ApiKeysSheet(onDismiss = { keysSheet = 0 })
    }

    if (aboutSheet) {
        AboutSheet(onDismiss = { aboutSheet = false })
    }

    if (syncSheet) {
        SyncSheet(
            onGoogleSignIn = {
                runCatching { gAuthLauncher.launch(GDriveAuth.signInIntent(context)) }
                    .onFailure { Toast.makeText(context, it.message, Toast.LENGTH_LONG).show() }
            },
            onPickSafFile = { safOpenLauncher.launch(arrayOf("*/*")) },
            onCreateSafFile = { safCreateLauncher.launch("vault.qtsync") },
            onDismiss = { syncSheet = false },
        )
    }

    pendingUri?.let { uri ->
        ImportPasswordDialog(
            onCancel = { pendingUri = null },
            onOk = { pw -> runImport(uri, pw) },
        )
    }
}

@Composable
private fun SheetAction(text: String, color: Color = Color.Unspecified, onClick: () -> Unit) {
    ListItem(
        headlineContent = { Text(text, color = color) },
        modifier = Modifier.clickable(onClick = onClick),
    )
}

private val avatarPalette = listOf(
    Color(0xFF3F7CAC), Color(0xFF5C946E), Color(0xFF9A6FB0),
    Color(0xFFB86B4B), Color(0xFF4B8A8A), Color(0xFF8A6D3B),
)

/** Тонкая кнопка-заголовок сортировки нод: активная подсвечена, со стрелкой направления. */
@Composable
private fun SortChip(m: NodeSortMode, active: Boolean, desc: Boolean, onClick: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    Box(
        Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(if (active) cs.secondaryContainer else Color.Transparent)
            .border(1.dp, if (active) cs.primary else cs.outlineVariant, RoundedCornerShape(6.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 4.dp),
    ) {
        Text(
            m.short + if (active && m != NodeSortMode.manual) (if (desc) " ↓" else " ↑") else "",
            style = MaterialTheme.typography.labelMedium,
            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
            color = if (active) cs.onSecondaryContainer else cs.onSurfaceVariant,
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun HostCard(s: Session, onClick: () -> Unit, onLongClick: () -> Unit) {
    Card(
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier
            .fillMaxWidth()
            .combinedClickable(onClick = onClick, onLongClick = onLongClick),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // аватарка ноды
            val color = avatarPalette[(s.host.hashCode() and 0x7fffffff) % avatarPalette.size]
            Box(
                Modifier.size(40.dp).clip(RoundedCornerShape(10.dp)).background(color),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Default.Dns, contentDescription = null, tint = Color.White)
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(s.name, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                Text(
                    "${s.username}@${s.host}:${s.port}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (s.keyID != null) {
                Icon(
                    Icons.Default.Key,
                    contentDescription = "Ключ из вейлта",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.width(8.dp))
            }
            val open = TermRegistry.get(s.id)
            if (open != null) {
                val st by open.controller.state.collectAsState()
                val dot = when (st) {
                    TermState.Connected -> Color(0xFF4CAF50)
                    is TermState.Failed, TermState.Disconnected -> Color(0xFFE53935)
                    else -> Color(0xFFFFC107)
                }
                Box(Modifier.size(10.dp).clip(CircleShape).background(dot))
            }
        }
    }
}

@Composable
private fun ImportPasswordDialog(onCancel: () -> Unit, onOk: (String) -> Unit) {
    var pw by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text("Пароль файла .qtvault") },
        text = {
            OutlinedTextField(
                value = pw,
                onValueChange = { pw = it },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                label = { Text("Пароль") },
            )
        },
        confirmButton = {
            TextButton(enabled = pw.isNotEmpty(), onClick = { onOk(pw) }) { Text("Импорт") }
        },
        dismissButton = { TextButton(onClick = onCancel) { Text("Отмена") } },
    )
}

/** Плитки главного экрана: значок + заголовок + подзаголовок (как сайдбар мака 2×2). */
@Composable
private fun HomeTiles(onXui: () -> Unit, onQDash: () -> Unit, onSync: () -> Unit) {
    @Suppress("UNUSED_VARIABLE") val v = VaultRepo.data // подписка: подзаголовки из вейлта
    val master = remember(v) { org.qterm.android.xui.XuiStore.panels().firstOrNull { it.isMaster }?.name }
    val hubs = remember(v) { org.qterm.android.qdash.QDashStore.hubs() }
    val sync by SyncEngine.status.collectAsState()
    val syncSub = when (val st = sync) {
        is SyncEngine.Status.Running -> "синхронизация…"
        is SyncEngine.Status.Ok -> "ок · " + st.at.take(16).replace("T", " ")
        is SyncEngine.Status.Error -> "ошибка"
        else -> if (v?.syncConfig?.enabled == true) "включён" else "выключен"
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Tile("3x-ui", master ?: "главная не задана", Icons.Default.Hub, Color(0xFF3F7CAC), Modifier.weight(1f), onXui)
        Tile("QDash", hubs.firstOrNull()?.display ?: "хабов нет", Icons.Default.Lan, Color(0xFF5C946E), Modifier.weight(1f), onQDash)
        Tile("Синк", syncSub, Icons.Default.Sync, Color(0xFF9A6FB0), Modifier.weight(1f), onSync)
    }
}

@Composable
private fun Tile(title: String, sub: String, icon: androidx.compose.ui.graphics.vector.ImageVector, color: Color, modifier: Modifier, onClick: () -> Unit) {
    Card(shape = RoundedCornerShape(12.dp), modifier = modifier.clickable(onClick = onClick)) {
        Column(Modifier.padding(10.dp)) {
            Box(Modifier.size(28.dp).clip(RoundedCornerShape(8.dp)).background(color), contentAlignment = Alignment.Center) {
                Icon(icon, contentDescription = null, tint = Color.White, modifier = Modifier.size(18.dp))
            }
            Spacer(Modifier.height(6.dp))
            Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, maxLines = 1)
            Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
        }
    }
}
