package com.itachi.android.core.planning

import com.itachi.android.core.Certainty
import com.itachi.android.core.Ids
import com.itachi.android.core.ItachiClock
import com.itachi.android.core.Origin
import com.itachi.android.core.store.MemoryStore
import com.itachi.android.core.store.SettingsStore
import com.itachi.android.core.store.SqlDriver
import com.itachi.android.core.store.SqlRow
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

enum class TaskStatus { TODO, DOING, WAITING, DONE, DROPPED }
enum class Actor { OWNER, ITACHI, OTHER }
enum class Severity(val rank: Int) { INFO(0), ATTENTION(1), URGENT(2) }

data class WorkTask(
    val id: String,
    val title: String,
    val project: String?,
    val stage: String,
    val status: TaskStatus,
    val estimate: Int,
    val actual: Int?,
    val due: Long?,
    val hard: Boolean,
    val weight: Int,
    val actor: Actor,
    val certainty: Certainty,
    val source: String,
    val created: Long,
    val updated: Long,
    val started: Long?,
    val done: Long?,
    val waitingOn: String?
) {
    val isOpen: Boolean get() = status != TaskStatus.DONE && status != TaskStatus.DROPPED
}

data class TimeSpanBlock(val startMs: Long, val endMs: Long) {
    val minutes: Double get() = (endMs - startMs) / 60_000.0
}

data class Routine(val home: LocalTime, val start: LocalTime, val end: LocalTime) {
    companion object {
        fun from(settings: SettingsStore): Routine = Routine(
            home = settings.time("routine.home", "09:00"),
            start = settings.time("routine.start", "09:30"),
            end = settings.time("routine.end", "21:30")
        )
    }
}

class WorkTime(private val routine: Routine, private val busy: List<TimeSpanBlock> = emptyList()) {
    private fun at(day: LocalDate, t: LocalTime): Long =
        day.atTime(t).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

    fun daySlots(day: LocalDate): List<TimeSpanBlock> {
        val end = if (routine.end > routine.start) at(day, routine.end) else at(day.plusDays(1), routine.end)
        var cur = at(day, routine.start)
        val out = mutableListOf<TimeSpanBlock>()
        for (b in busy.filter { it.endMs > cur && it.startMs < end }.sortedBy { it.startMs }) {
            if (b.startMs > cur) out.add(TimeSpanBlock(cur, b.startMs))
            if (b.endMs > cur) cur = b.endMs
        }
        if (cur < end) out.add(TimeSpanBlock(cur, end))
        return out
    }

    fun from(tMs: Long): Sequence<TimeSpanBlock> = sequence {
        val startDay = Instant.ofEpochMilli(tMs).atZone(ZoneId.systemDefault()).toLocalDate()
        for (i in 0 until 90) {
            for (s in daySlots(startDay.plusDays(i.toLong()))) {
                if (s.endMs > tMs) {
                    yield(if (s.startMs >= tMs) s else TimeSpanBlock(tMs, s.endMs))
                }
            }
        }
    }

    fun between(aMs: Long, bMs: Long): Double {
        if (bMs <= aMs) return 0.0
        var sum = 0.0
        for (s in from(aMs)) {
            if (s.startMs >= bMs) break
            sum += (min(s.endMs, bMs) - s.startMs) / 60_000.0
        }
        return sum
    }

    fun back(byMs: Long, minutes: Double): Long {
        var left = minutes
        val startDay = Instant.ofEpochMilli(byMs).atZone(ZoneId.systemDefault()).toLocalDate()
        for (i in 0 until 90) {
            for (s in daySlots(startDay.minusDays(i.toLong())).asReversed()) {
                if (s.startMs >= byMs) continue
                val end = min(s.endMs, byMs)
                val have = (end - s.startMs) / 60_000.0
                if (have >= left) return end - (left * 60_000.0).toLong()
                left -= have
            }
        }
        return byMs - 90L * 86_400_000L
    }
}

data class ScheduleBlock(val taskId: String, val title: String, val startMs: Long, val endMs: Long)

data class Outlook(
    val task: WorkTask,
    val finishMs: Long,
    val mustFinishMs: Long?,
    val mustStartMs: Long?,
    val slackMinutes: Double?,
    val blockedBy: List<String>
) {
    val isLate: Boolean get() = (slackMinutes ?: 0.0) < 0.0
}

data class Plan(
    val atMs: Long,
    val blocks: List<ScheduleBlock>,
    val outlooks: List<Outlook>,
    val openMinutes: Double,
    val needsToday: List<Outlook> = emptyList()
) {
    fun on(day: LocalDate): List<ScheduleBlock> = blocks.filter {
        Instant.ofEpochMilli(it.startMs).atZone(ZoneId.systemDefault()).toLocalDate() == day
    }
    fun forTask(id: String): Outlook? = outlooks.firstOrNull { it.task.id == id }
}

