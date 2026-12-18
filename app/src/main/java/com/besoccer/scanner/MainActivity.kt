package com.besoccer.scanner

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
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
import org.json.JSONTokener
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
private const val DESKTOP_UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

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

data class AnalyzeOutcome(val result: ScanResult?, val reason: String)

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

private val JS_OUTER_HTML =
    "(function(){return (document.documentElement&&document.documentElement.outerHTML)||''})()"
private val JS_COUNT_MATCHES =
    "(function(){return document.querySelectorAll('a[href*=\"/match/\"]').length})"
private val JS_CLICK_ALL = """(function(){
var els=document.querySelectorAll('a,button');
for(var i=0;i<els.length;i++){
var t=(els[i].innerText||'').trim().toLowerCase();
var w=t.split(/\s+/)[0];
if(w==='all'||w==='все'||w==='todos'){els[i].click();return 'clicked:'+t;}
}
return 'notfound';
})()"""
private val JS_SCROLL = """(function(){
window.scrollBy(0,2200);
var els=document.querySelectorAll('button,a,.load-more,.btn-more');
for(var i=0;i<els.length;i++){
var t=(els[i].innerText||'').trim().toLowerCase();
if(t.indexOf('show more')>=0||t.indexOf('load more')>=0||t.indexOf('ver mas')>=0||t.indexOf('еще')>=0||t.indexOf('ещё')>=0){try{els[i].click();}catch(e){}}
}
return true;
})()"""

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
    url = url.replace(Regex("/(analysis|summary|lineups|events|stats|odds|preview)$"), "")
    return url
}

private fun isTrash(title: String, league: String, country: String, url: String, enabled: Boolean): Boolean {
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
                return Instant.ofEpochSecond(ts).atZone(MSK_ZONE)
                    .format(DateTimeFormatter.ofPattern("HH:mm"))
            } catch (_: Exception) { }
        }
        try {
            return OffsetDateTime.parse(s.replace("Z", "+00:00"))
                .atZoneSameInstant(MSK_ZONE)
                .format(DateTimeFormatter.ofPattern("HH:mm"))
        } catch (_: Exception) { }
        try {
            return LocalDateTime.parse(s).format(DateTimeFormatter.ofPattern("HH:mm"))
        } catch (_: Exception) { }
    }
    val m = RE_TIME.find(raw.orEmpty()) ?: return ""
    return m.groupValues[1].padStart(2, '0') + ":" + m.groupValues[2]
}

private fun normalizeCountry(raw: String?, flagSrc: String?): String {
    var country = raw.orEmpty().replace(Regex("\\s+"), " ").trim()
    country = country.replace(Regex("^(flag\\s+of\\s+|flag\\s+)", RegexOption.IGNORE_CASE), "").trim()
    if (country.isNotEmpty() && country.lowercase() !in setOf("flag", "icon", "logo", "country")) {
        return country
    }
    if (!flagSrc.isNullOrBlank()) {
        val m = Regex("/([a-z]{2}(?:-[a-z]{2,3})?)\\.(?:png|svg|jpg|webp)").find(flagSrc.lowercase())
        if (m != null) {
            val code = m.groupValues[1]
            return COUNTRY_CODES[code] ?: code.uppercase()
        }
    }
    return ""
}

private fun classifyStatus(statusText: String, cardText: String, hasTime: Boolean): Pair<String, String> {
    if (RE_LIVE.containsMatchIn(statusText)) return "live" to statusText.ifBlank { "LIVE" }
    if (RE_FINISHED.containsMatchIn(statusText)) return "finished" to statusText.ifBlank { "FT" }
    RE_LIVE.find(cardText)?.let { return "live" to it.value }
    if (RE_FINISHED.containsMatchIn(cardText)) return "finished" to "FT"
    if (hasTime) return "upcoming" to ""
    if (Regex("\\b\\d{1,2}\\s*[-:]\\s*\\d{1,2}\\b").containsMatchIn("$statusText $cardText")) {
        return "finished" to "FT"
    }
    return "unknown" to ""
}

