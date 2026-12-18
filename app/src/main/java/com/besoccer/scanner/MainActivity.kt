package com.besoccer.scanner

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicInteger

private const val BASE_URL = "https://www.besoccer.com"
private val MSK_ZONE: ZoneId = ZoneId.of("Europe/Moscow")

data class FilterSettings(
    val minXg: Double = 1.0,
    val maxSingle: Double = 6.9,
    val maxSum: Double = 14.0,
    val trashFilter: Boolean = true
)

data class MatchMeta(
    val url: String,
    val country: String,
    val league: String,
    val kickoff: String,
    val status: String,
    val minute: String,
    val minuteInt: Int?,
    val scoreTuple: Pair<Int, Int>?,
    val scoreCard: String,
    val titleHint: String
)

data class ScanResult(
    val date: String,
    val kickoff: String,
    val statusKey: String,
    val statusLabel: String,
    val minuteInt: Int,
    val country: String,
    val league: String,
    val teams: String,
    val score: String,
    val xgHome: Double,
    val xgAway: Double,
    val p00: Double,
    val p10: Double,
    val p01: Double,
    val pSum: Double,
    val url: String
)

private val TRASH_REGEX = listOf(
    "\\bU(?:1[5-9]|2[0-3])\\b",
    "\\b(?:WOMEN|WOMEN'?S|FEMALE|LADIES|FEMENINO|FEMININO|FEMININE|FRAUEN|FEMMINILE)\\b",
    "\\(W\\)|(?<=\\s)W$|\\bW(?=\\s+vs\\b)",
    "\\b(?:RESERVES?|YOUTH|ACADEMY|JUNIORS?|COLTS|PRIMAVERA|JUVENIL|PROMESAS)\\b",
    "\\bB[\\s-]?TEAM\\b",
    "\\b(?:FRIENDL(?:Y|IES)|AMATEUR)\\b",
    "\\bII\\b|\\bIII\\b",
    "\\b(?:OBERLIGA|LANDESLIGA|KREISLIGA|BEZIRKSLIGA|VERBANDSLIGA|REGIONALLIGA)\\b",
    "\\bLIGA\\s*[34]\\b",
    "\\b[34]\\.\\s*LIGA\\b"
).map { Regex(it, RegexOption.IGNORE_CASE) }

private val RE_LIVE = Regex(
    "\\b(?:\\d{1,3}(?:\\+\\d+)?['’]|HT|INT|DESC\\.?|HALF\\s*TIME|LIVE|ET|1T|2T|MT)\\b",
    RegexOption.IGNORE_CASE
)

private val RE_MINUTE = Regex("\\b(\\d{1,3})(?:\\+\\d+)?\\s*['’]")
private val RE_HT = Regex("\\b(?:HT|INT|DESC\\.?|HALF\\s*TIME|MT)\\b", RegexOption.IGNORE_CASE)

private val RE_FINISHED = Regex(
    "\\b(?:FT|FIN|FINAL|AET|PEN\\.?|AP|END|ENDED|POSTP\\.?|PPD|CANC\\.?|SUSP\\.?|ABD\\.?|DELAYED)\\b",
    RegexOption.IGNORE_CASE
)

private val RE_TIME = Regex("\\b([01]?\\d|2[0-3]):([0-5]\\d)\\b")

private val COUNTRY_CODES = mapOf(
    "es" to "Испания", "en" to "Англия", "gb-eng" to "Англия",
    "de" to "Германия", "it" to "Италия", "fr" to "Франция",
    "pt" to "Португалия", "nl" to "Нидерланды", "be" to "Бельгия",
    "tr" to "Турция", "ru" to "Россия", "ua" to "Украина",
    "pl" to "Польша", "cz" to "Чехия", "at" to "Австрия",
    "ch" to "Швейцария", "gr" to "Греция", "dk" to "Дания",
    "se" to "Швеция", "no" to "Норвегия", "fi" to "Финляндия",
    "ro" to "Румыния", "bg" to "Болгария", "hr" to "Хорватия",
    "rs" to "Сербия", "hu" to "Венгрия", "sk" to "Словакия",
    "si" to "Словения", "ie" to "Ирландия", "il" to "Израиль",
    "br" to "Бразилия", "ar" to "Аргентина", "co" to "Колумбия",
    "cl" to "Чили", "mx" to "Мексика", "us" to "США",
    "jp" to "Япония", "kr" to "Южная Корея", "au" to "Австралия"
)

