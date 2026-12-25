package com.itachi.android.core.mind

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.Locale
import kotlin.math.abs

data class Intent(
    val name: String,
    val lang: String,
    val slots: Map<String, String> = emptyMap()
) {
    operator fun get(key: String): String? = slots[key]
}

data class ParsedWhen(val atMs: Long?, val rest: String, val hasTime: Boolean)

/**
 * Hardened multilingual date/time parser (Chinese, English, Hindi, Hinglish).
 * Pro Audit Fixes:
 * - Guards LocalDate.of and toInt() against DateTimeException / NumberFormatException.
 * - Handles "半天" (12h) and "半周" (3.5d) accurately instead of 30 days/weeks.
 * - Uses word boundaries for "kal"/"aaj" so words like "alkali" never false-match.
 * - Handles "中午12点" / "晚上12点" properly.
 */
object WhenParser {
    private val relZh = Regex("(?:在)?(\\d+|一|两|二|三|四|五|六|七|八|九|十|半)\\s*(?:个)?(分钟|分|小时|天|周|星期)(?:后|之后|以后)?")
    private val relEn = Regex("\\b(?:in\\s+|after\\s+)?(\\d+|a|an|one|two|three|four|five|ten|fifteen|twenty|thirty)\\s+(minutes?|mins?|hours?|days?|weeks?)\\b", RegexOption.IGNORE_CASE)
    private val clock24 = Regex("(?<!\\d)(\\d{1,2})[:：](\\d{2})(?!\\d)")
    private val clockZh = Regex("(早上|上午|中午|下午|晚上)?(\\d{1,2})点(半|(\\d{1,2})分?)?")
    private val clockEn = Regex("\\b(\\d{1,2})(?::(\\d{2}))?\\s*(am|pm)\\b", RegexOption.IGNORE_CASE)
    private val isoDate = Regex("\\b(20\\d\\d)-(\\d{2})-(\\d{2})\\b")

    private val numMap = mapOf(
        "a" to 1, "an" to 1, "one" to 1, "two" to 2, "three" to 3, "four" to 4, "five" to 5,
        "ten" to 10, "fifteen" to 15, "twenty" to 20, "thirty" to 30,
        "一" to 1, "两" to 2, "二" to 2, "三" to 3, "四" to 4, "五" to 5,
        "六" to 6, "七" to 7, "八" to 8, "九" to 9, "十" to 10
    )

    fun parseNumber(raw: String): Int? = raw.toIntOrNull()?.takeIf { it in 0..10000 } ?: numMap[raw.lowercase()]

