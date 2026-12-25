package com.itachi.android.service

import com.itachi.android.core.ItachiJson
import com.itachi.android.core.mind.FactItem
import com.itachi.android.core.mind.GuideCard
import com.itachi.android.core.mind.GuideTab
import com.itachi.android.core.mind.Scene
import com.itachi.android.core.mind.ScenePart
import com.itachi.android.core.num
import com.itachi.android.core.str
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.net.URLEncoder

data class WikiArticle(
    val title: String,
    val description: String?,
    val extract: String,
    val url: String,
    val facts: List<FactItem>,
    val lang: String
)

data class WeatherReport(
    val place: String,
    val tempC: Double,
    val humidity: Int,
    val condition: String,
    val days: List<DayForecast>
)

data class DayForecast(val label: String, val minC: Double, val maxC: Double, val condition: String, val rainPct: Int)

data class FeedItem(val title: String, val source: String, val url: String, val meta: String = "")

object KnowledgeService {
    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    suspend fun lookup(topic: String, lang: String = "zh"): WikiArticle? = withContext(Dispatchers.IO) {
        val wl = when (lang) {
            "zh" -> "zh"
            "hi" -> "hi"
            else -> "en"
        }
        val searchRaw = runCatching {
            SafeWeb.fetchText("https://$wl.wikipedia.org/w/api.php?action=query&list=search&srsearch=${enc(topic)}&srlimit=1&format=json")
        }.getOrNull() ?: return@withContext null

        val hits = ItachiJson.parseObject(searchRaw)
            ?.get("query")?.jsonObject?.get("search")?.jsonArray
        if (hits.isNullOrEmpty()) {
            return@withContext if (wl != "en") lookup(topic, "en") else null
        }
        val title = hits.first().str("title") ?: return@withContext null
        val summaryRaw = runCatching {
            SafeWeb.fetchText("https://$wl.wikipedia.org/api/rest_v1/page/summary/${enc(title.replace(' ', '_'))}")
        }.getOrNull() ?: return@withContext null

        val s = ItachiJson.parseObject(summaryRaw) ?: return@withContext null
        val extract = s.str("extract").orEmpty()
        val pageUrl = s["content_urls"]?.jsonObject?.get("desktop")?.jsonObject?.str("page")
            ?: "https://$wl.wikipedia.org/wiki/${enc(title.replace(' ', '_'))}"
        val desc = s.str("description")
        val facts = mutableListOf<FactItem>()
        if (!desc.isNullOrBlank()) facts.add(FactItem("简介", desc))
        WikiArticle(s.str("title") ?: title, desc, extract, pageUrl, facts, wl)
    }

    fun toScene(article: WikiArticle): Scene = Scene(
        kind = "knowledge",
        parts = buildList {
            add(ScenePart.Headline(article.title, article.description))
            if (article.facts.isNotEmpty()) add(ScenePart.Facts(article.facts))
            add(ScenePart.Notice(article.extract.take(360), "quiet"))
        },
        source = "Wikipedia (${article.lang.uppercase()})",
        seconds = 24
    ).checked()

    suspend fun buildVisualGuide(topic: String, lang: String): Scene? {
        val article = lookup(topic, lang) ?: return null
        val sentences = article.extract.split(Regex("(?<=[。！？.!?])\\s*")).filter { it.isNotBlank() }
        val overviewCards = sentences.chunked(2).take(3).mapIndexed { idx, chunk ->
            GuideCard(if (idx == 0) "核心概念" else "要点 ${idx + 1}", chunk.joinToString(" "))
        }.ifEmpty { listOf(GuideCard("概述", article.extract.ifBlank { "暂无摘要" })) }

        val news = runCatching { FeedsService.news(topic).take(3) }.getOrDefault(emptyList())
        val tabs = mutableListOf(GuideTab("总览", overviewCards))
        if (article.facts.isNotEmpty()) {
            tabs.add(GuideTab("关键信息", article.facts.map { GuideCard(it.label, it.value) }))
        }
        if (news.isNotEmpty()) {
            tabs.add(GuideTab("近期动态", news.map { GuideCard(it.source, "${it.title}\n${it.url}") }))
        }
        return Scene(
            kind = "guide",
            parts = listOf(ScenePart.Guide(article.title, article.description, tabs, article.url)),
            source = "Wikipedia & News",
            seconds = 45
        ).checked()
    }
}

object WeatherService {
    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    private fun codeWords(code: Int): String = when (code) {
        0 -> "晴朗"
        1, 2 -> "晴间多云"
        3 -> "多云/阴"
        45, 48 -> "有雾"
        51, 53, 55 -> "毛毛雨"
        61, 63, 65 -> "降雨"
        71, 73, 75 -> "降雪"
        80, 81, 82 -> "阵雨"
        95, 96, 99 -> "雷暴"
        else -> "天气代码 $code"
    }