private fun cleanTitle(title: String?): String {
    var s = title.orEmpty()
    s = s.replace(Regex("\\s*predictions?\\s*$", RegexOption.IGNORE_CASE), "")
    s = s.replace(Regex("\\s*прогноз\\s*$", RegexOption.IGNORE_CASE), "")
    return s.replace(Regex("\\s+"), " ").trim()
}

private fun normalizeMatchUrl(href: String?): String {
    if (href.isNullOrBlank()) return ""
    var url = href.substringBefore("#").substringBefore("?").trimEnd('/')
    if (url.startsWith("/")) url = BASE_URL + url
    url = url.replace(
        Regex("/(analysis|summary|lineups|events|stats|odds|preview)$"),
        ""
    )
    return url
}

private fun isTrash(
    title: String,
    league: String,
    country: String,
    url: String,
    enabled: Boolean
): Boolean {
    if (!enabled) return false
    val target = " $title | $league | $country | ${url.replace("-", " ").replace("/", " ")} "
    return TRASH_REGEX.any { it.containsMatchIn(target) }
}

private fun parsePercentage(value: String?): Double? {
    if (value.isNullOrBlank()) return null
    val cleaned = value.replace("<", "").replace(">", "").replace(",", ".").trim()
    return Regex("\\d+(?:\\.\\d+)?").find(cleaned)?.value?.toDoubleOrNull()
}

private fun validScore(home: Int, away: Int): Boolean {
    return home in 0..12 && away in 0..12 && home + away <= 18
}

private fun parseScore(text: String?): Pair<Int, Int>? {
    if (text.isNullOrBlank()) return null
    val m = Regex("\\b(\\d{1,2})\\s*[-:]\\s*(\\d{1,2})\\b").find(text) ?: return null
    val home = m.groupValues[1].toInt()
    val away = m.groupValues[2].toInt()
    return if (validScore(home, away)) home to away else null
}

private fun parseMinute(text: String?, allowBare: Boolean = false): Int? {
    val s = text.orEmpty().trim()
    if (s.isEmpty()) return null

    RE_MINUTE.find(s)?.let {
        val value = it.groupValues[1].toInt()
        return if (value in 0..130) value else null
    }

    if (RE_HT.containsMatchIn(s)) return 45

    if (allowBare) {
        val m = Regex("^(\\d{1,3})(?:\\s*min\\.?)?$", RegexOption.IGNORE_CASE).find(s)
        if (m != null) {
            val value = m.groupValues[1].toInt()
            return if (value in 0..130) value else null
        }
    }

    return null
}

private fun minuteInRange(minute: Int, minMinute: Int?, maxMinute: Int?): Boolean {
    if (minMinute != null && minute < minMinute) return false
    if (maxMinute != null && minute > maxMinute) return false
    return true
}

private fun parseMskTime(raw: String?, iso: String?): String {
    if (!iso.isNullOrBlank()) {
        val s = iso.trim()
        if (s.all { it.isDigit() }) {
            try {
                var ts = s.toLong()
                if (ts > 1_000_000_000_000L) ts /= 1000
                return Instant.ofEpochSecond(ts)
                    .atZone(MSK_ZONE)
                    .format(DateTimeFormatter.ofPattern("HH:mm"))
            } catch (_: Exception) {
            }
        }
        try {
            return OffsetDateTime.parse(s.replace("Z", "+00:00"))
                .atZoneSameInstant(MSK_ZONE)
                .format(DateTimeFormatter.ofPattern("HH:mm"))
        } catch (_: Exception) {
        }
        try {
            return LocalDateTime.parse(s)
                .format(DateTimeFormatter.ofPattern("HH:mm"))
        } catch (_: Exception) {
        }
    }

    val m = RE_TIME.find(raw.orEmpty()) ?: return ""
    return m.groupValues[1].padStart(2, '0') + ":" + m.groupValues[2]
}

