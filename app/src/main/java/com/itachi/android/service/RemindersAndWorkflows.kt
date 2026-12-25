package com.itachi.android.service

import com.itachi.android.core.Ids
import com.itachi.android.core.ItachiClock
import com.itachi.android.core.ItachiJson
import com.itachi.android.core.Origin
import com.itachi.android.core.store.SqlDriver
import com.itachi.android.core.store.SqlRow
import com.itachi.android.core.str
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.io.InputStream

data class ReminderItem(
    val id: String,
    val atMs: Long,
    val text: String,
    val kind: String,
    val lang: String,
    val state: String,
    val created: Long
)

class ReminderStore(
    private val db: SqlDriver,
    private val clock: ItachiClock,
    private val onScheduled: (ReminderItem) -> Unit = {},
    private val onCancelled: (String) -> Unit = {}
) {
    fun add(atMs: Long, text: String, kind: String = "note", lang: String = "zh"): ReminderItem {
        val item = ReminderItem(
            id = Ids.newId("rem"),
            atMs = atMs,
            text = text.trim().take(160),
            kind = kind,
            lang = lang,
            state = "pending",
            created = clock.nowMs()
        )
        db.exec(
            "INSERT INTO reminders(id,at,text,kind,lang,state,created) VALUES(?,?,?,?,?,?,?)",
            listOf(item.id, item.atMs, item.text, item.kind, item.lang, item.state, item.created)
        )
        onScheduled(item)
        return item
    }

    fun pending(): List<ReminderItem> = db.query(
        "SELECT * FROM reminders WHERE state = 'pending' ORDER BY at",
        emptyList(),
        ::mapReminder
    )

    fun cancel(id: String): Boolean {
        val n = db.exec("UPDATE reminders SET state='cancelled' WHERE id=? AND state='pending'", listOf(id))
        if (n > 0) onCancelled(id)
        return n > 0
    }

    fun markFired(id: String) {
        db.exec("UPDATE reminders SET state='fired' WHERE id=?", listOf(id))
    }

    private fun mapReminder(r: SqlRow) = ReminderItem(
        r.str("id"), r.long("at"), r.str("text"), r.str("kind"),
        r.str("lang"), r.str("state"), r.long("created")
    )
}

data class WorkflowMacro(
    val id: String,
    val name: String,
    val command: String,
    val runs: Long
)

/**
 * Innovation #5: Activates the `workflows` table so the owner can save custom quick-command macros
 * displayed as chips in the Cockpit and executed through Guardian.
 */
class WorkflowStore(private val db: SqlDriver, private val clock: ItachiClock) {
    init {
        ensureDefaults()
    }

    private fun ensureDefaults() {
        val existing = (db.scalar("SELECT COUNT(*) FROM workflows") as? Number)?.toLong() ?: 0L
        if (existing > 0L) return
        val defaults = listOf(
            "今日计划" to "今日计划",
            "系统自检" to "系统状态",
            "图解量子" to "图解 量子计算",
            "北京天气" to "北京天气",
            "帮助指南" to "帮助"
        )
        defaults.forEach { (name, cmd) ->
            runCatching { save(name, cmd, Origin.OWNER) }
        }
    }

    fun all(): List<WorkflowMacro> = db.query(
        "SELECT id, name, body, runs FROM workflows ORDER BY runs DESC, updated DESC LIMIT 20"
    ) { WorkflowMacro(it.str("id"), it.str("name"), it.str("body"), it.long("runs")) }

    fun save(name: String, command: String, by: Origin): WorkflowMacro {
        if (by != Origin.OWNER) throw SecurityException("Only the owner can save workflow macros.")
        val cleanName = name.trim().take(24)
        val cleanCmd = command.trim().take(200)
        require(cleanName.isNotBlank() && cleanCmd.isNotBlank()) { "名称和指令不能为空。" }
        val id = Ids.newId("wf")
        val now = clock.nowMs()
        db.tx {
            val updated = db.exec(
                "UPDATE workflows SET body = ?, updated = ? WHERE name = ?",
                listOf(cleanCmd, now, cleanName)
            )
            if (updated == 0) {
                db.exec(
                    "INSERT INTO workflows(id,name,body,trusted,runs,failures,updated) VALUES(?,?,?,1,0,0,?)",
                    listOf(id, cleanName, cleanCmd, now)
                )
            }
        }
        return all().first { it.name == cleanName }
    }

    fun recordRun(name: String) {
        db.exec("UPDATE workflows SET runs = runs + 1, updated = ? WHERE name = ?", listOf(clock.nowMs(), name))
    }

