package com.itachi.android.core.store

import com.itachi.android.core.Certainty
import com.itachi.android.core.Ids
import com.itachi.android.core.ItachiClock
import com.itachi.android.core.ItachiJson
import com.itachi.android.core.Origin
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.serialization.json.put
import java.time.LocalTime

data class ItachiEvent(
    val id: Long,
    val at: Long,
    val type: String,
    val origin: Origin,
    val source: String,
    val payload: String
)

class EventLog(private val db: SqlDriver, private val clock: ItachiClock) {
    private val _stream = MutableSharedFlow<ItachiEvent>(extraBufferCapacity = 256)
    val stream: SharedFlow<ItachiEvent> = _stream.asSharedFlow()

    fun publish(
        type: String,
        payloadJson: String = "{}",
        origin: Origin = Origin.SYSTEM,
        source: String = "core",
        dedupe: String? = null
    ) {
        val now = clock.nowMs()
        val insertedId = db.tx {
            if (dedupe != null) {
                val existing = db.scalar("SELECT id FROM events WHERE dedupe = ?", listOf(dedupe))
                if (existing != null) return@tx null
            }
            db.exec(
                "INSERT OR IGNORE INTO events(at,type,origin,source,payload,dedupe) VALUES(?,?,?,?,?,?)",
                listOf(now, type, origin.wire(), source, payloadJson, dedupe)
            )
            (db.scalar("SELECT MAX(id) FROM events") as? Number)?.toLong() ?: 0L
        } ?: return
        _stream.tryEmit(ItachiEvent(insertedId, now, type, origin, source, payloadJson))
    }

    fun prune(olderThanMs: Long) {
        db.exec("DELETE FROM events WHERE at < ?", listOf(clock.nowMs() - olderThanMs))
    }
}

class SettingsStore(
    private val db: SqlDriver,
    private val events: EventLog,
    private val clock: ItachiClock
) {
    fun get(key: String, default: String = ""): String =
        db.scalar("SELECT value FROM settings WHERE key = ?", listOf(key)) as? String ?: default

    fun flag(key: String, default: Boolean = false): Boolean {
        val v = db.scalar("SELECT value FROM settings WHERE key = ?", listOf(key)) as? String ?: return default
        return v.equals("true", true) || v == "1" || v.equals("on", true)
    }

    fun number(key: String, default: Double): Double =
        get(key, "").toDoubleOrNull() ?: default

    fun time(key: String, default: String): LocalTime =
        runCatching { LocalTime.parse(get(key, default).ifBlank { default }) }
            .getOrElse { LocalTime.parse(default) }

    fun set(key: String, value: String, by: Origin) {
        if (by != Origin.OWNER) {
            throw SecurityException("Only the owner can change settings.")
        }
        val now = clock.nowMs()
        db.exec(
            """INSERT INTO settings(key,value,updated) VALUES(?,?,?)
               ON CONFLICT(key) DO UPDATE SET value=excluded.value, updated=excluded.updated""",
            listOf(key, value, now)
        )
        events.publish("settings.changed", ItachiJson.obj { put("key", key) }, by, "settings")
    }

    fun all(): Map<String, String> =
        db.query("SELECT key, value FROM settings ORDER BY key") { it.str("key") to it.str("value") }.toMap()
}

data class Entity(
    val id: String,
    val kind: String,
    val name: String,
    val norm: String,
    val created: Long
)

data class Fact(
    val id: String,
    val entity: String,
    val key: String,
    val value: String,
    val certainty: Certainty,
    val confidence: Double,
    val origin: Origin,
    val source: String,
    val created: Long,
    val updated: Long
)

data class Conflict(val current: Fact, val proposed: String)

