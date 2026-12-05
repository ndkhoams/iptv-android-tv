package com.iptv.tvapp.data

import android.content.Context
import com.iptv.tvapp.model.Category
import com.iptv.tvapp.model.Channel
import com.iptv.tvapp.parser.M3UParser
import com.iptv.tvapp.data.PreferencesHelper
import com.iptv.tvapp.util.NetworkUtils
import com.iptv.tvapp.util.GitHubCdnHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.Calendar
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

class SportsLiveManager(private val context: Context) {

    private val prefs = PreferencesHelper(context)
    private val httpClient = NetworkUtils.configureTrustAllSsl(
        OkHttpClient.Builder().apply {
            connectTimeout(8, TimeUnit.SECONDS)
            readTimeout(10, TimeUnit.SECONDS)
            writeTimeout(10, TimeUnit.SECONDS)
            followRedirects(true)
            followSslRedirects(true)
        }
    ).build()

    data class MatchGroup(
        val key: String,
        val homeTeam: String,
        val awayTeam: String,
        val time: String,
        val date: String = "",
        val timestamp: Long = 0L,
        val league: String,
        val leagueName: String,
        val sources: MutableList<Channel>,
        val isCompleted: Boolean = false,
        val isOngoing: Boolean = false,
        val homeLogo: String = "",
        val awayLogo: String = ""
    )

    data class EspnFixture(
        val team1: String,
        val team2: String,
        val league: String,
        val isCompleted: Boolean = false,
        val state: String = "pre",
        val detail: String = ""
    )

    private fun isTeamMatch(t1: String, t2: String): Boolean {
        if (t1.isEmpty() || t2.isEmpty()) return false
        if (t1 == t2) return true
        if (t1.length >= 4 && t2.length >= 4 && (t1.contains(t2) || t2.contains(t1))) return true
        return false
    }

    private fun isMatchBetweenTeams(h1: String, a1: String, h2: String, a2: String): Boolean {
        if (h1.length < 3 || a1.length < 3 || h2.length < 3 || a2.length < 3) return false
        val normal = isTeamMatch(h1, h2) && isTeamMatch(a1, a2)
        val reversed = isTeamMatch(h1, a2) && isTeamMatch(a1, h2)
        return normal || reversed
    }

    fun getMatch(key: String): MatchGroup? {
        matchGroupsMap[key]?.let { return it }
        // Fallback 1: Khớp theo đuôi key (loại bỏ chênh lệch giờ thi đấu)
        val cleanKey = key.substringAfter("_")
        for ((k, v) in matchGroupsMap) {
            if (k.substringAfter("_") == cleanKey) return v
        }

        // Fallback 2: Nếu key chứa tên 2 đội thi đấu (ví dụ truyền tên kênh hoặc tên trận)
        val (h, a, _) = extractTeamsAndLeague(key)
        val cH = canonicalizeTeam(h)
        val cA = canonicalizeTeam(a)
        if (cH.length >= 3 && cA.length >= 3) {
            for (v in matchGroupsMap.values) {
                val vHome = canonicalizeTeam(v.homeTeam)
                val vAway = canonicalizeTeam(v.awayTeam)
                if (isMatchBetweenTeams(cH, cA, vHome, vAway)) {
                    return v
                }
            }
        }

        // Fallback 3: Khớp theo key chính xác
        val keyLower = key.lowercase()
        for (v in matchGroupsMap.values) {
            if (v.key.equals(key, ignoreCase = true)) return v
        }
        return null
    }

    fun findFastMatchForChannel(channel: Channel?): MatchGroup? = Companion.findFastMatchForChannel(channel)

    fun findMatchForChannel(channel: Channel?): MatchGroup? {
        if (channel == null) return null
        if (channel.id == ACTION_REFRESH_SPORTS || channel.streamUrl.startsWith("action://")) return null

        // 0. Tra cứu nhanh O(1) qua bản đồ bộ nhớ đệm
        findFastMatchForChannel(channel)?.let { return it }

        if (unmatchedChannelIds.contains(channel.id)) return null

        // 1. Tra cứu thông minh theo URL luồng (xử lý triệt để đài/BLV dùng chung 1 URL cho nhiều trận khác giờ)
        findMatchByUrl(channel.streamUrl, channel.name)?.let {
            sourceIdToMatchMap[channel.id] = it
            return it
        }

        // Bỏ qua nếu là kênh TV thông thường không có vs hoặc ký hiệu thể thao
        if (!isEligibleSportsMatch(channel.name, channel.groupTitle) && !channel.name.contains("vs", ignoreCase = true)) {
            unmatchedChannelIds.add(channel.id)
            return null
        }

        // 4. Fallback thông minh: Tách tên 2 đội từ tên kênh để nhận diện trận đấu
        val (home, away, lg) = extractTeamsAndLeague(channel.name)
        val cHome = canonicalizeTeam(home)
        val cAway = canonicalizeTeam(away)
        if (cHome.length >= 3 && cAway.length >= 3) {
            // 4.1. Tìm trong các MatchGroup đã có sẵn theo tên cả 2 đội chuẩn hóa (bắt buộc khớp cả 2 đội)
            for (mg in matchGroupsMap.values) {
                val mgH = canonicalizeTeam(mg.homeTeam)
                val mgA = canonicalizeTeam(mg.awayTeam)
                if (isMatchBetweenTeams(cHome, cAway, mgH, mgA)) {
                    sourceIdToMatchMap[channel.id] = mg
                    addUrlMapping(channel.streamUrl, mg)
                    if (mg.sources.none { it.streamUrl == channel.streamUrl }) {
                        val updatedSources = mg.sources.toMutableList().apply { add(channel) }
                        val updatedMg = mg.copy(sources = updatedSources)
                        matchGroupsMap[mg.key] = updatedMg
                        sourceIdToMatchMap[channel.id] = updatedMg
                        addUrlMapping(channel.streamUrl, updatedMg)
                        return updatedMg
                    }
                    return mg
                }
            }

            // 4.2. Trận đấu ngoài LIVE EVENTS -> Quét toàn bộ danh mục để gom nhóm động tất cả các nguồn phát của trận này
            val foundSources = mutableListOf<Channel>()
            val visitedUrls = mutableSetOf<String>()
            foundSources.add(channel)
            visitedUrls.add(channel.streamUrl)

            for (cat in (cachedCategories ?: emptyList())) {
                for (ch in cat.channels) {
                    if (ch.streamUrl.startsWith("match://") || ch.id == ACTION_REFRESH_SPORTS || ch.streamUrl.startsWith("action://")) continue
                    if (visitedUrls.add(ch.streamUrl)) {
                        val (chH, chA, _) = extractTeamsAndLeague(ch.name)
                        val chHc = canonicalizeTeam(chH)
                        val chAc = canonicalizeTeam(chA)
                        if (isMatchBetweenTeams(cHome, cAway, chHc, chAc)) {
                            foundSources.add(ch)
                        }
                    }
                }
            }

            // Giới hạn an toàn (Sanity Check): Một trận đấu bóng đá không bao giờ có quá 25 nguồn phát thực tế
            if (foundSources.size > 25) {
                val strictSources = foundSources.filter { s ->
                    val (sH, sA, _) = extractTeamsAndLeague(s.name)
                    val sHc = canonicalizeTeam(sH)
                    val sAc = canonicalizeTeam(sA)
                    (sHc == cHome && sAc == cAway) || (sHc == cAway && sAc == cHome)
                }
                foundSources.clear()
                foundSources.addAll(if (strictSources.isNotEmpty()) strictSources else listOf(channel))
            }

            if (foundSources.isNotEmpty()) {
                val cal = parseMatchDateTime(channel.name) ?: java.util.Calendar.getInstance()
                val timeStr = Regex("""\b(\d{1,2}:\d{2})\b""").find(channel.name)?.groupValues?.get(1) ?: "LIVE"
                val dateStr = Regex("""\b(\d{1,2}[/-]\d{1,2})\b""").find(channel.name)?.groupValues?.get(1) ?: ""
                val dynKey = "${dateStr}_${timeStr}_${listOf(cHome, cAway).sorted().joinToString("_" )}"
                val now = System.currentTimeMillis()
                val matchTs = cal.timeInMillis
                val isOngoing = if (channel.name.contains("LIVE", ignoreCase = true)) {
                    true
                } else {
                    (now >= matchTs - 15 * 60 * 1000L) && (now - matchTs <= 140 * 60 * 1000L)
                }
                val dynMg = MatchGroup(
                    key = dynKey,
                    homeTeam = home.ifBlank { "Đội nhà" },
                    awayTeam = away.ifBlank { "Đội khách" },
                    time = timeStr,
                    date = dateStr,
                    timestamp = matchTs,
                    league = lg,
                    leagueName = LEAGUE_LABELS[lg] ?: "Bóng đá Quốc tế",
                    sources = foundSources,
                    isOngoing = isOngoing
                )
                matchGroupsMap[dynKey] = dynMg
                for (s in foundSources) {
                    // Dùng putIfAbsent để trận đấu gom nhóm động không ghi đè lên các trận chính thức của LIVE EVENTS
                    sourceIdToMatchMap.putIfAbsent(s.id, dynMg)
                    addUrlMapping(s.streamUrl, dynMg)
                }
                return dynMg
            }
        }

        unmatchedChannelIds.add(channel.id)
        return null
    }

    fun isMatchGroupCompleted(mg: MatchGroup?): Boolean {
        if (mg == null) return false
        if (mg.isCompleted) return true
        val now = System.currentTimeMillis()
        val isJsonFresh = (jsonUpdatedAtMs > 0L) && (now - jsonUpdatedAtMs <= 45 * 60 * 1000L)
        val espnFix = findEspnFixture(mg.homeTeam, mg.awayTeam)
        if (espnFix != null) {
            val detail = espnFix.detail.uppercase()
            if (espnFix.isCompleted || espnFix.state == "post" || detail.contains("FT") ||
                detail.contains("FINAL") || detail.contains("AET") || detail.contains("AP") ||
                detail.contains("POSTPONED") || detail.contains("CANCELED") || detail.contains("CANCELLED")) {
                return true
            }
            if (espnFix.state == "in" || detail.contains("'") || detail.contains("HT")) {
                val maxLiveDur = if (isJsonFresh) 165 * 60 * 1000L else 140 * 60 * 1000L
                if (mg.timestamp > 0 && now - mg.timestamp > maxLiveDur) {
                    return true
                }
                return false
            }
        }
        if (mg.timestamp > 0 && now - mg.timestamp > 140 * 60 * 1000L) {
            return true
        }
        return false
    }

    fun isMatchGroupOngoing(mg: MatchGroup?): Boolean {
        if (mg == null) return false
        if (isMatchGroupCompleted(mg)) return false
        val now = System.currentTimeMillis()
        val isJsonFresh = (jsonUpdatedAtMs > 0L) && (now - jsonUpdatedAtMs <= 45 * 60 * 1000L)
        val espnFix = findEspnFixture(mg.homeTeam, mg.awayTeam)
        if (espnFix != null && isJsonFresh) {
            val detail = espnFix.detail.uppercase()
            if (espnFix.state == "in" || detail.contains("'") || detail.contains("HT")) {
                return mg.timestamp <= 0 || (now - mg.timestamp <= 165 * 60 * 1000L)
            }
        }
        if (mg.timestamp > 0) {
            val maxDur = if (espnFix != null && isJsonFresh && espnFix.state == "in") 165 * 60 * 1000L else 140 * 60 * 1000L
            return (now >= mg.timestamp - 15 * 60 * 1000L) && (now - mg.timestamp <= maxDur)
        }
        if (mg.time == "LIVE") return true
        return mg.isOngoing
    }

    fun isMatchOngoing(channel: Channel?): Boolean {
        if (channel == null) return false
        if (channel.id == ACTION_REFRESH_SPORTS || channel.streamUrl.startsWith("action://")) return false
        val mg = if (channel.streamUrl.startsWith("match://")) {
            val key = channel.streamUrl.removePrefix("match://")
            matchGroupsMap[key]
        } else {
            sourceIdToMatchMap[channel.id] ?: findMatchByUrl(channel.streamUrl, channel.name)
        }
        if (mg != null) {
            return isMatchGroupOngoing(mg)
        }

        val name = channel.name
        val isExplicitFt = Regex("""\b(FT|FINAL|KẾT THÚC)\b""", RegexOption.IGNORE_CASE).containsMatchIn(name)
        if (isExplicitFt) return false

        val (h, a, _) = extractTeamsAndLeague(name)
        val espnFix = if (h.isNotBlank() && a.isNotBlank()) findEspnFixture(h, a) else null
        val matchCal = parseMatchDateTime(name)
        val matchTimestamp = matchCal?.timeInMillis ?: 0L
        val now = System.currentTimeMillis()
        val isJsonFresh = (jsonUpdatedAtMs > 0L) && (now - jsonUpdatedAtMs <= 45 * 60 * 1000L)

        if (espnFix != null) {
            val detail = espnFix.detail.uppercase()
            if (espnFix.isCompleted || espnFix.state == "post" || detail.contains("FT") ||
                detail.contains("FINAL") || detail.contains("AET") || detail.contains("AP") ||
                detail.contains("POSTPONED") || detail.contains("CANCELED")) {
                return false
            }
            if (isJsonFresh && (espnFix.state == "in" || detail.contains("'") || detail.contains("HT"))) {
                return matchTimestamp <= 0 || (now - matchTimestamp <= 165 * 60 * 1000L)
            }
        }

        if (matchTimestamp > 0) {
            val maxDur = if (espnFix != null && isJsonFresh && espnFix.state == "in") 165 * 60 * 1000L else 140 * 60 * 1000L
            return (now >= matchTimestamp - 15 * 60 * 1000L) && (now - matchTimestamp <= maxDur)
        }
        if (name.contains("LIVE", ignoreCase = true)) return true
        return false
    }

