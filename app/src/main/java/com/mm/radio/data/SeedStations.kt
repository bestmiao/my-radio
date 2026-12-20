package com.mm.radio.data

import com.mm.radio.model.Station

/**
 * 内置台单：首次启动离线可用。全部是 2026-12-06 实测通过的流地址。
 * 每个台可带多个候选地址（主 + 备用），播不了时自动换源。
 * 音乐台规则（2026-12-06 用户要求）：只收音乐台，不收新闻/谈话/体育等非音乐台；
 * 码率不再设限（≥128 kbps 硬规则已取消，低于 128 的音乐台已全部恢复）。
 * 因非音乐下架：CNR-1 中国之声（新闻）、RTHK Radio 1（新闻/谈话/教育）、
 * WKDM 纽约华语广播（综合资讯/生活，非音乐为主）——自动更新也不再加入。
 * 分类（2026-12-06 用户定，2026-12-07 取消纯音乐）：中文（含粤语 + 海外华语）/ 日韩 / 欧美；
 * 2026-12-07 新增其他分类；2026-12-18 1.0.24 哥哥定：其他只放故事/相声/情感，
 * 文艺/曲艺/欢乐类移出，补情感电台；1.0.25 哥哥定其他再加 4 个国语新闻台
 * （CAPITAL 958 自中文类移入、香港电台普通话台、警察广播电台、中广新闻网；
 * 只国语、不听政治、不要国内的），其他现为 20 个，内置台共 75 个；
 * 1.0.26 哥哥定情感类多加几个：越夜越动听、黑龙江都市女性广播、988 FM（马来西亚国语谈话）；
 * 刷新拉新台时其他也只收故事/相声/情感/这 4 个新闻台，其余新闻台不加。
 * 笑话类在 Radio Browser 上一个能用的中文台都没有，不凑数；新闻台只加上面 4 个白名单。
 * 其他分类的台不带 favicon（不往安装包里再塞 15 张 logo），显示彩色首字 tile。
 * 2026-12-20 哥哥定：只要国内直连，需要代理/地域限制的台不要。内置台只留国内
 * 流地址（中文 11 + 其他 12 = 23 个），境外台（港台新马/日韩/欧美等）全部下架，
 * 日韩/欧美分类取消；刷新也只拉国内台（RadioBrowserApi 按 countrycode=CN 过滤），
 * 旧缓存里的境外台读进来就清（BlockedStations 名单 + 分类拦截）。
 */
object SeedStations {

