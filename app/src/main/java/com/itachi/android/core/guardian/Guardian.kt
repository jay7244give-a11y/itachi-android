package com.itachi.android.core.guardian

import com.itachi.android.core.Ids
import com.itachi.android.core.ItachiClock
import com.itachi.android.core.ItachiJson
import com.itachi.android.core.Origin
import com.itachi.android.core.store.EventLog
import com.itachi.android.core.store.SettingsStore
import com.itachi.android.core.store.SqlDriver
import com.itachi.android.core.store.SqlRow
import com.itachi.android.core.str
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.put
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

enum class Risk { READ, REVERSIBLE, CONSEQUENTIAL, IRREVERSIBLE }
enum class Verdict { ALLOW, ASK, DENY }
enum class Autonomy { OBSERVER, BALANCED, AUTONOMOUS }

data class Capability(
    val id: String,
    val risk: Risk,
    val what: String,
    val ownerOnly: Boolean = false,
    val scoped: String? = null,
    val confirm: Boolean = false
)

data class ActionRequest(
    val capability: String,
    val argsJson: String,
    val origin: Origin,
    val trigger: String,
    val objective: String,
    val tainted: Boolean = false,
    val named: Boolean = false
)

data class Decision(
    val verdict: Verdict,
    val reason: String,
    val approvalId: String? = null
)

data class Approval(
    val id: String,
    val capability: String,
    val args: String,
    val summary: String,
    val reason: String,
    val origin: Origin,
    val status: String,
    val created: Long,
    val expires: Long
)

data class LedgerEntry(
    val seq: Long,
    val action: String,
    val at: Long,
    val phase: String,
    val capability: String,
    val origin: Origin,
    val trigger: String,
    val objective: String,
    val detail: String,
    val prev: String,
    val hash: String
)

data class GrantRule(
    val capability: String,
    val scope: String,
    val mode: String,
    val expires: Long?
)

data class Outcome(
    val ok: Boolean,
    val message: String,
    val verified: Boolean = false,
    val evidence: String? = null,
    val approval: String? = null,
    val denied: Boolean = false
)

/**
 * Keyed ledger chain signer. On Android, backed by AndroidKeyStore HMAC-SHA256 so an attacker
 * cannot silently drop triggers and recompute the chain from genesis.
 */
interface LedgerSigner {
    fun sign(payload: String): String
}

object Sha256LedgerSigner : LedgerSigner {
    override fun sign(payload: String): String = Ids.sha256Hex(payload)
}

class HmacLedgerSigner(private val keyBytes: ByteArray) : LedgerSigner {
    override fun sign(payload: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(keyBytes, "HmacSHA256"))
        return mac.doFinal(payload.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }
}

