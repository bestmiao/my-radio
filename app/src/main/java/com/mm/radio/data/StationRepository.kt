package com.mm.radio.data

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.mm.radio.model.Station
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 台单仓库：内置台 + 本地缓存的 API 台单合并；收藏夹用 SharedPreferences 存 uuid。
 * 自动更新：每 6 小时一次，整点 00:00 / 06:00 / 12:00 / 18:00。启动、回前台、
 * 前台跨整点时都查：上次成功更新在最近一个整点之前，就在后台拉 Radio Browser，
 * 合并后写缓存；失败静默，下次查到再试。
 */
class StationRepository(private val context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences("radio_prefs", Context.MODE_PRIVATE)
    private val cacheFile = File(context.filesDir, "stations_cache.json")

    // 1.0.33 卡顿优化：台单进程内共享。以前每次 new Repository 都在主线程重跑一遍
    // 内置台去重（正则归一化），切上一台/下一台、回前台都卡一下；现在首个实例算好后共享。
    @Volatile
    var stations: List<Station> = sharedStations ?: dedupeStations(SeedStations.all).also { sharedStations = it }
        private set

    @Volatile
    var lastUpdated: Long = prefs.getLong(KEY_LAST_UPDATED, 0L)
        private set

    /** 收藏的 uuid 集合 */
    fun favorites(): Set<String> =
        prefs.getStringSet(KEY_FAVORITES, emptySet())?.toSet() ?: emptySet()

    fun isFavorite(uuid: String): Boolean = favorites().contains(uuid)

    fun setFavorite(uuid: String, fav: Boolean) {
        val set = favorites().toMutableSet()
        if (fav) set.add(uuid) else set.remove(uuid)
        prefs.edit().putStringSet(KEY_FAVORITES, set).apply()
    }

    /** 启动时调用：先读缓存，再决定是否后台刷新。回调在主线程触发。 */
    fun load(onStationsChanged: () -> Unit) {
        if (cacheLoaded) {
            onStationsChanged()
            refreshIfDue(onStationsChanged)
            return
        }
        // 读缓存文件+解析+去重放后台，不占启动主线程（1.0.33）；先用内置台显示
        onStationsChanged()
        Thread {
            loadCache()
            cacheLoaded = true
            sharedStations = stations
            onStationsChanged()
            refreshIfDue(onStationsChanged)
        }.start()
    }

    /**
     * 到 6 小时整点（00:00 / 06:00 / 12:00 / 18:00）就后台刷新台单。
     * 启动时查一次还不够：App 在后台放过整点再回来，Activity 不重建、
     * load() 不再走，所以回前台（onStart）和前台跨整点时都要再查这里。
     */
    fun refreshIfDue(onStationsChanged: () -> Unit) {
        if (isRefreshDue()) {
            refreshInBackground(onStationsChanged)
        }
    }

    /** 距下一个 6 小时整点还有多少毫秒（前台定时复查用，至少 1 秒）。 */
    fun millisUntilNextBoundary(nowMs: Long = System.currentTimeMillis()): Long {
        val windowHours = (REFRESH_INTERVAL_MS / 3_600_000L).toInt()
        val next = java.util.Calendar.getInstance().apply {
            timeInMillis = nowMs
            set(java.util.Calendar.HOUR_OF_DAY, (get(java.util.Calendar.HOUR_OF_DAY) / windowHours + 1) * windowHours)
            set(java.util.Calendar.MINUTE, 0)
            set(java.util.Calendar.SECOND, 5)
            set(java.util.Calendar.MILLISECOND, 0)
        }.timeInMillis
        return (next - nowMs).coerceAtLeast(1_000L)
    }

    /**
     * 到刷新的时间了吗：上次成功刷新是否在最近一个 6 小时整点边界（00:00 / 06:00 / 12:00 / 18:00）之前。
     * 每天最多刷 4 次；失败不记时间（lastUpdated 只在刷新成功后写），下次启动再试。
     * 用设备本地时区的整点（用户要求“从凌晨 00:00 开始”）。
     */
    private fun isRefreshDue(nowMs: Long = System.currentTimeMillis()): Boolean {
        val windowHours = (REFRESH_INTERVAL_MS / 3_600_000L).toInt()
        val boundary = java.util.Calendar.getInstance().apply {
            timeInMillis = nowMs
            set(java.util.Calendar.HOUR_OF_DAY, (get(java.util.Calendar.HOUR_OF_DAY) / windowHours) * windowHours)
            set(java.util.Calendar.MINUTE, 0)
            set(java.util.Calendar.SECOND, 0)
            set(java.util.Calendar.MILLISECOND, 0)
        }.timeInMillis
        return lastUpdated < boundary
    }

    @Volatile
    private var refreshing = false

    fun refreshInBackground(onStationsChanged: () -> Unit) {
        // 回前台复查可能和启动刷新撞上，只跑一个，免得重复拉接口
        synchronized(this) {
            if (refreshing) return
            refreshing = true
        }
        Thread {
            try {
                val apiStations = RadioBrowserApi.fetchAllStations()
                if (apiStations.isEmpty()) {
                    Log.w(TAG, "API returned no stations, keep current list")
                    return@Thread
                }
                // 一直失效的内置台去掉：全部候选地址都被 Radio Browser 判定失效，
                // 且上次刷新时也已失效（连续两次确认，避免一次误判删掉好台）。
                // 只清确认失效的；API 没返回的台不作判断，留着。
                val deadUrls = RadioBrowserApi.deadStreamUrls()
                val deadOnce = prefs.getStringSet(KEY_DEAD_ONCE, emptySet())?.toSet() ?: emptySet()
                val allDeadUuids = SeedStations.all.filter { s ->
                    s.urls.isNotEmpty() && s.urls.all { normalizeUrl(it) in deadUrls }
                }.map { it.uuid }.toSet()
                val toRemove = allDeadUuids.intersect(deadOnce)
                if (toRemove.isNotEmpty()) {
                    // 收藏里也一起清掉，免得 喜欢 里留着点不开的空条目
                    val favs = favorites().toMutableSet()
                    if (favs.removeAll(toRemove)) {
                        prefs.edit().putStringSet(KEY_FAVORITES, favs).apply()
                    }
                    Log.i(TAG, "Removed persistently dead seed stations: $toRemove")
                }
                prefs.edit().putStringSet(KEY_DEAD_ONCE, allDeadUuids).apply()
                val seeds = SeedStations.all.filterNot { it.uuid in toRemove }
                val merged = merge(seeds, apiStations)
                stations = merged
                sharedStations = merged
                cacheLoaded = true
                saveCache(merged)
                lastUpdated = System.currentTimeMillis()
                prefs.edit().putLong(KEY_LAST_UPDATED, lastUpdated).apply()
                onStationsChanged()
                Log.i(TAG, "Refreshed stations: ${merged.size} total (${apiStations.size} from API)")
            } catch (e: Exception) {
                Log.w(TAG, "Refresh failed: ${e.message}")
            } finally {
                refreshing = false
            }
        }.start()
    }

    /**
     * 排除规则（刷新/缓存/内置都走这里）：
     * 地域排除名单（BlockedStations，中国大陆/香港播不了的台）。
     * 新闻台：按台名 + 地址判断（RadioBrowserApi.isNewsStation），刷新和读缓存都拦——
     * 1.0.5 的教训：旧缓存里的新闻台（1.0.3 加过滤之前合并进来的）读进来时从不过滤，
     * 一直留到现在；从 1.0.6 起，读缓存时也按同一规则清掉。
     * 非音乐台在 RadioBrowserApi.parseStation 里就拦住了（Station 不存 tags），
     * 内置台则在 SeedStations.kt 里人工审计过；码率不再设限
     * （≥128 kbps 硬规则已于 2026-12-06 取消）。
     */
    private fun isExcluded(s: Station): Boolean {
        if (BlockedStations.isBlocked(s)) return true
        if (RadioBrowserApi.isNewsStation(s.name, "", s.primaryUrl)) return true
        if (s.urls.any { it.contains("wsSession=") }) return true
        // 其他分类只留故事/相声/情感（2026-12-18）：旧缓存里的文艺/曲艺等台读进来就清掉
        if (s.category == Station.CAT_OTHER && !RadioBrowserApi.isOtherAllowed(s.name)) return true
        return false
    }

    /**
     * 合并 + 自动去重（刷新电台时处理，2026-12-17 1.0.14 加强）：
     * 同一个台只留一条，判定认四样——uuid、归一化台名（含繁简/画质后缀/别名表）、
     * 归一化流地址、以及合并过程中登记的别名（API 拉回的异名/异址都登记到保留条目上，
     * 后面再来同别名的条目也能认出来，不再攒出第三条）。
     * 名字命中 A、地址命中 B 时 A/B 是同一个台，传递合并成一条（优先保留内置台）。
     * 被合并掉的条目若在收藏里，收藏自动迁到保留条目，不丢喜欢、也不留重复。
     * 内置台之间、API 台之间、内置与 API 之间都走同一套判定；排除名单永远不进列表。
     */
    private fun merge(seed: List<Station>, api: List<Station>): List<Station> =
        dedupeMerge(seed, api.map { it.copy(category = Station.normalizeCategory(it.category)) })

    /** 列表内去重（读缓存 / 内置台用）：与刷新合并同一套判定，旧缓存里的重复读进来就清掉。 */
    private fun dedupeStations(list: List<Station>): List<Station> = dedupeMerge(list, emptyList())

    private fun dedupeMerge(first: List<Station>, second: List<Station>): List<Station> {
        val kept = LinkedHashMap<String, Station>()
        val byName = HashMap<String, String>() // 归一化台名/别名 -> 保留条目 uuid
        val byUrl = HashMap<String, String>()  // 归一化流地址 -> 保留条目 uuid
        val remap = HashMap<String, String>()  // 被合并掉的 uuid -> 保留条目 uuid（收藏迁移用）

        fun registerAliases(uuid: String, name: String, urls: List<String>) {
            byName[normalizeNameKey(name)] = uuid
            for (u in urls) byUrl[normalizeUrl(u)] = uuid
        }

        for (incoming in first + second) {
            if (isExcluded(incoming)) continue
            if (incoming.urls.isEmpty()) continue
            val candidates = LinkedHashSet<String>()
            byName[normalizeNameKey(incoming.name)]?.let { candidates.add(it) }
            for (u in incoming.urls) byUrl[normalizeUrl(u)]?.let { candidates.add(it) }
            if (kept.containsKey(incoming.uuid)) candidates.add(incoming.uuid)
            if (candidates.isEmpty()) {
                kept[incoming.uuid] = incoming
                registerAliases(incoming.uuid, incoming.name, incoming.urls)
                continue
            }
            // 保留条目：优先内置台，其次先到的
            val targetUuid = candidates.firstOrNull { it.startsWith("seed-") } ?: candidates.first()
            var target = kept.getValue(targetUuid)
            val allUrls = ArrayList(target.urls)
            for (otherUuid in candidates) {
                if (otherUuid == targetUuid) continue
                val other = kept.remove(otherUuid) ?: continue
                allUrls.addAll(other.urls)
                if (target.favicon.isEmpty() && other.favicon.isNotEmpty()) {
                    target = target.copy(favicon = other.favicon)
                }
                if (target.bitrate == 0 && other.bitrate > 0) {
                    target = target.copy(bitrate = other.bitrate)
                }
                registerAliases(targetUuid, other.name, other.urls)
                remap[otherUuid] = targetUuid
            }
            allUrls.addAll(incoming.urls)
            if (target.favicon.isEmpty() && incoming.favicon.isNotEmpty()) {
                target = target.copy(favicon = incoming.favicon)
            }
            if (target.bitrate == 0 && incoming.bitrate > 0) {
                target = target.copy(bitrate = incoming.bitrate)
            }
            // 候选地址按归一化地址去重（http/https 同一条流只留先到的），最多 4 个
            target = target.copy(urls = allUrls.distinctBy { normalizeUrl(it) }.take(4))
            kept[targetUuid] = target
            registerAliases(targetUuid, target.name, target.urls)
            registerAliases(targetUuid, incoming.name, incoming.urls) // 异名/异址登记为别名
            if (incoming.uuid != targetUuid) remap[incoming.uuid] = targetUuid
        }
        if (remap.isNotEmpty()) remapFavorites(remap)
        return kept.values.toList()
    }

    /** 被合并掉的条目若被收藏，收藏迁到保留条目（跟随传递链），喜欢里不丢台、不重复。 */
    private fun remapFavorites(remap: Map<String, String>) {
        fun resolve(uuid: String): String {
            var cur = uuid
            val seen = HashSet<String>()
            while (remap.containsKey(cur) && seen.add(cur)) cur = remap.getValue(cur)
            return cur
        }
        val favs = favorites()
        val migrated = favs.map { resolve(it) }.toSet()
        if (migrated != favs) {
            prefs.edit().putStringSet(KEY_FAVORITES, migrated).apply()
            Log.i(TAG, "Favorites migrated after dedupe: $remap")
        }
    }

    /**
     * 台名归一化（去重用）：小写 + 繁体转简体（常用字）+ 去标点空白 +
     * 去画质后缀（高清/HD/HQ/码率）+ 去通用后缀（音乐台/电台/广播/radio）+ 别名表。
     * 例：“891线上音乐台 高清”与“891 线上音乐台”归一后相同；
     * “AsiaFM HD音樂臺”与“AsiaFM 亚洲音乐台”靠别名表认成同一个台
     * （只靠名字规则对不上：一个带“亚洲”、一个是繁体“音樂臺”）。
     */
    private fun normalizeNameKey(name: String): String {
        var key = name.lowercase().map { TRAD_TO_SIMP[it] ?: it }.joinToString("")
        key = key.replace(Regex("[^\\p{L}\\p{N}]+"), "")
        key = key.replace("高清版", "").replace("高清", "").replace("超清", "")
            .replace(Regex("(hd|hq|sq)(?![a-z])"), "")
            .replace(Regex("\\d+k(bps)?$"), "")
        var stripped = true
        while (stripped) {
            stripped = false
            for (suffix in GENERIC_SUFFIXES) {
                if (key.length > suffix.length && key.endsWith(suffix)) {
                    key = key.dropLast(suffix.length)
                    stripped = true
                }
            }
        }
        return NAME_ALIASES[key] ?: key
    }

    /**
     * 流地址归一化（去重用）：host 小写去 www. + 去协议/默认端口/查询串/尾部斜杠/
     * Shoutcast 的 ";..." 后缀——同一条流 http/https、带不带 www.、带不带默认端口
     * 都算同一地址。非默认端口保留（不同端口视为不同地址）。
     */
    private fun normalizeUrl(url: String): String {
        val raw = url.trim().lowercase()
        return try {
            val u = java.net.URI(raw)
            val host = (u.host ?: return raw.substringAfter("://").split("?")[0].trimEnd('/'))
                .removePrefix("www.")
            val isDefaultPort = (u.scheme == "http" && u.port == 80) ||
                (u.scheme == "https" && u.port == 443)
            val port = if (u.port != -1 && !isDefaultPort) ":${u.port}" else ""
            val path = (u.path ?: "").substringBefore(';').trimEnd('/')
            "$host$port$path"
        } catch (e: Exception) {
            raw.substringAfter("://").split("?")[0].trimEnd('/')
        }
    }

    private fun loadCache() {
        try {
            if (!cacheFile.exists()) return
            val json = cacheFile.readText()
            val arr = JSONArray(json)
            val list = ArrayList<Station>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val urls = ArrayList<String>()
                val ja = o.optJSONArray("urls")
                if (ja != null) for (j in 0 until ja.length()) urls.add(ja.getString(j))
                if (urls.isEmpty()) continue
                val station = Station(
                    uuid = o.optString("uuid"),
                    name = o.optString("name"),
                    category = Station.normalizeCategory(o.optString("category")),
                    urls = urls,
                    bitrate = o.optInt("bitrate", 0),
                    codec = o.optString("codec"),
                    fromApi = o.optBoolean("fromApi", false),
                    favicon = o.optString("favicon"),
                )
                // 旧缓存里可能还有已下架的台（地域限制 / 非音乐 / 已取消的纯音乐分类），读进来时一并排除
                if (isExcluded(station)) continue
                if (station.category == "纯音乐") continue // 纯音乐分类已取消（2026-12-07），旧缓存里的该类台不再显示
                list.add(station)
            }
            if (list.isNotEmpty()) stations = dedupeStations(list) // 旧缓存里的重复条目读进来就清掉（1.0.10）
        } catch (e: Exception) {
            Log.w(TAG, "loadCache failed: ${e.message}")
        }
    }

    private fun saveCache(list: List<Station>) {
        try {
            val arr = JSONArray()
            for (s in list) {
                val o = JSONObject()
                o.put("uuid", s.uuid)
                o.put("name", s.name)
                o.put("category", s.category)
                o.put("urls", JSONArray(s.urls))
                o.put("bitrate", s.bitrate)
                o.put("codec", s.codec)
                o.put("fromApi", s.fromApi)
                o.put("favicon", s.favicon)
                arr.put(o)
            }
            cacheFile.writeText(arr.toString())
        } catch (e: Exception) {
            Log.w(TAG, "saveCache failed: ${e.message}")
        }
    }

    companion object {
        private const val TAG = "StationRepository"

        /** 进程内共享的台单（1.0.33）：避免每个 Repository 实例重复去重/读缓存。 */
        @Volatile
        private var sharedStations: List<Station>? = null

        @Volatile
        private var cacheLoaded = false
        private const val KEY_FAVORITES = "favorites"
        private const val KEY_LAST_UPDATED = "last_updated"
        /** 上次刷新时全部候选地址都被 Radio Browser 判定失效的内置台 uuid：连续两次才去掉，避免一次误判删掉好台。 */
        private const val KEY_DEAD_ONCE = "dead_once_uuids"
        /** 台单刷新窗口：6 小时，锚点 00:00 / 06:00 / 12:00 / 18:00（2026-12-07 用户要求，从凌晨 00:00 开始）。
         *  判断不用流逝时长，见 isRefreshDue：上次成功刷新在最近一个整点边界之前才刷。 */
        const val REFRESH_INTERVAL_MS = 6L * 60 * 60 * 1000

        /** 台名通用后缀（归一化时去掉）：只差这类后缀的是同一个台。 */
        private val GENERIC_SUFFIXES = listOf(
            "音乐广播", "音乐电台", "音乐台", "广播电台", "电台", "广播", "radio",
        )

        /**
         * 已知同台异名别名表（归一化后的台名 -> 统一键）：名字规则认不出的手动登记，
         * 刷新时自动合并，不再在列表/喜欢里出现两条。
         */
        private val NAME_ALIASES = mapOf(
            // AsiaFM：内置“AsiaFM 亚洲音乐台” vs API“AsiaFM HD音樂臺”
            "asiafm亚洲" to "asiafm",
            "asiafm" to "asiafm",
            // 香港电台第二台 vs API 英文名 RTHK Radio 2（地址相同本就能合并，名字也登记上）
            "香港电台第二台" to "rthk2",
            "香港电台第二" to "rthk2",
            "rthk2" to "rthk2",
            "rthkradio2" to "rthk2",
            // 2026-12-17 新增台：API 英文名/异名与内置名对不上的登记别名，刷新不重复
            "爱fm" to "aifm",
            "aifm" to "aifm",
            "上海动感101" to "动感101",
            "haofm" to "963好fm",
            "963haofm" to "963好fm",
        )

        /** 繁体转简体常用字（台名归一化用，只收电台名里常见的）。 */
        private val TRAD_TO_SIMP = mapOf(
            '臺' to '台', '樂' to '乐', '廣' to '广', '電' to '电', '線' to '线',
            '國' to '国', '亞' to '亚', '歡' to '欢', '調' to '调', '頻' to '频',
            '聲' to '声', '經' to '经', '灣' to '湾', '龍' to '龙', '鳳' to '凤',
            '愛' to '爱', '夢' to '梦', '風' to '风', '雲' to '云', '飛' to '飞',
            '動' to '动', '聽' to '听', '書' to '书', '說' to '说', '講' to '讲',
            '戲' to '戏', '劇' to '剧', '兒' to '儿', '們' to '们', '這' to '这',
            '個' to '个', '時' to '时', '間' to '间', '點' to '点', '選' to '选',
            '優' to '优', '質' to '质', '畫' to '画', '標' to '标', '準' to '准',
            '際' to '际', '邊' to '边', '遠' to '远', '進' to '进', '還' to '还',
            '過' to '过', '運' to '运', '車' to '车', '馬' to '马', '鳥' to '鸟',
            '魚' to '鱼', '門' to '门', '開' to '开', '關' to '关', '問' to '问',
            '題' to '题', '頭' to '头', '臉' to '脸', '髮' to '发', '發' to '发',
            '後' to '后', '裏' to '里', '麼' to '么', '嗎' to '吗', '華' to '华',
            '語' to '语', '韓' to '韩', '島' to '岛', '縣' to '县', '區' to '区',
            '鄉' to '乡', '鎮' to '镇', '陽' to '阳', '陰' to '阴', '東' to '东',
            '南' to '南', '西' to '西', '北' to '北', '實' to '实', '現' to '现',
            '場' to '场', '慶' to '庆', '節' to '节', '禮' to '礼', '藝' to '艺',
            '術' to '术', '創' to '创', '作' to '作', '為' to '为', '與' to '与',
            '無' to '无', '萬' to '万', '億' to '亿', '歲' to '岁', '齡' to '龄',
        )
    }
}