    val all: List<Station> = listOf(

        Station(
            uuid = "seed-cnr3",
            name = "CNR-3 音乐之声",
            favicon = "https://cnvod.cnr.cn/audio2017/ondemand/img/1100/20191224/1577155745280.png",
            category = Station.CAT_MANDARIN,
            bitrate = 192,
            urls = listOf(
                "https://ngcdn001.cnr.cn/live/yyzs/index.m3u8",
                "https://satellitepull.cnr.cn/live/wxyyzs/playlist.m3u8",
            ),
        ),
        Station(
            uuid = "seed-fm891",
            name = "891 线上音乐台",
            favicon = "https://pic.qtfm.cn/2025/1001/20251001070637.png",
            category = Station.CAT_MANDARIN,
            bitrate = 192,
            urls = listOf("https://live.fm891.net/192k.aac"), codec = "AAC",
        ),
        Station(
            uuid = "seed-cnr14",
            name = "CNR-14 香港之声",
            favicon = "https://cnvod.cnr.cn/audio2017/ondemand/img/1100/20230612/1686554792374.png",
            category = Station.CAT_MANDARIN,
            bitrate = 192,
            urls = listOf("http://ngcdn002.cnr.cn/live/xgzs/index.m3u8"),
        ),
        Station(
            uuid = "seed-tianlai",
            name = "天籁之音-经典正流行",
            category = Station.CAT_MANDARIN,
            bitrate = 320,
            urls = listOf("http://play-radio-stream3.hndt.com/now/WUBA5hW2/chunklist.m3u8"),
        ),
        Station(
            uuid = "seed-asiafm",
            name = "AsiaFM 亚洲音乐台",
            category = Station.CAT_MANDARIN,
            bitrate = 65,
            urls = listOf("https://live.xmcdn.com/live/764/64.m3u8"),
        ),
        Station(
            uuid = "seed-jiangsu-classic",
            name = "江苏经典流行音乐广播",
            favicon = "https://www.vojs.cn/favicon.ico",
            category = Station.CAT_MANDARIN,
            bitrate = 73,
            urls = listOf("https://lhttp.qtfm.cn/live/4938/64k.mp3"), codec = "MP3",
        ),
        Station(
            uuid = "seed-qingdao-fm926",
            name = "青岛 FM9.26",
            favicon = "https://pic.qtfm.cn/2015/0731/20150731171523884.jpg",
            category = Station.CAT_MANDARIN,
            bitrate = 76,
            urls = listOf("https://lhttp.qtfm.cn/live/20176/64k.mp3"), codec = "MP3",
        ),
        Station(
            uuid = "seed-dongting",
            name = "动听音乐台",
            favicon = "https://pic.qtfm.cn/2021/0411/20210411040015.jpeg",
            category = Station.CAT_MANDARIN,
            bitrate = 84,
            urls = listOf("https://lhttp-hw.qtfm.cn/live/5022107/64k.mp3"), codec = "MP3",
        ),
        Station(
            uuid = "seed-liangguang",
            name = "两广之声音乐台",
            favicon = "https://pic.qtfm.cn/2022/0619/20220619063631.jpeg",
            category = Station.CAT_MANDARIN,
            bitrate = 105,
            urls = listOf("https://lhttp.qtfm.cn/live/20500149/64k.mp3"), codec = "MP3",
        ),
        Station(
            uuid = "seed-star-radio",
            name = "星空电台 STAR RADIO",
            favicon = "https://so1.360tres.com/t017f7678dc1805885e.jpg",
            category = Station.CAT_MANDARIN,
            bitrate = 67,
            urls = listOf("https://lhttp-hw.qtfm.cn/live/5022379/64k.mp3"), codec = "MP3",
        ),
        Station(
            uuid = "seed-donggan101",
            name = "动感 101",
            favicon = "http://www.fm101.cn/template/conch/asset/img/ico.png",
            category = Station.CAT_MANDARIN,
            bitrate = 64,
            urls = listOf("https://lhttp.qtfm.cn/live/274/64k.mp3"), codec = "MP3",
        ),

        // ---- 其他分类：只放国内故事 / 评书 / 情感（2026-12-20 只留国内直连） ----
        Station(
            uuid = "seed-anhui-pingshu",
            name = "安徽小说评书广播",
            category = Station.CAT_OTHER,
            urls = listOf("https://lhttp.qtfm.cn/live/1951/64k.mp3"), codec = "MP3",
        ),
        Station(
            uuid = "seed-ajmd-gushi",
            name = "故事广播-阿基米德故事会",
            favicon = "https://pic.qtfm.cn/sso/48/1681194685101_C-GRakvDz.png",
            category = Station.CAT_OTHER,
            urls = listOf("https://lhttp.qtfm.cn/live/20500182/64k.mp3"), codec = "MP3",
        ),
        Station(
            uuid = "seed-jinan-gushi",
            name = "济南故事广播",
            category = Station.CAT_OTHER,
            urls = listOf("https://lhttp.qtfm.cn/live/1672/64k.mp3"), codec = "MP3",
        ),
        Station(
            uuid = "seed-jiangsu-gushi",
            name = "江苏故事广播",
            favicon = "http://pic.qingting.fm/2016/1214/20161214124757.jpeg",
            category = Station.CAT_OTHER,
            urls = listOf("http://lzlive.vojs.cn/rWjyus9/92/live.m3u8?"),
        ),
        Station(
            uuid = "seed-hefei-gushi",
            name = "合肥故事广播",
            category = Station.CAT_OTHER,
            urls = listOf("http://lhttp.qingting.fm/live/1961/64k.mp3"), codec = "MP3",
        ),
        Station(
            uuid = "seed-xuanyi",
            name = "悬疑电台",
            favicon = "http://pic.qtfm.cn/device/77b53413f0cb42388b7b90ffc8b48acb/1600852100658_5--ln3qaH.jpeg!200",
            category = Station.CAT_OTHER,
            urls = listOf("https://rscdn.ajmide.com/r_3143/nglive_3143.m3u8"),
        ),
        Station(
            uuid = "seed-shanxi-gushi",
            name = "山西故事广播",
            favicon = "https://pic.qtfm.cn/2016/0425/20160425145725344.png",
            category = Station.CAT_OTHER,
            urls = listOf("https://lhttp-hw.qtfm.cn/live/5022511/64k.mp3"), codec = "MP3",
        ),
        Station(
            uuid = "seed-nanning-gushi",
            name = "南宁故事广播",
            favicon = "https://www.mlzhongguo.com/uploads/image/08/15669638846523.png",
            category = Station.CAT_OTHER,
            urls = listOf("https://hls.nntv.cn/nnradio/895_24.m3u8"),
        ),
        // 故事
        Station(
            uuid = "seed-geli-gushi",
            name = "蛤蜊讲故事",
            favicon = "https://upload-qn.ajmide.com/image/2025/04/07/179075ed0d91731118a2745994df85a8.jpg@350w_1l",
            category = Station.CAT_OTHER,
            urls = listOf("https://rscdn.ajmide.com/r_2951/nglive_2951.m3u8"),
        ),

        // 新闻（2026-12-18 哥哥定：只加这 4 个国语新闻台，不要国内的、不听政治，其余新闻台不加）
        // 情感
        Station(
            uuid = "seed-qinggan",
            name = "情感电台",
            favicon = "https://upload-qn.ajmide.com/image/2023/08/04/e4cb2f99d964b31802c13e6e3d9d7284.jpg@350w_1l",
            category = Station.CAT_OTHER,
            urls = listOf("https://rscdn.ajmide.com/r_3131/nglive_3131.m3u8"),
        ),
        Station(
            uuid = "seed-yueye",
            name = "越夜越动听",
            favicon = "https://upload-qn.ajmide.com/image/2023/11/22/063e8da3919526cdf256bfc293c8f606.png@350w_1l",
            category = Station.CAT_OTHER,
            urls = listOf("https://rscdn.ajmide.com/r_3184/nglive_3184.m3u8"),
        ),
        Station(
            uuid = "seed-hlj-women",
            name = "黑龙江都市女性广播",
            favicon = "https://pic.qtfm.cn/2014/0330/20140330112742795.jpg",
            category = Station.CAT_OTHER,
            urls = listOf(
                "https://lhttp.qtfm.cn/live/4968/64k.mp3",
                "https://ls-hw.qtfm.cn/live/4968.m3u8",
            ), codec = "MP3",
        ),
    )
}