private fun normalizeCountry(raw: String?, flagSrc: String?): String {
    var country = raw.orEmpty().replace(Regex("\\s+"), " ").trim()
    country = country.replace(
        Regex("^(flag\\s+of\\s+|flag\\s+)", RegexOption.IGNORE_CASE),
        ""
    ).trim()

    if (country.isNotEmpty() &&
        country.lowercase() !in setOf("flag", "icon", "logo", "country")
    ) {
        return country
    }

    if (!flagSrc.isNullOrBlank()) {
        val m = Regex("/([a-z]{2}(?:-[a-z]{2,3})?)\\.(?:png|svg|jpg|webp)")
            .find(flagSrc.lowercase())
        if (m != null) {
            val code = m.groupValues[1]
            return COUNTRY_CODES[code] ?: code.uppercase()
        }
    }
    return ""
}

private fun classifyStatus(
    statusText: String,
    cardText: String,
    hasTime: Boolean
): Pair<String, String> {
    if (RE_LIVE.containsMatchIn(statusText)) {
        return "live" to statusText.ifBlank { "LIVE" }
    }
    if (RE_FINISHED.containsMatchIn(statusText)) {
        return "finished" to statusText.ifBlank { "FT" }
    }
    RE_LIVE.find(cardText)?.let {
        return "live" to it.value
    }
    if (RE_FINISHED.containsMatchIn(cardText)) {
        return "finished" to "FT"
    }
    if (hasTime) return "upcoming" to ""
    if (Regex("\\b\\d{1,2}\\s*[-:]\\s*\\d{1,2}\\b").containsMatchIn("$statusText $cardText")) {
        return "finished" to "FT"
    }
    return "unknown" to ""
}

private fun fetchDoc(url: String): Document? {
    repeat(3) { attempt ->
        try {
            return Jsoup.connect(url)
                .userAgent(
                    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) " +
                        "AppleWebKit/537.36 (KHTML, like Gecko) " +
                        "Chrome/124.0.0.0 Safari/537.36"
                )
                .header("Accept-Language", "ru-RU,ru;q=0.9")
                .cookie("bs_tz", "Europe%2FMoscow")
                .cookie("legal_age", "1")
                .cookie("euconsent-v2", "accepted")
                .timeout(30_000)
                .followRedirects(true)
                .get()
        } catch (_: Exception) {
            try {
                Thread.sleep(1500L + attempt * 1500L)
            } catch (_: Exception) {
            }
        }
    }
    return null
}