class MemoryStore(
    private val db: SqlDriver,
    private val events: EventLog,
    private val clock: ItachiClock
) {
    companion object {
        fun norm(s: String): String =
            s.lowercase().trim()
                .replace(Regex("[^\\p{L}\\p{N}\\s]"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
    }

    fun entity(kind: String, name: String): Entity = db.tx {
        val n = norm(name).ifBlank { name.lowercase().trim() }
        val existing = db.query(
            "SELECT * FROM entities WHERE kind = ? AND norm = ? LIMIT 1",
            listOf(kind, n),
            ::mapEntity
        ).firstOrNull()
        if (existing != null) return@tx existing
        val e = Entity(Ids.newId("ent"), kind, name.trim(), n, clock.nowMs())
        db.exec(
            "INSERT INTO entities(id,kind,name,norm,created) VALUES(?,?,?,?,?)",
            listOf(e.id, e.kind, e.name, e.norm, e.created)
        )
        e
    }

    fun byId(id: String?): Entity? {
        if (id.isNullOrBlank()) return null
        return db.query("SELECT * FROM entities WHERE id = ? LIMIT 1", listOf(id), ::mapEntity).firstOrNull()
    }

    fun find(name: String): Entity? {
        val n = norm(name)
        if (n.isBlank()) return null
        return db.query("SELECT * FROM entities WHERE norm = ? LIMIT 1", listOf(n), ::mapEntity).firstOrNull()
            ?: db.query(
                "SELECT * FROM entities WHERE norm LIKE ? ORDER BY length(norm) LIMIT 1",
                listOf("%$n%"),
                ::mapEntity
            ).firstOrNull()
    }

    fun current(entityId: String, key: String): Fact? =
        db.query(
            "SELECT * FROM facts WHERE entity = ? AND lower(key) = lower(?) AND replaced_by IS NULL ORDER BY updated DESC LIMIT 1",
            listOf(entityId, key),
            ::mapFact
        ).firstOrNull()

    fun about(entityId: String): List<Fact> =
        db.query(
            "SELECT * FROM facts WHERE entity = ? AND replaced_by IS NULL ORDER BY updated DESC",
            listOf(entityId),
            ::mapFact
        )

    fun allFacts(limit: Int = 100): List<Pair<Entity, Fact>> =
        db.query(
            """SELECT e.id eid, e.kind ekind, e.name ename, e.norm enorm, e.created ecreated,
                      f.id, f.entity, f.key, f.value, f.certainty, f.confidence, f.origin, f.source, f.created, f.updated
               FROM facts f JOIN entities e ON e.id = f.entity
               WHERE f.replaced_by IS NULL
               ORDER BY f.updated DESC LIMIT ?""",
            listOf(limit)
        ) { r ->
            Entity(r.str("eid"), r.str("ekind"), r.str("ename"), r.str("enorm"), r.long("ecreated")) to mapFact(r)
        }

    fun learn(
        entityId: String,
        key: String,
        value: String,
        certainty: Certainty,
        confidence: Double,
        origin: Origin,
        source: String
    ): Pair<Fact, Conflict?> {
        val safeCert = when (origin) {
            Origin.EXTERNAL -> Certainty.ASSUMED
            Origin.MODEL -> if (certainty == Certainty.CONFIRMED) Certainty.PROPOSED else certainty
            else -> certainty
        }
        val now = clock.nowMs()
        var contradiction = false
        val result = db.tx {
            val existing = current(entityId, key)
            if (existing != null && existing.value.equals(value.trim(), true)) {
                return@tx existing to null
            }
            if (existing != null) {
                val existingRank = (if (existing.origin == Origin.OWNER) 100 else 0) + existing.certainty.rank
                val incomingRank = (if (origin == Origin.OWNER) 100 else 0) + safeCert.rank
                if (incomingRank < existingRank) {
                    contradiction = true
                    return@tx existing to Conflict(existing, value)
                }
            }
            val fact = Fact(
                id = Ids.newId("fct"),
                entity = entityId,
                key = key.trim(),
                value = value.trim(),
                certainty = safeCert,
                confidence = confidence.coerceIn(0.0, 1.0),
                origin = origin,
                source = source,
                created = now,
                updated = now
            )
            if (existing != null) {
                db.exec(
                    "UPDATE facts SET replaced_by = ?, replaced_why = ? WHERE id = ?",
                    listOf(fact.id, "updated by ${origin.wire()}", existing.id)
                )
            }
            db.exec(
                """INSERT INTO facts(id,entity,key,value,certainty,confidence,origin,source,created,updated)
                   VALUES(?,?,?,?,?,?,?,?,?,?)""",
                listOf(
                    fact.id, fact.entity, fact.key, fact.value, fact.certainty.wire(),
                    fact.confidence, fact.origin.wire(), fact.source, fact.created, fact.updated
                )
            )
            fact to null
        }
        if (contradiction) {
            events.publish(
                "memory.contradiction",
                ItachiJson.obj { put("entity", entityId); put("key", key) },
                origin,
                "memory"
            )
        }
        return result
    }

    fun correct(entityId: String, key: String, value: String): Fact =
        learn(entityId, key, value, Certainty.CONFIRMED, 1.0, Origin.OWNER, "owner correction").first

    fun forget(factId: String, by: Origin) {
        if (by != Origin.OWNER) throw SecurityException("Only the owner can delete memory.")
        db.exec("DELETE FROM facts WHERE id = ?", listOf(factId))
        events.publish("memory.forgotten", ItachiJson.obj { put("id", factId) }, by, "memory")
    }

    fun search(query: String, limit: Int = 20): List<Pair<Entity, Fact>> {
        val tokens = norm(query).split(" ").filter { it.isNotBlank() }
        if (tokens.isEmpty()) return allFacts(limit)
        val all = allFacts(300)
        return all.filter { (e, f) ->
            val hay = norm("${e.name} ${f.key} ${f.value}")
            tokens.all { hay.contains(it) } || tokens.any { it.length >= 2 && hay.contains(it) }
        }.sortedByDescending { (e, f) ->
            val hay = norm("${e.name} ${f.key} ${f.value}")
            tokens.count { hay.contains(it) } * 10 + f.certainty.rank
        }.take(limit)
    }

    private fun mapEntity(r: SqlRow) = Entity(
        r.str("id"), r.str("kind"), r.str("name"), r.str("norm"), r.long("created")
    )

    private fun mapFact(r: SqlRow) = Fact(
        id = r.str("id"),
        entity = r.str("entity"),
        key = r.str("key"),
        value = r.str("value"),
        certainty = Certainty.parse(r.str("certainty")),
        confidence = r.double("confidence"),
        origin = Origin.parse(r.str("origin")),
        source = r.str("source"),
        created = r.long("created"),
        updated = r.long("updated")
    )
}
