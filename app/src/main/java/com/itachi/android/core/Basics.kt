package com.itachi.android.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime

interface ItachiClock {
    fun nowMs(): Long
    fun now(): ZonedDateTime = Instant.ofEpochMilli(nowMs()).atZone(ZoneId.systemDefault())
}

object SystemItachiClock : ItachiClock {
    override fun nowMs(): Long = System.currentTimeMillis()
}

class FakeItachiClock(private var currentMs: Long) : ItachiClock {
    override fun nowMs(): Long = currentMs
    fun advanceMs(deltaMs: Long) {
        currentMs += deltaMs
    }
    fun setMs(ms: Long) {
        currentMs = ms
    }
}

enum class Origin {
    OWNER, SYSTEM, MODEL, EXTERNAL;
    fun wire(): String = name.lowercase()
    companion object {
        fun parse(raw: String): Origin = entries.firstOrNull { it.name.equals(raw, true) } ?: EXTERNAL
    }
}

enum class Certainty(val rank: Int) {
    OBSERVED(0), ASSUMED(1), PROPOSED(2), CONFIRMED(3);
    fun wire(): String = name.lowercase()
    companion object {
        fun parse(raw: String): Certainty = entries.firstOrNull { it.name.equals(raw, true) } ?: ASSUMED
    }
}

object Ids {
    private val rng = SecureRandom()

    fun newId(prefix: String): String {
        val bytes = ByteArray(6)
        rng.nextBytes(bytes)
        val hex = bytes.joinToString("") { "%02x".format(it) }
        return "${prefix}_${System.currentTimeMillis()}_$hex"
    }

    fun sha256Hex(text: String): String = sha256Hex(text.toByteArray(Charsets.UTF_8))

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }
}

object ItachiJson {
    val codec = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        isLenient = true
        prettyPrint = false
    }

    /**
     * Type-safe JSON object builder replacing all raw string interpolation (Pro Audit Security Fix #1).
     */
    fun obj(builder: JsonObjectBuilder.() -> Unit): String = buildJsonObject(builder).toString()

    fun parseObject(raw: String): JsonObject? = runCatching {
        codec.parseToJsonElement(raw).jsonObject
    }.getOrNull()

    fun parseElement(raw: String): JsonElement? = runCatching {
        codec.parseToJsonElement(raw)
    }.getOrNull()
}

/**
 * Unified secret-pattern guard applied across Tools, Assistant fast-path remember, Share Sheet, and MemoryScreen.
 */
object SecretGuard {
    private val pattern = Regex(
        "password|passwd|passcode|otp|\\bcvv\\b|api.?key|secret|private.?key|access.?token|bearer\\s+\\S+|" +
            "密码|验证码|私钥|助记词|银行卡号|信用卡号|\\b(?:\\d[ -]?){12,19}\\b",
        RegexOption.IGNORE_CASE
    )

    fun looksLikeSecret(text: String): Boolean = pattern.containsMatchIn(text)
}

fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
fun JsonObject.num(key: String): Double? = (this[key] as? JsonPrimitive)?.doubleOrNull
fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull
fun JsonElement.str(key: String): String? = runCatching { this.jsonObject.str(key) }.getOrNull()
fun JsonElement.num(key: String): Double? = runCatching { this.jsonObject.num(key) }.getOrNull()
fun JsonElement.bool(key: String): Boolean? = runCatching { this.jsonObject.bool(key) }.getOrNull()
