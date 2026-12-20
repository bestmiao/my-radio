package com.mm.radio.data

import com.mm.radio.model.Station

/**
 * 永久排除名单：因地域限制（中国大陆 / 香港播不了）下架的电台。
 * 一旦进入这里，自动更新（Radio Browser 刷新）和本地缓存都不会再把它加回来。
 * 匹配三要素：Radio Browser 的 stationuuid、台名（不区分大小写）、流地址的 host。
 *
 * 审计记录（2026-12-06）：56 个内置台逐个核查——
 * 没有一个属于已知的墙内封禁服务（BBC / VOA / RFA 不在列表里），
 * 也没有一个有公开的地域限制说明：
 * Global（Capital / Heart / Smooth）直播流明确全球可听；
 * SBS PopAsia 的广播流（streamguys）在澳大利亚境外也可听
 * （仅 SBS On Demand 视频限澳大利亚，广播流不限）；
 * RTHK 官网注明约 40% 访问来自海外（含中国大陆）；
 * Your Classical、Virgin Radio Italy 均明确可在境外收听；
 * 其余小众流（SomaFM、Zeno、laut.fm、TorontoCast 等）没有任何地域限制记录，
 * 流地址的 host 也不在已知墙内封禁名单上。
 * 所以本次审计 0 个下架，56 个全部保留；名单目前为空，只留机制。
 * 以后发现某台在中国大陆 / 香港播不了，就把它的 uuid / 台名 / host 加进来。
 *
 * 2026-12-07 1.0.9：新闻台下架也复用同一机制（isExcluded 先查这里，种子/刷新/缓存都拦）——
 * CNR-1 中国之声、RTHK Radio 1（香港电台第一台）是新闻台，1.0.3 已从内置台单下架，
 * 但 1.0.6 新闻过滤之前经自动更新合进本地缓存，读缓存时 isNewsStation 按台名查
 * （名字里没有“新闻/资讯”等关键词）拦不住，一直残留；uuid + 台名双匹配，刷新也加不回来。
 * 注意：台名不能用宽泛关键词（比如“之声”会误杀音乐之声），这里只列精确全名。
 */
object BlockedStations {

    /** Radio Browser 的 stationuuid（API 台用这个 id；内置台用 seed-xxx 的 uuid）。 */
    val blockedUuids: Set<String> = setOf(
        // CNR-1 中国之声（新闻，tags "news" / "information,news"）
        "835070cd-bf45-4e48-88a4-e9f9a0d7dd9e",
        // RTHK Radio 1 / 香港电台第一台（新闻/谈话/教育，tags "educational,entertainment,news"）
        "0e495b97-0a3d-49cf-9476-8814450b4cd0",
    )

    /** 台名（小写比对）。 */
    val blockedNames: Set<String> = setOf(
        "cnr-1 中国之声",
        "rthk 香港电台第一台",
        "rthk radio 1",
    )

    /** 流地址的 host（小写；命中任一候选地址即排除）。 */
    val blockedHosts: Set<String> = setOf()

    /** 该台是否在排除名单里。 */
    fun isBlocked(station: Station): Boolean {
        if (station.uuid in blockedUuids) return true
        if (station.name.lowercase() in blockedNames) return true
        for (url in station.urls) {
            val host = hostOf(url) ?: continue
            if (host in blockedHosts) return true
        }
        return false
    }

    private fun hostOf(url: String): String? {
        return try {
            java.net.URI(url).host?.lowercase()?.removePrefix("www.")
        } catch (e: Exception) {
            null
        }
    }
}