object Capabilities {
    val all: Map<String, Capability> = listOf(
        Capability("memory.read", Risk.READ, "读取记忆"),
        Capability("task.read", Risk.READ, "读取任务"),
        Capability("screen.read", Risk.READ, "读取当前屏幕控件"),
        Capability("web.read", Risk.READ, "读取公开网页"),
        Capability("mail.read", Risk.READ, "读取授权邮件"),
        Capability("calendar.read", Risk.READ, "读取日程"),
        Capability("drive.read", Risk.READ, "查找云盘文件"),
        Capability("youtube.read", Risk.READ, "读取频道信息"),
        Capability("files.read", Risk.READ, "查找本地文件"),
        Capability("memory.write", Risk.REVERSIBLE, "保存记忆"),
        Capability("task.write", Risk.REVERSIBLE, "管理任务与提醒"),
        Capability("deal.write", Risk.REVERSIBLE, "更新合作记录"),
        Capability("overlay.show", Risk.REVERSIBLE, "显示悬浮面板"),
        Capability("speak", Risk.REVERSIBLE, "语音播报"),
        Capability("app.launch", Risk.REVERSIBLE, "打开应用", scoped = "app"),
        Capability("url.open", Risk.REVERSIBLE, "打开网页", scoped = "host"),
        Capability("window.manage", Risk.REVERSIBLE, "系统导航/切换应用", scoped = "app"),
        Capability("media.pause", Risk.REVERSIBLE, "控制媒体播放", scoped = "app"),
        Capability("volume.set", Risk.REVERSIBLE, "调节音量"),
        Capability("file.open", Risk.REVERSIBLE, "打开文件"),
        Capability("screen.save", Risk.REVERSIBLE, "保存截图"),
        Capability("power.lock", Risk.REVERSIBLE, "锁定屏幕"),
        Capability("draft.write", Risk.REVERSIBLE, "创建邮件草稿"),
        Capability("media.process", Risk.REVERSIBLE, "处理媒体副本"),
        Capability("view.scroll", Risk.REVERSIBLE, "滚动页面", scoped = "app"),
        Capability("input.act", Risk.CONSEQUENTIAL, "在应用中点击或输入", scoped = "app"),
        Capability("window.close", Risk.CONSEQUENTIAL, "返回或关闭页面", scoped = "app"),
        Capability("power.off", Risk.CONSEQUENTIAL, "锁屏/电源敏感操作", confirm = true),
        Capability("tab.close", Risk.CONSEQUENTIAL, "关闭标签页", scoped = "host"),
        Capability("workflow.run", Risk.CONSEQUENTIAL, "运行已保存工作流", scoped = "workflow"),
        Capability("calendar.write", Risk.CONSEQUENTIAL, "修改日程"),
        Capability("sheets.write", Risk.CONSEQUENTIAL, "更新表格"),
        Capability("files.write", Risk.CONSEQUENTIAL, "创建或移动文件"),
        Capability("mail.send", Risk.IRREVERSIBLE, "发送邮件"),
        Capability("video.publish", Risk.IRREVERSIBLE, "发布视频"),
        Capability("deal.accept", Risk.IRREVERSIBLE, "接受合作"),
        Capability("money.spend", Risk.IRREVERSIBLE, "资金消费"),
        Capability("files.delete", Risk.IRREVERSIBLE, "删除文件"),
        Capability("data.share", Risk.IRREVERSIBLE, "外发或跳转未知地址"),
        Capability("command.run", Risk.IRREVERSIBLE, "执行系统命令"),
        Capability("software.install", Risk.IRREVERSIBLE, "安装软件"),
        Capability("settings.write", Risk.IRREVERSIBLE, "修改系统设置", ownerOnly = true),
        Capability("grant.write", Risk.IRREVERSIBLE, "修改权限授权", ownerOnly = true)
    ).associateBy { it.id }
}

/**
 * Hardened port of Itachi.Core/Guardian/Guardian.cs.
 * Security improvements over Windows v0.9.0:
 * 1. Enforces !request.tainted on the `named` fast-allow branch (defense-in-depth).
 * 2. Safe JSON scope parsing (never crashes on malformed args).
 * 3. Keyed HMAC-SHA256 ledger hash chain when backed by AndroidKeyStore.
 * 4. Atomic stop Job cancellation for immediate Emergency Stop.
 */
