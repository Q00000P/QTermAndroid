package org.qterm.android.vault

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.Collator

/** Режим сортировки нод — свой на этом устройстве, в синк не идёт. */
enum class NodeSortMode(val title: String, val short: String) {
    ip("По IP", "IP"),
    added("По дате добавления", "Дата"),
    name("По подписи", "Подпись"),
    manual("Вручную", "Вручную"),
}

/**
 * Сортировка нод — канон мака (NodeSort.swift) и винды (NodeSort.cs).
 * Режим — SharedPreferences "hosts"/"nodeSortMode".
 * Ручной порядок — общий: секрет вейлта "nodes.order" = {"ids":[UUID…],"updatedAt":ISO},
 * LWW по updatedAt (VaultMerge.isLwwSecret). UUID — в верхнем регистре, читаем без учёта регистра.
 * Дата добавления — extra["createdAt"] ноды (ISO8601 без долей секунд), едет вместе с нодой.
 */
object NodeSort {
    const val SECRET_KEY = "nodes.order"
    const val CREATED_KEY = "createdAt"

    fun isLww(key: String): Boolean = key.startsWith("nodes.")

    fun loadMode(ctx: Context): NodeSortMode {
        val raw = ctx.getSharedPreferences("hosts", Context.MODE_PRIVATE).getString("nodeSortMode", null)
        return NodeSortMode.entries.firstOrNull { it.name == raw } ?: NodeSortMode.manual
    }

    fun saveMode(ctx: Context, m: NodeSortMode) {
        ctx.getSharedPreferences("hosts", Context.MODE_PRIVATE).edit().putString("nodeSortMode", m.name).apply()
    }

    /** Обратный порядок (повторное нажатие на кнопку режима) — свой на устройстве; для manual не действует. */
    fun loadDesc(ctx: Context): Boolean =
        ctx.getSharedPreferences("hosts", Context.MODE_PRIVATE).getBoolean("nodeSortDesc", false)

    fun saveDesc(ctx: Context, d: Boolean) {
        ctx.getSharedPreferences("hosts", Context.MODE_PRIVATE).edit().putBoolean("nodeSortDesc", d).apply()
    }

    // ---------------------------------------------------------------- ручной порядок

    fun decodeOrder(raw: String?): List<String> {
        if (raw.isNullOrEmpty()) return emptyList()
        return runCatching {
            val a = JSONObject(raw).optJSONArray("ids") ?: return emptyList()
            (0 until a.length()).mapNotNull { a.optString(it).takeIf { s -> s.isNotEmpty() }?.uppercase() }
        }.getOrDefault(emptyList())
    }

    /** by — устройство, how — чем (меню / отмена), prev — порядок до изменения (для «Отменить» на любом устройстве). */
    fun encodeOrder(ids: List<String>, now: String, how: String = "", prev: List<String> = emptyList()): String {
        val o = JSONObject().put("ids", JSONArray(ids.map { it.uppercase() })).put("updatedAt", now)
            .put("by", "андроид ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}".trim()).put("how", how)
        if (prev.isNotEmpty()) o.put("prev", JSONArray(prev.map { it.uppercase() }))
        return o.toString()
    }

    // ---------------------------------------------------------------- ключи сравнения

    private val ipRe = Regex("""(?<![0-9.])(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})(?![0-9])""")

    /** Первый IPv4 в строке: октеты и совпадение. */
    fun firstIPv4(s: String?): Pair<IntArray, MatchResult>? {
        if (s.isNullOrEmpty()) return null
        for (m in ipRe.findAll(s)) {
            val o = IntArray(4) { m.groupValues[it + 1].toIntOrNull() ?: 999 }
            if (o.all { it <= 255 }) return o to m
        }
        return null
    }

    /** IP ноды: из хоста, иначе из подписи. */
    fun ip(s: Session): IntArray? = firstIPv4(s.host)?.first ?: firstIPv4(s.name)?.first

    private const val TRIM = " \t\r\n-–—·|:;,/\\()[]_#"

    /** Подпись после IP: «1.1.1.1 NL» → «NL». Без IP — подпись целиком. */
    fun label(s: Session): String {
        var n = s.name
        firstIPv4(n)?.let { n = n.removeRange(it.second.range) }
        return n.trim { it in TRIM }
    }

    private val collator: Collator = Collator.getInstance().apply { strength = Collator.SECONDARY }

    private fun cmpIp(a: Session, b: Session): Int {
        val x = ip(a)
        val y = ip(b)
        if (x != null && y != null) {
            for (i in 0 until 4) if (x[i] != y[i]) return x[i].compareTo(y[i])
            return 0
        }
        if (x != null) return -1 // адреса — раньше доменов
        if (y != null) return 1
        return collator.compare(a.host, b.host)
    }

    private fun cmpLabel(a: Session, b: Session): Int {
        val x = label(a)
        val y = label(b)
        if (x.isEmpty() != y.isEmpty()) return if (x.isEmpty()) 1 else -1 // без подписи — в конец
        return collator.compare(x, y)
    }

    private fun created(s: Session): String = s.extra[CREATED_KEY] ?: ""

    /** list — живые ноды в порядке хранения (он же — последний ключ: сортировка стабильная). */
    fun sort(list: List<Session>, mode: NodeSortMode, manual: List<String>, desc: Boolean): List<Session> {
        val r = sort(list, mode, manual)
        return if (desc && mode != NodeSortMode.manual) r.reversed() else r
    }

    fun sort(list: List<Session>, mode: NodeSortMode, manual: List<String>): List<Session> {
        // sortedWith стабильная — порядок хранения сохраняется при равенстве
        val byAdded = compareBy<Session> { created(it) }
        return when (mode) {
            NodeSortMode.ip -> list.sortedWith { a, b -> cmpIp(a, b).takeIf { it != 0 } ?: cmpLabel(a, b) }
            NodeSortMode.name -> list.sortedWith { a, b -> cmpLabel(a, b).takeIf { it != 0 } ?: cmpIp(a, b) }
            NodeSortMode.added -> list.sortedWith(byAdded)
            NodeSortMode.manual -> {
                val pos = HashMap<String, Int>()
                manual.forEachIndexed { i, id -> pos.putIfAbsent(id.uppercase(), i) }
                val placed = list.filter { pos.containsKey(it.id.uppercase()) }.sortedBy { pos[it.id.uppercase()] }
                // нет в ручном порядке (новые, пришедшие синком) — в конец, по дате добавления
                val rest = list.filter { !pos.containsKey(it.id.uppercase()) }.sortedWith(byAdded)
                placed + rest
            }
        }
    }
}