    private fun addUrlMapping(url: String, mg: MatchGroup) {
        if (url.isBlank()) return
        var list = urlToMatchesMap[url]
        if (list == null) {
            val newList = CopyOnWriteArrayList<MatchGroup>()
            val existing = urlToMatchesMap.putIfAbsent(url, newList)
            list = existing ?: newList
        }
        if (list.none { it.key == mg.key }) {
            list.add(mg)
        }
    }

    fun findMatchByUrl(url: String, channelName: String = ""): MatchGroup? {
        if (url.isBlank()) return null
        val list = urlToMatchesMap[url] ?: return null
        if (list.isEmpty()) return null

        val hasTwoTeams = if (channelName.isNotBlank()) {
            val (h, a, _) = extractTeamsAndLeague(channelName)
            val cH = canonicalizeTeam(h)
            val cA = canonicalizeTeam(a)
            if (cH.length >= 3 && cA.length >= 3) {
                list.firstOrNull { mg ->
                    val mgH = canonicalizeTeam(mg.homeTeam)
                    val mgA = canonicalizeTeam(mg.awayTeam)
                    isMatchBetweenTeams(cH, cA, mgH, mgA)
                }?.let { return it }
                true // Kênh có tên 2 đội cụ thể nhưng không khớp trận nào trong list URL này
            } else if (cH.length >= 3) {
                list.firstOrNull { mg ->
                    val mgH = canonicalizeTeam(mg.homeTeam)
                    val mgA = canonicalizeTeam(mg.awayTeam)
                    isTeamMatch(cH, mgH) || isTeamMatch(cH, mgA)
                }?.let { return it }
                false
            } else {
                false
            }
        } else {
            false
        }

        // Nếu kênh có tên 2 đội rõ ràng nhưng không khớp với danh sách URL này (ví dụ đài dùng chung link cho trận khác giờ),
        // TUYỆT ĐỐI không đoán bừa sang trận khác, trả về null để tầng trên tìm đúng trận theo tên đội.
        if (hasTwoTeams) return null

        if (list.size == 1) return list[0]

        // 2. Ưu tiên trận đang diễn ra (isOngoing)
        list.firstOrNull { it.isOngoing && !it.isCompleted }?.let { return it }

        // 3. Trận có thời gian thi đấu gần hiện tại nhất
        val now = System.currentTimeMillis()
        return list.minByOrNull { Math.abs(now - it.timestamp) }
    }

    fun registerClearKey(url: String, keyId: String, key: String) = Companion.registerClearKey(url, keyId, key)
    fun getClearKeyForUrl(url: String): Pair<String, String>? = Companion.getClearKeyForUrl(url)

