package com.itachi.android.service

import com.itachi.android.core.ItachiClock
import com.itachi.android.core.store.SettingsStore
import com.itachi.android.core.store.SqlDriver
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI
import java.net.UnknownHostException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit

/**
 * Port of Itachi.Service/Basics.cs Web SSRF-protected client + Usage tracker.
 * Blocks loopback, RFC1918, link-local, CGNAT (100.64/10), multicast, and IPv6 ULA/link-local
 * BEFORE socket connection (including across redirects).
 */
object SafeWeb {
    fun isPublicAddress(addr: InetAddress): Boolean {
        if (addr.isLoopbackAddress || addr.isAnyLocalAddress || addr.isLinkLocalAddress ||
            addr.isSiteLocalAddress || addr.isMulticastAddress
        ) return false

        val bytes = addr.address
        if (addr is Inet4Address && bytes.size == 4) {
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            val b2 = bytes[2].toInt() and 0xFF
            if (b0 == 0 || b0 == 10 || b0 == 127) return false
            if (b0 == 172 && b1 in 16..31) return false
            if (b0 == 192 && b1 == 168) return false
            if (b0 == 169 && b1 == 254) return false
            if (b0 == 100 && b1 in 64..127) return false // CGNAT
            if (b0 == 192 && b1 == 0 && (b2 == 0 || b2 == 2)) return false // IETF/TEST-NET-1
            if (b0 == 198 && b1 in 18..19) return false // Benchmarking
            if (b0 == 198 && b1 == 51 && b2 == 100) return false // TEST-NET-2
            if (b0 == 203 && b1 == 0 && b2 == 113) return false // TEST-NET-3
            if (b0 >= 224) return false
            return true
        }
        if (addr is Inet6Address && bytes.size == 16) {
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            if ((b0 and 0xFE) == 0xFC) return false // ULA fc00::/7
            if (b0 == 0x20 && b1 == 0x02) return false // 6to4 2002::/16
            if (b0 == 0x00 && b1 == 0x64 && (bytes[2].toInt() and 0xFF) == 0xFF && (bytes[3].toInt() and 0xFF) == 0x9B) return false // NAT64 64:ff9b::/96
            return true
        }
        return false
    }

    private val publicOnlyDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val resolved = Dns.SYSTEM.lookup(hostname)
            val safe = resolved.filter { isPublicAddress(it) }
            if (safe.isEmpty()) {
                throw UnknownHostException("该地址指向内网或保留地址，已由 SSRF 防护拦截。")
            }
            return safe
        }
    }

    val publicClient: OkHttpClient = OkHttpClient.Builder()
        .dns(publicOnlyDns)
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(18, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(false)
        .build()

    val apiClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    fun fetchText(url: String, maxBytes: Int = 2_000_000): String {
        val uri = runCatching { URI(url) }.getOrNull()
            ?: throw IllegalArgumentException("无效网址。")
        require(uri.scheme == "https" || uri.scheme == "http") { "仅支持 http/https 网址。" }
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "ITACHI-Android/${com.itachi.android.BuildConfig.VERSION_NAME}")
            .build()
        publicClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("网页返回 HTTP ${resp.code}")
            val body = resp.body ?: throw IOException("响应内容为空")
            val stream = body.byteStream()
            val buf = ByteArray(16384)
            val out = java.io.ByteArrayOutputStream()
            var read: Int
            while (stream.read(buf).also { read = it } > 0) {
                out.write(buf, 0, read)
                if (out.size() > maxBytes) throw IOException("网页体积超过安全限制。")
            }
            return out.toString(Charsets.UTF_8.name())
        }
    }

    fun htmlToPlain(html: String, limit: Int = 6000): String {
        // Guard against ReDoS by clamping input before regex cleaning.
        var s = html.take(350_000)
        s = s.replace(Regex("<(script|style|noscript|svg|nav|footer|header|form|aside)[^>]*>[\\s\\S]*?</\\1>", RegexOption.IGNORE_CASE), " ")
        s = s.replace(Regex("</(p|div|h[1-6]|li|tr)>|<br\\s*/?>", RegexOption.IGNORE_CASE), "\n")
        s = s.replace(Regex("<[^>]+>"), " ")
        s = s.replace("&nbsp;", " ").replace("&amp;", "&").replace("&lt;", "<")
            .replace("&gt;", ">").replace("&quot;", "\"").replace("&#39;", "'")
        val lines = s.lines()
            .map { it.replace(Regex("\\s+"), " ").trim() }
            .filter { it.length >= 16 }
        return lines.joinToString("\n").take(limit)
    }
}

data class UsageRow(val provider: String, val requests: Long, val unitsIn: Long, val unitsOut: Long)

class UsageTracker(
    private val db: SqlDriver,
    private val settings: SettingsStore,
    private val clock: ItachiClock
) {
    private val dayFmt = DateTimeFormatter.ofPattern("yyyy-MM-dd")
    private val monthFmt = DateTimeFormatter.ofPattern("yyyy-MM-01")

    private fun today(): String =
        Instant.ofEpochMilli(clock.nowMs()).atZone(ZoneId.systemDefault()).format(dayFmt)

    fun add(provider: String, unitsIn: Long = 0, unitsOut: Long = 0, cost: Double = 0.0) {
        val d = today()
        db.tx {
            val updated = db.exec(
                """UPDATE usage SET requests = requests + 1, units_in = units_in + ?, units_out = units_out + ?, cost = cost + ?
                   WHERE day = ? AND provider = ?""",
                listOf(unitsIn, unitsOut, cost, d, provider)
            )
            if (updated == 0) {
                db.exec(
                    "INSERT OR REPLACE INTO usage(day,provider,requests,units_in,units_out,cost) VALUES(?,?,1,?,?,?)",
                    listOf(d, provider, unitsIn, unitsOut, cost)
                )
            }
        }
    }

    fun requestsToday(provider: String): Long =
        (db.scalar("SELECT requests FROM usage WHERE day=? AND provider=?", listOf(today(), provider)) as? Number)?.toLong() ?: 0L

    fun totalRequestsToday(providers: Collection<String>): Long =
        providers.sumOf { requestsToday(it) }

    fun monthSummary(): List<UsageRow> {
        val from = Instant.ofEpochMilli(clock.nowMs()).atZone(ZoneId.systemDefault()).format(monthFmt)
        return db.query(
            """SELECT provider, SUM(requests) r, SUM(units_in) i, SUM(units_out) o
               FROM usage WHERE day >= ? GROUP BY provider ORDER BY provider""",
            listOf(from)
        ) { UsageRow(it.str("provider"), it.long("r"), it.long("i"), it.long("o")) }
    }
}