private fun extractMatches(doc: Document): List<MatchMeta> {
    val byUrl = linkedMapOf<String, MatchMeta>()

    for (a in doc.select("a[href*=\"/match/\"]")) {
        val url = normalizeMatchUrl(a.attr("href"))
        if (url.isEmpty() || "/match/" !in url || byUrl.containsKey(url)) continue

        val panel = a.parents().firstOrNull { element ->
            element.hasClass("panel") ||
                element.className().contains("competition", true) ||
                element.className().contains("league-block", true)
        }

        var league = ""
        var country = ""
        var flagSrc = ""

        if (panel != null) {
            val head = panel.selectFirst(".panel-head, .panel-title, .title-box, header") ?: panel
            league = head.selectFirst(".title-link, .panel-title span, .panel-title, h2, h3")
                ?.text().orEmpty()
            val flagImg = head.selectFirst("img")
            if (flagImg != null) {
                country = flagImg.attr("alt").ifBlank { flagImg.attr("title") }
                flagSrc = flagImg.attr("src")
            }
        }

        val statusEl = a.selectFirst(
            ".match-status-label, .status, .minute, .date-transform, .hour, .tag, [class*=status]"
        )
        val statusText = statusEl?.text().orEmpty()

        val timeEl = a.selectFirst(".date-transform, time, .hour, [datetime], [data-date], [starttime]")

        val iso = listOf(
            timeEl?.attr("datetime"),
            timeEl?.attr("data-date"),
            timeEl?.attr("starttime"),
            a.attr("starttime"),
            a.attr("data-date")
        ).firstOrNull { !it.isNullOrBlank() }.orEmpty()

        val cardText = a.text().replace(Regex("\\s+"), " ").trim()
        val rawTimeText = timeEl?.text().orEmpty().ifBlank { cardText }
        val kickoff = parseMskTime(rawTimeText, iso)

        val scoreText = a.selectFirst(".marker, .score, .result")
            ?.text().orEmpty()
            .replace(Regex("\\s+"), " ").trim()

        val (status, minute) = classifyStatus(statusText, cardText, kickoff.isNotBlank())

        country = normalizeCountry(country, flagSrc)
        league = league.replace(Regex("\\s+"), " ").trim()

        if (country.isBlank() && " - " in league) {
            val parts = league.split(" - ", limit = 2)
            if (parts.size == 2 && parts[0].length <= 25) {
                country = parts[0].trim()
                league = parts[1].trim()
            }
        }

        byUrl[url] = MatchMeta(
            url = url,
            country = country,
            league = league,
            kickoff = kickoff,
            status = status,
            minute = minute,
            minuteInt = if (status == "live") parseMinute(minute, true) else null,
            scoreTuple = if (status == "live") parseScore(scoreText) else null,
            scoreCard = scoreText,
            titleHint = cleanTitle(a.attr("title"))
        )
    }
    return byUrl.values.toList()
}

private data class PageMeta(
    val country: String,
    val league: String,
    val kickoff: String,
    val statusText: String,
    val headerText: String
)

private fun extractPageMeta(doc: Document): PageMeta {
    val header = doc.selectFirst(".match-header, .header-match, .head-match, .scoreboard, header") ?: doc.body()

    var league = header?.selectFirst(
        ".competition, .comp-name, a[href*=\"/competition/\"], a[href*=\"/category/\"]"
    )?.text().orEmpty()

    var country = ""
    var flagSrc = ""

    val flagImg = header?.selectFirst("img")
    if (flagImg != null) {
        country = flagImg.attr("alt").ifBlank { flagImg.attr("title") }
        flagSrc = flagImg.attr("src")
    }

    if (country.isBlank() || league.isBlank()) {
        val crumbs = doc.select(".breadcrumb a, nav.breadcrumb a")
            .map { it.text().trim() }
            .filter {
                it.isNotEmpty() &&
                    !it.equals("home", true) &&
                    !it.equals("football", true) &&
                    !it.equals("soccer", true)
            }
        if (crumbs.size >= 2) {
            if (country.isBlank()) country = crumbs[0]
            if (league.isBlank()) league = crumbs[1]
        } else if (crumbs.size == 1 && league.isBlank()) {
            league = crumbs[0]
        }
    }

    val timeEl = header?.selectFirst(".date-transform, time, .date, [datetime], [data-date], [starttime]")
    val iso = listOf(
        timeEl?.attr("datetime"),
        timeEl?.attr("data-date"),
        timeEl?.attr("starttime")
    ).firstOrNull { !it.isNullOrBlank() }.orEmpty()

    val headerText = header?.text().orEmpty()
        .replace(Regex("\\s+"), " ")
        .take(500)

    val statusText = header?.selectFirst(
        ".match-status-label, .status, .minute, .marker-status, [class*=status]"
    )?.text().orEmpty()

    return PageMeta(
        country = normalizeCountry(country, flagSrc),
        league = league.replace(Regex("\\s+"), " ").trim(),
        kickoff = parseMskTime(timeEl?.text().orEmpty().ifBlank { headerText }, iso),
        statusText = statusText,
        headerText = headerText
    )
}

