package com.itachi.android.core.mind

sealed interface ScenePart {
    data class Headline(val title: String, val sub: String? = null) : ScenePart
    data class Facts(val items: List<FactItem>) : ScenePart
    data class Agenda(val items: List<AgendaItem>, val title: String? = null) : ScenePart
    data class Comparison(val columns: List<String>, val rows: List<List<String>>) : ScenePart
    data class Notice(val text: String, val tone: String = "normal") : ScenePart
    data class Ask(val approvalId: String, val question: String, val detail: String) : ScenePart
    data class Guide(val title: String, val summary: String?, val tabs: List<GuideTab>, val sourceUrl: String?) : ScenePart
}

data class FactItem(val label: String, val value: String)
data class AgendaItem(val title: String, val meta: String? = null, val detail: String? = null, val tone: String = "normal")
data class GuideTab(val name: String, val cards: List<GuideCard>)
data class GuideCard(val heading: String, val body: String)

data class Scene(
    val kind: String,
    val parts: List<ScenePart>,
    val source: String? = null,
    val seconds: Int = 12
) {
    /**
     * Port of Scene.Checked: strips control chars and clamps lengths/item counts before rendering.
     */
    fun checked(): Scene {
        fun clean(s: String, max: Int): String =
            s.replace(Regex("[\\u0000-\\u0008\\u000B\\u000C\\u000E-\\u001F]"), "")
                .trim().take(max)

        val safeParts = parts.take(8).map { p ->
            when (p) {
                is ScenePart.Headline -> ScenePart.Headline(clean(p.title, 120), p.sub?.let { clean(it, 200) })
                is ScenePart.Facts -> ScenePart.Facts(p.items.take(12).map { FactItem(clean(it.label, 48), clean(it.value, 180)) })
                is ScenePart.Agenda -> ScenePart.Agenda(
                    p.items.take(10).map { AgendaItem(clean(it.title, 120), it.meta?.let { m -> clean(m, 48) }, it.detail?.let { d -> clean(d, 180) }, if (it.tone in setOf("normal", "warn", "good", "quiet")) it.tone else "normal") },
                    p.title?.let { clean(it, 60) }
                )
                is ScenePart.Comparison -> ScenePart.Comparison(
                    p.columns.take(5).map { clean(it, 36) },
                    p.rows.take(12).map { row -> row.take(5).map { clean(it, 80) } }
                )
                is ScenePart.Notice -> ScenePart.Notice(clean(p.text, 600), if (p.tone in setOf("normal", "warn", "good", "quiet")) p.tone else "normal")
                is ScenePart.Ask -> ScenePart.Ask(clean(p.approvalId, 64), clean(p.question, 160), clean(p.detail, 240))
                is ScenePart.Guide -> ScenePart.Guide(
                    clean(p.title, 100),
                    p.summary?.let { clean(it, 260) },
                    p.tabs.take(6).map { tab ->
                        GuideTab(clean(tab.name, 40), tab.cards.take(6).map { GuideCard(clean(it.heading, 80), clean(it.body, 400)) })
                    },
                    p.sourceUrl?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
                )
            }
        }
        return Scene(kind, safeParts, source?.let { clean(it, 120) }, seconds.coerceIn(3, 120))
    }
}
