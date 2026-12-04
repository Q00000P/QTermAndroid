package org.qterm.android.qdash

import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_WEAK
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.qterm.android.vault.VaultRepo
import org.qterm.android.vault.nowIso
import org.qterm.android.xui.BtnRow
import org.qterm.android.xui.J
import org.qterm.android.xui.LogKind
import org.qterm.android.xui.SmallBtn
import org.qterm.android.xui.XuiCenter
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale

// Аварийный ключ подписей QDash (хаб 7.11+) — порт QDashSOS.swift / QDashSOS.cs. Второй ключ, которому роутеры
// верят как хабу; хаб его не хранит. Хранение — канон: секрет вейлта "qdash.sos:<pub>" (шифром, едет синком,
// LWW по updatedAt как всё qdash.*). pub — открытая половина ed25519, base64 без «=» (как GET /api/sig → sos).
// Новый выпуск того же хаба прежний не стирает: тот получает replacedAt («заменён»).
// Ключ не пишется ни в журналы, ни в историю запросов: в журнал — только 12 знаков открытой половины.

@Serializable
data class QDashSOS(
    val kind: String = "qdash-sos",
    val title: String = "",
    val secret: String = "",
    val pub: String = "",
    val hub: String = "",
    val hubFP: String = "",
    val hubId: String? = null,
    val at: Long = 0,
    val replacedAt: String? = null,
    val updatedAt: String? = null,
    val deleted: Boolean? = null,
) {
    val pubShort: String get() = pub.take(22)
    val pub12: String get() = pub.take(12)
    val atText: String get() = if (at > 0) SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.ROOT).format(Date(at * 1000)) else "—"
    val replacedText: String?
        get() = replacedAt?.takeIf { it.isNotEmpty() }?.let { r ->
            "заменён " + (runCatching { SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.ROOT).format(Date.from(java.time.Instant.parse(r))) }.getOrNull() ?: r)
        }

    /** Тот же хаб: по подписи хаба (если она есть у обеих записей), иначе по хабу QTerm. */
    fun sameHub(o: QDashSOS): Boolean {
        val a = SosKey.normFP(hubFP)
        val b = SosKey.normFP(o.hubFP)
        if (a.isNotEmpty() && b.isNotEmpty()) return a == b
        return !hubId.isNullOrEmpty() && hubId.equals(o.hubId, ignoreCase = true)
    }
}

/** Ключ QDSOS1-<base64url seed 32 байта>: проверка формата и открытая половина (ed25519 из seed). */
object SosKey {
    const val PREFIX = "QDSOS1-"

    fun normFP(s: String?): String = (s ?: "").uppercase().filter { it.isLetterOrDigit() }

    /** Без пробелов и переносов (ключ из заметок). */
    fun normalize(s: String?): String = (s ?: "").filter { !it.isWhitespace() }

    data class Checked(val key: String?, val pub: String?, val error: String?)

    fun check(text: String?): Checked {
        val t = normalize(text)
        if (t.isEmpty()) return Checked(null, null, "ключ пуст")
        if (!t.startsWith(PREFIX)) return Checked(null, null, "ключ должен начинаться с $PREFIX — это не аварийный ключ QDash (или скопирован не с начала)")
        val b = t.substring(PREFIX.length).trimEnd('=')
        b.firstOrNull { !(it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '_') }?.let {
            return Checked(null, null, "в ключе лишний знак «$it»: после $PREFIX — только base64url (A–Z a–z 0–9 - _)")
        }
        val seed = runCatching { Base64.getUrlDecoder().decode(b) }.getOrNull()
            ?: return Checked(null, null, "ключ не читается как base64url — скопирован с ошибкой или обрезан")
        if (seed.size != 32) return Checked(null, null, "после $PREFIX ${seed.size} байт, а нужно 32 — ключ скопирован не целиком (${b.length} знаков из 43)")
        val pub = Ed25519PrivateKeyParameters(seed, 0).generatePublicKey().encoded
        return Checked(PREFIX + b, Base64.getEncoder().withoutPadding().encodeToString(pub), null)
    }
}

object QDashSOSStore {
    const val PREFIX = "qdash.sos:"

    /** Меняется при каждой записи — экраны перечитывают список. */
    var rev by mutableIntStateOf(0)