    fun parse(text: String, nowMs: Long, dayEnd: LocalTime = LocalTime.of(21, 0)): ParsedWhen {
        val zone = ZoneId.systemDefault()
        val nowZdt = Instant.ofEpochMilli(nowMs).atZone(zone)
        val today = nowZdt.toLocalDate()
        var rest = text
        var day: LocalDate? = null
        var time: LocalTime? = null
        var exactMs: Long? = null

        fun cut(m: MatchResult) {
            rest = rest.replaceRange(m.range, " ")
        }

        relZh.find(rest)?.let { m ->
            val rawNum = m.groupValues[1]
            val unit = m.groupValues[2]
            if (rawNum == "半") {
                when (unit) {
                    "分钟", "分" -> exactMs = nowMs + 30_000L
                    "小时" -> exactMs = nowMs + 30L * 60_000L
                    "天" -> exactMs = nowMs + 12L * 3_600_000L
                    "周", "星期" -> exactMs = nowMs + 84L * 3_600_000L
                }
                cut(m)
            } else {
                val n = parseNumber(rawNum)
                if (n != null && n > 0) {
                    when (unit) {
                        "分钟", "分" -> exactMs = nowMs + n * 60_000L
                        "小时" -> exactMs = nowMs + n * 3_600_000L
                        "天" -> day = today.plusDays(n.toLong())
                        "周", "星期" -> day = today.plusWeeks(n.toLong())
                    }
                    cut(m)
                }
            }
        } ?: relEn.find(rest)?.let { m ->
            val n = parseNumber(m.groupValues[1])
            if (n != null && n > 0) {
                val u = m.groupValues[2].lowercase()
                when {
                    u.startsWith("min") -> exactMs = nowMs + n * 60_000L
                    u.startsWith("hour") -> exactMs = nowMs + n * 3_600_000L
                    u.startsWith("week") -> day = today.plusWeeks(n.toLong())
                    else -> day = today.plusDays(n.toLong())
                }
                cut(m)
            }
        }

        if (exactMs == null) {
            val iso = isoDate.find(rest)
            val parsedIso = iso?.let { m ->
                runCatching {
                    val y = m.groupValues[1].toInt()
                    val mo = m.groupValues[2].toInt()
                    val d = m.groupValues[3].toInt()
                    LocalDate.of(y, mo, d)
                }.getOrNull()
            }
            if (iso != null && parsedIso != null) {
                day = parsedIso
                cut(iso)
            } else {
                val rxAfterTomorrow = Regex("后天|後天|\\bday after tomorrow\\b", RegexOption.IGNORE_CASE)
                val rxTomorrow = Regex("明天|明日|\\btomorrow\\b|\\btmrw\\b|\\bkal\\b", RegexOption.IGNORE_CASE)
                val rxToday = Regex("今天|今晚|\\btoday\\b|\\btonight\\b|\\baaj\\b", RegexOption.IGNORE_CASE)
                when {
                    rxAfterTomorrow.containsMatchIn(rest) -> {
                        day = today.plusDays(2)
                        rest = rest.replace(rxAfterTomorrow, " ")
                    }
                    rxTomorrow.containsMatchIn(rest) -> {
                        day = today.plusDays(1)
                        rest = rest.replace(rxTomorrow, " ")
                    }
                    rxToday.containsMatchIn(rest) -> {
                        day = today
                        rest = rest.replace(rxToday, " ")
                    }
                    else -> {
                        val weekdays = listOf(
                            DayOfWeek.MONDAY to Regex("周一|星期一|\\bmonday\\b", RegexOption.IGNORE_CASE),
                            DayOfWeek.TUESDAY to Regex("周二|星期二|\\btuesday\\b", RegexOption.IGNORE_CASE),
                            DayOfWeek.WEDNESDAY to Regex("周三|星期三|\\bwednesday\\b", RegexOption.IGNORE_CASE),
                            DayOfWeek.THURSDAY to Regex("周四|星期四|\\bthursday\\b", RegexOption.IGNORE_CASE),
                            DayOfWeek.FRIDAY to Regex("周五|星期五|\\bfriday\\b", RegexOption.IGNORE_CASE),
                            DayOfWeek.SATURDAY to Regex("周六|星期六|\\bsaturday\\b", RegexOption.IGNORE_CASE),
                            DayOfWeek.SUNDAY to Regex("周日|星期日|星期天|\\bsunday\\b", RegexOption.IGNORE_CASE)
                        )
                        for ((dow, rx) in weekdays) {
                            rx.find(rest)?.let { m ->
                                val diff = (dow.value - today.dayOfWeek.value + 7) % 7
                                day = today.plusDays(if (diff == 0) 7L else diff.toLong())
                                cut(m)
                            }
                        }
                    }
                }
            }

            clockEn.find(rest)?.let { m ->
                var h = m.groupValues[1].toIntOrNull() ?: return@let
                val min = m.groupValues[2].toIntOrNull() ?: 0
                val half = m.groupValues[3].lowercase()
                if (half == "pm" && h < 12) h += 12
                if (half == "am" && h == 12) h = 0
                if (h in 0..23 && min in 0..59) {
                    time = LocalTime.of(h, min)
                    cut(m)
                }
            } ?: clockZh.find(rest)?.let { m ->
                val period = m.groupValues[1]
                var h = m.groupValues[2].toIntOrNull() ?: return@let
                val min = when {
                    m.groupValues[3] == "半" -> 30
                    m.groupValues[4].isNotEmpty() -> m.groupValues[4].toIntOrNull() ?: return@let
                    else -> 0
                }
                if ((period == "下午" || period == "晚上") && h in 1..11) h += 12
                if (period == "晚上" && h == 12) h = 0
                if (period == "中午" && h in 1..3) h += 12
                if (h in 0..23 && min in 0..59) {
                    time = LocalTime.of(h, min)
                    cut(m)
                }
            } ?: clock24.find(rest)?.let { m ->
                val h = m.groupValues[1].toIntOrNull() ?: return@let
                val min = m.groupValues[2].toIntOrNull() ?: return@let
                if (h in 0..23 && min in 0..59) {
                    time = LocalTime.of(h, min)
                    cut(m)
                }
            }
        }

        if (exactMs == null && day == null && time == null) {
            return ParsedWhen(null, text.trim(), false)
        }
        val cleaned = rest.replace(Regex("\\b(by|on|at|before|for|due|till|until)\\b", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("^(提醒我|记得|帮我|在)\\s*"), "")
            .replace(Regex("\\s{2,}"), " ")
            .trim(' ', ',', '，', '.', '。')
        if (exactMs != null) return ParsedWhen(exactMs, cleaned, true)
        var target = (day ?: today).atTime(time ?: dayEnd).atZone(zone)
        if (day == null && target.toInstant().toEpochMilli() < nowMs) {
            target = target.plusDays(1)
        }
        return ParsedWhen(target.toInstant().toEpochMilli(), cleaned, time != null)
    }
}

/**
 * Safe recursive-descent arithmetic evaluator (no eval, locale-independent formatting).
 */
object SafeMath {
    private val exprRx = Regex("^(?:(?:calculate|what(?:'s| is)|计算|算一下|等于多少)\\s*)?([0-9.+\\-*/()\\s×÷]+?)(?:\\s*=\\s*\\??|\\s*[?？])?$")