private fun extractTitle(doc: Document, url: String, hint: String): String {
    val teams = doc.select(".team .name, .team-name, .name-team")
        .map { it.text().trim() }
        .filter { it.isNotEmpty() }
        .distinct()

    if (teams.size >= 2) {
        return cleanTitle("${teams[0]} vs ${teams[1]}")
    }

    val h1 = doc.selectFirst("h1")?.text().orEmpty()
    if (h1.isNotBlank()) {
        val first = h1.split(Regex("\\s*[\\|–—]\\s*")).firstOrNull().orEmpty()
        val cleaned = cleanTitle(first)
        if (cleaned.isNotBlank()) return cleaned
    }

    if (hint.isNotBlank()) return cleanTitle(hint)

    val m = Regex("/match/([^/]+)/([^/]+)").find(url)
    return if (m != null) {
        val home = m.groupValues[1].replace("-", " ")
            .replaceFirstChar { it.uppercase() }
        val away = m.groupValues[2].replace("-", " ")
            .replaceFirstChar { it.uppercase() }
        "$home vs $away"
    } else {
        ""
    }
}

private fun analyzeMatch(
    meta: MatchMeta,
    date: String,
    mode: String,
    settings: FilterSettings,
    minMinute: Int?,
    maxMinute: Int?,
    only00: Boolean
): ScanResult? {
    val analysisUrl = meta.url + "/analysis"
    val doc = fetchDoc(analysisUrl) ?: return null
    val text = doc.body()?.text().orEmpty().ifBlank { doc.text() }
    val title = extractTitle(doc, meta.url, meta.titleHint)

    val pageMeta = extractPageMeta(doc)
    val country = meta.country.ifBlank { pageMeta.country }.ifBlank { "—" }
    val league = meta.league.ifBlank { pageMeta.league }.ifBlank { "—" }
    val kickoff = meta.kickoff.ifBlank { pageMeta.kickoff }.ifBlank { "—" }

    var status = meta.status
    var minute = meta.minute

    if (pageMeta.statusText.isNotBlank()) {
        when {
            RE_LIVE.containsMatchIn(pageMeta.statusText) -> {
                status = "live"
                minute = pageMeta.statusText
            }
            RE_FINISHED.containsMatchIn(pageMeta.statusText) -> return null
        }
    }

    if (status == "unknown") {
        when {
            RE_FINISHED.containsMatchIn(pageMeta.headerText) -> return null
            RE_LIVE.containsMatchIn(pageMeta.headerText) -> {
                status = "live"
                minute = RE_LIVE.find(pageMeta.headerText)?.value.orEmpty()
            }
            kickoff != "—" -> status = "upcoming"
        }
    }

    if (mode == "upcoming" && status != "upcoming") return null
    if (mode == "live" && status != "live") return null
    if (status == "finished") return null

    if (isTrash(title, league, country, meta.url, settings.trashFilter)) {
        return null
    }

    var minuteInt: Int? = null
    var scoreTuple = meta.scoreTuple
    var scoreText = meta.scoreCard.ifBlank { "—" }

    if (status == "live") {
        minuteInt = listOf(
            parseMinute(pageMeta.statusText, true),
            parseMinute(pageMeta.headerText, false),
            meta.minuteInt
        ).firstOrNull { it != null }

        if (minMinute != null || maxMinute != null) {
            val mi = minuteInt
            if (mi == null || !minuteInRange(mi, minMinute, maxMinute)) {
                return null
            }
        }

        val pageScoreText = doc.selectFirst(
            ".match-header .marker, .header-match .marker, .scoreboard .marker, .marker, .score, .result"
        )?.text()

        parseScore(pageScoreText)?.let { scoreTuple = it }

        if (scoreTuple != null) {
            scoreText = "${scoreTuple!!.first}:${scoreTuple!!.second}"
        }

        if (only00 && scoreTuple != (0 to 0)) return null
    }

    var xgValues = Regex(
        "(\\d+(?:\\.\\d+)?)\\s*(?:Expected goals|Goles esperados|xG)",
        RegexOption.IGNORE_CASE
    ).findAll(text).mapNotNull { it.groupValues[1].toDoubleOrNull() }.toList()

    if (xgValues.size < 2) {
        xgValues = Regex(
            "(?:Expected goals|Goles esperados|xG)\\s*(\\d+(?:\\.\\d+)?)",
            RegexOption.IGNORE_CASE
        ).findAll(text).mapNotNull { it.groupValues[1].toDoubleOrNull() }.toList()
    }

    if (xgValues.size < 2) return null

    val xgHome = xgValues[0]
    val xgAway = xgValues[1]

    if (xgHome <= settings.minXg || xgAway <= settings.minXg) return null

    fun probability(scorePattern: String): Double? {
        val m = Regex(
            "\\b${scorePattern}\\b[^\\d%<]{0,25}([<]?\\s*\\d+(?:\\.\\d+)?)\\s*%",
            RegexOption.IGNORE_CASE
        ).find(text) ?: return null
        return parsePercentage(m.groupValues[1])
    }

    val p00 = probability("0\\s*[-:]\\s*0") ?: return null
    val p10 = probability("1\\s*[-:]\\s*0") ?: return null
    val p01 = probability("0\\s*[-:]\\s*1") ?: return null

    if (p00 > settings.maxSingle || p10 > settings.maxSingle || p01 > settings.maxSingle) {
        return null
    }

    val pSum = Math.round((p00 + p10 + p01) * 100.0) / 100.0
    if (pSum > settings.maxSum) return null

    val statusLabel = if (status == "live") {
        if (minuteInt != null) "🔴 LIVE (${minuteInt}')" else "🔴 LIVE"
    } else {
        "🕒 Запланирован"
    }

    return ScanResult(
        date = date,
        kickoff = kickoff,
        statusKey = status,
        statusLabel = statusLabel,
        minuteInt = minuteInt ?: 999,
        country = country,
        league = league,
        teams = title,
        score = scoreText,
        xgHome = xgHome,
        xgAway = xgAway,
        p00 = p00,
        p10 = p10,
        p01 = p01,
        pSum = pSum,
        url = analysisUrl
    )
}

