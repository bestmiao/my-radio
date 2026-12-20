package com.mm.radio.data

import android.util.Log
import com.mm.radio.model.Station
import org.json.JSONArray
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Radio Browser API（免费，无需 key，数据库 CC0）。
 * https://www.radio-browser.info/
 * 自动更新源：台单每 6 小时整点（00:00 / 06:00 / 12:00 / 18:00）刷新，
 * 回前台/跨整点补刷（调度见 StationRepository），结果存本地。
 * 每天一次的是查软件新版（AppUpdateChecker），不要混。
 */
object RadioBrowserApi {
    private const val TAG = "RadioBrowserApi"
    private const val BASE = "https://de1.api.radio-browser.info"
    private const val USER_AGENT = "MusicRadio/1.0"
    private const val CONNECT_TIMEOUT = 10_000
    private const val READ_TIMEOUT = 15_000

    private fun get(path: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(BASE + path).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Accept", "application/json")
                connectTimeout = CONNECT_TIMEOUT
                readTimeout = READ_TIMEOUT
            }
            if (conn.responseCode != HttpURLConnection.HTTP_OK) {
                Log.w(TAG, "GET $path -> ${conn.responseCode}")
                return null
            }
            BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
        } catch (e: Exception) {
            Log.w(TAG, "GET $path failed: ${e.message}")
            null
        } finally {
            conn?.disconnect()
        }
    }

    /** 本次拉取中 Radio Browser 判定已失效的流地址（归一化后）：供合并时清掉一直失效的内置台。 */
    private val deadUrls = LinkedHashSet<String>()

    /** 本次 fetchAllStations() 拉到的失效流地址（快照）。 */
    fun deadStreamUrls(): Set<String> = LinkedHashSet(deadUrls)

    /** 流地址归一化（与 StationRepository.normalizeUrl 同规则）：host 小写 + 去协议/查询串/尾部斜杠，端口保留。 */
    private fun normalizeDeadUrl(url: String): String {
        val raw = url.trim().lowercase()
        return try {
            val u = java.net.URI(raw)
            val host = u.host ?: return raw.substringAfter("://").split("?")[0].trimEnd('/')
            val port = if (u.port != -1) ":${u.port}" else ""
            val path = (u.path ?: "").trimEnd('/')
            "$host$port$path"
        } catch (e: Exception) {
            raw.substringAfter("://").split("?")[0].trimEnd('/')
        }
    }

    /** 把一条 API 记录转成 Station；lastcheckok 必须为 1 才会保留。 */
    private fun parseStation(obj: org.json.JSONObject): Station? {
        return try {
            val url = obj.optString("url_resolved").ifEmpty { obj.optString("url") }.trim()
            if (obj.optInt("lastcheckok", 0) != 1) {
                // 失效的流记下来：合并时据此清掉一直失效的内置台
                if (url.isNotEmpty() && !url.contains("wsSession=")) deadUrls.add(normalizeDeadUrl(url))
                return null
            }
            val uuid = obj.optString("stationuuid").ifEmpty { return null }
            val name = obj.optString("name").trim().ifEmpty { return null }
            if (url.isEmpty()) return null
            // 单次会话令牌地址会过期，不能当备用源
            if (url.contains("wsSession=")) return null
            val language = obj.optString("language").lowercase()
            val tags = obj.optString("tags").lowercase()
            val country = obj.optString("country")
            // 新闻台一律不要（2026-12-07 用户要求过滤新闻）：
            // 只看 tags 不够——CCTV-13 新闻 tags 为空、环球资讯 tags 只有 "radio"，
            // 靠 tags 的 isNonMusicTags 根本拦不住，所以台名也要查。
            if (isNewsStation(name, tags, url)) return null
            val tagList = tags.split(",").map { it.trim() }.filter { it.isNotEmpty() }
            // 其他分类（2026-12-18 哥哥定）：只放故事/相声/情感 + 4 个国语新闻台，其余不要加。
            // 注意 tags 里 "storytelling" 本身在 NON_MUSIC_TAGS 里，所以必须先判其他、
            // 再走下面的 isNonMusicTags，否则故事台会被当非音乐台丢掉。
            // 只收中文台（语言中文/粤语，或国家是中国/香港/台湾），外语故事台不收。
            val isChinese = language.contains("chinese") || language.contains("cantonese") ||
                language.contains("mandarin") ||
                country == "China" || country == "Hong Kong" || country == "Taiwan"
            val isOther = isChinese && isOtherAllowed(name) &&
                tagList.none { it in MUSIC_TAGS }
            if (isOther) {
                return Station(
                    uuid = uuid, name = name, category = Station.CAT_OTHER,
                    urls = listOf(url), bitrate = obj.optInt("bitrate", 0),
                    codec = obj.optString("codec"), fromApi = true,
                    favicon = obj.optString("favicon"),
                )
            }
            // 只收音乐台（2026-12-06 用户要求）：tags 里有明确非音乐标签
            // （news/talk/sports/宗教等）且没有任何音乐标签 → 丢弃。
            // tags 为空 → 保留（tags 稀疏，不能靠猜删台）——但新闻台已在上面按台名拦过。
            if (isNonMusicTags(tags)) return null
            // 分类（2026-12-06 定，2026-12-07 取消纯音乐，2026-12-07 国语改名中文）：中文 / 日韩 / 欧美 / 其他。
            // 器乐/古典/爵士等不再单分一类，按语言/国家归类；中文含粤语 + 海外华语；其余归欧美。
            val category = when {
                language.contains("japanese") || language.contains("korean") ||
                    tags.contains("j-pop") || tags.contains("jpop") ||
                    tags.contains("k-pop") || tags.contains("kpop") ||
                    tags.contains("anime") -> Station.CAT_JP_KR
                language.contains("cantonese") || language.contains("chinese") ||
                    tags.contains("cantonese") || tags.contains("mandopop") ||
                    tags.contains("c-pop") -> Station.CAT_MANDARIN
                country == "China" || country == "Hong Kong" || country == "Taiwan" -> Station.CAT_MANDARIN
                else -> Station.CAT_WESTERN
            }
            Station(
                uuid = uuid,
                name = name,
                category = category,
                urls = listOf(url),
                bitrate = obj.optInt("bitrate", 0),
                codec = obj.optString("codec"),
                fromApi = true,
                favicon = obj.optString("favicon"),
            )
        } catch (e: Exception) {
            Log.w(TAG, "parse station failed: ${e.message}")
            null
        }
    }

    private fun parseList(json: String?): List<Station> {
        if (json.isNullOrBlank()) return emptyList()
        val out = ArrayList<Station>()
        return try {
            val arr = JSONArray(json)
            for (i in 0 until arr.length()) {
                parseStation(arr.getJSONObject(i))?.let { out.add(it) }
            }
            out
        } catch (e: Exception) {
            Log.w(TAG, "parse list failed: ${e.message}")
            emptyList()
        }
    }

    /** 其他分类只收故事/相声/情感 + 4 个国语新闻台（2026-12-18 哥哥定）：台名命中才算，
     *  音乐台不算（如情感摇滚）。刷新归类与读缓存清旧台（StationRepository.isExcluded）共用。 */
    fun isOtherAllowed(name: String): Boolean {
        if (isAllowedNewsStation(name)) return true
        if (isAllowedEmotionStation(name)) return true
        if (name.contains("摇滚") || name.contains("音乐")) return false
        return name.contains("故事") || name.contains("评书") || name.contains("悬疑") ||
            name.contains("相声") || name.contains("情感")
    }

    /** 新闻白名单（2026-12-18 哥哥定）：只加这 4 个国语新闻台（只国语、不听政治、不要国内的），
     *  其余新闻台一律不加。繁简/英文异名都认，刷新合并靠台名/流地址去重，不会重复。 */
    fun isAllowedNewsStation(name: String): Boolean {
        val n = name.lowercase().replace(" ", "")
        return n.contains("capital958") || n.contains("普通话台") || n.contains("普通話台") ||
            n.contains("putonghua") || n.contains("警察广播") || n.contains("警察廣播") ||
            n.contains("中广新闻") || n.contains("中廣新聞")
    }

    /** 情感白名单（2026-12-18 哥哥定情感类多加几个）：台名不含「情感」二字的这 3 个国语
     *  情感/深夜倾诉/生活谈话台放行进其他，其余不加。刷新合并靠台名/流地址去重。 */
    fun isAllowedEmotionStation(name: String): Boolean {
        val n = name.lowercase().replace(" ", "").replace("·", "")
        return n.contains("越夜越动听") || n.contains("都市女性广播") || n == "988fm"
    }

    /** 新闻判断：tags 或台名命中新闻关键词即新闻台。台名也要查——
     *  1.0.5 的教训：CCTV-13 新闻（伴音）tags 为空、环球资讯 tags 只有 "radio"，
     *  只看 tags 的 isNonMusicTags 拦不住；且旧缓存里的新闻台读进来时也不再过滤，
     *  所以这里和 StationRepository.isExcluded 共用同一判断。 */
    fun isNewsStation(name: String, tagsLower: String, url: String = ""): Boolean {
        if (url.contains("wsSession=")) return true // 单次会话令牌地址永不过缓存（顺带拦下）
        if (isAllowedNewsStation(name)) return false // 哥哥定的 4 个国语新闻台放行
        val tags = tagsLower.split(",").map { it.trim() }.filter { it.isNotEmpty() }
        if (tags.any { it in NEWS_TAGS }) return true
        val n = name.lowercase()
        if (NEWS_NAME_KEYWORDS.any { n.contains(it) }) return true
        return false
    }

    /** 新闻类标签（多词标签按逗号切分后的整词匹配）。 */
    private val NEWS_TAGS = setOf(
        "news", "information", "business", "traffic", "politics", "political",
        "weather", "full service", "economic news", "world news", "news talk",
    )
    /** 台名里的新闻关键词（小写匹配，"news" 用于 REPLAY NEWS - 中文这类英文名）。 */
    private val NEWS_NAME_KEYWORDS = listOf(
        "新闻", "资讯", "时政", "交通", "经济", "综合", "news",
    )

    /** 非音乐判断（tags 小写串）：有非音乐标签且无任何音乐标签 → 非音乐。 */
    fun isNonMusicTags(tagsLower: String): Boolean {
        if (tagsLower.isBlank()) return false
        val tags = tagsLower.split(",").map { it.trim() }.filter { it.isNotEmpty() }
        if (tags.any { it in MUSIC_TAGS }) return false
        return tags.any { it in NON_MUSIC_TAGS }
    }

    /** 明确的非音乐标签。 */
    private val NON_MUSIC_TAGS = setOf(
        "news", "talk", "sports", "sport", "religion", "religious",
        "christian", "islamic", "politics", "political", "weather",
        "traffic", "drama", "comedy", "education", "educational",
        "kids", "children", "storytelling", "audiobook", "podcast",
        "business", "finance", "health", "science", "information",
        "lifestyle", "full service",
    )
    /** 音乐标签；命中任一即当音乐台。 */
    private val MUSIC_TAGS = setOf(
        "music", "pop", "rock", "jazz", "classical", "dance",
        "electronic", "hip-hop", "hiphop", "r&b", "soul", "country",
        "folk", "metal", "punk", "indie", "k-pop", "kpop", "j-pop",
        "jpop", "anime", "mandopop", "cantopop", "c-pop", "cpop",
        "oldies", "hits", "top 40", "top40", "chillout", "ambient",
        "instrumental", "lounge", "latin", "reggae", "blues", "disco",
        "house", "techno", "trance", "edm", "lofi", "lo-fi",
        "soundtrack", "christmas", "world", "bollywood", "asian",
        "chinese pop", "hong kong music", "japanese music",
        "korean music", "taiwanese pop", "entertainment",
    )

    /** 拉中文台（国语 + 粤语），按点击量排序，各取前 200。 */
    fun fetchChineseStations(): List<Station> {
        val list = ArrayList<Station>()
        list += parseList(get("/json/stations/bylanguage/chinese?order=clickcount&reverse=true&limit=200"))
        list += parseList(get("/json/stations/bylanguage/cantonese?order=clickcount&reverse=true&limit=200"))
        // 按 uuid 去重，保留点击量高的（先返回的优先）
        return list.distinctBy { it.uuid }
    }

    /** 拉英文音乐台（取前 100，过滤为音乐类）。 */
    fun fetchEnglishStations(): List<Station> {
        val list = parseList(get("/json/stations/bylanguage/english?order=clickcount&reverse=true&limit=100"))
        return list.distinctBy { it.uuid }
    }

    /** 拉日韩台：日语 + 韩语 + k-pop / j-pop 标签。 */
    fun fetchJapaneseKoreanStations(): List<Station> {
        val list = ArrayList<Station>()
        list += parseList(get("/json/stations/bylanguage/japanese?order=clickcount&reverse=true&limit=100"))
        list += parseList(get("/json/stations/bylanguage/korean?order=clickcount&reverse=true&limit=100"))
        list += parseList(get("/json/stations/bytag/k-pop?order=clickcount&reverse=true&limit=50"))
        list += parseList(get("/json/stations/bytag/j-pop?order=clickcount&reverse=true&limit=50"))
        return list.distinctBy { it.uuid }
    }

    /** 拉故事/相声/情感类台（其他分类用）：按标签 + 按台名搜，parseStation 里再归类过滤。 */
    fun fetchOtherStations(): List<Station> {
        val list = ArrayList<Station>()
        list += parseList(get("/json/stations/bytag/crosstalk?order=clickcount&reverse=true&limit=50"))
        list += parseList(get("/json/stations/bytag/storytelling?order=clickcount&reverse=true&limit=100"))
        for (q in listOf("相声", "评书", "故事", "情感", "越夜越动听", "都市女性", "988")) {
            val enc = URLEncoder.encode(q, "UTF-8")
            list += parseList(get("/json/stations/byname/$enc?order=clickcount&reverse=true&limit=50"))
        }
        return list.distinctBy { it.uuid }
    }

    /** 一次拉全部分类（自动更新用）。 */
    fun fetchAllStations(): List<Station> {
        deadUrls.clear()
        val list = ArrayList<Station>()
        list += fetchChineseStations()
        list += fetchEnglishStations()
        list += fetchJapaneseKoreanStations()
        list += fetchOtherStations()
        return list.distinctBy { it.uuid }
    }

    /** 按台名搜同名台，取全部 url_resolved 做备用源（自动换源用）。 */
    fun fetchAlternates(name: String): List<String> {
        val q = URLEncoder.encode(name, "UTF-8")
        val json = get("/json/stations/search?name=$q&order=clickcount&reverse=true") ?: return emptyList()
        val out = ArrayList<String>()
        return try {
            val arr = JSONArray(json)
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                if (obj.optInt("lastcheckok", 0) != 1) continue
                val url = obj.optString("url_resolved").ifEmpty { obj.optString("url") }.trim()
                if (url.isNotEmpty() && !url.contains("wsSession=") && url !in out) out.add(url)
            }
            out
        } catch (e: Exception) {
            Log.w(TAG, "fetchAlternates failed: ${e.message}")
            emptyList()
        }
    }
}