fun unquoteJsString(raw: String?): String {
    if (raw == null) return ""
    val t = raw.trim()
    if (t == "null") return ""
    if (t.length >= 2 && t.first() == '"' && t.last() == '"') {
        return try { JSONTokener(t).nextValue().toString() } catch (_: Exception) { t }
    }
    return t
}

class WV(val view: WebView) {

    suspend fun evalJs(script: String): String? = withContext(Dispatchers.Main) {
        val done = CompletableDeferred<String?>()
        view.evaluateJavascript(script) { res -> done.complete(res) }
        done.await()
    }

    suspend fun loadHtml(url: String, extraWaitMs: Long): Pair<String?, String> {
        val result = withTimeoutOrNull(60_000) {
            withContext(Dispatchers.Main) {
                var errText = ""
                val done = CompletableDeferred<Pair<String?, String>>()

                view.webViewClient = object : WebViewClient() {
                    private var handled = false

                    override fun onPageFinished(v: WebView, u: String) {
                        if (handled) return
                        handled = true
                        v.postDelayed({
                            v.evaluateJavascript(JS_OUTER_HTML) { value ->
                                done.complete(unquoteJsString(value) to errText)
                            }
                        }, extraWaitMs)
                    }

                    override fun onReceivedError(
                        v: WebView,
                        request: WebResourceRequest,
                        error: WebResourceError
                    ) {
                        if (request.isForMainFrame && !handled) {
                            handled = true
                            errText = "сеть: ${error.description ?: "неизвестная ошибка"}"
                            done.complete(null to errText)
                        }
                    }

                    override fun onReceivedHttpError(
                        v: WebView,
                        request: WebResourceRequest,
                        response: WebResourceResponse
                    ) {
                        if (request.isForMainFrame && !handled) {
                            handled = true
                            errText = "HTTP ${response.statusCode}"
                            done.complete(null to errText)
                        }
                    }
                }

                view.loadUrl(url, mapOf("Accept-Language" to "ru-RU,ru;q=0.9"))
                done.await()
            }
        }
        return result ?: (null to "таймаут 60 сек")
    }
}

object WebStore {
    private var appContext: Context? = null
    private val pool = mutableListOf<WebView>()
    private val locks = mutableListOf<Mutex>()
    private val poolMutex = Mutex()
    private var rr = 0
    private const val SIZE = 2