    fun evaluate(input: String): Pair<String, Double>? {
        val raw = input.trim()
        val m = exprRx.matchEntire(raw) ?: return null
        val expr = m.groupValues[1].replace('×', '*').replace('÷', '/').replace(" ", "")
        if (!expr.any { it in "+-*/" } || expr.length > 64) return null
        return runCatching {
            val parser = MathParser(expr)
            val res = parser.parseExpr()
            require(parser.atEnd() && res.isFinite())
            expr to res
        }.getOrNull()
    }

    private class MathParser(private val expr: String) {
        private var pos = 0
        fun atEnd(): Boolean = pos == expr.length
        private fun peek(): Char = if (pos < expr.length) expr[pos] else '\u0000'

        fun parseExpr(): Double {
            var v = parseTerm()
            while (peek() == '+' || peek() == '-') {
                val op = expr[pos++]
                val r = parseTerm()
                v = if (op == '+') v + r else v - r
            }
            return v
        }

        private fun parseTerm(): Double {
            var v = parseFactor()
            while (peek() == '*' || peek() == '/') {
                val op = expr[pos++]
                val r = parseFactor()
                if (op == '/' && abs(r) < 1e-12) throw ArithmeticException("divide by zero")
                v = if (op == '*') v * r else v / r
            }
            return v
        }