    fun delete(name: String, by: Origin) {
        if (by != Origin.OWNER) throw SecurityException("Only the owner can delete workflow macros.")
        db.exec("DELETE FROM workflows WHERE name = ?", listOf(name))
    }
}

data class ChatEntry(val id: String, val source: String, val title: String, val atMs: Long, val text: String)

/**
 * Hardened ChatImportStore (Pro Audit Fix #12):
 * - Caps stream at 10 MB to avoid budget-device OOM during DOM parsing.
 * - Sorts ChatGPT mapping nodes chronologically via create_time and uses contentOrNull safely.
 * - Hashes full body content (not just first 200 chars) to avoid collisions.
 */
class ChatImportStore(private val db: SqlDriver, private val clock: ItachiClock) {
    companion object {
        const val MAX_IMPORT_BYTES = 10 * 1024 * 1024
    }

    fun importJsonStream(stream: InputStream, sourceHint: String = "import"): Int {
        val buf = java.io.ByteArrayOutputStream()
        val chunk = ByteArray(16384)
        var n: Int
        while (stream.read(chunk).also { n = it } > 0) {
            buf.write(chunk, 0, n)
            if (buf.size() > MAX_IMPORT_BYTES) {
                throw IllegalArgumentException("导入文件超过 10 MB 移动内存安全上限，请拆分后导入。")
            }
        }
        val raw = buf.toString(Charsets.UTF_8.name())
        val root = ItachiJson.parseElement(raw) ?: throw IllegalArgumentException("无法解析 JSON 文件。")
        var count = 0
        val now = clock.nowMs()

        fun save(title: String, text: String, source: String) {
            if (text.isBlank()) return
            val id = Ids.sha256Hex("$source|$title|$text").take(24)
            db.exec(
                """INSERT OR REPLACE INTO chats(id,source,title,at,text,imported)
                   VALUES(?,?,?,?,?,?)""",
                listOf(id, source, title.take(120), now, text.take(40_000), now)
            )
            count++
        }

        if (root is JsonArray) {
            for (item in root.take(300)) {
                val obj = item as? JsonObject ?: continue
                val title = obj.str("title") ?: obj.str("name") ?: "导入对话"
                val chatMessages = obj["chat_messages"] as? JsonArray
                if (chatMessages != null) {
                    val body = chatMessages.mapNotNull { m ->
                        val mo = m as? JsonObject ?: return@mapNotNull null
                        val sender = mo.str("sender") ?: "msg"
                        val txt = mo.str("text").orEmpty()
                        if (txt.isBlank()) null else "$sender: $txt"
                    }.joinToString("\n")
                    save(title, body, "claude")
                    continue
                }
                val mapping = obj["mapping"] as? JsonObject
                if (mapping != null) {
                    val ordered = mapping.values.mapNotNull { v ->
                        val msg = (v as? JsonObject)?.get("message") as? JsonObject ?: return@mapNotNull null
                        val ts = (msg["create_time"] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull() ?: 0.0
                        val role = (msg["author"] as? JsonObject)?.str("role") ?: "msg"
                        val contentParts = (msg["content"] as? JsonObject)?.get("parts") as? JsonArray
                        val text = contentParts?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                            ?.joinToString(" ").orEmpty().trim()
                        if (text.isBlank()) null else ts to "$role: $text"
                    }.sortedBy { it.first }
                    save(title, ordered.joinToString("\n") { it.second }, "chatgpt")
                    continue
                }
                val text = obj.str("text") ?: obj.str("content").orEmpty()
                if (text.isNotBlank()) save(title, text, sourceHint)
            }
        } else if (root is JsonObject) {
            val title = root.str("title") ?: "导入对话"
            val text = root.str("text") ?: root.toString()
            save(title, text, sourceHint)
        }
        return count
    }

    fun search(query: String, limit: Int = 8): List<ChatEntry> {
        val q = query.trim().lowercase()
        val rows = db.query("SELECT * FROM chats ORDER BY imported DESC LIMIT 200") { r ->
            ChatEntry(r.str("id"), r.str("source"), r.str("title"), r.long("at"), r.str("text"))
        }
        if (q.isBlank()) return rows.take(limit)
        val tokens = q.split(Regex("\\s+")).filter { it.isNotBlank() }
        return rows.filter { c ->
            val hay = "${c.title} ${c.text}".lowercase()
            tokens.any { hay.contains(it) }
        }.take(limit)
    }

    fun count(): Long = (db.scalar("SELECT COUNT(*) FROM chats") as? Number)?.toLong() ?: 0L
}