    companion object {
        const val ACTION_REFRESH_SPORTS = "action_refresh_sports"
        const val CATEGORY_LIVE_EVENTS = "🔴 LIVE EVENTS"
        const val CATEGORY_SPORT_TV = "📺 SPORT 24/7 TV"
        private val matchGroupsMap = ConcurrentHashMap<String, MatchGroup>()
        private val sourceIdToMatchMap = ConcurrentHashMap<String, MatchGroup>()
        private val urlToMatchesMap = ConcurrentHashMap<String, CopyOnWriteArrayList<MatchGroup>>()
        private val urlToClearKeyMap = ConcurrentHashMap<String, Pair<String, String>>()
        private val unmatchedChannelIds = java.util.Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
        private val detectLeagueCache = ConcurrentHashMap<String, String>()

        fun findFastMatchForChannel(channel: Channel?): MatchGroup? {
            if (channel == null) return null
            if (channel.id == ACTION_REFRESH_SPORTS || channel.streamUrl.startsWith("action://")) return null

            // 0. Tra cứu trực tiếp theo sourceId O(1)
            sourceIdToMatchMap[channel.id]?.let { return it }

            // 1. match:// URI O(1)
            if (channel.streamUrl.startsWith("match://")) {
                val key = channel.streamUrl.removePrefix("match://")
                matchGroupsMap[key]?.let { return it }
                val cleanKey = key.substringAfter("_")
                for ((k, v) in matchGroupsMap) {
                    if (k.substringAfter("_") == cleanKey) return v
                }
                return null
            }

            // 2. Tra cứu trực tiếp theo URL luồng O(1)
            val cleanUrl = channel.streamUrl.substringBefore('|').trim()
            urlToMatchesMap[cleanUrl]?.firstOrNull()?.let { return it }
            if (cleanUrl != channel.streamUrl) {
                urlToMatchesMap[channel.streamUrl]?.firstOrNull()?.let { return it }
            }

            // 3. Tra cứu trực tiếp theo key hoặc tên trong matchGroupsMap O(1)
            matchGroupsMap[channel.name]?.let { return it }

            return null
        }

        fun registerClearKey(url: String, keyId: String, key: String) {
            if (url.isNotBlank() && keyId.isNotBlank() && key.isNotBlank()) {
                val cleanUrl = url.substringBefore('|').trim()
                urlToClearKeyMap[cleanUrl] = Pair(keyId.trim(), key.trim())
            }
        }

        fun getClearKeyForUrl(url: String): Pair<String, String>? {
            val cleanUrl = url.substringBefore('|').trim()
            return urlToClearKeyMap[cleanUrl]
        }
        private val canonicalTeamCache = ConcurrentHashMap<String, String>()
        private val teamsAndLeagueCache = ConcurrentHashMap<String, Triple<String, String, String>>()
        private val espnFixturesCache = ConcurrentHashMap<String, List<EspnFixture>>()
        @Volatile private var lastEspnFetchTimeMs: Long = 0L
        @Volatile private var jsonUpdatedAtMs: Long = 0L
        private const val CACHE_TTL_MS = 30 * 60 * 1000L // Tự động cập nhật 30 phút 1 lần
        private const val ESPN_CACHE_TTL_MS = 60 * 60 * 1000L // Cache lịch thi đấu 1 tiếng
        const val DEFAULT_SPORTS_URL = "https://raw.githubusercontent.com/ndkhoams/iptv/main/thethao.m3u"
        private const val CHROME_UA = "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

        val PRIORITY_LEAGUES = listOf(
            "UCL", "UEL", "UECL", "EPL", "VLEAGUE", "LALIGA", "BUNDESLIGA", "SERIE_A", "LIGUE1",
            "WC_QUAL", "WORLD_CUP", "NATIONS_LEAGUE", "CONCACAF_NL", "EURO", "COPA_AMERICA", "ASIAN_CUP", "AFC_CL",
            "FA_CUP", "EFL_CUP"
        )
        val FEATURED_SPORTS = listOf("F1", "TENNIS", "NBA")

        val ENGLISH_LOWER_CLUBS = listOf(
            "bristol rovers", "chesterfield", "colchester", "gillingham", "crewe", "newport county",
            "port vale", "accrington", "rochdale", "york", "salford city", "northampton",
            "wimbledon", "afc wimbledon", "blackpool", "bolton", "reading", "wrexham",
            "stockport", "mansfield", "notts county", "doncaster", "bradford", "mk dons",
            "bromley", "fleetwood", "harrogate", "morecambe", "swindon", "tranmere",
            "walsall", "barrow", "carlisle", "cheltenham", "grimsby"
        )

        val NATIONAL_TEAMS = listOf(
            "việt nam", "vietnam", "thái lan", "thailand", "indonesia", "malaysia", "singapore", "philippines",
            "myanmar", "lao", "laos", "campuchia", "cambodia", "nhật bản", "japan", "hàn quốc", "korea",
            "trung quốc", "china", "đài bắc", "taiwan", "iran", "ir iran", "iraq", "palestine", "saudi arabia",
            "qatar", "uae", "uzbekistan", "jordan", "oman", "bahrain", "kuwait", "lebanon", "syria", "india",
            "kyrgyzstan", "tajikistan", "turkmenistan", "afghanistan", "anh", "england", "pháp", "france",
            "đức", "germany", "ý", "italy", "tây ban nha", "spain", "bồ đào nha", "portugal", "hà lan",
            "netherlands", "bỉ", "belgium", "croatia", "thụy sĩ", "switzerland", "đan mạch", "denmark",
            "na uy", "norway", "thụy điển", "sweden", "ba lan", "poland", "séc", "czech", "áo", "austria",
            "hungary", "serbia", "scotland", "xứ wales", "wales", "bắc ireland", "thổ nhĩ kỳ", "turkey",
            "hy lạp", "greece", "ukraine", "romania", "georgia", "slovakia", "slovenia", "albania", "ireland",
            "brazil", "argentina", "uruguay", "colombia", "chile", "ecuador", "peru", "paraguay", "venezuela",
            "bolivia", "mỹ", "usa", "mexico", "canada", "costa rica", "jamaica", "panama", "senegal", "morocco",
            "nigeria", "ai cập", "egypt", "algeria", "ghana", "bờ biển ngà", "ivory coast", "cameroon",
            "nam phi", "south africa", "tunisia", "uganda", "botswana", "úc", "australia", "new zealand",
            "cyprus", "síp", "sip", "montenegro", "bosnia", "armenia", "latvia", "kazakhstan",
            "haiti", "belize", "saint vincent"
        )

        val EURO_NATIONS = listOf(
            "norway", "na uy", "wales", "xứ wales", "georgia", "hungary", "england", "anh", "france", "pháp",
            "germany", "đức", "italy", "ý", "spain", "tây ban nha", "portugal", "bồ đào nha", "netherlands",
            "hà lan", "belgium", "bỉ", "croatia", "switzerland", "thụy sĩ", "denmark", "đan mạch", "sweden",
            "thụy điển", "poland", "ba lan", "czech", "séc", "austria", "áo", "serbia", "scotland", "turkey",
            "thổ nhĩ kỳ", "ukraine", "romania", "slovakia", "slovenia", "albania", "ireland", "greece", "hy lạp",
            "cyprus", "síp", "sip", "montenegro", "bosnia", "armenia", "latvia", "kazakhstan",
            "kosovo", "israel", "luxembourg", "faroe", "moldova", "azerbaijan", "macedonia", "malta", "estonia", "lithuania", "belarus"
        )

        val LEAGUE_LABELS = mapOf(
            "UCL" to "Champions League",
            "UEL" to "Europa League",
            "UECL" to "Conference League",
            "EPL" to "EPL",
            "EFL" to "EFL Championship",
            "LEAGUE_ONE" to "League One",
            "LEAGUE_TWO" to "League Two",
            "NATIONAL_LEAGUE" to "National League",
            "FA_CUP" to "FA Cup",
            "EFL_CUP" to "Carabao Cup",
            "LALIGA" to "La Liga",
            "LALIGA_2" to "La Liga 2",
            "SERIE_A" to "Serie A",
            "SERIE_B" to "Serie B",
            "BUNDESLIGA" to "Bundesliga",
            "BUNDESLIGA_2" to "2. Bundesliga",
            "LIGUE1" to "Ligue 1",
            "LIGUE2" to "Ligue 2",
            "VLEAGUE" to "V-League 1",
            "V_LEAGUE_2" to "V-League 2",
            "WC_QUAL" to "World Cup Qualifiers",
            "WORLD_CUP" to "World Cup",
            "NATIONS_LEAGUE" to "UEFA Nations League",
            "CONCACAF_NL" to "CONCACAF Nations League",
            "EURO" to "UEFA Euro",
            "COPA_AMERICA" to "Copa America",
            "ASIAN_CUP" to "AFC Asian Cup",
            "AFC_CL" to "AFC Champions League",
            "AFC_CUP" to "AFC Cup",
            "SAUDI_LEAGUE" to "Saudi Pro League",
            "MLS" to "MLS",
            "EREDIVISIE" to "Eredivisie",
            "EERSTE_DIVISIE" to "Eerste Divisie",
            "COPA_DEL_REY" to "Copa del Rey",
            "COPPA_ITALIA" to "Coppa Italia",
            "DFB_POKAL" to "DFB-Pokal",
            "COUPE_DE_FRANCE" to "Coupe de France",
            "BRAZIL_SERIE_A" to "VĐQG Brazil (Série A)",
            "BRAZIL_SERIE_B" to "Hạng 2 Brazil (Série B)",
            "FRIENDLY" to "Friendly",
            "F1" to "Formula 1",
            "TENNIS" to "Tennis",
            "NBA" to "NBA",
            "RUGBY" to "Rugby",
            "NFL" to "Bóng bầu dục Mỹ",
            "NCAAF" to "NCAA Football",
            "MMA" to "Võ thuật",
            "OTHER" to "Bóng đá Quốc tế"
        )

        // Bảng ánh xạ định danh chuẩn hóa cho các CLB & đội tuyển quốc tế để gom nhóm các cách viết khác nhau thành 1 trận duy nhất
        val TEAM_ALIASES = listOf(
            // Quốc gia / Đội tuyển quốc tế
            "vietnam" to listOf("vietnam", "viet nam", "việt nam", "vn"),
            "taiwan" to listOf("chinese taipei", "đài loan", "đài bắc trung hoa", "dai loan", "dai bac trung hoa", "taiwan", "đài bắc", "dai bac"),
            "india" to listOf("india", "ấn độ", "an do", "ando"),
            "maldives" to listOf("maldives", "man-đi-vơ", "mandivo"),
            "thailand" to listOf("thailand", "thái lan", "thai lan"),
            "indonesia" to listOf("indonesia", "indo", "in-đô-nê-xi-a"),
            "malaysia" to listOf("malaysia", "malay", "ma-lai-xi-a"),
            "singapore" to listOf("singapore", "sing", "xin-ga-po"),
            "philippines" to listOf("philippines", "philip", "phi-líp-pin"),
            "myanmar" to listOf("myanmar", "miến điện", "mien dien", "mi-an-ma"),
            "cambodia" to listOf("cambodia", "campuchia", "cam-pu-chia"),
            "laos" to listOf("laos", "lào", "lao"),
            "japan" to listOf("japan", "nhật bản", "nhat ban", "nhật", "nhat"),
            "korea" to listOf("south korea", "korea", "hàn quốc", "han quoc", "hàn", "han"),
            "northkorea" to listOf("north korea", "triều tiên", "trieu tien", "bắc triều tiên", "bac trieu tien"),
            "china" to listOf("china", "trung quốc", "trung quoc", "trung"),
            "australia" to listOf("australia", "úc", "uc"),
            "saudiarabia" to listOf("saudi arabia", "saudi", "ả rập xê út", "a rap xe ut", "ả rập saudi", "a rap saudi"),
            "qatar" to listOf("qatar", "ca-ta"),
            "uae" to listOf("uae", "u.a.e", "các tiểu vương quốc ả rập thống nhất", "cac tieu vuong quoc a rap thong nhat"),
            "iran" to listOf("iran", "i-ran"),
            "iraq" to listOf("iraq", "i-rắc", "i rac"),
            "uzbekistan" to listOf("uzbekistan", "u-dơ-bê-ki-xtan"),
            "russia" to listOf("russia", "nga"),
            "england" to listOf("england", "tam sư", "anh"),
            "france" to listOf("france", "pháp", "phap"),
            "germany" to listOf("germany", "đức", "duc"),
            "spain" to listOf("spain", "tây ban nha", "tay ban nha"),
            "italy" to listOf("italy", "italia", "ý"),
            "portugal" to listOf("portugal", "bồ đào nha", "bo dao nha"),
            "netherlands" to listOf("netherlands", "holland", "hà lan", "ha lan"),
            "belgium" to listOf("belgium", "bỉ", "bi", "belgium indoor soccer"),
            "slovenia" to listOf("slovenia", "xlo-ven-ni-a", "slovenia indoor soccer"),
            "croatia" to listOf("croatia"),
            "switzerland" to listOf("switzerland", "thụy sĩ", "thuy si"),
            "sweden" to listOf("sweden", "thụy điển", "thuy dien"),
            "denmark" to listOf("denmark", "đan mạch", "dan mach"),
            "norway" to listOf("norway", "na uy"),
            "poland" to listOf("poland", "ba lan"),
            "turkey" to listOf("turkey", "thổ nhĩ kỳ", "tho nhi ky"),
            "brazil" to listOf("brazil", "bờ-ra-din"),
            "argentina" to listOf("argentina", "ác-ghen-ti-na"),
            "uruguay" to listOf("uruguay"),
            "colombia" to listOf("colombia"),
            "usa" to listOf("usa", "united states", "mỹ", "hoa kỳ", "hoa ky"),
            "canada" to listOf("canada"),
            "mexico" to listOf("mexico", "mê-hi-cô"),
            "morocco" to listOf("morocco", "maroc", "ma rốc"),
            "senegal" to listOf("senegal"),
            "egypt" to listOf("egypt", "ai cập", "ai cap"),
            "cameroon" to listOf("cameroon"),
            "ghana" to listOf("ghana"),
            "southafrica" to listOf("south africa", "nam phi"),
            "newzealand" to listOf("new zealand", "tân tây lan"),
            "bangladesh" to listOf("bangladesh"),
            "srilanka" to listOf("sri lanka"),
            "kuwait" to listOf("kuwait"),
            "syria" to listOf("syria"),
            "albania" to listOf("albania"),
            "finland" to listOf("finland", "phần lan", "phan lan"),
            "austria" to listOf("austria", "áo", "ao"),
            "ireland" to listOf("republic of ireland", "ireland", "cộng hòa ireland", "cong hoa ireland", "ai-len"),
            "northernireland" to listOf("northern ireland", "bắc ireland", "bac ireland"),
            "bosnia" to listOf("bosnia and herzegovina", "bosnia & herzegovina", "bosnia", "bô-xni-a", "bo-xni-a"),
            "cyprus" to listOf("cyprus", "síp", "sip", "đảo síp", "dao sip"),
            "montenegro" to listOf("montenegro", "môn-tê-nê-grô", "mon-te-ne-gro"),
            "czech" to listOf("czech republic", "czechia", "séc", "sec", "tiệp khắc"),
            "greece" to listOf("greece", "hy lạp", "hy lap"),
            "wales" to listOf("wales", "xứ wales", "xu wales"),
            "scotland" to listOf("scotland", "xcốt-len", "xcot-len"),
            "romania" to listOf("romania", "ru-ma-ni", "rumani"),
            "armenia" to listOf("armenia", "ác-mê-ni-a", "ac-me-ni-a"),
            "latvia" to listOf("latvia", "lát-vi-a", "lat-vi-a"),
            "kazakhstan" to listOf("kazakhstan", "ca-dắc-xtan", "ca-dac-xtan"),
            "slovakia" to listOf("slovakia", "xlo-va-ki-a"),
            "hungary" to listOf("hungary", "hung-ga-ri"),
            "serbia" to listOf("serbia", "xéc-bi"),
            "georgia" to listOf("georgia", "gióoc-gi-a"),
            "kosovo" to listOf("kosovo", "cô-xô-vô"),
            "israel" to listOf("israel", "ích-xra-en"),
            "luxembourg" to listOf("luxembourg", "lục xâm bảo"),
            "faroe" to listOf("faroe islands", "quần đảo faroe", "faroe", "quan dao faroe"),
            "moldova" to listOf("moldova", "môn-đô-va"),
            "azerbaijan" to listOf("azerbaijan", "ai-déc-bai-gian"),
            "macedonia" to listOf("north macedonia", "bắc macedonia", "macedonia", "bac macedonia"),
            "malta" to listOf("malta", "man-ta"),
            "estonia" to listOf("estonia", "ét-xtô-ni-a"),
            "lithuania" to listOf("lithuania", "lít-va"),
            "belarus" to listOf("belarus", "bê-la-rút"),
            "haiti" to listOf("haiti", "hai-ti"),
            "belize" to listOf("belize", "bê-li-xê"),
            "saintvincent" to listOf("saint vincent and the grenadines", "saint vincent & the grenadines", "saint vincent", "st. vincent", "st vincent"),
            "jamaica" to listOf("jamaica", "gia-mai-ca"),

            // CLB
            "bilbao" to listOf("athletic bilbao", "athletic club", "ath bilbao", "bilbao"),
            "realsociedad" to listOf("real sociedad", "sociedad"),
            "tphcm" to listOf("công an tp.hồ chí minh", "cong an ho chi minh", "tp. hồ chí minh", "tp.hồ chí minh", "hồ chí minh", "ho chi minh", "tp.hcm", "tphcm", "clb tp.hcm"),
            "danang" to listOf("shb đà nẵng", "shb da nang", "đà nẵng", "da nang"),
            "manutd" to listOf("manchester united", "manchester utd", "man united", "man utd", "mu"),
            "mancity" to listOf("manchester city", "man city", "mc"),
            "tottenham" to listOf("tottenham hotspur", "tottenham", "spurs"),
            "wolves" to listOf("wolverhampton", "wolves"),
            "newcastle" to listOf("newcastle united", "newcastle"),
            "westham" to listOf("west ham united", "west ham"),
            "brighton" to listOf("brighton & hove albion", "brighton"),
            "nottingham" to listOf("nottingham forest", "nottingham"),
            "leicester" to listOf("leicester city", "leicester"),
            "ipswich" to listOf("ipswich town", "ipswich"),
            "atleticomadrid" to listOf("atletico madrid", "atletico de madrid", "atlético madrid"),
            "realmadrid" to listOf("real madrid"),
            "betis" to listOf("real betis", "betis"),
            "celtavigo" to listOf("celta vigo", "celta"),
            "rayovallecano" to listOf("rayo vallecano", "rayo"),
            "alaves" to listOf("deportivo alaves", "alaves"),
            "valladolid" to listOf("real valladolid", "valladolid"),
            "santander" to listOf("racing santander", "santander"),
            "brest" to listOf("stade brestois 29", "stade brestois", "brestois", "brest"),
            "osasuna" to listOf("ca osasuna", "osasuna", "club atletico osasuna"),
            "deportivo" to listOf("deportivo la coruña", "deportivo la coruna", "rc deportivo", "deportivo coruna", "deportivo"),
            "bayern" to listOf("bayern munich", "bayern munchen", "bayern"),
            "dortmund" to listOf("borussia dortmund", "dortmund"),
            "leverkusen" to listOf("bayer leverkusen", "leverkusen"),
            "leipzig" to listOf("rb leipzig", "leipzig"),
            "frankfurt" to listOf("eintracht frankfurt", "frankfurt"),
            "stuttgart" to listOf("vfb stuttgart", "stuttgart"),
            "monchengladbach" to listOf("borussia monchengladbach", "monchengladbach", "gladbach"),
            "unionberlin" to listOf("1. fc union berlin", "union berlin"),
            "bremen" to listOf("werder bremen", "bremen"),
            "koln" to listOf("1. fc koln", "fc koln", "fc köln", "koln", "köln"),
            "hamburg" to listOf("hamburg sv", "hamburg"),
            "intermilan" to listOf("internazionale", "inter milan", "inter"),
            "acmilan" to listOf("ac milan", "milan"),
            "juventus" to listOf("juventus", "juve"),
            "roma" to listOf("as roma", "roma"),
            "lazio" to listOf("s.s. lazio", "ss lazio", "lazio"),
            "verona" to listOf("hellas verona", "verona"),
            "psg" to listOf("paris saint-germain", "paris sg", "psg"),
            "marseille" to listOf("olympique marseille", "marseille"),
            "lyon" to listOf("olympique lyon", "lyon"),
            "monaco" to listOf("as monaco", "monaco"),
            "auxerre" to listOf("aj auxerre", "auxerre"),
            "strasbourg" to listOf("strasbourg alsace", "strasbourg"),
            "viettel" to listOf("thể công viettel", "thể công", "viettel"),
            "hagl" to listOf("hoàng anh gia lai", "hagl"),
            "cahn" to listOf("công an hà nội", "cahn"),
            "slna" to listOf("sông lam nghệ an", "slna"),
            "namdinh" to listOf("thép xanh nam định", "nam định", "nam dinh"),
            "haiphong" to listOf("hải phòng", "hai phong"),
            "thanhhoa" to listOf("đông á thanh hóa", "thanh hóa", "thanh hoa"),
            "binhduong" to listOf("becamex bình dương", "bình dương", "binh duong"),
            "binhdinh" to listOf("quy nhơn bình định", "bình định", "binh dinh"),
            "quangnam" to listOf("quảng nam", "quang nam"),
            "hatinh" to listOf("hồng lĩnh hà tĩnh", "hà tĩnh", "ha tinh"),
            "hanoi" to listOf("hà nội fc", "clb hà nội", "hà nội", "ha noi"),
            "pakhtakor" to listOf("pakhtakor tashkent", "clb pakhtakor", "pakhtakor"),
            "alnassr" to listOf("al-nassr", "al nassr", "al nassr fc", "al nassr riyadh", "alnassr"),
            "alhilal" to listOf("al-hilal", "al hilal", "al hilal riyadh", "alhilal"),
            "alittihad" to listOf("al-ittihad", "al ittihad", "alittihad"),
            "alahli" to listOf("al-ahli", "al ahli", "alahli"),
            "intermiami" to listOf("inter miami cf", "inter miami", "miami"),
            "sportingcp" to listOf("sporting cp", "sporting lisbon", "sporting"),
            "benfica" to listOf("sl benfica", "benfica"),
            "porto" to listOf("fc porto", "porto"),
            "ajax" to listOf("afc ajax", "ajax amsterdam", "ajax"),
            "feyenoord" to listOf("feyenoord rotterdam", "feyenoord"),
            "psv" to listOf("psv eindhoven", "psv"),
            "celtic" to listOf("celtic fc", "celtic"),
            "rangers" to listOf("glasgow rangers", "rangers")
        )

        val EPL_CLUBS = listOf(
            "arsenal", "aston villa", "bournemouth", "brentford", "brighton", "chelsea", "crystal palace",
            "everton", "fulham", "ipswich", "leicester", "liverpool", "manchester city", "man city",
            "manchester united", "man utd", "man united", "newcastle", "nottingham", "southampton",
            "tottenham", "spurs", "west ham", "wolves", "wolverhampton"
        )

        val LALIGA_CLUBS = listOf(
            "real madrid", "barcelona", "barca", "atletico madrid", "atletico de madrid", "atlético madrid", "athletic bilbao",
            "athletic club", "real sociedad", "villarreal", "real betis", "sevilla", "celta vigo",
            "valencia", "osasuna", "getafe", "girona", "mallorca", "las palmas", "rayo vallecano",
            "espanyol", "alaves", "leganes", "valladolid", "racing santander", "elche"
        )

        val SERIE_A_CLUBS = listOf(
            "juventus", "inter milan", "ac milan", "napoli", "as roma", "roma", "lazio", "s.s. lazio",
            "atalanta", "fiorentina", "bologna", "torino", "como", "venezia", "genoa", "cagliari",
            "lecce", "monza", "parma", "udinese", "empoli", "verona", "hellas verona", "frosinone"
        )

        val BUNDESLIGA_CLUBS = listOf(
            "bayern munich", "bayern", "borussia dortmund", "dortmund", "bayer leverkusen", "leverkusen",
            "rb leipzig", "leipzig", "eintracht frankfurt", "frankfurt", "vfb stuttgart", "stuttgart",
            "wolfsburg", "freiburg", "borussia monchengladbach", "monchengladbach", "union berlin",
            "werder bremen", "bremen", "augsburg", "heidenheim", "mainz", "hoffenheim", "st. pauli",
            "st pauli", "holstein kiel", "bochum", "fc koln", "fc köln", "köln", "hamburg sv"
        )

        val LIGUE1_CLUBS = listOf(
            "psg", "paris saint-germain", "paris sg", "marseille", "olympique marseille", "as monaco",
            "monaco", "olympique lyon", "lyon", "lille", "lens", "rennes", "nice", "reims", "strasbourg",
            "brest", "toulouse", "montpellier", "nantes", "auxerre", "aj auxerre", "le havre", "angers",
            "saint-etienne", "paris fc"
        )

        val VLEAGUE_CLUBS = listOf(
            "hà nội", "ha noi", "hoàng anh gia lai", "hagl", "thể công viettel", "viettel", "nam định",
            "nam dinh", "thép xanh nam định", "hải phòng", "hai phong", "công an hà nội", "cahn",
            "sông lam nghệ an", "slna", "bình dương", "binh duong", "becamex bình dương", "thanh hóa",
            "thanh hoa", "đông á thanh hóa", "shb đà nẵng", "shb da nang", "đà nẵng", "da nang",
            "quy nhơn bình định", "bình định", "binh dinh", "quảng nam", "quang nam", "hồng lĩnh hà tĩnh",
            "hà tĩnh", "ha tinh", "tp.hồ chí minh", "tp hồ chí minh", "clb tp.hcm", "tp.hcm"
        )

        @Volatile
        private var cachedCategories: List<Category>? = null
        @Volatile
        private var lastFetchTimeMs: Long = 0L

        fun isYouthMatch(vararg texts: String): Boolean {
            val combined = texts.joinToString(" ").lowercase()
            val patterns = listOf(
                Regex("""\b(u[- ]?(?:1[4-9]|2[0-3]))\b"""), // U14 - U23
                Regex("""\b(youth|primavera|juvenil|cadete|sub[- ]?(?:1[4-9]|2[0-3]))\b"""),
                Regex("""\b(trẻ|đội trẻ)\b"""),
                Regex("""\b(premier\s+league\s+2|pl2|fa\s+youth\s+cup|uefa\s+youth)\b"""),
                Regex("""\b(castilla|jong\s+[a-z]+)\b"""),
                Regex("""\b(barcelona\s+b|bayern\s+ii|dortmund\s+ii)\b""")
            )
            return patterns.any { it.containsMatchIn(combined) }
        }

        fun isWomenMatch(vararg texts: String): Boolean {
            val combined = texts.joinToString(" ").lowercase()
            val patterns = listOf(
                Regex("""\b(nu|nữ|women|woman|wsl|ladies|femenino|frauen|dames|femmes|féminin|femme)\b"""),
                Regex("""\(w\)|\[w\]|\(nữ\)|\[nữ\]|\(nu\)|\[nu\]"""),
                Regex("""\b(u\d{2}\s+nữ|nữ\s+u\d{2})\b"""),
                Regex("""\bnu\s+"""),
                Regex("""\bnữ\s+"""),
                Regex("""\s+nu\b"""),
                Regex("""\s+nữ\b""")
            )
            return patterns.any { it.containsMatchIn(combined) }
        }

        private fun stripVnAccents(text: String): String {
            if (text.isBlank()) return ""
            val normalized = text.replace('đ', 'd').replace('Đ', 'D')
            return java.text.Normalizer.normalize(normalized, java.text.Normalizer.Form.NFD)
                .replace(Regex("""\p{InCombiningDiacriticalMarks}+"""), "")
        }

        fun canonicalizeTeam(name: String): String {
            if (name.isBlank()) return ""
            canonicalTeamCache[name]?.let { return it }

            val rawT = name.lowercase().trim()
            val isYouth = isYouthMatch(rawT)

            // Loại bỏ tiền tố / hậu tố thông dụng
            val tClean = rawT.replace(Regex("""(?i)\b(đội tuyển quốc gia|đội tuyển|đtqg|đt|tuyển qg|tuyển|national team|clb|fc|cf|fk|sc|ac|as|rc|ca|stade|calcio|indoor soccer|indoor football)\b\.?"""), " ")
                .replace(Regex("""\s+"""), " ").trim()
            val tUnacc = stripVnAccents(tClean)

            for ((canon, aliases) in TEAM_ALIASES) {
                for (al in aliases) {
                    val alClean = al.lowercase().trim()
                    val alUnacc = stripVnAccents(alClean)
                    val matches = if (alClean.contains(" ")) {
                        tClean.contains(alClean) || tUnacc.contains(alUnacc)
                    } else {
                        Regex("""\b${Regex.escape(alClean)}\b""").containsMatchIn(tClean) ||
                        Regex("""\b${Regex.escape(alUnacc)}\b""").containsMatchIn(tUnacc)
                    }
                    if (matches) {
                        val result = if (isYouth) "${canon}_youth" else canon
                        canonicalTeamCache[name] = result
                        return result
                    }
                }
            }
            val fallback = tUnacc.replace(Regex("""[^a-z0-9]"""), "")
            val finalRes = if (isYouth) "${fallback}_youth" else fallback
            canonicalTeamCache[name] = finalRes
            return finalRes
        }

        private fun findEspnFixture(home: String, away: String): EspnFixture? {
            if (isYouthMatch(home, away) || isWomenMatch(home, away)) return null
            val h = home.lowercase()
            val a = away.lowercase()
            val cHome = canonicalizeTeam(home)
            val cAway = canonicalizeTeam(away)
            for ((_, fixtures) in espnFixturesCache) {
                for (f in fixtures) {
                    val t1 = f.team1.lowercase()
                    val t2 = f.team2.lowercase()
                    val ct1 = canonicalizeTeam(f.team1)
                    val ct2 = canonicalizeTeam(f.team2)

                    val match1 = ((h.contains(t1) || t1.contains(h)) || (cHome.isNotBlank() && (cHome.contains(ct1) || ct1.contains(cHome)))) &&
                                 ((a.contains(t2) || t2.contains(a)) || (cAway.isNotBlank() && (cAway.contains(ct2) || ct2.contains(cAway))))
                    val match2 = ((h.contains(t2) || t2.contains(h)) || (cHome.isNotBlank() && (cHome.contains(ct2) || ct2.contains(cHome)))) &&
                                 ((a.contains(t1) || t1.contains(a)) || (cAway.isNotBlank() && (cAway.contains(ct1) || ct1.contains(cAway))))
                    if (match1 || match2) return f
                }
            }
            return null
        }

        private fun matchEspnFixture(home: String, away: String): String? {
            return findEspnFixture(home, away)?.league
        }

        private fun matchClub(teamName: String, club: String): Boolean {
            val t = teamName.lowercase().trim()
            val c = club.lowercase().trim()
            if (t == c) return true
            if (c.contains(" ")) {
                return t.contains(c)
            }
            return Regex("""\b${Regex.escape(c)}\b""").containsMatchIn(t)
        }

        /**
         * Nhận diện giải đấu:
         * 1. Đối chiếu lịch thi đấu thực tế hôm nay từ ESPN
         * 2. Kiểm tra các môn thể thao nổi bật (F1, Tennis ATP/Grand Slam, NBA, Rugby, American Football)
         * 3. Kiểm tra từ khóa giải đấu trực tiếp trong tiêu đề
         * 4. So sánh CẢ 2 CLB để chắc chắn chứ không chỉ 1 CLB
         */
        @JvmStatic
        fun detectLeague(text: String, homeTeam: String, awayTeam: String): String {
            val key = "$text|$homeTeam|$awayTeam"
            detectLeagueCache[key]?.let { return it }
            val res = detectLeagueInternal(text, homeTeam, awayTeam)
            detectLeagueCache[key] = res
            return res
        }

        private fun detectLeagueInternal(text: String, homeTeam: String, awayTeam: String): String {
            val t = text.lowercase()

            // 1. Kiểm tra các môn thể thao nổi bật được yêu cầu (F1, Tennis Grand Slam/ATP, NBA, Rugby, American Football)
            if (Regex("""\b(f1|formula\s*1|formula\s*one|grand\s*prix|công\s*thức\s*1)\b""", RegexOption.IGNORE_CASE).containsMatchIn(t)) {
                return "F1"
            }
            val isWimbledonFootball = t.contains("afc wimbledon") || t.contains("wimbledon fc") ||
                (t.contains("wimbledon") && (t.contains("blackpool") || t.contains("efl") || t.contains("fa cup") || t.contains("league two") || t.contains("league 2")))
            if (!isWimbledonFootball && (t.contains("grand slam") || t.contains("atp 1000") || t.contains("atp1000") || (t.contains("wimbledon") && !t.contains("afc")) ||
                t.contains("us open") || t.contains("australian open") || t.contains("roland garros") || t.contains("tennis") || t.contains("quần vợt"))) {
                return "TENNIS"
            }
            if (t.contains("nba") || t.contains("bóng rổ nba")) {
                return "NBA"
            }
            if (t.contains("rugby") || t.contains("bóng bầu dục") || t.contains("nations championship") ||
                t.contains("autumn nations") || t.contains("six nations") || t.contains("all blacks") ||
                (t.contains("italy") && t.contains("argentina") && (t.contains("nations") || t.contains("rugby"))) ||
                (t.contains("wales") && t.contains("new zealand") && (t.contains("nations") || t.contains("rugby")))) {
                return "RUGBY"
            }
            if (t.contains("nfl") || t.contains("super bowl") || t.contains("bóng bầu dục mỹ") || t.contains("cfl") ||
                t.contains("ncaaf") || t.contains("us ncaaf") || t.contains("🏈") ||
                (t.contains("ncaa") && !t.contains("soccer") && !t.contains("bóng đá") && !t.contains("basketball"))) {
                return if (t.contains("ncaa")) "NCAAF" else "NFL"
            }

            // Nếu là trận đội trẻ hoặc đội nữ: Tuyệt đối không xếp vào giải đấu hàng đầu của đội chính (UCL, EPL, La Liga...)
            if (isYouthMatch(text, homeTeam, awayTeam) || isWomenMatch(text, homeTeam, awayTeam)) {
                return "OTHER"
            }

            // 2. Đối chiếu lịch thi đấu thực tế hôm nay
            val espnLeague = matchEspnFixture(homeTeam, awayTeam)
            if (espnLeague != null) return espnLeague

            // 3. Kiểm tra trực tiếp tên giải đấu trong tiêu đề
            if ((t.contains("uefa champions") || t.contains("cúp c1") || t.contains("cup c1") || t.contains("champions league")) &&
                !t.contains("afc") && !t.contains("women")) {
                return "UCL"
            }
            if (t.contains("europa league") || t.contains("cúp c2") || t.contains("uel")) return "UEL"
            if (t.contains("conference league") || t.contains("cúp c3") || t.contains("uecl")) return "UECL"
            if (t.contains("premier league") || t.contains("ngoại hạng anh") || t.split(" ").contains("epl")) return "EPL"

            // CONCACAF Nations League (Bắc & Trung Mỹ) - Phải kiểm tra trước UEFA Nations League
            if (t.contains("concacaf nations") || t.contains("concacaf nl") || (t.contains("concacaf") && t.contains("nations"))) {
                return "CONCACAF_NL"
            }

            // UEFA Nations League (Châu Âu)
            if (t.contains("uefa nations") || t.contains("uefa nl") || (t.contains("nations league") && !t.contains("concacaf"))) {
                return "NATIONS_LEAGUE"
            }

            if (t.contains("world cup") || t.contains("wcq") || t.contains("vòng loại world cup") || t.contains("fifa world cup")) return "WC_QUAL"
            if (t.contains("giao hữu") || t.contains("friendly") || t.contains("club friendly") || t.contains("interf")) return "FRIENDLY"
            if (t.contains("fa cup") || t.contains("cúp fa")) return "FA_CUP"
            if (t.contains("carabao") || t.contains("efl cup") || t.contains("cúp liên đoàn")) return "EFL_CUP"
            if (t.contains("efl championship") || t.contains("championship") || t.contains("hạng nhất anh")) return "EFL"
            if (t.contains("league two") || t.contains("league 2") || t.contains("hạng 4 anh") || t.contains("hạng ba anh")) return "LEAGUE_TWO"
            if (t.contains("league one") || t.contains("league 1") || t.contains("hạng 3 anh") || t.contains("hạng nhì anh")) return "LEAGUE_ONE"
            if (t.contains("national league")) return "NATIONAL_LEAGUE"
            if (t.contains("la liga 2") || t.contains("laliga 2") || t.contains("segunda") || t.contains("hypermotion")) return "LALIGA_2"
            if (t.contains("la liga") || t.contains("laliga")) return "LALIGA"

            // Giải VĐQG Brazil (Brasileirão Série A / Série B) - KHÔNG ĐƯỢC NHẬN NHẦM THÀNH SERIE A CỦA Ý
            if (t.contains("brazil") || t.contains("brazilian") || t.contains("brasileir")) {
                if (t.contains("serie b") || t.contains("serie-b") || t.contains("série b")) return "BRAZIL_SERIE_B"
                if (t.contains("serie a") || t.contains("serie-a") || t.contains("série a")) return "BRAZIL_SERIE_A"
                return "BRAZIL"
            }

            // Giải VĐQG Ý (Serie A / Serie B)
            if (t.contains("serie b") && !t.contains("brazil") && !t.contains("ecuador")) return "SERIE_B"
            if ((t.contains("serie a") || t.contains("serie-a")) && !t.contains("brazil") && !t.contains("ecuador") && !t.contains("colombia")) return "SERIE_A"
            if (t.contains("bundesliga 2") || t.contains("2. bundesliga")) return "BUNDESLIGA_2"
            if (t.contains("bundesliga")) return "BUNDESLIGA"
            if (t.contains("ligue 2")) return "LIGUE2"
            if (t.contains("ligue 1") || t.contains("ligue1")) return "LIGUE1"
            if (t.contains("v.league 2") || t.contains("v-league 2") || t.contains("hạng nhất việt nam")) return "V_LEAGUE_2"
            if (t.contains("v.league 1") || t.contains("v-league 1") || t.contains("vleague 1") || t.contains("v.league") || t.contains("vleague")) return "VLEAGUE"
            if (t.contains("copa del rey") || t.contains("cúp nhà vua")) return "COPA_DEL_REY"
            if (t.contains("coppa italia")) return "COPPA_ITALIA"
            if (t.contains("dfb-pokal") || t.contains("dfb pokal")) return "DFB_POKAL"
            if (t.contains("coupe de france")) return "COUPE_DE_FRANCE"
            if (t.contains("afc champions") || t.contains("cúp c1 châu á") || t.contains("afc cl")) return "AFC_CL"
            if (t.contains("asian cup") || t.contains("cúp châu á")) return "ASIAN_CUP"
            if (t.contains("saudi") || t.contains("roshn")) return "SAUDI_LEAGUE"
            if (t.contains("mls")) return "MLS"
            if (t.contains("eredivisie")) return "EREDIVISIE"
            if (t.contains("eerste divisie")) return "EERSTE_DIVISIE"

            // 4. So sánh CẢ 2 CLB để chắc chắn (không nhầm khi chỉ có 1 đội hoặc đội bóng chuyền)
            val h = homeTeam.lowercase()
            val a = awayTeam.lowercase()
            if (h.isNotBlank() && a.isNotBlank()) {
                if (EPL_CLUBS.any { matchClub(h, it) } && EPL_CLUBS.any { matchClub(a, it) }) return "EPL"
                if (LALIGA_CLUBS.any { matchClub(h, it) } && LALIGA_CLUBS.any { matchClub(a, it) }) return "LALIGA"
                if (SERIE_A_CLUBS.any { matchClub(h, it) } && SERIE_A_CLUBS.any { matchClub(a, it) }) return "SERIE_A"
                if (BUNDESLIGA_CLUBS.any { matchClub(h, it) } && BUNDESLIGA_CLUBS.any { matchClub(a, it) }) return "BUNDESLIGA"
                if (LIGUE1_CLUBS.any { matchClub(h, it) } && LIGUE1_CLUBS.any { matchClub(a, it) }) return "LIGUE1"
                if (VLEAGUE_CLUBS.any { matchClub(h, it) } && VLEAGUE_CLUBS.any { matchClub(a, it) }) return "VLEAGUE"
                if (ENGLISH_LOWER_CLUBS.any { matchClub(h, it) } && ENGLISH_LOWER_CLUBS.any { matchClub(a, it) }) return "LEAGUE_TWO"

                // Nhận diện trận đấu giữa hai đội tuyển quốc gia
                val isHNat = NATIONAL_TEAMS.any { matchClub(h, it) }
                val isANat = NATIONAL_TEAMS.any { matchClub(a, it) }
                if (isHNat && isANat) {
                    if (EURO_NATIONS.any { matchClub(h, it) } && EURO_NATIONS.any { matchClub(a, it) }) {
                        return "NATIONS_LEAGUE"
                    }
                    return "WC_QUAL"
                }
            }

            return "OTHER"
        }
    }