        private fun parseFactor(): Double {
            if (peek() == '-') { pos++; return -parseFactor() }
            if (peek() == '+') { pos++; return parseFactor() }
            if (peek() == '(') {
                pos++
                val v = parseExpr()
                require(peek() == ')')
                pos++
                return v
            }
            val start = pos
            while (peek().isDigit() || peek() == '.') pos++
            require(pos > start)
            return expr.substring(start, pos).toDouble()
        }
    }
}

/**
 * Hardened OnscreenSafety rules (Pro Audit Security Fix #5c).
 * - Never exempts link/text regardless of word count.
 * - Includes submit/reply/comment/withdraw/shutdown/restart + Chinese equivalents.
 * - Prevents single-character substring false matches in `fits()`.
 */
object OnscreenSafety {
    private val graveWords = Regex(
        "\\b(buy|pay|purchase|checkout|order|send|post|publish|upload|delete|remove|erase|uninstall|install|download|" +
            "transfer|wire|withdraw|submit|reply|comment|confirm|approve|allow|accept|authorize|grant|share|" +
            "sign\\s*out|log\\s*out|reset|format|shutdown|restart|reboot)\\b|" +
            "(购买|付款|支付|下单|转账|提现|发送|提交|回复|评论|发布|上传|删除|清空|卸载|安装|下载|确认|授权|允许|同意|分享|退出登录|格式化|重置|关机|重启)",
        RegexOption.IGNORE_CASE
    )
    private val negation = Regex(
        "\\b(don'?t|do not|never|no|stop|cancel|avoid|mat)\\b|(不要|别|不要点|停止|取消|拒绝|मत)",
        RegexOption.IGNORE_CASE
    )
    private val actionVerb = Regex(
        "\\b(open|play|click|press|tap|select|close|type|search)\\b|(打开|播放|点击|按|选择|关闭|输入|搜索)",
        RegexOption.IGNORE_CASE
    )

    fun isGrave(label: String): Boolean = graveWords.containsMatchIn(label)

    fun isRisky(label: String, kind: String): Boolean = isGrave(label)

    fun isOrderedByOwner(recentOwnerWords: String, label: String, kind: String): Boolean {
        if (recentOwnerWords.isBlank()) return false
        if (isRisky(label, kind)) return false
        if (negation.containsMatchIn(recentOwnerWords)) return false
        if (!actionVerb.containsMatchIn(recentOwnerWords)) return false
        return fits(label, recentOwnerWords) >= 0.72
    }

    fun fits(target: String, ownerText: String): Double {
        val a = target.lowercase().trim()
        val b = ownerText.lowercase().trim()
        if (a.length < 2 || b.isBlank()) return 0.0
        if (b.contains(a)) return 1.0
        val tokens = a.split(Regex("[\\s,，.。:：]+")).filter { it.length >= 2 }
        if (tokens.isEmpty()) return 0.0
        return tokens.count { b.contains(it) }.toDouble() / tokens.size.toDouble()
    }
}

object IntentRouter {
    private val wakePrefix = Regex(
        "^\\s*(?:hey|ok|okay|hi|你好|嗨|喂)?[\\s,，]*(?:itachi|伊塔奇|宇智波鼬|鼬|jarvis)[\\s,，.!！:：]*",
        RegexOption.IGNORE_CASE
    )

    private val politePrefix = Regex(
        "^(?:(?:请|麻煩|麻烦|帮我|幫我|帮|幫|给我|給我|能不能|可以|顺便|順便|现在|現在)[\\s,，]*)+(?:把\\s*)?",
        RegexOption.IGNORE_CASE
    )
    private val multiStepConnector = Regex("(?:然后|然後|并且|並且|接着|接著|再去|之后再|之後再|并帮|並幫|\\band then\\b)", RegexOption.IGNORE_CASE)

    fun detectLang(text: String): String {
        if (text.any { it in '\u4E00'..'\u9FFF' }) return "zh"
        if (text.any { it in '\u0900'..'\u097F' }) return "hi"
        return "en"
    }

    fun stripWake(text: String): String = wakePrefix.replace(text, "").trim()

    private fun stripPolite(text: String): String {
        val stripped = politePrefix.replace(text, "").trim()
        return stripped.ifBlank { text }
    }