    fun list(): List<QDashSOS> = VaultRepo.secretsSnapshot()
        .filterKeys { it.startsWith(PREFIX) }.values
        .mapNotNull { runCatching { QJson.decodeFromString(QDashSOS.serializer(), it) }.getOrNull() }
        .filter { it.deleted != true && it.secret.isNotEmpty() }

    /** Сохранить ключ; прежние живые ключи того же хаба — «заменён <сейчас>». Возвращает, сколько помечено. */
    fun save(rec: QDashSOS): Int {
        val now = nowIso()
        var n = 0
        for (old in list()) {
            if (old.pub == rec.pub || old.replacedAt != null || !old.sameHub(rec)) continue
            VaultRepo.putSecret(PREFIX + old.pub, QJson.encodeToString(QDashSOS.serializer(), old.copy(replacedAt = now, updatedAt = now)))
            n++
        }
        VaultRepo.putSecret(PREFIX + rec.pub, QJson.encodeToString(QDashSOS.serializer(), rec.copy(replacedAt = null, deleted = null, updatedAt = now)))
        rev++
        return n
    }

    /** Показ и копирование ключа — каждый раз отпечаток или PIN телефона (нет ни того, ни другого — без вопроса). */
    suspend fun confirm(reason: String): Boolean {
        val act = QDashBio.activity ?: return false
        val auth = BIOMETRIC_WEAK or DEVICE_CREDENTIAL
        if (BiometricManager.from(act).canAuthenticate(auth) != BiometricManager.BIOMETRIC_SUCCESS) return true
        return try { QDashBio.prompt("QDash", reason, null, auth); true } catch (_: QDashBio.Cancelled) { false }
    }

    /** Ответ хаба на «use» целиком: ok / error, по каждому роутеру «ok» или причина, остальные поля — как есть. */
    fun resultText(j: JsonObject, hub: String): String {
        val sb = StringBuilder("Хаб «$hub» — восстановление аварийным ключом: " + if (J.bool(j, "ok")) "ok" else "ОШИБКА: " + J.str(j, "error"))
        J.obj(j, "result")?.takeIf { it.isNotEmpty() }?.let { res ->
            val good = res.values.count { (it as? JsonPrimitive)?.content == "ok" }
            sb.append("\nРоутеры: ok $good из ${res.size}")
            res.keys.sortedBy { it.lowercase() }.forEach { k -> sb.append("\n  $k: ${(res[k] as? JsonPrimitive)?.content ?: res[k].toString()}") }
        }
        j.keys.sorted().filter { it !in setOf("ok", "error", "result", "key") }.forEach { k ->
            val v = j[k].toString()
            sb.append("\n$k: " + if (v.length > 400) v.take(400) + "…" else v)
        }
        return sb.toString()
    }
}

/** Выпуск в портале QTerm: ответ POST /api/sig/sos с ключом → диалог «сохранить в вейлт?» (QDashSOSOfferDialog). */
object QDashSOSOffer {
    data class Pending(val rec: QDashSOS, val warn: String)

    var pending by mutableStateOf<Pending?>(null)

    /** vault (хаб 7.11.3+) — готовая запись; у 7.11.1–7.11.2 её нет — собираем из key/pub и хаба вкладки. */
    fun offer(j: JsonObject, hub: QDashHub?) {
        val v = J.obj(j, "vault")?.takeIf { J.str(it, "kind") == "qdash-sos" }
        var r = if (v != null) QDashSOS(title = J.str(v, "title"), secret = J.str(v, "secret"), pub = J.str(v, "pub"),
            hub = J.str(v, "hub"), hubFP = J.str(v, "hubFP"), at = J.long(v, "at"))
        else QDashSOS(secret = J.str(j, "key"), pub = J.str(j, "pub"))
        if (!r.secret.startsWith(SosKey.PREFIX)) return
        if (r.hub.isEmpty()) r = r.copy(hub = hub?.display ?: "")
        if (r.title.isEmpty()) r = r.copy(title = "QDash — аварийный ключ подписей (${r.hub})")
        if (r.at == 0L) r = r.copy(at = System.currentTimeMillis() / 1000)
        r = r.copy(hubId = hub?.id?.uppercase())
        val c = SosKey.check(r.secret)
        var warn = ""
        if (c.error == null) {
            if (r.pub.isNotEmpty() && r.pub != c.pub) warn = "⚠ Открытая половина из ответа хаба (${r.pubShort}…) не совпадает с посчитанной из ключа (${c.pub!!.take(22)}…)."
            r = r.copy(secret = c.key!!, pub = c.pub!!)
        } else {
            warn = "⚠ Ключ из ответа хаба не прошёл проверку: ${c.error}"
            if (r.pub.isEmpty()) return
        }
        val p = Pending(r, warn)
        XuiCenter.launch { pending = p }
    }
}