data class PlanIssue(
    val key: String,
    val severity: Severity,
    val what: String,
    val why: String,
    val recommend: String
)

object Planner {
    private const val OVERHEAD = 1.15
    private const val REPLY_HOURS = 24L
    private fun minutes(t: WorkTask): Double = max(5.0, t.estimate * OVERHEAD)

    fun make(
        nowMs: Long,
        tasks: List<WorkTask>,
        deps: List<Pair<String, String>>,
        time: WorkTime
    ): Plan {
        val plan = pass(nowMs, tasks, deps, time)
        val tomorrowStart = Instant.ofEpochMilli(nowMs).atZone(ZoneId.systemDefault())
            .toLocalDate().plusDays(1).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val idle = pass(tomorrowStart, tasks, deps, time)
        val lost = idle.outlooks.filter { it.isLate }
            .flatMap { listOfNotNull(it.task.id, it.task.project) }.toSet()
        val needsToday = plan.outlooks.filter { o ->
            o.task.actor == Actor.OWNER &&
                o.task.status != TaskStatus.WAITING &&
                o.blockedBy.isEmpty() &&
                (o.task.id in lost || (o.task.project != null && o.task.project in lost))
        }
        return plan.copy(needsToday = needsToday)
    }

    private fun pass(
        nowMs: Long,
        tasks: List<WorkTask>,
        deps: List<Pair<String, String>>,
        time: WorkTime
    ): Plan {
        val open = tasks.filter { it.isOpen }.associateBy { it.id }
        val needs = deps.filter { it.first in open && it.second in open }
            .groupBy({ it.first }, { it.second })
        val feeds = deps.filter { it.first in open && it.second in open }
            .groupBy({ it.second }, { it.first })

        val mustEnd = mutableMapOf<String, Long?>()
        val mustStart = mutableMapOf<String, Long?>()
        val visiting = mutableSetOf<String>()

        fun latest(id: String): Long? {
            if (id in mustEnd) return mustEnd[id]
            if (!visiting.add(id)) return open[id]?.due
            val t = open.getValue(id)
            var e = t.due
            for (f in feeds[id].orEmpty()) {
                latest(f)
                val s = mustStart[f]
                if (s != null && (e == null || s < e)) e = s
            }
            mustEnd[id] = e
            mustStart[id] = if (e == null) null else when (t.actor) {
                Actor.OWNER -> time.back(e, minutes(t))
                Actor.OTHER -> e - REPLY_HOURS * 3_600_000L
                Actor.ITACHI -> e - (minutes(t) * 60_000.0).toLong()
            }
            visiting.remove(id)
            return e
        }
        open.keys.forEach { latest(it) }

        val finish = mutableMapOf<String, Long>()
        val blocks = mutableListOf<ScheduleBlock>()
        val left = open.values.toMutableList()
        var cursor = nowMs

        while (left.isNotEmpty()) {
            val ready = left.filter { t -> needs[t.id].orEmpty().all { it in finish } }.toMutableList()
            if (ready.isEmpty()) break

            fun freeAt(t: WorkTask): Long =
                (needs[t.id].orEmpty().map { finish.getValue(it) } + nowMs).maxOrNull() ?: nowMs

            val passive = ready.filter { it.actor != Actor.OWNER || it.status == TaskStatus.WAITING }
            for (t in passive) {
                finish[t.id] = if (t.actor == Actor.OTHER || t.status == TaskStatus.WAITING) {
                    freeAt(t) + REPLY_HOURS * 3_600_000L
                } else {
                    freeAt(t) + (minutes(t) * 60_000.0).toLong()
                }
                left.remove(t)
                ready.remove(t)
            }
            if (ready.isEmpty()) continue

            val soon = ready.filter { freeAt(it) <= cursor }
            if (soon.isEmpty()) {
                cursor = ready.minOf { freeAt(it) }
                continue
            }
            val pick = soon.sortedWith(
                compareByDescending<WorkTask> { it.status == TaskStatus.DOING }
                    .thenBy { mustStart[it.id] ?: Long.MAX_VALUE }
                    .thenByDescending { it.weight }
                    .thenBy { it.created }
            ).first()

            var todo = minutes(pick)
            for (s in time.from(cursor)) {
                val take = min(todo, s.minutes)
                if (take < 1.0) continue
                val end = s.startMs + (take * 60_000.0).toLong()
                blocks.add(ScheduleBlock(pick.id, pick.title, s.startMs, end))
                todo -= take
                cursor = end
                if (todo < 1.0) break
            }
            finish[pick.id] = cursor
            left.remove(pick)
        }

        val outlooks = open.values.map { t ->
            val f = finish[t.id] ?: (nowMs + 365L * 86_400_000L)
            val e = mustEnd[t.id]
            val slack = if (e != null) {
                if (f <= e) time.between(f, e)
                else -max(1.0, if (t.actor == Actor.OWNER) time.between(e, f) else (f - e) / 60_000.0)
            } else null
            Outlook(t, f, e, mustStart[t.id], slack, needs[t.id].orEmpty())
        }.sortedBy { it.mustStartMs ?: Long.MAX_VALUE }

        return Plan(
            atMs = nowMs,
            blocks = blocks,
            outlooks = outlooks,
            openMinutes = open.values.filter { it.actor == Actor.OWNER }.sumOf { minutes(it) }
        )
    }