    fun route(rawText: String): Intent? {
        val t = stripWake(rawText)
        if (t.isBlank()) return null
        val lang = detectLang(t)

        // Allow multi-line / longer remember commands safely without misrouting to cloud AI
        val rememberRx = Regex("^(?:remember(?: that)?|note(?: that)?|记住|帮我记住|记录一下)[\\s:：,]*(?<fact>.+)$", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        rememberRx.matchEntire(t)?.let { m ->
            val fact = m.groups["fact"]?.value?.trim().orEmpty()
            if (fact.isNotEmpty()) return Intent("remember", lang, mapOf("fact" to fact.take(600)))
        }

        if (t.length > 220) return null

        SafeMath.evaluate(t)?.let { (expr, value) ->
            val fmt = if (value == value.toLong().toDouble()) {
                value.toLong().toString()
            } else {
                String.format(Locale.US, "%.4f", value).trimEnd('0').trimEnd('.')
            }
            return Intent("sum", lang, mapOf("shown" to expr, "value" to fmt))
        }

        val isMultiStep = multiStepConnector.containsMatchIn(t)
        val politeTrimmed = stripPolite(t)

        val rules: List<Pair<String, Regex>> = listOf(
            "stop" to Regex("^(stop|stop everything|abort|freeze|紧急停止|停止|停下|闭嘴|别说了)[.!！。]*$", RegexOption.IGNORE_CASE),
            "resume" to Regex("^(resume|continue working|恢复|继续工作|解除停止)[.!！。]*$", RegexOption.IGNORE_CASE),
            "undo" to Regex("^(undo|undo that|撤销|撤回)[.!！。]*$", RegexOption.IGNORE_CASE),
            "approve" to Regex("^(approve|yes|go ahead|do it|同意|批准|允许|确认执行|好的执行)[.!！。]*$", RegexOption.IGNORE_CASE),
            "decline" to Regex("^(decline|reject|cancel|no|拒绝|不同意|取消执行|算了)[.!！。]*$", RegexOption.IGNORE_CASE),
            "time" to Regex("^(what(?:'s| is) (?:the )?(?:time|date)|现在几点|几点了|今天几号|今天星期几)[?？.!！。]*$", RegexOption.IGNORE_CASE),
            "agenda" to Regex("(what should i (?:do|work on)|today'?s (?:plan|agenda|schedule)|brief me|今天(?:的)?(?:计划|日程|安排|待办|要做什么)|今日计划)", RegexOption.IGNORE_CASE),
            "issues" to Regex("(any (?:problems?|issues?|risks?)|what needs (?:my )?attention|有什么(?:风险|问题|紧急事项|快逾期))", RegexOption.IGNORE_CASE),
            "remind" to Regex(
                "^(?:(?:remind me(?: to)?|提醒我|设(?:置)?(?:一个)?提醒|别忘了(?:提醒我|叫我)?)[\\s:：,]*(?<about>.+)|" +
                    "(?<whenLead>(?:\\d+|一|两|二|三|四|五|六|七|八|九|十|半)\\s*(?:个)?(?:分钟|分|小时)(?:后|之后|以后))(?:提醒我|叫我|通知我)[\\s:：,]*(?<aboutLead>.+))$",
                RegexOption.IGNORE_CASE
            ),
            "task.add" to Regex("^(?:add(?: a)? task|new task|todo|添加任务|新建任务|记个待办|待办)[\\s:：,]*(?<title>.+)$", RegexOption.IGNORE_CASE),
            "task.done" to Regex("^(?:(?:i )?(?:finished|completed|done with)|完成任务|已完成|标记完成)[\\s:：,]*(?<task>.+)$", RegexOption.IGNORE_CASE),
            "task.start" to Regex("^(?:start(?:ing)?(?: work on)?|开始任务|开始做)[\\s:：,]*(?<task>.+)$", RegexOption.IGNORE_CASE),
            "video.new" to Regex("^(?:new video|plan(?: a)? video|新视频项目|规划视频)[\\s:：,]*(?<title>.+)$", RegexOption.IGNORE_CASE),
            "recall" to Regex("^(?:what do you (?:know|remember) about|回忆一下|你记得关于|查一下记忆)[\\s:：,]*(?<topic>.*?)[?？]*$", RegexOption.IGNORE_CASE),
            "weather" to Regex("^(?:weather(?: in)?|what'?s the weather(?: in)?|天气|查(?:一下)?天气|(?<city1>[\\u4e00-\\u9fa5A-Za-z\\s]{2,20})(?:的)?天气)[\\s]*(?<city2>[\\u4e00-\\u9fa5A-Za-z\\s]{0,20})[?？]*$", RegexOption.IGNORE_CASE),
            "volume" to Regex(
                "^(?:(?:turn |set )?volume\\s+(?<dir>up|down|mute|unmute|louder|quieter|quiet|soft|\\d+%?)|" +
                    "(?:音量|声音|聲音)(?:调|調)?(?<dirZh>大|高|小|低|静音|靜音|调到\\d+%?|調到\\d+%?)(?:一点|一點|些)?|" +
                    "(?<dirDown>太吵了|声音太吵了?|有点吵|太响了|声音轻(?:一)?点|声音小(?:一)?点|小声(?:一)?点|调小(?:一)?点|關小(?:一)?點|关小(?:一)?点|too loud|turn it down|quieter please)|" +
                    "(?<dirUp>听不清|声音太小了?|太轻了|声音大(?:一)?点|大声(?:一)?点|调大(?:一)?点|開大(?:一)?點|开大(?:一)?点|too quiet|turn it up|louder please)|" +
                    "(?<dirMute>静音|靜音|消音|mute(?: please)?))[.!！。]*$",
                RegexOption.IGNORE_CASE
            ),
            "media" to Regex("^(?<op>pause|play|next|previous|暂停|暫停|继续播放|繼續播放|播放|下一首|上一首)(?:\\s*(?:music|video|song|playback|音乐|音樂|视频|影片))?[.!！。]*$", RegexOption.IGNORE_CASE),
            "device.nav" to Regex(
                "^(?:(?<navBack>返回(?:上一页|上一頁)?|后退|後退|退回|go back|back)|" +
                    "(?<navHome>返?回(?:到)?(?:桌面|主页|主頁|主屏|首页|首頁)|go home|home screen)|" +
                    "(?<navRecents>最近任务|最近任務|多任务|多任務|切换应用|切換應用|recent apps|recents)|" +
                    "(?<navLock>锁屏|鎖屏|锁定屏幕|鎖定螢幕|息屏|lock screen))[.!！。]*$",
                RegexOption.IGNORE_CASE
            ),
            "screen.look" to Regex("^(?:what(?:'s| is) on (?:my )?screen|look at (?:the )?screen|看(?:一下|看)?(?:当前|當前)?(?:屏幕|螢幕)(?:上有什么|上有什麼)?|读取屏幕|讀取螢幕|查看(?:当前|當前)?(?:屏幕|螢幕))[?？.!！。]*$", RegexOption.IGNORE_CASE),
            "click" to Regex("^(?:click|press|tap|点击|點擊|点一下|點一下|按一下|按下)(?: on)?(?: the)?\\s*(?<label>.+?)[.!！。]*$", RegexOption.IGNORE_CASE),
            "scroll" to Regex("^(?:scroll|向上|向下|往上|往下)?\\s*(?<dir>up|down|上滑|下滑|向上滚动|向下滚动|向上滾動|向下滾動|往上滑|往下滑)[.!！。]*$", RegexOption.IGNORE_CASE),
            "type" to Regex("^(?:type|输入|輸入)[\\s:：]+(?<text>.+)$", RegexOption.IGNORE_CASE),
            "url.open" to Regex("^(?:open|visit|go to|打开网页|打開網頁|访问|訪問)\\s+(?<site>(?:https?://)?[\\w-]+(?:\\.[\\w-]+)+(?:/\\S*)?)[.!！。]*$", RegexOption.IGNORE_CASE),
            "search" to Regex("^(?:search|google|搜索|搜尋|搜一下|查一下)\\s+(?<q>.+)$", RegexOption.IGNORE_CASE),
            "app.open" to Regex("^(?:open|launch|start|打开|打開|启动|啟動|开启|開啟)(?:一下)?\\s*(?<app>[\\u4e00-\\u9fa5A-Za-z0-9_.+\\- ]{1,30})(?:\\s*(?:app|应用|應用|软件|軟體))?[.!！。]*$", RegexOption.IGNORE_CASE),
            "explain" to Regex("^(?:explain\\s+(?<t1>.+?)\\s+visually|可视化解释\\s*(?<t2>.+)|图解\\s*(?<t3>.+))$", RegexOption.IGNORE_CASE),
            "knowledge" to Regex("^(?:who (?:is|was)|what (?:is|are|was)|什么是|谁是|介绍一下)\\s*(?<topic>.+?)[?？.!！。]*$", RegexOption.IGNORE_CASE),
            "status" to Regex("^(?:status|system status|系统状态|系統狀態|系统自检|系統自檢|自检|自檢|状态|狀態)[?？.!！。]*$", RegexOption.IGNORE_CASE),
            "help" to Regex("^(?:help|what can you do|帮助|幫助|你能做什么|你能做什麼)[?？.!！。]*$", RegexOption.IGNORE_CASE)
        )

        val politeFriendlyIntents = setOf(
            "volume", "media", "device.nav", "screen.look", "click", "scroll",
            "type", "url.open", "search", "app.open", "status", "weather", "time"
        )
        val singleStepOnlyIntents = setOf(
            "volume", "media", "device.nav", "screen.look", "click", "scroll",
            "type", "url.open", "search", "app.open"
        )

        for ((name, rx) in rules) {
            if (isMultiStep && name in singleStepOnlyIntents) continue
            val candidate = if (name in politeFriendlyIntents) politeTrimmed else t
            val m = rx.matchEntire(t)
                ?: (if (candidate != t) rx.matchEntire(candidate) else null)
                ?: rx.find(t).takeIf { name in setOf("agenda", "issues") }
                ?: continue
            val slots = mutableMapOf<String, String>()
            for (g in listOf("about", "whenLead", "aboutLead", "title", "task", "topic", "city1", "city2", "dir", "dirZh", "dirDown", "dirUp", "dirMute", "op", "navBack", "navHome", "navRecents", "navLock", "label", "text", "site", "q", "app", "t1", "t2", "t3")) {
                runCatching { m.groups[g]?.value?.trim() }.getOrNull()?.takeIf { it.isNotEmpty() }?.let { slots[g] = it }
            }
            if (name == "remind" && slots["about"].isNullOrBlank()) {
                val lead = listOfNotNull(slots["whenLead"], slots["aboutLead"]).joinToString(" ").trim()
                if (lead.isNotEmpty()) slots["about"] = lead
            }
            if (name == "volume" && slots["dir"].isNullOrBlank() && slots["dirZh"].isNullOrBlank()) {
                when {
                    !slots["dirDown"].isNullOrBlank() -> slots["dir"] = "down"
                    !slots["dirUp"].isNullOrBlank() -> slots["dir"] = "up"
                    !slots["dirMute"].isNullOrBlank() -> slots["dir"] = "mute"
                }
            }
            if (name == "device.nav") {
                slots["action"] = when {
                    !slots["navHome"].isNullOrBlank() -> "home"
                    !slots["navRecents"].isNullOrBlank() -> "recents"
                    !slots["navLock"].isNullOrBlank() -> "lock"
                    else -> "back"
                }
            }
            if (name == "explain") {
                slots["topic"] = slots["t1"] ?: slots["t2"] ?: slots["t3"] ?: ""
            }
            if (name == "weather") {
                slots["city"] = (slots["city1"] ?: slots["city2"] ?: "").trim()
            }
            return Intent(name, lang, slots)
        }
        return null
    }
}