    fun clearCache() {
        cachedCategories = null
        lastFetchTimeMs = 0L
        matchGroupsMap.clear()
        sourceIdToMatchMap.clear()
        urlToMatchesMap.clear()
        urlToClearKeyMap.clear()
        canonicalTeamCache.clear()
        teamsAndLeagueCache.clear()
        espnFixturesCache.clear()
        lastEspnFetchTimeMs = 0L
        unmatchedChannelIds.clear()
        detectLeagueCache.clear()
    }

    /**
     * Tự động lấy lịch thi đấu thực tế hôm nay từ ESPN Scoreboard API để đối chiếu lần 2
     */
    fun parseSportsDataJson(jsonStr: String) {
        try {
            val root = JSONObject(jsonStr)
            parseSportsDataJson(root)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    fun parseSportsDataJson(root: JSONObject) {
        try {
            val updatedAtStr = root.optString("updated_at", "").trim()
            if (updatedAtStr.isNotBlank()) {
                try {
                    val sdf = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
                    sdf.timeZone = java.util.TimeZone.getTimeZone("GMT+07:00")
                    jsonUpdatedAtMs = sdf.parse(updatedAtStr)?.time ?: 0L
                } catch (_: Exception) {
                    jsonUpdatedAtMs = 0L
                }
            }
            val fixturesArr = root.optJSONArray("fixtures")
            if (fixturesArr != null) {
                val byLeague = mutableMapOf<String, MutableList<EspnFixture>>()
                for (i in 0 until fixturesArr.length()) {
                    val f = fixturesArr.getJSONObject(i)
                    val t1 = f.optString("home_team", "")
                    val t2 = f.optString("away_team", "")
                    val lg = f.optString("league", "OTHER")
                    val isComp = f.optBoolean("is_completed", false)
                    val state = f.optString("state", "pre")
                    val detail = f.optString("detail", "")
                    if (t1.isNotBlank() && t2.isNotBlank()) {
                        byLeague.getOrPut(lg) { mutableListOf() }.add(
                            EspnFixture(t1, t2, lg, isComp, state, detail)
                        )
                    }
                }
                for ((k, list) in byLeague) {
                    espnFixturesCache[k] = list
                }
            }
            lastEspnFetchTimeMs = System.currentTimeMillis()
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    /**
     * Tối ưu hiệu năng đột phá: Đọc trực tiếp dữ liệu đã gom nhóm sẵn từ thethao-data.json
     * do máy chủ Armbian tính toán (chỉ mất ~2ms trên Android TV, không tốn CPU)
     */
    fun parseSportsCategoriesFromDataJson(root: JSONObject): List<Category> {
        val categories = mutableListOf<Category>()

        val newMatchGroupsMap = ConcurrentHashMap<String, MatchGroup>()
        val newSourceIdToMatchMap = ConcurrentHashMap<String, MatchGroup>()
        val newUrlToMatchesMap = ConcurrentHashMap<String, CopyOnWriteArrayList<MatchGroup>>()
        val newUrlToClearKeyMap = ConcurrentHashMap<String, Pair<String, String>>()

        fun localAddUrlMapping(url: String, mg: MatchGroup) {
            if (url.isBlank()) return
            var list = newUrlToMatchesMap[url]
            if (list == null) {
                val newList = CopyOnWriteArrayList<MatchGroup>()
                val existing = newUrlToMatchesMap.putIfAbsent(url, newList)
                list = existing ?: newList
            }
            if (list.none { it.key == mg.key }) {
                list.add(mg)
            }
        }

        fun localRegisterClearKey(url: String, keyId: String, key: String) {
            if (url.isNotBlank() && keyId.isNotBlank() && key.isNotBlank()) {
                val cleanUrl = url.substringBefore('|').trim()
                newUrlToClearKeyMap[cleanUrl] = Pair(keyId.trim(), key.trim())
            }
        }

        // 1. Cập nhật lịch thi đấu ESPN và bảng xếp hạng
        parseSportsDataJson(root)

        // 2. Danh mục LIVE EVENTS (Trận đấu trực tiếp hôm nay)
        val liveEventsArr = root.optJSONArray("live_events")
        if (liveEventsArr != null && liveEventsArr.length() > 0) {
            val matchesWithRefresh = mutableListOf<Channel>()
            val addedMatches = mutableListOf<MatchGroup>()
            val refreshItem = Channel(
                id = ACTION_REFRESH_SPORTS,
                name = "Cập nhật trận đấu (Bấm OK để tải lại)",
                logoUrl = null,
                streamUrl = "action://refresh_sports",
                groupTitle = CATEGORY_LIVE_EVENTS,
                number = 0
            )
            matchesWithRefresh.add(refreshItem)

            val validLiveItems = mutableListOf<Triple<MatchGroup, String, String>>()

            for (i in 0 until liveEventsArr.length()) {
                val item = liveEventsArr.getJSONObject(i)
                val key = item.optString("key")
                val homeTeam = item.optString("homeTeam")
                val awayTeam = item.optString("awayTeam")
                val homeLogo = item.optString("homeLogo")
                val awayLogo = item.optString("awayLogo")
                val time = item.optString("time")
                val date = item.optString("date")
                val timestamp = item.optLong("timestamp")
                val league = item.optString("league")
                val leagueName = item.optString("leagueName")
                val logo = item.optString("logo")
                val isOngoing = item.optBoolean("isOngoing", false)
                val isCompleted = item.optBoolean("isCompleted", false)
                val displayTitle = item.optString("displayTitle")

                val srcArr = item.optJSONArray("sources")
                val sourceChannels = mutableListOf<Channel>()
                if (srcArr != null) {
                    for (s in 0 until srcArr.length()) {
                        val sObj = srcArr.getJSONObject(s)
                        val sName = sObj.optString("name")
                        val sUrl = sObj.optString("url")
                        val sLogo = sObj.optString("logo").ifBlank { null }
                        val sGroup = sObj.optString("group")
                        val clearKeyObj = sObj.optJSONObject("clearKey")
                        val drmKid = clearKeyObj?.optString("keyId")?.ifBlank { null }
                        val drmK = clearKeyObj?.optString("key")?.ifBlank { null }
                        if (drmKid != null && drmK != null) {
                            localRegisterClearKey(sUrl, drmKid, drmK)
                        }
                        sourceChannels.add(
                            Channel(
                                id = "src_${key}_${s}_${sUrl.hashCode()}",
                                name = sName,
                                logoUrl = sLogo,
                                streamUrl = sUrl,
                                groupTitle = sGroup,
                                number = s + 1,
                                drmScheme = if (drmKid != null && drmK != null) "clearkey" else null,
                                drmKeyId = drmKid,
                                drmKey = drmK
                            )
                        )
                    }
                }

                // Khử trùng lặp trận đấu (loại bỏ triệt để 1 trận đấu hiển thị 2 thẻ)
                val curH = canonicalizeTeam(homeTeam)
                val curA = canonicalizeTeam(awayTeam)
                val existingMg = addedMatches.firstOrNull { existing ->
                    val eH = canonicalizeTeam(existing.homeTeam)
                    val eA = canonicalizeTeam(existing.awayTeam)
                    isMatchBetweenTeams(curH, curA, eH, eA) &&
                        (time == "LIVE" || existing.time == "LIVE" || Math.abs(timestamp - existing.timestamp) <= 120 * 60 * 1000L)
                }
                if (existingMg != null) {
                    for (src in sourceChannels) {
                        if (existingMg.sources.none { it.streamUrl == src.streamUrl }) {
                            existingMg.sources.add(src)
                        }
                        newSourceIdToMatchMap[src.id] = existingMg
                        localAddUrlMapping(src.streamUrl, existingMg)
                    }
                    continue
                }

                // Xác định động trạng thái isCompleted và isOngoing theo API và thời gian thực
                val espnFix = findEspnFixture(homeTeam, awayTeam)
                val nowTimestamp = System.currentTimeMillis()
                val isJsonFresh = (jsonUpdatedAtMs > 0L) && (nowTimestamp - jsonUpdatedAtMs <= 45 * 60 * 1000L)
                var resolvedCompleted = isCompleted
                var resolvedOngoing = isOngoing

                if (espnFix != null) {
                    val detail = espnFix.detail.uppercase()
                    val isEspnFt = espnFix.isCompleted || espnFix.state == "post" || detail.contains("FT") ||
                        detail.contains("FINAL") || detail.contains("AET") || detail.contains("AP") ||
                        detail.contains("POSTPONED") || detail.contains("CANCELED") || detail.contains("CANCELLED")
                    if (isEspnFt) {
                        resolvedCompleted = true
                        resolvedOngoing = false
                    } else if (espnFix.state == "in" || detail.contains("'") || detail.contains("HT")) {
                        val maxLiveDur = if (isJsonFresh) 165 * 60 * 1000L else 140 * 60 * 1000L
                        if (timestamp > 0 && nowTimestamp - timestamp > maxLiveDur) {
                            resolvedCompleted = true
                            resolvedOngoing = false
                        } else {
                            resolvedCompleted = false
                            resolvedOngoing = isJsonFresh || (timestamp <= 0 || nowTimestamp >= timestamp - 15 * 60 * 1000L)
                        }
                    } else if (timestamp > 0) {
                        if (nowTimestamp - timestamp > 140 * 60 * 1000L) {
                            resolvedCompleted = true
                            resolvedOngoing = false
                        } else {
                            resolvedCompleted = false
                            resolvedOngoing = (nowTimestamp >= timestamp - 15 * 60 * 1000L)
                        }
                    }
                } else if (timestamp > 0) {
                    // Không có trên API tỉ số: Dùng mốc fallback 140 phút
                    if (nowTimestamp - timestamp > 140 * 60 * 1000L) {
                        resolvedCompleted = true
                        resolvedOngoing = false
                    } else if (nowTimestamp >= timestamp - 15 * 60 * 1000L) {
                        resolvedOngoing = true
                    } else {
                        resolvedOngoing = false
                    }
                } else if (time == "LIVE" && !resolvedCompleted) {
                    resolvedOngoing = true
                }

                var cleanLeagueName = leagueName.replace("🌐 Trực tiếp", "").replace("Trực tiếp", "").trim()
                if (cleanLeagueName.isBlank() || cleanLeagueName.equals("OTHER", ignoreCase = true)) {
                    val detectedLg = detectLeague("$homeTeam vs $awayTeam", homeTeam, awayTeam)
                    cleanLeagueName = LEAGUE_LABELS[detectedLg] ?: "Bóng đá Quốc tế"
                }

                val mg = MatchGroup(
                    key = key,
                    homeTeam = homeTeam.ifBlank { "Đội nhà" },
                    awayTeam = awayTeam.ifBlank { "Đội khách" },
                    time = time,
                    date = date,
                    timestamp = timestamp,
                    league = league,
                    leagueName = cleanLeagueName,
                    sources = sourceChannels,
                    isCompleted = resolvedCompleted,
                    isOngoing = resolvedOngoing,
                    homeLogo = homeLogo,
                    awayLogo = awayLogo
                )
                addedMatches.add(mg)
                newMatchGroupsMap[key] = mg
                val matchKeyVal = item.optString("match_key", key)
                if (matchKeyVal.isNotBlank()) {
                    newMatchGroupsMap[matchKeyVal] = mg
                }
                val canonKey = "${canonicalizeTeam(mg.homeTeam)}_vs_${canonicalizeTeam(mg.awayTeam)}"
                newMatchGroupsMap[canonKey] = mg
                newMatchGroupsMap["${canonicalizeTeam(mg.awayTeam)}_vs_${canonicalizeTeam(mg.homeTeam)}"] = mg
                for (src in sourceChannels) {
                    newSourceIdToMatchMap[src.id] = mg
                    localAddUrlMapping(src.streamUrl, mg)
                }

                // Chỉ hiển thị những trận chưa kết thúc (Full-time)
                if (!resolvedCompleted) {
                    val matchName = if (displayTitle.isNotBlank()) {
                        displayTitle
                    } else {
                        val initialIcon = when (league.uppercase()) {
                            "F1" -> "🏎️"
                            "TENNIS" -> "🎾"
                            "NBA", "BASKETBALL" -> "🏀"
                            "VOLLEYBALL" -> "🏐"
                            "HANDBALL" -> "🤾"
                            "HOCKEY" -> "🏒"
                            "BILLIARDS" -> "🎱"
                            "RUGBY" -> "🏉"
                            "NFL", "NCAAF" -> "🏈"
                            "MMA" -> "🥊"
                            "OTHER_SPORT" -> "🏆"
                            else -> if (resolvedOngoing) "🔴" else "⚽"
                        }
                        val sportIcon = if (initialIcon == "⚽" || initialIcon == "🔴") {
                            if (sourceChannels.any { it.name.contains("🏈") } || cleanLeagueName.contains("NCAA", ignoreCase = true) || cleanLeagueName.contains("Bầu dục", ignoreCase = true) || displayTitle.contains("🏈")) "🏈"
                            else if (sourceChannels.any { it.name.contains("🏉") } || cleanLeagueName.contains("Rugby", ignoreCase = true) || displayTitle.contains("🏉")) "🏉"
                            else if (sourceChannels.any { it.name.contains("🏐") } || cleanLeagueName.contains("Bóng chuyền", ignoreCase = true) || displayTitle.contains("🏐")) "🏐"
                            else if (sourceChannels.any { it.name.contains("🤾") } || cleanLeagueName.contains("Bóng ném", ignoreCase = true) || cleanLeagueName.contains("Handball", ignoreCase = true) || displayTitle.contains("🤾")) "🤾"
                            else if (sourceChannels.any { it.name.contains("🏀") } || cleanLeagueName.contains("Bóng rổ", ignoreCase = true) || displayTitle.contains("🏀")) "🏀"
                            else if (sourceChannels.any { it.name.contains("🏒") } || displayTitle.contains("🏒")) "🏒"
                            else if (sourceChannels.any { it.name.contains("🎱") } || displayTitle.contains("🎱")) "🎱"
                            else initialIcon
                        } else initialIcon
                        val timePart = if (date.isNotBlank()) "[$time $date]" else "[$time]"
                        if (awayTeam.isNotBlank()) "$sportIcon $timePart $homeTeam vs $awayTeam" else "$sportIcon $timePart $homeTeam"
                    }
                    val leagueLogoUri = if (logo.isNotBlank()) logo else getLeagueLogoUri(league)
                    validLiveItems.add(Triple(mg, matchName, leagueLogoUri))
                }
            }

            // YÊU CẦU: Live Events CHỈ hiển thị những giải đấu ưu tiên như từ đầu mới làm app quy định
            val allTopLeagues = listOf(
                "UCL", "EPL", "VLEAGUE", "LALIGA", "SERIE_A", "BUNDESLIGA", "LIGUE1",
                "WORLD_CUP", "EURO", "COPA_AMERICA", "ASIAN_CUP", "WC_QUAL", "NATIONS_LEAGUE", "UEL", "UECL", "AFC_CL",
                "F1", "NBA", "TENNIS", "RUGBY", "NFL", "NCAAF", "MMA",
                "FA_CUP", "EFL_CUP"
            )
            fun getPrioIdx(lg: String): Int {
                val idx = allTopLeagues.indexOf(lg.uppercase())
                return if (idx >= 0) idx else 999
            }

            // 1. TẤT CẢ CÁC TRẬN ĐANG LIVE (isOngoing == True) LUÔN ĐƯỢC XẾP LÊN ĐẦU
            // Trong các trận LIVE: Ưu tiên các giải đấu hàng đầu lên trước, rồi đến timestamp
            val liveMatches = validLiveItems.filter { it.first.isOngoing }.sortedWith(
                compareBy(
                    { getPrioIdx(it.first.league) },
                    { it.first.timestamp }
                )
            )

            // 2. CÁC TRẬN CHƯA ĐÁ (SẮP DIỄN RA) HIỂN THỊ PHÍA SAU CÁC TRẬN LIVE
            // Ưu tiên theo thời gian diễn ra gần nhất trước (hôm nay trước ngày mai), cùng giờ thì ưu tiên giải hàng đầu
            val upcomingMatches = validLiveItems.filter { !it.first.isOngoing }
            val upcomingPriority = upcomingMatches.filter { getPrioIdx(it.first.league) < 999 }
            val upcomingOther = upcomingMatches.filter { getPrioIdx(it.first.league) >= 999 }
            val upcomingSorted = (if (upcomingPriority.isNotEmpty()) upcomingPriority else upcomingOther).sortedWith(
                compareBy(
                    { it.first.timestamp },
                    { getPrioIdx(it.first.league) }
                )
            )

            val targetMatches = mutableListOf<Triple<MatchGroup, String, String>>()
            targetMatches.addAll(liveMatches)
            targetMatches.addAll(upcomingSorted)

            targetMatches.forEachIndexed { idx, item ->
                val mg = item.first
                val matchName = item.second
                val leagueLogoUri = item.third
                matchesWithRefresh.add(
                    Channel(
                        id = "match_${mg.key}",
                        name = matchName,
                        logoUrl = leagueLogoUri,
                        streamUrl = "match://${mg.key}",
                        groupTitle = CATEGORY_LIVE_EVENTS,
                        number = idx + 1
                    )
                )
            }

            if (matchesWithRefresh.size > 1) {
                categories.add(Category(CATEGORY_LIVE_EVENTS, matchesWithRefresh))
            }
        }

        // 3. Danh mục theo nguồn phát (Chuối Chiên, Gà Vàng, F4K Sport, Xôi Chè...)
        val sourceGroupsArr = root.optJSONArray("source_groups")
        if (sourceGroupsArr != null) {
            for (g in 0 until sourceGroupsArr.length()) {
                val gObj = sourceGroupsArr.getJSONObject(g)
                val gName = gObj.optString("name")
                // Loại bỏ Live Events khỏi source groups (đã có ở mục 2)
                if (gName.contains("Live Events", ignoreCase = true)) {
                    continue
                }
                val chArr = gObj.optJSONArray("channels")
                val channels = mutableListOf<Channel>()
                if (chArr != null) {
                    for (c in 0 until chArr.length()) {
                        val cObj = chArr.getJSONObject(c)
                        val cName = cObj.optString("name")
                        val cUrl = cObj.optString("url")
                        val cLogo = cObj.optString("logo").ifBlank { null }
                        val cGroup = cObj.optString("group", gName)
                        val cNum = cObj.optInt("number", c + 1)
                        val clearKeyObj = cObj.optJSONObject("clearKey")
                        val drmKid = clearKeyObj?.optString("keyId")?.ifBlank { null }
                        val drmK = clearKeyObj?.optString("key")?.ifBlank { null }
                        if (drmKid != null && drmK != null) {
                            localRegisterClearKey(cUrl, drmKid, drmK)
                        }
                        val ch = Channel(
                            id = "src_${gName.hashCode()}_$c",
                            name = cName,
                            logoUrl = cLogo,
                            streamUrl = cUrl,
                            groupTitle = cGroup,
                            number = cNum,
                            drmScheme = if (drmKid != null && drmK != null) "clearkey" else null,
                            drmKeyId = drmKid,
                            drmKey = drmK
                        )
                        channels.add(ch)
                        val cleanUrl = cUrl.substringBefore('|').trim()
                        val matchKey = cObj.optString("match_key", "")
                        var matchedMg = if (matchKey.isNotEmpty()) newMatchGroupsMap[matchKey] else null
                        if (matchedMg == null) {
                            matchedMg = newUrlToMatchesMap[cUrl]?.firstOrNull()
                                ?: newUrlToMatchesMap[cleanUrl]?.firstOrNull()
                                ?: newMatchGroupsMap[cName]
                        }

                        if (matchedMg == null) {
                            val (h, a, _) = extractTeamsAndLeague(cName)
                            val cH = canonicalizeTeam(h)
                            val cA = canonicalizeTeam(a)
                            if (cH.length >= 3 && cA.length >= 3) {
                                matchedMg = newMatchGroupsMap["${cH}_vs_${cA}"]
                                    ?: newMatchGroupsMap["${cA}_vs_${cH}"]
                                    ?: newMatchGroupsMap.values.firstOrNull { mg ->
                                        val mgH = canonicalizeTeam(mg.homeTeam)
                                        val mgA = canonicalizeTeam(mg.awayTeam)
                                        isMatchBetweenTeams(cH, cA, mgH, mgA)
                                    }
                            }
                        }

                        if (matchedMg != null) {
                            newSourceIdToMatchMap[ch.id] = matchedMg
                            localAddUrlMapping(cUrl, matchedMg)
                            if (cleanUrl != cUrl) {
                                localAddUrlMapping(cleanUrl, matchedMg)
                            }
                            if (matchedMg.sources.none { it.streamUrl == ch.streamUrl }) {
                                matchedMg.sources.add(ch)
                            }
                        }
                    }
                }
                if (channels.isNotEmpty()) {
                    categories.add(Category(gName, channels))
                }
            }
        }

        // Hoàn tất phân tích dữ liệu: Hoán đổi bản đồ đồng thời (Atomic swap) để UI không bị gián đoạn hay mất dữ liệu
        matchGroupsMap.clear()
        matchGroupsMap.putAll(newMatchGroupsMap)
        sourceIdToMatchMap.clear()
        sourceIdToMatchMap.putAll(newSourceIdToMatchMap)
        urlToMatchesMap.clear()
        urlToMatchesMap.putAll(newUrlToMatchesMap)
        urlToClearKeyMap.clear()
        urlToClearKeyMap.putAll(newUrlToClearKeyMap)
        unmatchedChannelIds.clear()
        detectLeagueCache.clear()

        return categories
    }

    /**
     * Lấy ngay danh sách thể thao từ RAM hoặc bộ nhớ đệm cache file trên đĩa (< 3ms)
     * Giúp mở tab Thể thao lên là hiển thị tức thì, không bị trống hay giật lag.
     */
    fun getCachedSportsCategories(): List<Category> {
        cachedCategories?.let { if (it.isNotEmpty()) return it }
        val dataCacheFile = File(context.cacheDir, "thethao_data_cache.json")
        if (dataCacheFile.exists() && dataCacheFile.length() > 200L) {
            try {
                val jsonStr = dataCacheFile.readText(Charsets.UTF_8)
                val root = JSONObject(jsonStr)
                val list = parseSportsCategoriesFromDataJson(root)
                if (list.isNotEmpty()) {
                    cachedCategories = list
                    lastFetchTimeMs = System.currentTimeMillis()
                    return list
                }
            } catch (e: Exception) {}
        }
        // Fallback đọc assets thethao-data.json tích hợp sẵn trong APK nếu chưa có cache
        try {
            context.assets.open("thethao-data.json").use { input ->
                val jsonStr = input.bufferedReader(Charsets.UTF_8).readText()
                val root = JSONObject(jsonStr)
                val list = parseSportsCategoriesFromDataJson(root)
                if (list.isNotEmpty()) {
                    cachedCategories = list
                    return list
                }
            }
        } catch (e: Exception) {}
        return emptyList()
    }

    private fun loadLocalSportsDataJson(): Boolean {
        val f = File(context.cacheDir, "thethao_data_cache.json")
        if (f.exists() && f.length() > 0L) {
            try {
                val jsonStr = f.readText(Charsets.UTF_8)
                parseSportsDataJson(jsonStr)
                return true
            } catch (e: Exception) {}
        }
        return false
    }

    /**
     * Lấy URI logo của giải đấu thay vì logo của luồng
     */
    fun getLeagueLogoUri(league: String): String {
        val resName = when (league) {
            "UCL" -> "ic_league_ucl"
            "EPL" -> "ic_league_epl"
            "VLEAGUE" -> "ic_league_vleague"
            "LALIGA" -> "ic_league_laliga"
            "BUNDESLIGA" -> "ic_league_bundesliga"
            "SERIE_A" -> "ic_league_seriea"
            "LIGUE1" -> "ic_league_ligue1"
            "F1" -> "ic_league_f1"
            "TENNIS" -> "ic_league_tennis"
            "NBA" -> "ic_league_nba"
            else -> "ic_nav_sports"
        }
        return "android.resource://${context.packageName}/drawable/$resName"
    }

    /**
     * Tách tên 2 đội và nhận diện giải đấu từ tiêu đề luồng (dùng cho mọi nguồn TV/Thể thao)
     */
    fun extractTeamsAndLeague(rawName: String): Triple<String, String, String> {
        teamsAndLeagueCache[rawName]?.let { return it }
        val cleaned = cleanTeamName(rawName)
        val vsRegex = Regex("""\s+(?:vs|Vs|VS)\s+""")
        val (homeTeam, awayTeam, compPrefix) = if (cleaned.contains(vsRegex)) {
            val vsMatch = cleaned.split(vsRegex, 2)
            val leftPart = vsMatch[0].trim()
            val away = if (vsMatch.size >= 2) vsMatch[1].trim() else ""
            val subParts = leftPart.split(Regex("""(?:\s+[-–—]\s+|\s*:\s+)"""))
            if (subParts.size >= 2) {
                Triple(subParts.last().trim(), away, subParts.dropLast(1).joinToString(" ").trim())
            } else {
                Triple(leftPart, away, "")
            }
        } else {
            val dashParts = cleaned.split(Regex("""\s+[-–—]\s+"""))
            if (dashParts.size >= 3) {
                Triple(dashParts[1].trim(), dashParts[2].trim(), dashParts[0].trim())
            } else if (dashParts.size == 2) {
                Triple(dashParts[0].trim(), dashParts[1].trim(), "")
            } else {
                Triple(cleaned.trim(), "", "")
            }
        }
        val lg = detectLeague(if (compPrefix.isNotEmpty()) "$rawName $compPrefix" else rawName, homeTeam, awayTeam)
        val result = Triple(homeTeam, awayTeam, lg)
        teamsAndLeagueCache[rawName] = result
        return result
    }

    /**
     * Lọc các môn thể thao: Giữ bóng đá, F1, Quần vợt (ATP/Grand Slam), Bóng rổ NBA
     * Loại bỏ bóng đá nữ, bóng chuyền 🏐, bóng bàn 🏓, cầu lông 🏸, bida 🎱
     */
    private fun isEligibleSportsMatch(name: String, groupTitle: String): Boolean {
        if (isWomenMatch(name, groupTitle) || isYouthMatch(name, groupTitle)) {
            return false
        }
        val nonSports = listOf("🏐", "🏸", "🏓", "🎱", "🥊", "🥋", "🏒", "bóng chuyền", "bóng bàn", "cầu lông")
        if (nonSports.any { name.contains(it) || groupTitle.contains(it, ignoreCase = true) }) {
            return false
        }
        return true
    }

    /**
     * Trích xuất chính xác thời điểm thi đấu từ tiêu đề luồng (HH:mm dd/MM)
     * Tự động xử lý qua nửa đêm (cross-midnight) cho các trận rạng sáng
     */
    fun parseMatchDateTime(name: String): Calendar? {
        val dateMatch = Regex("""\b(\d{1,2})[/-](\d{1,2})\b""").find(name)
        val timeMatch = Regex("""\b(\d{1,2}):(\d{2})\b""").find(name)

        val now = Calendar.getInstance()
        val curYear = now.get(Calendar.YEAR)
        val curMonth = now.get(Calendar.MONTH) + 1
        val curDay = now.get(Calendar.DAY_OF_MONTH)
        val curHour = now.get(Calendar.HOUR_OF_DAY)

        val hour = timeMatch?.groupValues?.get(1)?.toIntOrNull()
        val minute = timeMatch?.groupValues?.get(2)?.toIntOrNull() ?: 0

        if (dateMatch != null) {
            val d = dateMatch.groupValues[1].toIntOrNull() ?: curDay
            val m = dateMatch.groupValues[2].toIntOrNull() ?: curMonth
            var y = curYear
            if (curMonth == 12 && m == 1) y++
            if (curMonth == 1 && m == 12) y--

            return Calendar.getInstance().apply {
                set(Calendar.YEAR, y)
                set(Calendar.MONTH, m - 1)
                set(Calendar.DAY_OF_MONTH, d)
                set(Calendar.HOUR_OF_DAY, hour ?: 12)
                set(Calendar.MINUTE, minute)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }
        } else if (hour != null) {
            val cal = Calendar.getInstance().apply {
                set(Calendar.HOUR_OF_DAY, hour)
                set(Calendar.MINUTE, minute)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }
            // Trận đá đêm muộn (20h - 23h) khi đang ở rạng sáng (0h - 5h) => lùi về ngày hôm qua
            if (curHour in 0..5 && hour in 20..23) {
                cal.add(Calendar.DAY_OF_MONTH, -1)
            }
            // Trận đá rạng sáng (0h - 5h) khi đang ở đêm muộn (20h - 23h) => tiến tới ngày mai
            else if (curHour in 20..23 && hour in 0..5) {
                cal.add(Calendar.DAY_OF_MONTH, 1)
            }
            return cal
        }
        return null
    }

    /**
     * Kiểm tra trạng thái trận đấu:
     * - Trận đang diễn ra hoặc vừa mới đá xong (<= 3.5 tiếng từ khi bắt đầu)
     * - Trận sắp diễn ra trong vòng 48 tiếng tới (hôm nay và ngày mai)
     */
    private fun isDateTodayOrUpcoming(name: String): Boolean {
        val matchCal = parseMatchDateTime(name) ?: return true
        val matchTimeMs = matchCal.timeInMillis
        val nowMs = System.currentTimeMillis()
        val diffMs = nowMs - matchTimeMs

        // Trận đã diễn ra (kickoff trước hoặc bằng hiện tại):
        if (diffMs >= 0) {
            // Vẫn giữ lại nếu chưa quá 3.5 tiếng (trận đang diễn ra hoặc vừa kết thúc)
            return diffMs <= (3.5 * 3600 * 1000L).toLong()
        }

        // Trận sắp diễn ra trong tương lai (diffMs < 0):
        val futureHours = (-diffMs) / (1000.0 * 3600.0)
        return futureHours <= 48.0
    }

    /**
     * Làm sạch tiêu đề trận đấu để gom nhóm đồng nhất 100%
     */
    private fun cleanTeamName(name: String): String {
        var s = name
        // 1. Xóa emoji
        s = s.replace(Regex("""[\u2600-\u26ff\u2700-\u27bf\uD83C-\uDBFF\uDC00-\uDFFF]"""), "")
        // 2. Xóa các khối ngoặc vuông [18:30], [hls], [geo], [hls 2]
        s = s.replace(Regex("""\[[^\]]*\]"""), "")
        // 3. Xóa các khối ngoặc đơn (BLV ...), (Lưu Bang), (TIGER), (HD2)
        s = s.replace(Regex("""\([^\)]*\)"""), "")
        // 4. Xóa ngày tháng dd/MM hoặc dd-MM
        s = s.replace(Regex("""\b\d{1,2}[/-]\d{1,2}\b"""), "")
        // 5. Xóa giờ thi đấu HH:mm
        s = s.replace(Regex("""\b\d{1,2}:\d{2}\b"""), "")
        // 6. Xóa tên nhà cung cấp / website (có hoặc không có dấu gạch ngang, có hoặc không có chữ TV)
        s = s.replace(Regex("""(?i)(?:-|\s)?\s*(?:Chuối Chiên|Gà Vàng|Xôi Lạc|Cà Khịa|TQM|Cola|Bia Ôm|Phá Làng|Vua Sân Cỏ|S8|Khô Gà|Giờ Vàng|Sao Kê|Xôi Gấc|Tiếu Lâm|Xôi Chè|Film4k|Film 4k|F4K Sport|F4K|Antsports|TV360|SocoLive|FPT Play|K\+|VTVcab|Vebo|Mitom)(?:\s+TV)?\b"""), "")
        // 7. Xóa các từ phụ trợ kỹ thuật và tiền tố CLB
        s = s.replace(Regex("""(?i)\b(CLB|FC|CF|S\.S\.|AC|AS|FK|RC|CA|Stade|Olympique|Calcio|hls|geo|hd|fhd|sd|4k|live)\b\.?"""), "")
        // 8. Cắt các ký tự phân cách ở đầu và cuối chuỗi
        s = s.replace(Regex("""^[^\p{L}\p{N}]+|[^\p{L}\p{N}]+$"""), "")
        return s.replace(Regex("""\s+"""), " ").trim()
    }

    /**
     * Tải danh sách trực tiếp thể thao từ máy chủ Armbian Hub & GitHub (thethao-data.json / thethao.m3u).
     * Áp dụng Stale-While-Revalidate: Trả về ngay lập tức dữ liệu cache nếu có (< 2ms),
     * sau đó cập nhật dữ liệu mới từ máy chủ mạng mà không gây đơ/lag UI.
     */
    suspend fun getSportsCategories(forceRefresh: Boolean = false): List<Category> =
        withContext(Dispatchers.IO) {
            val now = System.currentTimeMillis()
            val dataCacheFile = File(context.cacheDir, "thethao_data_cache.json")
            val cacheFile = File(context.cacheDir, "thethao_sports_cache.m3u")
            val baseSportsUrl = prefs.sportsPlaylistUrl.ifBlank { DEFAULT_SPORTS_URL }

            // 1. Trả về ngay lập tức nếu không ép tải lại và dữ liệu trong RAM còn mới (< 10 phút)
            if (!forceRefresh && cachedCategories != null && cachedCategories!!.isNotEmpty() && (now - lastFetchTimeMs < 10 * 60 * 1000L)) {
                return@withContext cachedCategories!!
            }

            // 2. Nạp từ cache đĩa tức thì nếu RAM chưa có và không ép tải lại (< 3ms)
            if (!forceRefresh && dataCacheFile.exists() && dataCacheFile.length() > 200L && (now - dataCacheFile.lastModified() < 30 * 60 * 1000L)) {
                try {
                    val jsonStr = dataCacheFile.readText(Charsets.UTF_8)
                    val root = JSONObject(jsonStr)
                    val list = parseSportsCategoriesFromDataJson(root)
                    if (list.isNotEmpty()) {
                        cachedCategories = list
                        lastFetchTimeMs = now
                        return@withContext list
                    }
                } catch (e: Exception) {}
            }

            // 3. TẢI TỪ MẠNG (Armbian Hub 10.0.0.222:8080 & GitHub CDN)
            val updatedList = refreshSportsDataFromNetwork(dataCacheFile, cacheFile, baseSportsUrl)
            if (updatedList.isNotEmpty()) {
                cachedCategories = updatedList
                lastFetchTimeMs = System.currentTimeMillis()
                return@withContext updatedList
            }

            // 4. Nếu mạng lỗi/mất kết nối: Dùng cache đĩa JSON làm phương án cứu trợ offline
            if (dataCacheFile.exists() && dataCacheFile.length() > 200L) {
                try {
                    val jsonStr = dataCacheFile.readText(Charsets.UTF_8)
                    val root = JSONObject(jsonStr)
                    val list = parseSportsCategoriesFromDataJson(root)
                    if (list.isNotEmpty()) {
                        cachedCategories = list
                        lastFetchTimeMs = now
                        return@withContext list
                    }
                } catch (e: Exception) {}
            }

            // 5. Fallback cuối cùng nếu cả dữ liệu mạng và cache JSON đều thất bại: parse file M3U cũ
            if (cacheFile.exists() && cacheFile.length() > 0L) {
                val fallbackList = parseSportsCategoriesFromFile(cacheFile, baseSportsUrl)
                if (fallbackList.isNotEmpty()) {
                    cachedCategories = fallbackList
                    lastFetchTimeMs = System.currentTimeMillis()
                    return@withContext fallbackList
                }
            }

            cachedCategories ?: emptyList()
        }

    private suspend fun refreshSportsDataFromNetwork(
        dataCacheFile: File,
        m3uCacheFile: File,
        baseSportsUrl: String
    ): List<Category> = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val fastClient = httpClient.newBuilder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .build()

        // 1. Tải thethao-data.json (chứa sẵn live_events, source_groups, fixtures, standings do Armbian tính toán)
        // Ưu tiên số 1: Máy chủ nội bộ Armbian Hub (10.0.0.222:8080) siêu tốc (< 2ms) giống Samsung Tizen TV
        val dataUrls = mutableListOf<String>().apply {
            add("http://10.0.0.222:8080/data/thethao-data.json?_ts=$now")
            addAll(GitHubCdnHelper.buildFallbackUrls("https://raw.githubusercontent.com/ndkhoams/iptv/main/thethao-data.json?_ts=$now"))
        }

        val dataTempFile = File(context.cacheDir, "thethao_data_cache.tmp")
        for (u in dataUrls) {
            try {
                val req = Request.Builder()
                    .url(u)
                    .header("User-Agent", CHROME_UA)
                    .header("Cache-Control", "no-cache")
                    .build()
                val resp = fastClient.newCall(req).execute()
                if (resp.isSuccessful) {
                    val bytes = resp.body?.bytes()
                    if (bytes != null && bytes.size > 200) {
                        FileOutputStream(dataTempFile).use { it.write(bytes) }
                        dataTempFile.renameTo(dataCacheFile)
                        val jsonStr = String(bytes, Charsets.UTF_8)
                        val root = JSONObject(jsonStr)
                        val parsed = parseSportsCategoriesFromDataJson(root)
                        if (parsed.isNotEmpty()) {
                            return@withContext parsed
                        }
                    }
                }
            } catch (e: Exception) {
                // Thử URL CDN tiếp theo
            }
        }

        // 2. Nếu không tải được thethao-data.json, mới fallback tải thethao.m3u (ưu tiên Armbian Hub nội bộ)
        val timestampedBaseUrl = if (baseSportsUrl.contains("?")) "$baseSportsUrl&_ts=$now" else "$baseSportsUrl?_ts=$now"
        val m3uUrls = mutableListOf<String>().apply {
            add("http://10.0.0.222:8080/data/thethao.m3u?_ts=$now")
            addAll(GitHubCdnHelper.buildFallbackUrls(timestampedBaseUrl))
        }
        val m3uTempFile = File(context.cacheDir, "thethao_sports_cache.tmp")
        for (u in m3uUrls) {
            try {
                val request = Request.Builder()
                    .url(u)
                    .header("User-Agent", CHROME_UA)
                    .header("Cache-Control", "no-cache")
                    .build()
                val response = fastClient.newCall(request).execute()
                if (response.isSuccessful) {
                    val bodyBytes = response.body?.bytes()
                    if (bodyBytes != null && bodyBytes.size > 500) {
                        FileOutputStream(m3uTempFile).use { it.write(bodyBytes) }
                        m3uTempFile.renameTo(m3uCacheFile)
                        val parsedM3u = parseSportsCategoriesFromFile(m3uCacheFile, baseSportsUrl)
                        if (parsedM3u.isNotEmpty()) {
                            return@withContext parsedM3u
                        }
                    }
                }
            } catch (e: Exception) {
                // Thử tiếp URL
            }
        }

        emptyList()
    }

    private fun parseSportsCategoriesFromFile(cacheFile: File, sportsUrl: String): List<Category> {
        if (!cacheFile.exists() || cacheFile.length() == 0L) return emptyList()
        if (espnFixturesCache.isEmpty()) {
            loadLocalSportsDataJson()
        }

        return try {
            val rawChannels = FileInputStream(cacheFile).use { input ->
                M3UParser.parse(input, baseUrl = sportsUrl)
            }

            val channels = rawChannels.filter {
                !it.streamUrl.contains("/refresh") && it.streamUrl.isNotBlank()
            }

            if (channels.isEmpty()) return emptyList()

            val matchChannels = channels.filter {
                !it.groupTitle.contains("QUỐC TẾ", ignoreCase = true) &&
                !it.name.contains("[24/7]", ignoreCase = true) &&
                isEligibleSportsMatch(it.name, it.groupTitle) &&
                isDateTodayOrUpcoming(it.name)
            }

            val categories = mutableListOf<Category>()

            if (matchChannels.isNotEmpty()) {
                val grouped = LinkedHashMap<String, MatchGroup>()

                for (ch in matchChannels) {
                    val rawName = ch.name
                    val cleaned = cleanTeamName(rawName)
                    val timeMatch = Regex("""\b(\d{1,2}:\d{2})\b""").find(rawName)
                    val timeStr = timeMatch?.groupValues?.get(1) ?: "LIVE"

                    val matchCal = parseMatchDateTime(rawName) ?: Calendar.getInstance()
                    val matchTimestamp = if (timeStr == "LIVE") System.currentTimeMillis() else matchCal.timeInMillis
                    val mDay = matchCal.get(Calendar.DAY_OF_MONTH)
                    val mMonth = matchCal.get(Calendar.MONTH) + 1
                    val dateStr = String.format("%02d/%02d", mDay, mMonth)

                    val vsRegex = Regex("""\s+(?:vs|Vs|VS)\s+""")
                    val (rawHome, rawAway, compPrefix) = if (cleaned.contains(vsRegex)) {
                        val vsMatch = cleaned.split(vsRegex, 2)
                        val leftPart = vsMatch[0].trim()
                        val away = if (vsMatch.size >= 2) vsMatch[1].trim() else ""
                        val subParts = leftPart.split(Regex("""(?:\s+[-–—]\s+|\s*:\s+)"""))
                        if (subParts.size >= 2) {
                            Triple(subParts.last().trim(), away, subParts.dropLast(1).joinToString(" ").trim())
                        } else {
                            Triple(leftPart, away, "")
                        }
                    } else {
                        val dashParts = cleaned.split(Regex("""\s+[-–—]\s+"""))
                        if (dashParts.size >= 3) {
                            Triple(dashParts[1].trim(), dashParts[2].trim(), dashParts[0].trim())
                        } else if (dashParts.size == 2) {
                            Triple(dashParts[0].trim(), dashParts[1].trim(), "")
                        } else {
                            Triple(cleaned.trim(), "", "")
                        }
                    }
                    val homeTeam = rawHome.replace(Regex("""(?i)^\s*(?:đội tuyển quốc gia|đội tuyển|đtqg|đt|tuyển)\s+"""), "").trim()
                    val awayTeam = rawAway.replace(Regex("""(?i)^\s*(?:đội tuyển quốc gia|đội tuyển|đtqg|đt|tuyển)\s+"""), "").trim()

                    if (isWomenMatch(rawName, homeTeam, awayTeam) || isYouthMatch(rawName, homeTeam, awayTeam)) {
                        continue
                    }

                    val isExplicitFt = Regex("""\b(FT|FINAL|KẾT THÚC)\b""", RegexOption.IGNORE_CASE).containsMatchIn(rawName)
                    val espnFix = findEspnFixture(homeTeam, awayTeam)
                    val nowTimestamp = System.currentTimeMillis()

                    var isCompleted = false
                    var isOngoing = false

                    if (isExplicitFt) {
                        isCompleted = true
                        isOngoing = false
                    } else if (espnFix != null) {
                        val detail = espnFix.detail.uppercase()
                        val isEspnFt = espnFix.isCompleted || espnFix.state == "post" || detail.contains("FT") || detail.contains("FINAL") || detail.contains("AET") || detail.contains("AP")
                        if (isEspnFt) {
                            isCompleted = true
                            isOngoing = false
                        } else if (espnFix.state == "in" || detail.contains("'") || detail.contains("HT")) {
                            isCompleted = false
                            isOngoing = true
                        } else if (espnFix.state == "pre") {
                            isCompleted = false
                            isOngoing = matchTimestamp > 0 && (nowTimestamp >= matchTimestamp - 15 * 60 * 1000L)
                        }
                    } else {
                        // Không có trên API tỉ số: Dùng mốc fallback 140 phút
                        if (matchTimestamp > 0) {
                            if (nowTimestamp - matchTimestamp > 140 * 60 * 1000L) {
                                isCompleted = true
                                isOngoing = false
                            } else if (nowTimestamp >= matchTimestamp - 15 * 60 * 1000L) {
                                isOngoing = true
                            }
                        }
                    }
                    if (timeStr == "LIVE" && !isCompleted) {
                        isOngoing = true
                    }

                    val cHome = canonicalizeTeam(homeTeam)
                    val cAway = canonicalizeTeam(awayTeam)
                    val normKey = if (cAway.isNotBlank()) {
                        "${dateStr}_${timeStr}_${listOf(cHome, cAway).sorted().joinToString("_")}"
                    } else {
                        "${dateStr}_${timeStr}_$cHome"
                    }

                    val existing = grouped[normKey] ?: grouped.values.firstOrNull { gm ->
                        val gmH = canonicalizeTeam(gm.homeTeam)
                        val gmA = canonicalizeTeam(gm.awayTeam)
                        isMatchBetweenTeams(cHome, cAway, gmH, gmA) &&
                            (timeStr == "LIVE" || gm.time == "LIVE" || Math.abs(matchTimestamp - gm.timestamp) <= 120 * 60 * 1000L)
                    }
                    if (existing != null) {
                        if (existing.sources.none { it.streamUrl == ch.streamUrl }) {
                            existing.sources.add(ch)
                        }
                        val newOngoing = existing.isOngoing || isOngoing
                        val newCompleted = existing.isCompleted || isCompleted
                        var updated = existing.copy(isOngoing = newOngoing, isCompleted = newCompleted)
                        if (existing.league == "OTHER") {
                            val lg = detectLeague(rawName, existing.homeTeam, existing.awayTeam)
                            if (lg != "OTHER") {
                                updated = updated.copy(
                                    league = lg,
                                    leagueName = LEAGUE_LABELS[lg] ?: "Bóng đá Quốc tế"
                                )
                            }
                        }
                        grouped[normKey] = updated
                    } else {
                        val lg = detectLeague(rawName, homeTeam, awayTeam)
                        val lgName = LEAGUE_LABELS[lg] ?: "Bóng đá Quốc tế"
                        val group = MatchGroup(
                            key = normKey,
                            homeTeam = homeTeam.ifBlank { "Đội nhà" },
                            awayTeam = awayTeam.ifBlank { "Đội khách" },
                            time = timeStr,
                            date = dateStr,
                            timestamp = matchTimestamp,
                            league = lg,
                            leagueName = lgName,
                            sources = mutableListOf(ch),
                            isCompleted = isCompleted,
                            isOngoing = isOngoing
                        )
                        grouped[normKey] = group
                    }
                }

                // Yêu cầu 3: Lọc bỏ toàn bộ các trận đã kết thúc (FULL-TIME) ra khỏi danh sách
                val validMatches = grouped.values.filter { !it.isCompleted }

                // Tách thành:
                // 1. Giải bóng đá ưu tiên (chỉ đội chính, không lấy đội U hay đội nữ)
                val priorityMatches = validMatches.filter {
                    it.league in PRIORITY_LEAGUES && !isYouthMatch(it.homeTeam, it.awayTeam) && !isWomenMatch(it.homeTeam, it.awayTeam)
                }
                val allTopLeagues = listOf(
                    "UCL", "EPL", "VLEAGUE", "LALIGA", "SERIE_A", "BUNDESLIGA", "LIGUE1",
                    "WORLD_CUP", "EURO", "COPA_AMERICA", "ASIAN_CUP", "WC_QUAL", "NATIONS_LEAGUE", "UEL", "UECL", "AFC_CL",
                    "F1", "NBA", "TENNIS", "RUGBY", "NFL", "NCAAF", "MMA",
                    "FA_CUP", "EFL_CUP"
                )
                fun getPrioIdx(lg: String): Int {
                    val idx = allTopLeagues.indexOf(lg.uppercase())
                    return if (idx >= 0) idx else 999
                }

                // 1. TẤT CẢ CÁC TRẬN ĐANG LIVE (isOngoing == True) LUÔN ĐƯỢC XẾP LÊN ĐẦU
                val liveMatches = validMatches.filter { it.isOngoing }.sortedWith(
                    compareBy(
                        { getPrioIdx(it.league) },
                        { it.timestamp }
                    )
                )

                // 2. CÁC TRẬN CHƯA ĐÁ (SẮP DIỄN RA) HIỂN THỊ PHÍA SAU CÁC TRẬN LIVE
                val upcomingMatches = validMatches.filter { !it.isOngoing }
                val upcomingPriority = upcomingMatches.filter { getPrioIdx(it.league) < 999 }
                val upcomingOther = upcomingMatches.filter { getPrioIdx(it.league) >= 999 }
                val upcomingSorted = (if (upcomingPriority.isNotEmpty()) upcomingPriority else upcomingOther).sortedWith(
                    compareBy(
                        { it.timestamp },
                        { getPrioIdx(it.league) }
                    )
                )

                val targetMatches = mutableListOf<MatchGroup>()
                targetMatches.addAll(liveMatches)
                targetMatches.addAll(upcomingSorted)

                // Lưu vào cache Map để MatchSourcesDialog và Web Remote truy xuất khi click
                for (m in grouped.values) {
                    matchGroupsMap[m.key] = m
                    for (src in m.sources) {
                        sourceIdToMatchMap[src.id] = m
                        addUrlMapping(src.streamUrl, m)
                    }
                }

                val matchesWithRefresh = mutableListOf<Channel>()
                val refreshItem = Channel(
                    id = ACTION_REFRESH_SPORTS,
                    name = "Cập nhật trận đấu (Bấm OK để tải lại)",
                    logoUrl = null,
                    streamUrl = "action://refresh_sports",
                    groupTitle = CATEGORY_LIVE_EVENTS,
                    number = 0
                )
                matchesWithRefresh.add(refreshItem)

                // Yêu cầu 6: Không ghi cờ quốc gia và tên giải ở đằng sau tên 2 đội ở LIVE EVENTS, chỉ cần ghi thời gian và 2 đội tham gia
                targetMatches.forEachIndexed { idx, mg ->
                    val ongoing = mg.isOngoing
                    val initialIcon = when (mg.league.uppercase()) {
                        "F1" -> "🏎️"
                        "TENNIS" -> "🎾"
                        "NBA" -> "🏀"
                        "RUGBY" -> "🏉"
                        "NFL", "NCAAF" -> "🏈"
                        "MMA" -> "🥊"
                        else -> if (ongoing) "🔴" else "⚽"
                    }
                    val sportIcon = if (initialIcon == "⚽" || initialIcon == "🔴") {
                        if (mg.sources.any { it.name.contains("🏈") } || mg.leagueName.contains("NCAA", ignoreCase = true) || mg.leagueName.contains("Bầu dục", ignoreCase = true)) "🏈"
                        else if (mg.sources.any { it.name.contains("🏉") } || mg.leagueName.contains("Rugby", ignoreCase = true)) "🏉"
                        else initialIcon
                    } else initialIcon
                    val timePart = if (mg.date.isNotBlank()) "[${mg.time} ${mg.date}]" else "[${mg.time}]"
                    val matchName = if (mg.awayTeam.isNotBlank()) {
                        "$sportIcon $timePart ${mg.homeTeam} vs ${mg.awayTeam}"
                    } else {
                        "$sportIcon $timePart ${mg.homeTeam}"
                    }
                    val leagueLogoUri = getLeagueLogoUri(mg.league)
                    val matchChannel = Channel(
                        id = "match_${mg.key}",
                        name = matchName,
                        logoUrl = leagueLogoUri,
                        streamUrl = "match://${mg.key}",
                        groupTitle = CATEGORY_LIVE_EVENTS,
                        number = idx + 1
                    )
                    matchesWithRefresh.add(matchChannel)
                }

                categories.add(Category(CATEGORY_LIVE_EVENTS, matchesWithRefresh))
            }

            // Yêu cầu 4: Đã loại bỏ mục SPORT 24/7 TV ra khỏi mục trực tiếp thể thao

            // Các nhóm theo nguồn: "🍌 Chuối Chiên TV", "🐔 Gà Vàng / Tiếu Lâm", "🌶️ Cà Khịa TV", ...
            val groupedBySource = channels.groupBy { it.groupTitle }
            for ((groupName, groupList) in groupedBySource) {
                if (groupName.isNotBlank() &&
                    !groupName.contains("LIVE EVENTS", ignoreCase = true) &&
                    !groupName.contains("Film4k", ignoreCase = true) &&
                    !groupName.contains("F4K Sport", ignoreCase = true) &&
                    !groupName.contains("TRỰC TIẾP", ignoreCase = true) &&
                    !groupName.contains("SPORT 24/7", ignoreCase = true) &&
                    !groupName.contains("QUỐC TẾ", ignoreCase = true)) {
                    groupList.forEachIndexed { idx, ch -> ch.number = idx + 1 }
                    categories.add(Category(groupName, groupList.toMutableList()))
                }
            }

            categories
        } catch (e: Exception) {
            emptyList()
        }
    }

    suspend fun resolveLiveStreamUrl(rawUrl: String): String = withContext(Dispatchers.IO) {
        rawUrl
    }
}