class GuardianService(
    private val db: SqlDriver,
    private val events: EventLog,
    private val settings: SettingsStore,
    private val clock: ItachiClock,
    private val signer: LedgerSigner = Sha256LedgerSigner
) {
    companion object {
        private const val APPROVAL_LIFE_MS = 10L * 60L * 1000L
    }

    private val haltedFlag = AtomicBoolean(false)
    private val stopJob = AtomicReference(Job())

    val mode: Autonomy
        get() = Autonomy.entries.firstOrNull {
            it.name.equals(settings.get("autonomy", "balanced"), true)
        } ?: Autonomy.BALANCED

    val isHalted: Boolean get() = haltedFlag.get()

    fun emergencyStop(how: String) {
        haltedFlag.set(true)
        stopJob.get().cancel(CancellationException("Emergency stop: $how"))
        db.exec(
            "UPDATE approvals SET status='cancelled', decided=? WHERE status='pending'",
            listOf(clock.nowMs())
        )
        val detail = ItachiJson.obj { put("how", how) }
        log(
            action = Ids.newId("act"),
            phase = "stopped",
            capability = "emergency.stop",
            origin = Origin.OWNER,
            trigger = how,
            objective = "Stop everything",
            detailJson = detail
        )
        events.publish("guardian.stopped", detail, Origin.OWNER, "guardian")
    }

    fun resume(by: Origin) {
        if (by != Origin.OWNER) throw SecurityException("Only the owner can resume after an emergency stop.")
        stopJob.set(Job())
        haltedFlag.set(false)
        events.publish("guardian.resumed", "{}", Origin.OWNER, "guardian")
    }

    private fun bound(cap: String, argsJson: String): String = Ids.sha256Hex("$cap\n$argsJson")

    fun evaluate(r: ActionRequest, approvalId: String? = null): Decision {
        val cap = Capabilities.all[r.capability]
            ?: return Decision(Verdict.DENY, "未知能力「${r.capability}」，拒绝执行。")
        if (haltedFlag.get() && cap.risk != Risk.READ) {
            return Decision(Verdict.DENY, "紧急停止已激活，已拦截所有写操作。")
        }
        if (cap.ownerOnly) {
            return if (r.origin == Origin.OWNER && !r.tainted) {
                Decision(Verdict.ALLOW, "用户直接发起的本人专属操作。")
            } else {
                Decision(Verdict.DENY, "此操作仅限用户本人在 ITACHI 界面中直接执行。")
            }
        }
        if (r.origin == Origin.EXTERNAL && cap.risk != Risk.READ) {
            return Decision(Verdict.DENY, "外部来源内容无权触发任何变更操作。")
        }

        if (approvalId != null) {
            return redeem(approvalId, r.capability, r.argsJson)
        }
        if (cap.risk == Risk.READ) {
            return Decision(Verdict.ALLOW, "只读操作。")
        }

        val grant = lookupGrant(cap, r.argsJson)
        if (grant == "never") {
            return Decision(Verdict.DENY, "你已在权限设置中禁止此项操作。")
        }
        if (cap.risk == Risk.IRREVERSIBLE) {
            return Decision(Verdict.ASK, "不可逆操作，每次都需要你亲自审批。")
        }
        if (cap.confirm) {
            return Decision(Verdict.ASK, "敏感操作，需要你再次确认。")
        }

        // Security fix (Audit Medium #3): enforce !r.tainted BEFORE allowing named model press/close.
        if (r.tainted && cap.risk == Risk.CONSEQUENTIAL) {
            return Decision(Verdict.ASK, "本次请求接触过外部不可信内容，高影响操作必须经你审批。")
        }
        if (r.named && !r.tainted && cap.id in setOf("input.act", "window.close", "tab.close") &&
            r.origin == Origin.MODEL && mode != Autonomy.OBSERVER
        ) {
            return Decision(Verdict.ALLOW, "与你刚刚亲口下达的指令一致且未受外部内容污染。")
        }
        if (mode == Autonomy.OBSERVER && r.origin != Origin.OWNER) {
            return Decision(Verdict.ASK, "当前处于观察者（Observer）模式，需要你的确认。")
        }
        if (cap.risk == Risk.REVERSIBLE) {
            return if (r.origin == Origin.OWNER || mode != Autonomy.OBSERVER) {
                Decision(Verdict.ALLOW, "常规可逆操作。")
            } else {
                Decision(Verdict.ASK, "当前处于观察者模式。")
            }
        }
        if (grant == "always" && mode != Autonomy.OBSERVER) {
            return Decision(Verdict.ALLOW, "已匹配你授予的长期权限。")
        }
        if (r.origin == Origin.OWNER) {
            return Decision(Verdict.ALLOW, "用户直接下达的单步指令。")
        }
        return Decision(Verdict.ASK, "该操作会产生实际影响，需要你的确认。")
    }

    private fun lookupGrant(cap: Capability, argsJson: String): String? {
        val scope = if (cap.scoped != null && argsJson.trimStart().startsWith("{")) {
            ItachiJson.parseObject(argsJson)?.str(cap.scoped)?.lowercase()
        } else null
        return db.scalar(
            """SELECT mode FROM grants
               WHERE capability = ? AND scope IN ('*', ?)
                 AND (expires IS NULL OR expires > ?)
               ORDER BY (mode = 'never') DESC, (scope = '*') ASC
               LIMIT 1""",
            listOf(cap.id, scope ?: "*", clock.nowMs())
        ) as? String
    }

    fun setGrant(capability: String, scope: String, mode: String, by: Origin, lifeMs: Long? = null) {
        if (by != Origin.OWNER) throw SecurityException("Permissions can only be granted by the owner.")
        val cap = Capabilities.all[capability] ?: throw IllegalArgumentException("Unknown capability $capability")
        require(mode in setOf("always", "ask", "never")) { "Mode must be always, ask or never." }
        if (mode == "always" && (cap.risk == Risk.IRREVERSIBLE || cap.confirm)) {
            throw IllegalArgumentException("「${cap.what}」必须每次单独审批，不能预设为始终允许。")
        }
        val normScope = scope.lowercase().ifBlank { "*" }
        val now = clock.nowMs()
        if (mode == "ask") {
            db.exec("DELETE FROM grants WHERE capability = ? AND scope = ?", listOf(capability, normScope))
        } else {
            val exp = lifeMs?.let { now + it }
            db.exec(
                """INSERT INTO grants(capability,scope,mode,created,expires) VALUES(?,?,?,?,?)
                   ON CONFLICT(capability,scope) DO UPDATE SET mode=excluded.mode, expires=excluded.expires""",
                listOf(capability, normScope, mode, now, exp)
            )
        }
        log(
            Ids.newId("act"), "granted", "grant.write", by, "owner",
            "$mode $capability for $normScope",
            ItachiJson.obj {
                put("capability", capability)
                put("scope", normScope)
                put("mode", mode)
            }
        )
    }

    fun grants(): List<GrantRule> = db.query("SELECT * FROM grants ORDER BY capability, scope") {
        GrantRule(it.str("capability"), it.str("scope"), it.str("mode"), it.longOrNull("expires"))
    }

    fun requestApproval(r: ActionRequest, summary: String, reason: String): Approval {
        val b = bound(r.capability, r.argsJson)
        val existing = pending().firstOrNull { bound(it.capability, it.args) == b }
        if (existing != null) return existing
        val now = clock.nowMs()
        val a = Approval(
            id = Ids.newId("apr"),
            capability = r.capability,
            args = r.argsJson,
            summary = summary,
            reason = reason,
            origin = r.origin,
            status = "pending",
            created = now,
            expires = now + APPROVAL_LIFE_MS
        )
        db.exec(
            """INSERT INTO approvals(id,capability,args,bound,summary,reason,origin,status,created,expires,decided)
               VALUES(?,?,?,?,?,?,?,?,?,?,NULL)""",
            listOf(a.id, a.capability, a.args, b, a.summary, a.reason, a.origin.wire(), a.status, a.created, a.expires)
        )
        events.publish(
            "approval.requested",
            ItachiJson.obj { put("id", a.id); put("summary", summary) },
            r.origin,
            "guardian"
        )
        return a
    }

    fun pending(): List<Approval> = db.query(
        "SELECT * FROM approvals WHERE status='pending' AND expires > ? ORDER BY created",
        listOf(clock.nowMs()),
        ::mapApproval
    )

    fun decide(id: String, yes: Boolean, by: Origin): Approval? {
        if (by != Origin.OWNER) throw SecurityException("Only the owner can approve.")
        val status = if (yes) "approved" else "declined"
        val updated = db.exec(
            "UPDATE approvals SET status=?, decided=? WHERE id=? AND status='pending' AND expires > ?",
            listOf(status, clock.nowMs(), id, clock.nowMs())
        )
        val a = db.query("SELECT * FROM approvals WHERE id=?", listOf(id), ::mapApproval).firstOrNull()
        if (updated == 0 || a == null) return null
        events.publish(
            if (yes) "approval.given" else "approval.declined",
            ItachiJson.obj { put("id", a.id) },
            Origin.OWNER,
            "guardian"
        )
        return a
    }

    private fun redeem(id: String, capability: String, argsJson: String): Decision {
        val updated = db.exec(
            """UPDATE approvals SET status='used'
               WHERE id=? AND status='approved' AND capability=? AND bound=? AND expires > ?""",
            listOf(id, capability, bound(capability, argsJson), clock.nowMs())
        )
        return if (updated == 1) {
            Decision(Verdict.ALLOW, "你已精确审批此操作。", id)
        } else {
            Decision(Verdict.DENY, "审批无效、已使用、参数不匹配或已过期。")
        }
    }

    suspend fun run(
        r: ActionRequest,
        summary: String,
        approvalId: String? = null,
        execute: suspend () -> Outcome
    ): Outcome {
        val actionId = Ids.newId("act")
        val d = evaluate(r, approvalId)
        val phase = when (d.verdict) {
            Verdict.ALLOW -> "allowed"
            Verdict.ASK -> "asked"
            Verdict.DENY -> "denied"
        }
        log(
            actionId, phase, r.capability, r.origin, r.trigger, r.objective,
            ItachiJson.obj {
                put("summary", summary)
                put("reason", d.reason)
                put("tainted", r.tainted)
            }
        )
        if (d.verdict == Verdict.DENY) return Outcome(false, d.reason, denied = true)
        if (d.verdict == Verdict.ASK) {
            val a = requestApproval(r, summary, d.reason)
            return Outcome(false, d.reason, approval = a.id)
        }
        val outcome = try {
            val job = stopJob.get()
            if (job.isCancelled || haltedFlag.get()) {
                Outcome(false, "已被用户紧急停止。")
            } else {
                withContext(job) { execute() }
            }
        } catch (_: CancellationException) {
            Outcome(false, if (haltedFlag.get()) "已被用户紧急停止。" else "操作已取消。")
        } catch (e: Exception) {
            Outcome(false, e.message ?: "执行失败")
        }
        val finalPhase = when {
            outcome.ok && outcome.verified -> "verified"
            outcome.ok -> "done-unverified"
            else -> "failed"
        }
        log(
            actionId, finalPhase, r.capability, r.origin, r.trigger, r.objective,
            ItachiJson.obj {
                put("ok", outcome.ok)
                put("verified", outcome.verified)
                put("message", outcome.message)
            }
        )
        events.publish(
            "action.finished",
            ItachiJson.obj {
                put("id", actionId)
                put("capability", r.capability)
                put("ok", outcome.ok)
            },
            r.origin,
            "guardian"
        )
        return outcome
    }

    private fun log(
        action: String,
        phase: String,
        capability: String,
        origin: Origin,
        trigger: String,
        objective: String,
        detailJson: String
    ) = db.tx {
        val at = clock.nowMs()
        val prev = db.scalar("SELECT hash FROM ledger ORDER BY seq DESC LIMIT 1") as? String ?: "genesis"
        val hash = chain(prev, action, at, phase, capability, origin.wire(), trigger, objective, detailJson)
        db.exec(
            """INSERT INTO ledger(action,at,phase,capability,origin,trigger,objective,detail,prev,hash)
               VALUES(?,?,?,?,?,?,?,?,?,?)""",
            listOf(action, at, phase, capability, origin.wire(), trigger, objective, detailJson, prev, hash)
        )
    }

    private fun chain(prev: String, vararg parts: Any): String {
        val joined = parts.joinToString("\n") { Ids.sha256Hex(it.toString()) }
        return signer.sign("$prev\n$joined")
    }

    fun ledgerCount(): Long =
        (db.scalar("SELECT COUNT(*) FROM ledger") as? Number)?.toLong() ?: 0L

    fun history(limit: Int = 80): List<LedgerEntry> = db.query(
        "SELECT * FROM ledger ORDER BY seq DESC LIMIT ?",
        listOf(limit)
    ) { r ->
        LedgerEntry(
            seq = r.long("seq"),
            action = r.str("action"),
            at = r.long("at"),
            phase = r.str("phase"),
            capability = r.str("capability"),
            origin = Origin.parse(r.str("origin")),
            trigger = r.str("trigger"),
            objective = r.str("objective"),
            detail = r.str("detail"),
            prev = r.str("prev"),
            hash = r.str("hash")
        )
    }

    /**
     * Recomputes the full HMAC/SHA-256 chain. Returns null if intact, or the first broken seq.
     */
    fun verifyLedger(): Long? {
        data class RowCheck(val seq: Long, val storedPrev: String, val storedHash: String, val expectedHash: String)
        val rows = db.query("SELECT * FROM ledger ORDER BY seq") { r ->
            val storedPrev = r.str("prev")
            val expected = chain(
                storedPrev,
                r.str("action"),
                r.long("at"),
                r.str("phase"),
                r.str("capability"),
                r.str("origin"),
                r.str("trigger"),
                r.str("objective"),
                r.str("detail")
            )
            RowCheck(r.long("seq"), storedPrev, r.str("hash"), expected)
        }
        var prev = "genesis"
        for (row in rows) {
            if (row.storedPrev != prev || row.storedHash != row.expectedHash) return row.seq
            prev = row.storedHash
        }
        return null
    }

    /**
     * Exports full signed ledger as JSONL plus a head-integrity summary line (Innovation #4).
     */
    fun exportSignedLedgerJsonl(): String {
        val all = db.query("SELECT * FROM ledger ORDER BY seq") { r ->
            ItachiJson.obj {
                put("seq", r.long("seq"))
                put("action", r.str("action"))
                put("at", r.long("at"))
                put("phase", r.str("phase"))
                put("capability", r.str("capability"))
                put("origin", r.str("origin"))
                put("trigger", r.str("trigger"))
                put("objective", r.str("objective"))
                put("detail", r.str("detail"))
                put("prev", r.str("prev"))
                put("hash", r.str("hash"))
            }
        }
        val broken = verifyLedger()
        val headHash = db.scalar("SELECT hash FROM ledger ORDER BY seq DESC LIMIT 1") as? String ?: "genesis"
        val header = ItachiJson.obj {
            put("format", "itachi-signed-ledger-v1")
            put("exportedAt", clock.nowMs())
            put("count", all.size)
            put("intact", broken == null)
            put("headHash", headHash)
        }
        return (listOf(header) + all).joinToString("\n")
    }

    private fun mapApproval(r: SqlRow) = Approval(
        id = r.str("id"),
        capability = r.str("capability"),
        args = r.str("args"),
        summary = r.str("summary"),
        reason = r.str("reason"),
        origin = Origin.parse(r.str("origin")),
        status = r.str("status"),
        created = r.long("created"),
        expires = r.long("expires")
    )
}