object Scanner {
    suspend fun scan(
        date: String,
        mode: String,
        settings: FilterSettings,
        minMinute: Int?,
        maxMinute: Int?,
        only00: Boolean,
        onProgress: (Int, Int, String) -> Unit,
        onFound: (ScanResult) -> Unit
    ): List<ScanResult> = withContext(Dispatchers.IO) {
        onProgress(0, 0, "Загружаю расписание BeSoccer...")

        val doc = fetchDoc("$BASE_URL/livescore/$date")
            ?: return@withContext emptyList()

        val all = extractMatches(doc)
        val queue = mutableListOf<MatchMeta>()

        for (meta in all) {
            if (meta.status == "finished") continue
            if (mode == "upcoming" && meta.status == "live") continue
            if (mode == "live" && meta.status == "upcoming") continue

            if (meta.status == "live") {
                if (only00 && meta.scoreTuple != null && meta.scoreTuple != (0 to 0)) {
                    continue
                }
                val mi = meta.minuteInt
                if (mi != null && !minuteInRange(mi, minMinute, maxMinute)) {
                    continue
                }
            }

            if (isTrash(meta.titleHint, meta.league, meta.country, meta.url, settings.trashFilter)) {
                continue
            }

            queue.add(meta)
        }

        onProgress(0, queue.size, "Всего матчей: ${all.size}. К проверке: ${queue.size}")

        if (queue.isEmpty()) return@withContext emptyList()

        val semaphore = Semaphore(3)
        val checked = AtomicInteger(0)
        val foundCount = AtomicInteger(0)
        val callbackMutex = Mutex()

        val deferred = queue.map { meta ->
            async {
                semaphore.withPermit {
                    val result = try {
                        analyzeMatch(meta, date, mode, settings, minMinute, maxMinute, only00)
                    } catch (_: CancellationException) {
                        throw CancellationException()
                    } catch (_: Exception) {
                        null
                    }

                    val currentChecked = checked.incrementAndGet()
                    if (result != null) foundCount.incrementAndGet()

                    callbackMutex.withLock {
                        onProgress(
                            currentChecked,
                            queue.size,
                            "Проверено $currentChecked из ${queue.size}. Найдено: ${foundCount.get()}"
                        )
                        if (result != null) onFound(result)
                    }

                    result
                }
            }
        }

        val found = deferred.awaitAll().filterNotNull()

        return@withContext if (mode == "live") {
            found.sortedWith(compareBy<ScanResult> { it.minuteInt }.thenBy { it.kickoff })
        } else {
            found.sortedWith(
                compareBy<ScanResult> { if (it.statusKey == "live") 0 else 1 }.thenBy { it.kickoff }
            )
        }
    }
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    ScannerScreen()
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ScannerScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var dateMode by remember { mutableIntStateOf(0) }
    var modeIndex by remember { mutableIntStateOf(0) }