@Composable
fun QDashSOSOfferDialog(onLog: (String) -> Unit) {
    val p = QDashSOSOffer.pending ?: return
    val r = p.rec
    AlertDialog(
        onDismissRequest = { },
        title = { Text("Сохранить аварийный ключ хаба «${r.hub}» в вейлт?") },
        text = {
            SelectionContainer {
                Text(
                    "Ключ, которому роутеры верят как хабу. Хаб его не хранит — без сохранения он останется только на экране портала.\n" +
                        "В вейлте — шифром, синком уедет на мак и винду. Прежний ключ этого хаба останется с пометкой «заменён».\n\n" +
                        "Хаб: ${r.hub}" + (if (r.hubFP.isNotEmpty()) "\nПодпись хаба: ${r.hubFP}" else "") +
                        "\nОткрытая половина: ${r.pubShort}…\nВыпущен: ${r.atText}" + (if (p.warn.isNotEmpty()) "\n\n${p.warn}" else ""),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                QDashSOSOffer.pending = null
                val n = QDashSOSStore.save(r)
                onLog("✓ аварийный ключ ${r.pub12}… сохранён в вейлт" + if (n > 0) " · прежний помечен «заменён»" else "")
            }) { Text("Сохранить в вейлт") }
        },
        dismissButton = {
            TextButton(onClick = {
                QDashSOSOffer.pending = null
                onLog("аварийный ключ ${r.pub12}… не сохранён — остался только на экране портала")
            }) { Text("Не сохранять") }
        },
    )
}