    fun init(context: Context) {
        if (appContext == null) appContext = context.applicationContext
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun ensurePool() = withContext(Dispatchers.Main) {
        if (pool.isEmpty() && appContext != null) {
            repeat(SIZE) {
                val wv = WebView(appContext!!)
                wv.settings.javaScriptEnabled = true
                wv.settings.domStorageEnabled = true
                wv.settings.userAgentString = DESKTOP_UA
                wv.settings.blockNetworkImage = true
                wv.settings.loadsImagesAutomatically = false
                CookieManager.getInstance().setAcceptCookie(true)
                pool.add(wv)
                locks.add(Mutex())
            }
        }
    }

    suspend fun <T> useWebView(block: suspend (WV) -> T): T {
        ensurePool()
        var idx = 0
        poolMutex.withLock {
            idx = rr
            rr = (rr + 1) % SIZE
        }
        return locks[idx].withLock { block(WV(pool[idx])) }
    }
}

private suspend fun fetchViaWebView(url: String, extraWaitMs: Long): Pair<String?, String> {
    val first = WebStore.useWebView { it.loadHtml(url, extraWaitMs) }
    val firstOk = first.first != null && first.first!!.length > 800
    if (firstOk) return first
    delay(900)
    val second = WebStore.useWebView { it.loadHtml(url, extraWaitMs + 800) }
    val secondOk = second.first != null && second.first!!.length > 800
    return when {
        secondOk -> second
        first.first != null -> first
        else -> second
    }
}

data class ScheduleData(
    val html: String?,
    val matchCount: Int,
    val tabInfo: String,
    val error: String
)

object ScheduleLoader {
    suspend fun load(date: String): ScheduleData = WebStore.useWebView { wv ->
        val url = "$BASE_URL/livescore/$date"

        val firstLoad = wv.loadHtml(url, 2500)
        var html: String? = firstLoad.first
        var err: String = firstLoad.second

        if (html == null || html.length < 1000) {
            delay(900)
            val retry = wv.loadHtml(url, 3500)
            html = retry.first
            err = retry.second
        }

        if (html == null || html.length < 1000) {
            return@useWebView ScheduleData(null, 0, "", err.ifBlank { "страница пустая" })
        }

        val tab = wv.evalJs(JS_CLICK_ALL) ?: "notfound"
        delay(1500)

        var iter = 0
        var last = -1
        var stable = 0
        while (iter < 45) {
            iter++
            wv.evalJs(JS_SCROLL)
            delay(400)
            val cnt = wv.evalJs(JS_COUNT_MATCHES)?.trim()?.toIntOrNull()
            if (cnt != null && cnt > 0) {
                if (cnt == last) {
                    stable++
                    if (stable >= 3) break
                } else {
                    last = cnt
                    stable = 0
                }
            }
        }

        val finalHtml = wv.evalJs(JS_OUTER_HTML)
        ScheduleData(finalHtml ?: html, last, tab, "")
    }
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
            league = head.selectFirst(".title-link, .panel-title span, .panel-title, h2, h3")?.text().orEmpty()
            val flagImg = head.selectFirst("img")
            if (flagImg != null) {
                country = flagImg.attr("alt").ifBlank { flagImg.attr("title") }
                flagSrc = flagImg.attr("src")
            }
        }

        val statusEl = a.selectFirst(".match-status-label, .status, .minute, .date-transform, .hour, .tag, [class*=status]")
        val statusText = statusEl?.text().orEmpty()
        val timeEl = a.selectFirst(".date-transform, time, .hour, [datetime], [data-date], [starttime]")
        val iso = listOf(
            timeEl?.attr("datetime"), timeEl?.attr("data-date"), timeEl?.attr("starttime"),
            a.attr("starttime"), a.attr("data-date")
        ).firstOrNull { !it.isNullOrBlank() }.orEmpty()

        val cardText = a.text().replace(Regex("\\s+"), " ").trim()
        val rawTimeText = timeEl?.text().orEmpty().ifBlank { cardText }
        val kickoff = parseMskTime(rawTimeText, iso)
        val scoreText = a.selectFirst(".marker, .score, .result")?.text().orEmpty()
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
            url = url, country = country, league = league, kickoff = kickoff,
            status = status, minute = minute,
            minuteInt = if (status == "live") parseMinute(minute, true) else null,
            scoreTuple = if (status == "live") parseScore(scoreText) else null,
            scoreCard = scoreText, titleHint = cleanTitle(a.attr("title"))
        )
    }
    return byUrl.values.toList()
}

private data class PageMeta(
    val country: String, val league: String, val kickoff: String,
    val statusText: String, val headerText: String
)