    var minXgText by remember { mutableStateOf("1.0") }
    var maxSingleText by remember { mutableStateOf("6.9") }
    var maxSumText by remember { mutableStateOf("14.0") }
    var maxMinuteText by remember { mutableStateOf("30") }
    var trashEnabled by remember { mutableStateOf(true) }

    var scanning by remember { mutableStateOf(false) }
    var scanJob by remember { mutableStateOf<Job?>(null) }
    var progressText by remember { mutableStateOf("Готово к сканированию") }
    var checked by remember { mutableIntStateOf(0) }
    var total by remember { mutableIntStateOf(0) }
    var results by remember { mutableStateOf<List<ScanResult>>(emptyList()) }

    val targetDate = LocalDate.now(MSK_ZONE).plusDays(if (dateMode == 1) 1L else 0L)
    val targetDateText = targetDate.toString()

    fun startScan() {
        if (scanning) return

        val settings = FilterSettings(
            minXg = minXgText.toDoubleOrNull() ?: 1.0,
            maxSingle = maxSingleText.toDoubleOrNull() ?: 6.9,
            maxSum = maxSumText.toDoubleOrNull() ?: 14.0,
            trashFilter = trashEnabled
        )

        val effectiveMode = when (modeIndex) {
            1 -> "upcoming"
            2 -> "live"
            else -> "all"
        }

        val only00 = modeIndex == 2
        val minMinute = if (modeIndex == 2) 21 else null
        val maxMinute = if (modeIndex == 2) maxMinuteText.toIntOrNull() else null

        results = emptyList()
        checked = 0
        total = 0
        progressText = "Запуск сканирования..."
        scanning = true

        scanJob = scope.launch {
            try {
                val found = Scanner.scan(
                    date = targetDateText,
                    mode = effectiveMode,
                    settings = settings,
                    minMinute = minMinute,
                    maxMinute = maxMinute,
                    only00 = only00,
                    onProgress = { current, allCount, message ->
                        checked = current
                        total = allCount
                        progressText = message
                    },
                    onFound = { result ->
                        results = results + result
                    }
                )
                results = found
                progressText = "Готово. Найдено матчей: ${found.size}"
            } catch (_: CancellationException) {
                progressText = "Сканирование остановлено"
            } catch (e: Exception) {
                progressText = "Ошибка: ${e.message ?: "неизвестная ошибка"}"
            } finally {
                scanning = false
                scanJob = null
            }
        }
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    text = "⚽ Сканер ТБ 1.5",
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold
                )

                Text(
                    text = "Дата: $targetDateText • BeSoccer",
                    style = MaterialTheme.typography.bodyMedium
                )