    fun inspectIssues(plan: Plan, memory: MemoryStore): List<PlanIssue> {
        val now = plan.atMs
        val issues = mutableListOf<PlanIssue>()
        for (o in plan.outlooks.filter { it.isLate && it.task.due != null }) {
            val due = o.task.due ?: continue
            val proj = memory.byId(o.task.project)?.name
            val over = -(o.slackMinutes ?: 0.0)
            issues.add(
                PlanIssue(
                    key = "late:${o.task.id}",
                    severity = if (o.task.hard || (due - now) < 2L * 86_400_000L) Severity.URGENT else Severity.ATTENTION,
                    what = "${proj ?: o.task.title} 预计将错过截止时间 (${Phrase.day(due, now)})",
                    why = "预计超出可用工时约 ${Phrase.length(over)}。",
                    recommend = "立即开始「${o.task.title}」或推迟非硬性任务。"
                )
            )
        }
        for (o in plan.outlooks.filter { !it.isLate && it.task.due != null && (it.task.due - now) < 3L * 86_400_000L && (it.slackMinutes ?: 999.0) < 90.0 }) {
            issues.add(
                PlanIssue(
                    key = "tight:${o.task.id}",
                    severity = Severity.ATTENTION,
                    what = "「${o.task.title}」余量极紧",
                    why = "距离截止仅剩约 ${Phrase.length(o.slackMinutes ?: 0.0)} 缓冲。",
                    recommend = "今天优先预留时间完成它。"
                )
            )
        }
        return issues.sortedByDescending { it.severity.rank }
    }
}