private fun extractPageMeta(doc: Document): PageMeta {
    val header = doc.selectFirst(".match-header, .header-match, .head-match, .scoreboard, header") ?: doc.body()
    var league = header?.selectFirst(".competition, .comp-name, a[href*=\"/competition/\"], a[href*=\"/category/\"]")?.text().orEmpty()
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
            .filter { it.isNotEmpty() && !it.equals("home", true) && !it.equals("football", true) && !it.equals("soccer", true) }
        if (crumbs.size >= 2) {
            if (country.isBlank()) country = crumbs[0]
            if (league.isBlank()) league = crumbs[1]
        } else if (crumbs.size == 1 && league.isBlank()) {
            league = crumbs[0]
        }
    }
    val timeEl = header?.selectFirst(".date-transform, time, .date, [datetime], [data-date], [starttime]")
    val iso = listOf(timeEl?.attr("datetime"), timeEl?.attr("data-date"), timeEl?.attr("starttime"))
        .firstOrNull { !it.isNullOrBlank() }.orEmpty()
    val headerText = header?.text().orEmpty().replace(Regex("\\s+"), " ").take(500)
    val statusText = header?.selectFirst(".match-status-label, .status, .minute, .marker-status, [class*=status]")?.text().orEmpty()
    return PageMeta(
        country = normalizeCountry(country, flagSrc),
        league = league.replace(Regex("\\s+"), " ").trim(),
        kickoff = parseMskTime(timeEl?.text().orEmpty().ifBlank { headerText }, iso),
        statusText = statusText, headerText = headerText
    )
}

private fun extractTitle(doc: Document, url: String, hint: String): String {
    val teams = doc.select(".team .name, .team-name, .name-team")
        .map { it.text().trim() }.filter { it.isNotEmpty() }.distinct()
    if (teams.size >= 2) return cleanTitle("${teams[0]} vs ${teams[1]}")
    val h1 = doc.selectFirst("h1")?.text().orEmpty()
    if (h1.isNotBlank()) {
        val first = h1.split(Regex("\\s*[\\|–—]\\s*")).firstOrNull().orEmpty()
        val cleaned = cleanTitle(first)
        if (cleaned.isNotBlank()) return cleaned
    }
    if (hint.isNotBlank()) return cleanTitle(hint)
    val m = Regex("/match/([^/]+)/([^/]+)").find(url)
    return if (m != null) {
        val home = m.groupValues[1].replace("-", " ").replaceFirstChar { it.uppercase() }
        val away = m.groupValues[2].replace("-", " ").replaceFirstChar { it.uppercase() }
        "$home vs $away"
    } else ""
}