                Text(
                    text = "Дата",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = dateMode == 0,
                        onClick = { if (!scanning) dateMode = 0 },
                        label = { Text("Сегодня") }
                    )
                    FilterChip(
                        selected = dateMode == 1,
                        onClick = { if (!scanning) dateMode = 1 },
                        label = { Text("Завтра") }
                    )
                }

                Text(
                    text = "Режим",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = modeIndex == 0,
                        onClick = { if (!scanning) modeIndex = 0 },
                        label = { Text("Все") }
                    )
                    FilterChip(
                        selected = modeIndex == 1,
                        onClick = { if (!scanning) modeIndex = 1 },
                        label = { Text("Предстоящие") }
                    )
                    FilterChip(
                        selected = modeIndex == 2,
                        onClick = { if (!scanning) modeIndex = 2 },
                        label = { Text("LIVE 0:0") }
                    )
                }

                if (modeIndex == 2) {
                    Text(
                        text = "LIVE: счёт 0:0, начиная с 21-й минуты",
                        style = MaterialTheme.typography.bodyMedium
                    )

                    OutlinedTextField(
                        value = maxMinuteText,
                        onValueChange = { maxMinuteText = it.filter { ch -> ch.isDigit() } },
                        label = { Text("Максимальная минута, пусто = без ограничения") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                Text(
                    text = "Фильтры",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = minXgText,
                        onValueChange = { minXgText = it },
                        label = { Text("Мин. xG") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.weight(1f)
                    )

                    OutlinedTextField(
                        value = maxSingleText,
                        onValueChange = { maxSingleText = it },
                        label = { Text("Макс. один %") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.weight(1f)
                    )

                    OutlinedTextField(
                        value = maxSumText,
                        onValueChange = { maxSumText = it },
                        label = { Text("Макс. сумма %") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.weight(1f)
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("Отсекать мусорные лиги")
                    Switch(
                        checked = trashEnabled,
                        onCheckedChange = { if (!scanning) trashEnabled = it }
                    )
                }

                if (!scanning) {
                    Button(
                        onClick = { startScan() },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            when (modeIndex) {
                                2 -> "🔴 СКАНИРОВАТЬ LIVE 0:0"
                                1 -> "▶ СКАНИРОВАТЬ ПРЕДСТОЯЩИЕ"
                                else -> "▶ СКАНИРОВАТЬ"
                            }
                        )
                    }
                } else {
                    OutlinedButton(
                        onClick = {
                            scanJob?.cancel()
                            scanning = false
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Остановить сканирование")
                    }
                }

                Text(text = progressText)

                if (total > 0) {
                    LinearProgressIndicator(
                        progress = { checked.toFloat() / total.toFloat() },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text("Проверено: $checked / $total • Найдено: ${results.size}")
                }

                HorizontalDivider()

                Text(
                    text = "Результаты: ${results.size}",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold
                )

                if (!scanning && results.isEmpty()) {
                    Text("Подходящих матчей пока нет. Запусти сканирование.")
                }
            }
        }

        items(results, key = { it.url }) { match ->
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = if (match.statusKey == "live") {
                        MaterialTheme.colorScheme.secondaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceVariant
                    }
                )
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    Text(
                        text = match.statusLabel +
                            if (match.statusKey == "live") " • Счёт: ${match.score}" else "",
                        fontWeight = FontWeight.Bold
                    )

                    Text(
                        text = "${match.kickoff} МСК • ${match.country} — ${match.league}",
                        style = MaterialTheme.typography.bodyMedium
                    )

                    Text(
                        text = match.teams,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )

                    Text("xG: ${match.xgHome} / ${match.xgAway}")
                    Text("0:0 ${match.p00}% • 1:0 ${match.p10}% • 0:1 ${match.p01}%")
                    Text(
                        "Сумма: ${match.pSum}%",
                        fontWeight = FontWeight.SemiBold
                    )

                    OutlinedButton(
                        onClick = {
                            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(match.url))
                            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            context.startActivity(intent)
                        }
                    ) {
                        Text("Открыть на BeSoccer")
                    }
                }
            }
        }

        item {
            Text(
                text = "Версия 1.0: ручное сканирование. Excel и фоновый LIVE-мониторинг будут добавлены после проверки парсера.",
                style = MaterialTheme.typography.bodySmall
            )
        }
    }
}