    suspend fun lookup(city: String): WeatherReport? = withContext(Dispatchers.IO) {
        val geoRaw = runCatching {
            SafeWeb.fetchText("https://geocoding-api.open-meteo.com/v1/search?name=${enc(city)}&count=1&language=zh&format=json")
        }.getOrNull() ?: return@withContext null
        val first = ItachiJson.parseObject(geoRaw)?.get("results")?.jsonArray?.firstOrNull()?.jsonObject
            ?: return@withContext null
        val lat = first.num("latitude") ?: return@withContext null
        val lon = first.num("longitude") ?: return@withContext null
        val place = listOfNotNull(first.str("name"), first.str("admin1"), first.str("country")).distinct().joinToString(" · ")

        val fcRaw = runCatching {
            SafeWeb.fetchText(
                "https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon&current=temperature_2m,relative_humidity_2m,weather_code&daily=weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max&forecast_days=3&timezone=auto"
            )
        }.getOrNull() ?: return@withContext null
        val fc = ItachiJson.parseObject(fcRaw) ?: return@withContext null
        val cur = fc["current"]?.jsonObject ?: return@withContext null
        val daily = fc["daily"]?.jsonObject
        val labels = listOf("今天", "明天", "后天")
        val days = mutableListOf<DayForecast>()
        if (daily != null) {
            val mins = daily["temperature_2m_min"]?.jsonArray.orEmpty()
            val maxs = daily["temperature_2m_max"]?.jsonArray.orEmpty()
            val codes = daily["weather_code"]?.jsonArray.orEmpty()
            val rains = daily["precipitation_probability_max"]?.jsonArray.orEmpty()
            for (i in 0 until minOf(3, mins.size, maxs.size, codes.size)) {
                days.add(
                    DayForecast(
                        label = labels.getOrElse(i) { "第${i + 1}天" },
                        minC = mins[i].toString().toDoubleOrNull() ?: 0.0,
                        maxC = maxs[i].toString().toDoubleOrNull() ?: 0.0,
                        condition = codeWords(codes[i].toString().toDoubleOrNull()?.toInt() ?: 0),
                        rainPct = rains.getOrNull(i)?.toString()?.toDoubleOrNull()?.toInt() ?: 0
                    )
                )
            }
        }
        WeatherReport(
            place = place,
            tempC = cur.num("temperature_2m") ?: 0.0,
            humidity = cur.num("relative_humidity_2m")?.toInt() ?: 0,
            condition = codeWords(cur.num("weather_code")?.toInt() ?: 0),
            days = days
        )
    }
}

object FeedsService {
    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    suspend fun news(query: String): List<FeedItem> = withContext(Dispatchers.IO) {
        val xml = runCatching {
            SafeWeb.fetchText("https://news.google.com/rss/search?q=${enc(query)}&hl=zh-CN&gl=CN&ceid=CN:zh-Hans")
        }.getOrNull() ?: return@withContext emptyList()
        val itemRx = Regex("<item>([\\s\\S]*?)</item>")
        val titleRx = Regex("<title>(?:<!\\[CDATA\\[)?([\\s\\S]*?)(?:\\]\\]>)?<\\/title>")
        val linkRx = Regex("<link>([\\s\\S]*?)</link>")
        val srcRx = Regex("<source[^>]*>([\\s\\S]*?)</source>")
        itemRx.findAll(xml).take(8).mapNotNull { m ->
            val block = m.groupValues[1]
            val title = titleRx.find(block)?.groupValues?.get(1)?.trim() ?: return@mapNotNull null
            val link = linkRx.find(block)?.groupValues?.get(1)?.trim() ?: return@mapNotNull null
            val src = srcRx.find(block)?.groupValues?.get(1)?.trim() ?: "News"
            FeedItem(title, src, link)
        }.toList()
    }

    suspend fun githubRepos(query: String): List<FeedItem> = withContext(Dispatchers.IO) {
        val raw = runCatching {
            SafeWeb.fetchText("https://api.github.com/search/repositories?q=${enc(query)}&sort=stars&per_page=8")
        }.getOrNull() ?: return@withContext emptyList()
        val items = ItachiJson.parseObject(raw)?.get("items")?.jsonArray ?: return@withContext emptyList()
        items.mapNotNull { el ->
            val o = el.jsonObject
            val name = o.str("full_name") ?: return@mapNotNull null
            val url = o.str("html_url") ?: return@mapNotNull null
            val stars = o.num("stargazers_count")?.toInt() ?: 0
            val desc = o.str("description").orEmpty().take(100)
            FeedItem(name, "★$stars", url, desc)
        }
    }
}