private suspend fun analyzeMatch(
    meta: MatchMeta, date: String, mode: String, settings: FilterSettings,
    minMinute: Int?, maxMinute: Int?, only00: Boolean
): AnalyzeOutcome {
    val analysisUrl = meta.url + "/analysis"
    val (htmlStr, fetchErr) = fetchViaWebView(analysisUrl, 2200)
    if (htmlStr == null) {
        return AnalyzeOutcome(null, "fetch_error")
    }
    val doc = Jsoup.parse(htmlStr, analysisUrl)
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
            RE_LIVE.containsMatchIn(pageMeta.statusText) -> { status = "live"; minute = pageMeta.statusText }
            RE_FINISHED.containsMatchIn(pageMeta.statusText) -> return AnalyzeOutcome(null, "finished")
        }
    }
    if (status == "unknown") {
        when {
            RE_FINISHED.containsMatchIn(pageMeta.headerText) -> return AnalyzeOutcome(null, "finished")
            RE_LIVE.containsMatchIn(pageMeta.headerText) -> {
                status = "live"
                minute = RE_LIVE.find(pageMeta.headerText)?.value.orEmpty()
            }
            kickoff != "—" -> status = "upcoming"
        }
    }
    if (mode == "upcoming" && status != "upcoming") return AnalyzeOutcome(null, "status_skip")
    if (mode == "live" && status != "live") return AnalyzeOutcome(null, "status_skip")
    if (status == "finished") return AnalyzeOutcome(null, "finished")
    if (isTrash(title, league, country, meta.url, settings.trashFilter)) return AnalyzeOutcome(null, "trash")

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
            if (mi == null || !minuteInRange(mi, minMinute, maxMinute)) return AnalyzeOutcome(null, "minute_skip")
        }
        val pageScoreText = doc.selectFirst(".match-header .marker, .header-match .marker, .scoreboard .marker, .marker, .score, .result")?.text()
        parseScore(pageScoreText)?.let { scoreTuple = it }
        if (scoreTuple != null) scoreText = "${scoreTuple!!.first}:${scoreTuple!!.second}"
        if (only00 && scoreTuple != (0 to 0)) return AnalyzeOutcome(null, "score_skip")
    }

    var xgValues = Regex("(\\d+(?:\\.\\d+)?)\\s*(?:Expected goals|Goles esperados|xG)", RegexOption.IGNORE_CASE)
        .findAll(text).mapNotNull { it.groupValues[1].toDoubleOrNull() }.toList()
    if (xgValues.size < 2) {
        xgValues = Regex("(?:Expected goals|Goles esperados|xG)\\s*(\\d+(?:\\.\\d+)?)", RegexOption.IGNORE_CASE)
            .findAll(text).mapNotNull { it.groupValues[1].toDoubleOrNull() }.toList()
    }
    if (xgValues.size < 2) return AnalyzeOutcome(null, "no_xg")

    val xgHome = xgValues[0]
    val xgAway = xgValues[1]
    if (xgHome <= settings.minXg || xgAway <= settings.minXg) return AnalyzeOutcome(null, "xg_filter")

    fun probability(scorePattern: String): Double? {
        val m = Regex("\\b${scorePattern}\\b[^\\d%<]{0,25}([<]?\\s*\\d+(?:\\.\\d+)?)\\s*%", RegexOption.IGNORE_CASE)
            .find(text) ?: return null
        return parsePercentage(m.groupValues[1])
    }

    val p00 = probability("0\\s*[-:]\\s*0") ?: return AnalyzeOutcome(null, "no_probs")
    val p10 = probability("1\\s*[-:]\\s*0") ?: return AnalyzeOutcome(null, "no_probs")
    val p01 = probability("0\\s*[-:]\\s*1") ?: return AnalyzeOutcome(null, "no_probs")

    if (p00 > settings.maxSingle || p10 > settings.maxSingle || p01 > settings.maxSingle) {
        return AnalyzeOutcome(null, "prob_filter")
    }
    val pSum = Math.round((p00 + p10 + p01) * 100.0) / 100.0
    if (pSum > settings.maxSum) return AnalyzeOutcome(null, "prob_filter")

    val statusLabel = if (status == "live") {
        if (minuteInt != null) "🔴 LIVE (${minuteInt}')" else "🔴 LIVE"
    } else "🕒 Запланирован"

    return AnalyzeOutcome(
        ScanResult(
            date = date, kickoff = kickoff, statusKey = status, statusLabel = statusLabel,
            minuteInt = minuteInt ?: 999, country = country, league = league, teams = title,
            score = scoreText, xgHome = xgHome, xgAway = xgAway, p00 = p00, p10 = p10, p01 = p01,
            pSum = pSum, url = analysisUrl
        ), "ok"
    )
}

private fun formatReasons(reasons: Map<String, Int>): String {
    if (reasons.isEmpty()) return ""
    val labels = mapOf(
        "fetch_error" to "❌ Страница не загрузилась",
        "finished" to "Завершённые",
        "status_skip" to "Не подошёл статус",
        "trash" to "Мусорные лиги",
        "minute_skip" to "Минута LIVE не подошла",
        "score_skip" to "Счёт не 0:0",
        "no_xg" to "⚠️ Нет xG на странице",
        "xg_filter" to "Не прошёл фильтр xG",
        "no_probs" to "⚠️ Нет вероятностей 0:0/1:0/0:1",
        "prob_filter" to "Не прошёл фильтр вероятностей",
        "exception" to "Ошибка обработки",
        "ok" to "✅ Прошёл все фильтры"
    )
    return reasons.entries.sortedByDescending { it.value }
        .joinToString("\n") { "${labels[it.key] ?: it.key}: ${it.value}" }
}