/** Экран QDash → «Устройство»: аварийные ключи из вейлта, сверка с хабом, показ, восстановление, добавить руками. */
@Composable
fun QDashSOSCard(m: QDashModel) {
    val clip = LocalClipboardManager.current
    val rev = QDashSOSStore.rev
    val list = remember(rev, m.selectedHub) {
        QDashSOSStore.list().sortedWith(compareBy<QDashSOS> { if (it.replacedAt == null) 0 else 1 }.thenByDescending { it.at })
    }
    var revealed by remember { mutableStateOf(setOf<String>()) }
    var hubSos by remember(m.selectedHub) { mutableStateOf<String?>(null) }
    var hubSosAt by remember(m.selectedHub) { mutableStateOf("") }
    var note by remember(m.selectedHub) { mutableStateOf("") }
    var result by remember { mutableStateOf("") }
    var add by remember { mutableStateOf(false) }
    var restoreOf by remember { mutableStateOf<QDashSOS?>(null) }
    var sigRev by remember { mutableIntStateOf(0) }
    val h = m.sel
    val client = m.client

    LaunchedEffect(m.selectedHub, client, sigRev) {
        val c = client ?: run { hubSos = null; note = "нет ключа устройства"; return@LaunchedEffect }
        runCatching { c.get("/api/sig") }
            .onSuccess { j ->
                hubSos = J.str(j, "sos")
                val at = J.long(j, "sosAt")
                hubSosAt = if (at > 0) SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.ROOT).format(Date(at * 1000)) else ""
                note = ""
            }
            .onFailure { hubSos = null; note = "сверка не удалась — ${it.message} (хаб старше 7.11?)" }
    }

    Card(shape = RoundedCornerShape(12.dp)) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Аварийный ключ подписей (QDash 7.11+)", fontWeight = FontWeight.Bold)
            SelectionContainer {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Второй ключ, которому роутеры верят как хабу. Выпускается в портале: Настройки → Безопасность → Подписи роутеров → «выпустить» — QTerm сразу предлагает сохранить его сюда. Потерян хаб вместе с копиями — на новом хабе «Восстановить доступ этим ключом».",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    val s = hubSos
                    Text(
                        when {
                            h == null -> "Хаб не выбран."
                            s == null -> "Хаб «${h.display}»: " + note.ifEmpty { "не сверяли" }
                            s.isEmpty() -> "Хаб «${h.display}»: аварийный ключ не выпущен или снят — роутеры ему не верят."
                            else -> "Хаб «${h.display}» верит аварийному ключу ${s.take(22)}…" + (if (hubSosAt.isNotEmpty()) " (выпущен $hubSosAt)" else "") +
                                if (list.any { it.pub == s }) " — он есть в вейлте ✓" else " — ЕГО НЕТ В ВЕЙЛТЕ"
                        },
                        style = MaterialTheme.typography.bodySmall,
                    )
                    if (list.isEmpty()) Text("В вейлте аварийных ключей нет.", style = MaterialTheme.typography.bodySmall)
                }
            }
            list.forEach { r ->
                val shown = r.pub in revealed
                Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(8.dp)).padding(8.dp)) {
                    SelectionContainer {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(r.title.ifEmpty { "Аварийный ключ" }, fontWeight = FontWeight.SemiBold)
                            r.replacedText?.let { Text(it, color = Color(0xFFFFA726), style = MaterialTheme.typography.bodySmall) }
                            Text("хаб: ${r.hub.ifEmpty { "—" }}", style = MaterialTheme.typography.bodySmall)
                            Text("подпись хаба: ${r.hubFP.ifEmpty { "—" }}", style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                            Text("выпущен: ${r.atText}", style = MaterialTheme.typography.bodySmall)
                            Text("открытая половина: ${r.pubShort}…", style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                            Text("ключ: " + if (shown) r.secret else SosKey.PREFIX + "•".repeat(16), style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                            val s = hubSos
                            if (s != null && h != null) {
                                when {
                                    s == r.pub -> Text("хаб «${h.display}» верит этому ключу ✓", color = Color(0xFF66BB6A), style = MaterialTheme.typography.bodySmall)
                                    r.hubId.equals(h.id, ignoreCase = true) && s.isEmpty() ->
                                        Text("у хаба аварийный ключ снят — роутеры этому ключу больше не верят", color = Color(0xFFFFA726), style = MaterialTheme.typography.bodySmall)
                                    r.hubId.equals(h.id, ignoreCase = true) ->
                                        Text("хаб верит другому ключу (выпущен новый?) — ${s.take(22)}…", color = Color(0xFFFFA726), style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                    BtnRow {
                        SmallBtn(if (shown) "Скрыть" else "Показать…") {
                            if (shown) revealed = revealed - r.pub
                            else XuiCenter.launch { if (QDashSOSStore.confirm("показать аварийный ключ QDash")) revealed = revealed + r.pub }
                        }
                        SmallBtn("Скопировать ключ…") {
                            XuiCenter.launch {
                                if (shown || QDashSOSStore.confirm("скопировать аварийный ключ QDash")) {
                                    clip.setText(AnnotatedString(r.secret))
                                    m.log("аварийный ключ ${r.pub12}… скопирован в буфер")
                                }
                            }
                        }
                        SmallBtn("Скопировать открытую половину") { clip.setText(AnnotatedString(r.pub)) }
                        SmallBtn("Восстановить доступ этим ключом…", enabled = client != null) { restoreOf = r }
                    }
                }
            }
            if (result.isNotEmpty()) SelectionContainer { Text(result, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace) }
        }
        BtnRow {
            SmallBtn("Добавить ключ…") { add = true }
            SmallBtn("Сверить с хабом", enabled = client != null) { sigRev++ }
        }
    }

    restoreOf?.let { r ->
        AlertDialog(
            onDismissRequest = { restoreOf = null },
            title = { Text("Восстановить доступ к роутерам на хабе «${h?.display ?: ""}»?") },
            text = {
                SelectionContainer {
                    Text("Ключ: ${r.title} · открытая половина ${r.pubShort}…\n\nХаб узнает ключи агентов и раздаст им доверие к себе, подписав этим ключом; ключ проживёт в памяти хаба 15 минут. " +
                        "Ключ уйдёт хабу один раз (в конверте); в журналы QTerm не пишется. Код 2FA хаб спросит сам.", style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    restoreOf = null
                    val c = client ?: return@TextButton
                    val hub = h?.display ?: ""
                    XuiCenter.launch {
                        if (!QDashSOSStore.confirm("применить аварийный ключ QDash")) return@launch
                        m.log("аварийный ключ ${r.pub12}… → хаб «$hub»: восстановление доступа…")
                        runCatching { c.post("/api/sig/sos", buildJsonObject { put("action", "use"); put("key", r.secret) }) }
                            .onSuccess { j ->
                                result = QDashSOSStore.resultText(j, hub)
                                if (J.bool(j, "ok")) m.log("✓ восстановление аварийным ключом: ответ хаба — в блоке «Аварийный ключ»", LogKind.OK)
                                else m.log("✗ восстановление: ${J.str(j, "error")}", LogKind.ERR)
                            }
                            .onFailure {
                                result = "✗ хаб «$hub»: ${it.message}"
                                m.log("✗ восстановление аварийным ключом: ${it.message}", LogKind.ERR)
                            }
                        sigRev++
                    }
                }) { Text("Восстановить") }
            },
            dismissButton = { TextButton(onClick = { restoreOf = null }) { Text("Отмена") } },
        )
    }

    if (add) {
        var key by remember { mutableStateOf("") }
        var fp by remember { mutableStateOf("") }
        var title by remember { mutableStateOf("") }
        val hubs = remember { QDashStore.hubs() }
        var hubSel by remember { mutableStateOf(h?.id) }
        var menu by remember { mutableStateOf(false) }
        val c = SosKey.check(key)
        val empty = SosKey.normalize(key).isEmpty()
        AlertDialog(
            onDismissRequest = { add = false },
            title = { Text("Аварийный ключ QDash — добавить в вейлт") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Ключ QDSOS1-… — пробелы и переносы строк из заметок уберутся сами.", style = MaterialTheme.typography.bodySmall)
                    OutlinedTextField(key, { key = it }, minLines = 2, textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace), modifier = Modifier.fillMaxWidth())
                    if (!empty) SelectionContainer {
                        Text(if (c.error == null) "✓ ключ читается · открытая половина: ${c.pub}" else "✗ ${c.error}",
                            color = if (c.error == null) Color(0xFF66BB6A) else Color(0xFFEF5350), style = MaterialTheme.typography.bodySmall)
                    }
                    Box {
                        OutlinedButton(onClick = { menu = true }, modifier = Modifier.fillMaxWidth()) {
                            Text("Хаб: " + (hubs.firstOrNull { it.id.equals(hubSel, true) }?.display ?: "не из известных QTerm"))
                        }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            DropdownMenuItem(text = { Text("не из известных QTerm") }, onClick = { hubSel = null; menu = false })
                            hubs.forEach { hh -> DropdownMenuItem(text = { Text(hh.display) }, onClick = { hubSel = hh.id; menu = false }) }
                        }
                    }
                    OutlinedTextField(fp, { fp = it }, singleLine = true, label = { Text("Подпись хаба (необязательно)") }, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(title, { title = it }, singleLine = true, label = { Text("Название (необязательно)") }, modifier = Modifier.fillMaxWidth())
                }
            },
            confirmButton = {
                TextButton(enabled = !empty && c.error == null, onClick = {
                    val hh = hubs.firstOrNull { it.id.equals(hubSel, true) }
                    val hubName = hh?.display ?: ""
                    val r = QDashSOS(
                        secret = c.key!!, pub = c.pub!!, hub = hubName, hubId = hh?.id?.uppercase(), hubFP = fp.trim(),
                        title = title.trim().ifEmpty { "QDash — аварийный ключ подписей" + if (hubName.isNotEmpty()) " ($hubName)" else "" },
                    )
                    add = false
                    val n = QDashSOSStore.save(r)
                    m.log("✓ аварийный ключ ${r.pub12}… добавлен в вейлт руками" + if (n > 0) " · прежний помечен «заменён»" else "", LogKind.OK)
                }) { Text("Добавить") }
            },
            dismissButton = { TextButton(onClick = { add = false }) { Text("Отмена") } },
        )
    }
}