class WorkStore(
    private val db: SqlDriver,
    private val memory: MemoryStore,
    private val clock: ItachiClock
) {
    private val videoStages = listOf(
        Triple("script", "撰写脚本", 60),
        Triple("recording", "录制素材", 60),
        Triple("editing", "剪辑视频", 120),
        Triple("thumbnail", "制作封面", 30),
        Triple("published", "发布上线", 15)
    )

    fun add(
        title: String,
        dueMs: Long? = null,
        minutes: Int = 30,
        project: String? = null,
        stage: String = "task",
        hard: Boolean = false,
        weight: Int = 3,
        actor: Actor = Actor.OWNER,
        certainty: Certainty = Certainty.CONFIRMED,
        source: String = "owner"
    ): WorkTask {
        val now = clock.nowMs()
        val t = WorkTask(
            id = Ids.newId("tsk"),
            title = title.trim(),
            project = project,
            stage = stage,
            status = TaskStatus.TODO,
            estimate = minutes.coerceIn(5, 600),
            actual = null,
            due = dueMs,
            hard = hard,
            weight = weight,
            actor = actor,
            certainty = certainty,
            source = source,
            created = now,
            updated = now,
            started = null,
            done = null,
            waitingOn = null
        )
        db.exec(
            """INSERT INTO tasks(id,title,project,stage,status,estimate,actual,due,hard,weight,actor,certainty,source,created,updated,started,done,waiting_on)
               VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",
            listOf(
                t.id, t.title, t.project, t.stage, t.status.name.lowercase(), t.estimate, null,
                t.due, t.hard, t.weight, t.actor.name.lowercase(), t.certainty.wire(), t.source,
                t.created, t.updated, null, null, null
            )
        )
        return t
    }

    fun startVideoProject(title: String, uploadDueMs: Long, source: String = "owner"): Pair<String, List<WorkTask>> {
        val entity = memory.entity("video", title)
        val created = mutableListOf<WorkTask>()
        var prevId: String? = null
        for ((stage, verb, mins) in videoStages) {
            val t = add(
                title = "$verb：$title",
                dueMs = if (stage == "published") uploadDueMs else null,
                minutes = mins,
                project = entity.id,
                stage = stage,
                hard = stage == "published",
                source = source
            )
            if (prevId != null) addDep(t.id, prevId)
            prevId = t.id
            created.add(t)
        }
        return entity.name to created
    }

    fun addDep(taskId: String, needsId: String) {
        if (taskId == needsId) throw IllegalArgumentException("Task cannot depend on itself.")
        if (reaches(needsId, taskId)) throw IllegalArgumentException("Dependency cycle detected.")
        db.exec("INSERT OR IGNORE INTO deps(task, needs) VALUES(?, ?)", listOf(taskId, needsId))
    }

    private fun reaches(from: String, target: String): Boolean {
        val visited = mutableSetOf<String>()
        val queue = ArrayDeque<String>()
        queue.add(from)
        while (queue.isNotEmpty()) {
            val cur = queue.removeFirst()
            if (cur == target) return true
            if (!visited.add(cur)) continue
            db.query("SELECT needs FROM deps WHERE task = ?", listOf(cur)) { it.str("needs") }
                .forEach { queue.add(it) }
        }
        return false
    }

    fun deps(): List<Pair<String, String>> =
        db.query("SELECT task, needs FROM deps") { it.str("task") to it.str("needs") }

    fun all(openOnly: Boolean = true): List<WorkTask> {
        val sql = if (openOnly) {
            "SELECT * FROM tasks WHERE status NOT IN ('done','dropped') ORDER BY COALESCE(due, 9999999999999), created"
        } else {
            "SELECT * FROM tasks ORDER BY updated DESC LIMIT 100"
        }
        return db.query(sql, emptyList(), ::mapTask)
    }

    fun get(id: String): WorkTask? =
        db.query("SELECT * FROM tasks WHERE id = ? LIMIT 1", listOf(id), ::mapTask).firstOrNull()

    fun find(query: String): WorkTask? {
        val q = MemoryStore.norm(query)
        if (q.isBlank()) return null
        val open = all(true)
        return open.firstOrNull { MemoryStore.norm(it.title) == q }
            ?: open.firstOrNull { MemoryStore.norm(it.title).contains(q) || q.contains(MemoryStore.norm(it.title)) }
    }

    fun setStatus(id: String, status: TaskStatus): WorkTask {
        val now = clock.nowMs()
        val old = get(id) ?: throw IllegalArgumentException("Task not found.")
        val started = if (status == TaskStatus.DOING && old.started == null) now else old.started
        val done = if (status == TaskStatus.DONE) now else old.done
        val actual = if (status == TaskStatus.DONE && started != null) {
            ((now - started) / 60_000L).toInt().coerceIn(1, 600)
        } else old.actual
        db.exec(
            "UPDATE tasks SET status=?, updated=?, started=?, done=?, actual=? WHERE id=?",
            listOf(status.name.lowercase(), now, started, done, actual, id)
        )
        return get(id)!!
    }

    fun moveDue(id: String, dueMs: Long?) {
        db.exec("UPDATE tasks SET due=?, updated=? WHERE id=?", listOf(dueMs, clock.nowMs(), id))
    }

    private fun mapTask(r: SqlRow) = WorkTask(
        id = r.str("id"),
        title = r.str("title"),
        project = r.strOrNull("project"),
        stage = r.str("stage"),
        status = TaskStatus.entries.firstOrNull { it.name.equals(r.str("status"), true) } ?: TaskStatus.TODO,
        estimate = r.int("estimate"),
        actual = r.longOrNull("actual")?.toInt(),
        due = r.longOrNull("due"),
        hard = r.bool("hard"),
        weight = r.int("weight"),
        actor = Actor.entries.firstOrNull { it.name.equals(r.str("actor"), true) } ?: Actor.OWNER,
        certainty = Certainty.parse(r.str("certainty")),
        source = r.str("source"),
        created = r.long("created"),
        updated = r.long("updated"),
        started = r.longOrNull("started"),
        done = r.longOrNull("done"),
        waitingOn = r.strOrNull("waiting_on")
    )
}

object Phrase {
    private val clockFmt = DateTimeFormatter.ofPattern("HH:mm")
    private val dateFmt = DateTimeFormatter.ofPattern("M月d日")

    fun clock(ms: Long): String =
        Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).format(clockFmt)

    fun day(ms: Long, nowMs: Long): String {
        val zone = ZoneId.systemDefault()
        val d = Instant.ofEpochMilli(ms).atZone(zone).toLocalDate()
        val n = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
        return when (ChronoUnit.DAYS.between(n, d).toInt()) {
            0 -> "今天"
            1 -> "明天"
            2 -> "后天"
            -1 -> "昨天"
            else -> d.format(dateFmt)
        }
    }

    fun length(minutes: Double): String {
        val m = max(1, minutes.roundToInt())
        if (m < 60) return "${m}分钟"
        val h = m / 60
        val rem = m % 60
        return if (rem == 0) "${h}小时" else "${h}小时${rem}分钟"
    }
}