object Scanner {
    suspend fun scan(
        date: String, mode: String, settings: FilterSettings,
        minMinute: Int?, maxMinute: Int?, only00: Boolean,
        onProgress: (Int, Int, String) -> Unit,
        onFound: (ScanResult) -> Unit,
        onDiagnostics: (String) -> Unit = {}
    ): List<ScanResult> = withContext(Dispatchers.IO) {
        onProgress(0, 0, "Загружаю расписание через встроенный браузер...")

        val schedule = ScheduleLoader.load(date)
        if (schedule.html == null) {
            onDiagnostics("❌ Расписание не загрузилось: ${schedule.error}")
            return@withContext emptyList()
        }

        val doc = Jsoup.parse(schedule.html, "$BASE_URL/livescore/$date")
        val all = extractMatches(doc)

        onDiagnostics(
            "Расписание: ${schedule.tabInfo}, счётчик ссылок: ${schedule.matchCount}, извлечено матчей: ${all.size}"
        )

        val queue = mutableListOf<MatchMeta>()
        for (meta in all) {
            if (meta.status == "finished") continue
            if (mode == "upcoming" && meta.status == "live") continue
            if (mode == "live" && meta.status == "upcoming") continue
            if (meta.status == "live") {
                if (only00 && meta.scoreTuple != null && meta.scoreTuple != (0 to 0)) continue
                val mi = meta.minuteInt
                if (mi != null && !minuteInRange(mi, minMinute, maxMinute)) continue
            }
            if (isTrash(meta.titleHint, meta.league, meta.country, meta.url, settings.trashFilter)) continue
            queue.add(meta)
        }

        onProgress(0, queue.size, "Всего матчей: ${all.size}. К проверке: ${queue.size}")
        if (queue.isEmpty()) return@withContext emptyList()

        val semaphore = Semaphore(2)
        val checked = AtomicInteger(0)
        val foundCount = AtomicInteger(0)
        val callbackMutex = Mutex()
        val reasons = linkedMapOf<String, Int>()

        val deferred = queue.map { meta ->
            async {
                semaphore.withPermit {
                    val outcome = try {
                        analyzeMatch(meta, date, mode, settings, minMinute, maxMinute, only00)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        AnalyzeOutcome(null, "exception")
                    }
                    val result = outcome.result
                    val currentChecked = checked.incrementAndGet()
                    if (result != null) foundCount.incrementAndGet()
                    callbackMutex.withLock {
                        reasons[outcome.reason] = (reasons[outcome.reason] ?: 0) + 1
                        onDiagnostics(formatReasons(reasons))
                        onProgress(currentChecked, queue.size, "Проверено $currentChecked из ${queue.size}. Найдено: ${foundCount.get()}")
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
            found.sortedWith(compareBy<ScanResult> { if (it.statusKey == "live") 0 else 1 }.thenBy { it.kickoff })
        }
    }

    suspend fun debugOne(date: String): String = withContext(Dispatchers.IO) {
        val sb = StringBuilder()

        val schedule = ScheduleLoader.load(date)
        if (schedule.html == null) {
            return@withContext "ДИАГНОСТИКА\nРасписание не загрузилось: ${schedule.error}"
        }

        sb.appendLine("=== ДИАГНОСТИКА (v1.3.0, WebView) ===")
        sb.appendLine("Расписание: ${schedule.tabInfo}")
        sb.appendLine("Счётчик ссылок на матчи: ${schedule.matchCount}")

        val doc = Jsoup.parse(schedule.html, BASE_URL)
        val all = extractMatches(doc)
        sb.appendLine("Извлечено матчей из HTML: ${all.size}")
        if (all.isEmpty()) return@withContext sb.toString()

        val meta = all.firstOrNull { it.status != "finished" } ?: all.first()
        val analysisUrl = meta.url + "/analysis"
        sb.appendLine("Тест страницы: $analysisUrl")

        val (htmlStr, err) = fetchViaWebView(analysisUrl, 2500)
        if (htmlStr == null) {
            sb.appendLine("❌ Страница анализа не загрузилась: $err")
            return@withContext sb.toString()
        }

        val adoc = Jsoup.parse(htmlStr, analysisUrl)
        val text = adoc.body()?.text().orEmpty()
        sb.appendLine("HTML: ${htmlStr.length} симв., текст: ${text.length} симв.")
        sb.appendLine("Заголовок страницы: ${adoc.title()}")

        val lower = text.lowercase()
        val markers = listOf("just a moment", "cloudflare", "access denied", "доступ ограничен", "captcha", "проверка", "403")
        val hits = markers.filter { lower.contains(it) }
        sb.appendLine("Маркеры блокировки: ${if (hits.isEmpty()) "нет" else hits.joinToString(", ")}")

        sb.appendLine("--- Поиск ключевых слов в тексте ---")

        fun snippet(needle: String): String {
            val i = text.indexOf(needle, 0, true)
            if (i < 0) return "$needle — НЕТ"
            val start = maxOf(0, i - 70)
            val end = minOf(text.length, i + needle.length + 130)
            val clean = text.substring(start, end).replace(Regex("\\s+"), " ").trim()
            return "$needle — ...$clean..."
        }

        sb.appendLine(snippet("Expected goals"))
        sb.appendLine(snippet("Goles esperados"))
        sb.appendLine(snippet("xG"))
        sb.appendLine(snippet("0 - 0"))
        sb.appendLine(snippet("1 - 0"))
        sb.appendLine("Первые 300 символов: ${text.take(300).replace(Regex("\\s+"), " ")}")
        return@withContext sb.toString()
    }
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WebStore.init(this)
        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) { ScannerScreen() }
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
    var diagnosing by remember { mutableStateOf(false) }
    var scanJob by remember { mutableStateOf<Job?>(null) }
    var progressText by remember { mutableStateOf("Готово к сканированию") }
    var diagnosticsText by remember { mutableStateOf("") }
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
        val effectiveMode = when (modeIndex) { 1 -> "upcoming"; 2 -> "live"; else -> "all" }
        val only00 = modeIndex == 2
        val minMinute = if (modeIndex == 2) 21 else null
        val maxMinute = if (modeIndex == 2) maxMinuteText.toIntOrNull() else null

        results = emptyList()
        checked = 0
        total = 0
        progressText = "Запуск сканирования..."
        diagnosticsText = ""
        scanning = true

        scanJob = scope.launch {
            try {
                val found = Scanner.scan(
                    date = targetDateText, mode = effectiveMode, settings = settings,
                    minMinute = minMinute, maxMinute = maxMinute, only00 = only00,
                    onProgress = { current, allCount, message ->
                        checked = current; total = allCount; progressText = message
                    },
                    onFound = { result -> results = results + result },
                    onDiagnostics = { diagnosticsText = it }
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
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("⚽ Сканер ТБ 1.5", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
                Text("Дата: $targetDateText • BeSoccer", style = MaterialTheme.typography.bodyMedium)

                Text("Дата", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = dateMode == 0, onClick = { if (!scanning) dateMode = 0 }, label = { Text("Сегодня") })
                    FilterChip(selected = dateMode == 1, onClick = { if (!scanning) dateMode = 1 }, label = { Text("Завтра") })
                }

                Text("Режим", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = modeIndex == 0, onClick = { if (!scanning) modeIndex = 0 }, label = { Text("Все") })
                    FilterChip(selected = modeIndex == 1, onClick = { if (!scanning) modeIndex = 1 }, label = { Text("Предстоящие") })
                    FilterChip(selected = modeIndex == 2, onClick = { if (!scanning) modeIndex = 2 }, label = { Text("LIVE 0:0") })
                }

                if (modeIndex == 2) {
                    Text("LIVE: счёт 0:0, начиная с 21-й минуты", style = MaterialTheme.typography.bodyMedium)
                    OutlinedTextField(
                        value = maxMinuteText,
                        onValueChange = { maxMinuteText = it.filter { ch -> ch.isDigit() } },
                        label = { Text("Максимальная минута, пусто = без ограничения") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                Text("Фильтры", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = minXgText, onValueChange = { minXgText = it }, label = { Text("Мин. xG") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.weight(1f))
                    OutlinedTextField(value = maxSingleText, onValueChange = { maxSingleText = it }, label = { Text("Макс. один %") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.weight(1f))
                    OutlinedTextField(value = maxSumText, onValueChange = { maxSumText = it }, label = { Text("Макс. сумма %") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.weight(1f))
                }

                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Отсекать мусорные лиги")
                    Switch(checked = trashEnabled, onCheckedChange = { if (!scanning) trashEnabled = it })
                }

                if (!scanning) {
                    Button(onClick = { startScan() }, modifier = Modifier.fillMaxWidth()) {
                        Text(when (modeIndex) { 2 -> "🔴 СКАНИРОВАТЬ LIVE 0:0"; 1 -> "▶ СКАНИРОВАТЬ ПРЕДСТОЯЩИЕ"; else -> "▶ СКАНИРОВАТЬ" })
                    }
                } else {
                    OutlinedButton(onClick = { scanJob?.cancel(); scanning = false }, modifier = Modifier.fillMaxWidth()) {
                        Text("Остановить сканирование")
                    }
                }

                if (!scanning && !diagnosing) {
                    OutlinedButton(
                        onClick = {
                            diagnosing = true
                            diagnosticsText = "Загружаю расписание и тестовую страницу..."
                            scope.launch {
                                try { diagnosticsText = Scanner.debugOne(targetDateText) }
                                catch (e: Exception) { diagnosticsText = "Ошибка диагностики: ${e.message}" }
                                finally { diagnosing = false }
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("🔍 ДИАГНОСТИКА ОДНОГО МАТЧА (~30 сек)") }
                }
                if (diagnosing) {
                    OutlinedButton(onClick = {}, enabled = false, modifier = Modifier.fillMaxWidth()) {
                        Text("Идёт диагностика...")
                    }
                }

                Text(text = progressText)
                if (total > 0) {
                    LinearProgressIndicator(progress = { checked.toFloat() / total.toFloat() }, modifier = Modifier.fillMaxWidth())
                    Text("Проверено: $checked / $total • Найдено: ${results.size}")
                }

                if (diagnosticsText.isNotBlank()) {
                    Text("Диагностика", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Text(diagnosticsText, style = MaterialTheme.typography.bodySmall)
                }

                HorizontalDivider()
                Text("Результаты: ${results.size}", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                if (!scanning && results.isEmpty()) Text("Подходящих матчей пока нет. Запусти сканирование.")
            }
        }

        items(results, key = { it.url }) { match ->
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = if (match.statusKey == "live") MaterialTheme.colorScheme.secondaryContainer
                    else MaterialTheme.colorScheme.surfaceVariant
                )
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Text(match.statusLabel + if (match.statusKey == "live") " • Счёт: ${match.score}" else "", fontWeight = FontWeight.Bold)
                    Text("${match.kickoff} МСК • ${match.country} — ${match.league}", style = MaterialTheme.typography.bodyMedium)
                    Text(match.teams, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Text("xG: ${match.xgHome} / ${match.xgAway}")
                    Text("0:0 ${match.p00}% • 1:0 ${match.p10}% • 0:1 ${match.p01}%")
                    Text("Сумма: ${match.pSum}%", fontWeight = FontWeight.SemiBold)
                    OutlinedButton(onClick = {
                        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(match.url))
                        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        context.startActivity(intent)
                    }) { Text("Открыть на BeSoccer") }
                }
            }
        }

        item { Text("Версия 1.3.0 (WebView + точные ошибки)", style = MaterialTheme.typography.bodySmall) }
    }
}
