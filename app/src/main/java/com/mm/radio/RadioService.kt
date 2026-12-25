package com.mm.radio

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.TeeAudioProcessor
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaNotification
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaStyleNotificationHelper
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionResult
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.ListenableFuture
import com.mm.radio.data.ArtworkLoader
import com.mm.radio.data.RadioBrowserApi
import com.mm.radio.data.StationRepository
import com.mm.radio.model.Station
import com.mm.radio.player.LoudnessNormalizer
import com.mm.radio.player.PlayerState
import com.mm.radio.tile.RadioTileService
import com.mm.radio.widget.RadioWidgetProvider
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.IdentityHashMap
import java.util.Locale

/**
 * 后台播放服务：MediaSessionService + ExoPlayer。
 * - 前台服务 + 媒体通知（MediaSessionService 自动提供），切后台继续播。
 * - 自动换源（全在 Service 里跑，与界面无关，后台/锁屏也一样生效）：
 *   播不了（onPlayerError，或 20 秒内没进 READY）先同源退避重连 3 次，再试下一个候选地址；
 *   一个台的全部源都失败 → 自动切到列表里的下一个台继续播；
 *   整张台单都播不了才停，并在通知栏提示“播放已结束”。
 * - 耳机拔出自动暂停（ExoPlayer 的 handleAudioBecomingNoisy）。
 * - 封面：MediaSession 的标题固定为台名，封面用台的 favicon logo（缓存/下载），
 *   没有 logo 或下载失败时用 APP 图标兜底。流里的 ICY 标题（如 ADWTAG_xxx）
 *   会被拦截，不会盖掉台名。
 * - 桌面插件：台切换/播放状态变化时刷新插件。
 */
class RadioService : MediaSessionService() {

    private var mediaSession: MediaSession? = null
    private var player: ExoPlayer? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private var currentStation: Station? = null
    private var candidates: List<String> = emptyList()
    private var candidateIndex = 0
    private var readyTimeout: Runnable? = null
    /** 同源重连（1.0.30）：断流先在同一源退避重连几次，实在不行才换源/换台。 */
    private var sourceRetryCount = 0
    private var retryRunnable: Runnable? = null
    /** 缓冲看门狗（1.0.30）：一直 BUFFERING 又不报错（代理假死）时主动重连。 */
    private var bufferingWatchdog: Runnable? = null
    private var startTimeMs = 0L
    /** 自动切台链：本轮因“全部源失败”而跳过的台（防整单循环）；手动选台/手动切台时清空。 */
    private val autoFailChain = LinkedHashSet<String>()
    /** 当前台的规范元数据（标题=台名）。封面下载好后会带上 artworkData 再更新一次。 */
    private var canonicalMetadata: MediaMetadata? = null
    /** ICY 垃圾标题防循环：上次处理过的垃圾标题 + 时间（同一标题 120 秒内只处理一次）。 */
    private var lastIcyRevertTitle: String? = null
    private var lastIcyRevertMs = 0L
    /** 断网等待恢复：网络断了且播着的时候进入，等网络回来自动续播（不用打开 APP）。 */
    /** 用户主动暂停（1.0.23）：暂停后任何自动逻辑（封面/ICY 重挂源、换源、超时）都不能把播放顶回来。 */
    private var userPaused = false
    /** 暂停起始时刻（1.0.30）：暂停久了流连接已死/直播窗口已滑走，恢复时必须重连源。 */
    private var pausedAtMs = 0L
    private var reloadingAfterPause = false
    private var waitingForNetwork = false
    /** 进等待态的时刻 + 等待轮询（1.0.31）：网络校验（VALIDATED）在伪装/代理网络上可能永远不通过，
     *  只等校验会一直停在等待态、必须手动再开；改为轮询，校验通过立刻续，没校验但有网等满 45 秒也试。 */
    private var waitingSinceMs = 0L
    private var waitingPollRunnable: Runnable? = null
    /** 未校验就续播的时刻：续播后很快又报错且仍未校验 = 网还没真通，回等待态，别一路换源换台烧掉台单。 */
    private var unvalidatedResumeAtMs = 0L
    /** 焦点被抢暂停（1.0.31）：不是用户暂停。以前任何暂停都记 userPaused，
     *  焦点被别的 APP/通话抢走、或抑制太久被系统暂停后，就再也不会自动续，必须手动再开。 */
    private var focusPaused = false
    private var focusResumeRunnable: Runnable? = null
    /** 整单都失败后的自动重试（1.0.31）：以前直接停掉等手动；改为 60 秒后从用户选的台重新来一轮。 */
    private var preferredStation: Station? = null
    private var restartRunnable: Runnable? = null
    /** 整单失败等自动重试中：内部 stop() 触发的暂停不算用户暂停（同 waitingForNetwork 的道理）。 */
    private var waitingForRestart = false
    /** 断网时播着（用户本意在听）→ 网络回来才自动续播；用户自己暂停/定时停播时为 false。 */
    private var resumeOnReconnect = false
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    /** 定时关闭：到期时间（elapsedRealtime 毫秒）；0 = 没定。倒计时跑在 Service 里，黑屏/后台也生效。 */
    private var sleepTimerEndMs = 0L
    private var sleepTimerRunnable: Runnable? = null
    private var sleepTimerTickRunnable: Runnable? = null
    /** 定时淡出（1.0.15 默认开，无单独设置）：最后 30 秒音量慢慢降到 0 再停，睡觉不惊醒。 */
    private var sleepFadeRunnable: Runnable? = null
    private var fadeGain = 1f
    /** 音量均衡（1.0.15 默认开，无单独设置）：量 PCM 响度压响台，见 LoudnessNormalizer。 */
    private val loudnessNormalizer = LoudnessNormalizer { mainHandler.post { applyVolume() } }

    companion object {
        private const val TAG = "RadioService"
        const val ACTION_PLAY_STATION = "com.mm.radio.PLAY_STATION"
        const val ACTION_TOGGLE = "com.mm.radio.TOGGLE"
        const val ACTION_NEXT_STATION = "com.mm.radio.NEXT_STATION"
        const val ACTION_PREV_STATION = "com.mm.radio.PREV_STATION"
        const val ACTION_SET_SLEEP_TIMER = "com.mm.radio.SET_SLEEP_TIMER"
        const val ACTION_CANCEL_SLEEP_TIMER = "com.mm.radio.CANCEL_SLEEP_TIMER"
        const val EXTRA_SLEEP_MINUTES = "sleep_minutes"
        const val EXTRA_UUID = "uuid"
        const val EXTRA_NAME = "name"
        const val EXTRA_CATEGORY = "category"
        const val EXTRA_URLS = "urls"
        const val EXTRA_BITRATE = "bitrate"
        const val EXTRA_CODEC = "codec"
        const val EXTRA_FAVICON = "favicon"
        private const val SLEEP_FADE_MS = 30_000L // 定时关闭最后 30 秒淡出（默认开）
        private const val READY_TIMEOUT_MS = 20_000L // 起播缓冲加大到 10 秒后，慢代理 8 秒不够攒满，放宽到 20 秒再换源
        private const val MAX_SOURCE_RETRIES = 3 // 同源重连次数（退避 2/5/10 秒），用完才换源
        private const val BUFFERING_WATCHDOG_MS = 15_000L // 连续缓冲 15 秒且缓冲没进展 = 连接假死，重连（1.0.33 由 30 秒缩短）
        private const val WAITING_POLL_MS = 15_000L // 等网轮询间隔
        private const val WAITING_UNVALIDATED_MS = 45_000L // 有网但没校验满 45 秒也试续播
        private const val FOCUS_POLL_MS = 15_000L // 焦点暂停后轮询别的 APP 还在不在播
        private const val RESTART_AFTER_ALL_FAILED_MS = 60_000L // 整单失败后自动重试间隔
        private const val ICY_REVERT_COOLDOWN_MS = 120_000L // 同一 ICY 垃圾标题 120 秒内只处理一次
        private const val CHANNEL_ID = "mxradio_playback" // 播放已结束通知的渠道
        private const val MEDIA_CHANNEL_ID = "mxradio_media" // 媒体卡片渠道（新渠道，避开旧渠道被关/锁屏隐藏）
        private const val NOTIFY_ID_ENDED = 1003
        private const val NOTIFY_ID_FOREGROUND = 1002 // 立刻进前台的占位通知

        /** "自动更新于今天" 这种文案用：传上次更新时间戳，返回今天/昨天/x天前。 */
        fun updatedText(lastUpdated: Long): String {
            if (lastUpdated <= 0L) return "自动更新于首次启动"
            val now = System.currentTimeMillis()
            val diffDays = (now - lastUpdated) / (24 * 60 * 60 * 1000)
            return when (diffDays) {
                0L -> "自动更新于今天"
                1L -> "自动更新于昨天"
                else -> "自动更新于 ${diffDays}天前"
            }
        }

        fun todayText(): String =
            SimpleDateFormat("M月d日", Locale.CHINA).format(Date())
    }

    @OptIn(UnstableApi::class)
    override fun onCreate() {
        super.onCreate()
        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()
        // 缓冲再加大（1.0.30 哥哥要求缓冲多一点；此前 min 60s/max 120s/起播 5s/重缓冲 10s，
        // 开代理仍卡顿断流）：min 180s / max 300s / 起播 10s / 重缓冲后 20s。
        // 关键补两项：prioritizeTimeOverSizeThresholds + targetBufferBytes——
        // 不开的话默认按字节上限卡缓冲，高码率台攒不到标称秒数就停下，缓冲等于白设。
        // HLS 还受播放列表窗口限制，另在 MediaItem 里把直播偏移放宽（见 trySource）。
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                180_000, // minBufferMs：至少攒 180 秒音频才认为缓冲够
                300_000, // maxBufferMs：最多攒 300 秒
                3_000,   // bufferForPlaybackMs：起播先攒 3 秒（1.0.33 播放卡顿优化：直播流实时推送，
                         // 攒 10 秒要等 10 秒才出声；3 秒垫底足够，min 180s 仍在后台尽量攒）
                4_000    // bufferForPlaybackAfterRebufferMs：卡住后攒够 4 秒就续播（原 20 秒是卡顿主因：
                         // 直播流补缓冲的速度就是实时速度，攒 20 秒等于每次卡顿静默约 20 秒）
            )
            .setTargetBufferBytes(32 * 1024 * 1024) // 300 秒 × 320kbps ≈ 12MB，给足余量
            .setPrioritizeTimeOverSizeThresholds(true) // 按秒数攒满，不被字节上限提前截断
            .build()
        // 音量均衡的测量点：TeeAudioProcessor 旁路一份 PCM 给 LoudnessNormalizer 量响度
        val renderersFactory = object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean,
            ): AudioSink = DefaultAudioSink.Builder(context)
                .setEnableFloatOutput(enableFloatOutput)
                .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                .setAudioProcessors(arrayOf(TeeAudioProcessor(loudnessNormalizer)))
                .build()
        }
        player = ExoPlayer.Builder(this, renderersFactory)
            .setLoadControl(loadControl)
            .setAudioAttributes(audioAttributes, true) // 自动处理音频焦点
            .setHandleAudioBecomingNoisy(true) // 耳机拔出自动暂停
            // 1.0.31 修锁屏/后台播着播着暂停：WAKE_LOCK 权限早就声明了却一直没开 wakeMode，
            // 默认 NONE 时息屏后 CPU/Wi-Fi 会睡，流断了缓冲耗尽就停住，必须手动再开。
            // WAKE_MODE_NETWORK 播放期间保 CPU + Wi-Fi 不睡（暂停时自动释放，不费电）。
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build().apply {
                addListener(playerListener)
            }
        // 下拉大播放器（1.0.20，哥哥截图那种系统媒体卡片）：
        // 1) 服务在 Manifest 里 exported=true，系统 SystemUI 才能绑定会话出大卡片；
        // 2) 会话播放器包一层 ForwardingPlayer，把上一台/下一台命令补上
        //    （直播单条目本身没有 next/previous，不补的话卡片只有暂停一个按钮）；
        // 3) 媒体通知与占位前台通知同 ID、同渠道，Media3 接手时无缝替换不闪断；
        // 4) 点卡片回主界面（sessionActivity）。台标大图走元数据 artworkData（已有）。
        val sessionIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        mediaSession = MediaSession.Builder(this, StationForwardingPlayer(player!!))
            .setCallback(sessionCallback)
            .setSessionActivity(sessionIntent)
            .build()
        // 锁屏/下拉媒体卡（1.0.27 修）：不用 DefaultMediaNotificationProvider，
        // 自己建 MediaStyle 通知——绑会话 token、锁屏公开、上一台/播放暂停/下一台齐全，
        // 小图标用单色 drawable（不用 mipmap 启动图标，ColorOS 会丢卡）。
        setMediaNotificationProvider(mediaNotificationProvider)
        registerNetworkCallback()
        Log.i(TAG, "Service created")
    }

    /**
     * 断网自动续播（2026-12-07 用户反馈：进电梯断网后暂停，出电梯有网了也不续播，
     * 必须打开 APP 才播）。根因：断网时播放器报错/超时，旧逻辑一路换源换台最后停掉，
     * Service 里没有任何东西在等网络回来。修法：网络断了且播着时不换源、不停掉，
     * 只停住等着；网络一回来就自动从同一台同一源续播。
     * 回调跑在主线程（registerDefaultNetworkCallback 传 main Handler），后台/锁屏也生效。
     */
    private fun registerNetworkCallback() {
        connectivityManager =
            getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val cm = connectivityManager ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                maybeResumeOnNetwork()
            }

            override fun onCapabilitiesChanged(
                network: Network,
                capabilities: NetworkCapabilities,
            ) {
                // 刚连上时可能还没真正通网（没 VALIDATED）；能力变了再判断一次。
                maybeResumeOnNetwork()
            }

            override fun onLost(network: Network) {
                // 只是记一笔“断网时播着”；真正进等待态由播放器报错/超时那条路决定
                // （断网瞬间播放器可能还在用几分钟缓冲继续播，没必要立刻停）。
                val p = player
                if (currentStation != null && p != null &&
                    (p.isPlaying || p.playbackState == Player.STATE_BUFFERING)
                ) {
                    resumeOnReconnect = true
                    Log.i(TAG, "Network lost while playing ${currentStation?.name}")
                }
            }
        }
        networkCallback = cb
        try {
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            cm.registerNetworkCallback(request, cb, mainHandler)
        } catch (e: Exception) {
            Log.w(TAG, "register network callback failed: ${e.message}")
            networkCallback = null
        }
    }

    private fun unregisterNetworkCallback() {
        try {
            networkCallback?.let { connectivityManager?.unregisterNetworkCallback(it) }
        } catch (e: Exception) {
            Log.w(TAG, "unregister network callback failed: ${e.message}")
        }
        networkCallback = null
    }

    /** 当前有没有能上网的网络（只看系统状态，不测速）。 */
    private fun isNetworkAvailable(): Boolean {
        val cm = connectivityManager ?: return false
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    /** 网络是不是已经真正通了（连上 + 校验通过）。 */
    private fun isNetworkValidated(): Boolean {
        val cm = connectivityManager ?: return false
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    /** 网络回来了：如果正等着续播，就从同一台同一源续播（不用打开 APP）。
     *  1.0.31：不再只认 VALIDATED——伪装/代理网络上系统校验可能永远不通过，
     *  以前就会一直停在等待态必须手动再开。校验通过立刻续；没校验但有网，
     *  等满 45 秒也试（轮询兜底，见 scheduleWaitingPoll）。 */
    private fun maybeResumeOnNetwork() {
        if (!waitingForNetwork || !resumeOnReconnect) return
        if (currentStation == null) return
        if (isNetworkValidated()) {
            Log.i(TAG, "Network back (validated), auto-resuming ${currentStation?.name}")
            resumeFromWaiting()
        } else if (isNetworkAvailable() &&
            SystemClock.elapsedRealtime() - waitingSinceMs >= WAITING_UNVALIDATED_MS
        ) {
            Log.i(TAG, "Network present but not validated for a while, trying resume anyway")
            resumeFromWaiting()
        } else {
            scheduleWaitingPoll()
        }
    }

    /** 等网轮询：网络回调不来、校验不通过时也定期自己看一眼，别无限等下去。 */
    private fun scheduleWaitingPoll() {
        if (waitingPollRunnable != null) return
        val r = Runnable {
            waitingPollRunnable = null
            if (waitingForNetwork && resumeOnReconnect && !userPaused) {
                maybeResumeOnNetwork()
                if (waitingForNetwork) scheduleWaitingPoll()
            }
        }
        waitingPollRunnable = r
        mainHandler.postDelayed(r, WAITING_POLL_MS)
    }

    private fun cancelWaitingPoll() {
        waitingPollRunnable?.let { mainHandler.removeCallbacks(it) }
        waitingPollRunnable = null
    }

    /** 断网且播着：停住等着（不换源、不切台、不报“全部播不了”），留着当前台等网络回来。 */
    private fun enterWaitingForNetwork() {
        val station = currentStation ?: return
        cancelReadyTimeout()
        cancelRetryAndWatchdog()
        // 先立标记再停播放器：stop() 会触发 onIsPlayingChanged(false)，标记在前才不会被它清掉。
        waitingForNetwork = true
        resumeOnReconnect = true
        waitingSinceMs = SystemClock.elapsedRealtime()
        player?.stop()
        scheduleWaitingPoll()
        PlayerState.update {
            it.copy(isPlaying = false, isBuffering = false, waitingForNetwork = true)
        }
        Log.i(TAG, "Waiting for network to resume ${station.name}")
    }

    /** 从等待态续播：同一台、同一源先试；这源不行再走正常换源链。 */
    private fun resumeFromWaiting() {
        val station = currentStation ?: return
        waitingForNetwork = false
        resumeOnReconnect = false
        cancelWaitingPoll()
        unvalidatedResumeAtMs =
            if (isNetworkValidated()) 0L else SystemClock.elapsedRealtime()
        userPaused = false
        focusPaused = false
        cancelFocusResumePoll()
        PlayerState.update { it.copy(waitingForNetwork = false) }
        Log.i(TAG, "Resuming ${station.name} from source ${candidateIndex + 1}")
        trySource(candidateIndex)
    }

    /** 用户主动停等（通知栏/详情页按了暂停、切台、停播）：取消等待，之后网络回来也不续播。 */
    private fun cancelWaiting() {
        cancelWaitingPoll()
        if (!waitingForNetwork && !resumeOnReconnect) return
        waitingForNetwork = false
        resumeOnReconnect = false
        PlayerState.update { it.copy(waitingForNetwork = false) }
    }

    /** 焦点被抢/抑制太久被系统暂停后的自动续播轮询（1.0.31）：
     *  别的 APP 还在播音乐就不抢；它停了（isMusicActive=false）就自动续，
     *  不用哥哥手动再开。用户自己暂停/选台/停播都会取消这个轮询。 */
    private fun scheduleFocusResumePoll() {
        if (focusResumeRunnable != null) return
        val r = Runnable {
            focusResumeRunnable = null
            if (!focusPaused || userPaused || currentStation == null) return@Runnable
            val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            if (am?.isMusicActive == true) {
                scheduleFocusResumePoll() // 别的 APP 还在播，先不抢
            } else {
                Log.i(TAG, "Audio focus free again, auto-resuming ${currentStation?.name}")
                focusPaused = false
                player?.let { resumePlayback(it) }
            }
        }
        focusResumeRunnable = r
        mainHandler.postDelayed(r, FOCUS_POLL_MS)
    }

    private fun cancelFocusResumePoll() {
        focusResumeRunnable?.let { mainHandler.removeCallbacks(it) }
        focusResumeRunnable = null
    }

    private fun cancelRestart() {
        restartRunnable?.let { mainHandler.removeCallbacks(it) }
        restartRunnable = null
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? =
        mediaSession

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        // 先占前台：冷启动时，Media3 的媒体通知来得太慢会超 5 秒被系统杀掉
        val fgTitle = if (intent?.action == ACTION_PLAY_STATION) {
            intent.getStringExtra(EXTRA_NAME)?.takeIf { it.isNotEmpty() } ?: "MX"
        } else {
            "MX"
        }
        promoteToForegroundNow(fgTitle)
        when (intent?.action) {
            ACTION_PLAY_STATION -> {
                autoFailChain.clear() // 手动选台：重新开始一轮
                val station = Station(
                    uuid = intent.getStringExtra(EXTRA_UUID).orEmpty(),
                    name = intent.getStringExtra(EXTRA_NAME).orEmpty(),
                    category = intent.getStringExtra(EXTRA_CATEGORY).orEmpty(),
                    urls = intent.getStringArrayListExtra(EXTRA_URLS)?.toList() ?: emptyList(),
                    bitrate = intent.getIntExtra(EXTRA_BITRATE, 0),
                    codec = intent.getStringExtra(EXTRA_CODEC).orEmpty(),
                    favicon = intent.getStringExtra(EXTRA_FAVICON).orEmpty(),
                )
                playStation(station)
            }
            ACTION_TOGGLE -> togglePlayPause()
            ACTION_NEXT_STATION -> playAdjacent(1)
            ACTION_PREV_STATION -> playAdjacent(-1)
            ACTION_SET_SLEEP_TIMER -> {
                val minutes = intent.getIntExtra(EXTRA_SLEEP_MINUTES, 0)
                if (minutes > 0) setSleepTimer(minutes)
            }
            ACTION_CANCEL_SLEEP_TIMER -> cancelSleepTimer()
        }
        return START_STICKY
    }

    /** 对外：播放指定台（Activity 调 startService 发 Intent；暂停/恢复调 toggle）。
     *  auto=true 是失败自动切台，不覆盖用户选的台（整单失败重试要回用户选的台）。 */
    fun playStation(station: Station, auto: Boolean = false) {
        if (station.urls.isEmpty()) {
            PlayerState.update { it.copy(error = "该电台没有可用地址") }
            return
        }
        // 手动选台：重新开始一轮；断网等待也清掉（用户自己动手了，不用自动续播那套）
        waitingForNetwork = false
        resumeOnReconnect = false
        cancelWaitingPoll()
        cancelRestart()
        waitingForRestart = false
        if (!auto) preferredStation = station
        userPaused = false // 手动选台 = 明确要播
        focusPaused = false
        cancelFocusResumePoll()
        pausedAtMs = 0L
        loudnessNormalizer.reset() // 新台重新量响度，不带上一个台的增益
        currentStation = station
        candidates = station.urls
        candidateIndex = 0
        sourceRetryCount = 0
        cancelRetryAndWatchdog()
        // 初始封面：缓存有台 logo 就用台 logo；没有就先用 APP 图标兜底（不留空白），
        // favicon 下载好后再换成台 logo。
        canonicalMetadata = buildMetadata(
            station,
            cachedArtworkBytes(station) ?: appIconBytes()
        )
        PlayerState.clearError()
        PlayerState.update {
            it.copy(
                station = station, isPlaying = false, isBuffering = true,
                sourceIndex = 0, sourceCount = candidates.size,
                trackTitle = null, trackArtist = null, waitingForNetwork = false
            )
        }
        trySource(0)
        // 封面：缓存没有时后台下载，好了就更新元数据 + 插件
        if (ArtworkLoader.getCached(this, station) == null) {
            ArtworkLoader.load(this, station) { bmp ->
                if (currentStation?.uuid == station.uuid && bmp != null) {
                    canonicalMetadata = buildMetadata(station, bitmapToPngBytes(bmp))
                    // 1.0.30：不再为封面重挂源——重挂会把已攒的缓冲全丢掉重新缓冲，
                    // 正是“播着播着卡一下/断流”的来源之一。台 logo 下次选台时自然带上；
                    // 插件/界面走 ArtworkLoader 缓存，不受影响。
                    RadioWidgetProvider.updateAll(this)
                }
            }
        }
        RadioWidgetProvider.updateAll(this)
        RadioTileService.requestUpdate(this)
        // 同名台可能还有更多备用地址，后台补拉一次（不阻塞播放）
        Thread {
            try {
                val alternates = RadioBrowserApi.fetchAlternates(station.name)
                if (alternates.isNotEmpty()) {
                    val merged = (candidates + alternates).distinct().take(5)
                    if (merged.size > candidates.size) {
                        candidates = merged
                        PlayerState.update { it.copy(sourceCount = merged.size) }
                        Log.i(TAG, "Alternates for ${station.name}: ${merged.size} candidates")
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "fetchAlternates failed: ${e.message}")
            }
        }.start()
    }

    /** 桌面插件/通知栏的上/下一台：在当前台单里按顺序切，循环。手动切台清空自动失败链。 */
    private fun playAdjacent(delta: Int) {
        autoFailChain.clear()
        val current = currentStation ?: return
        val repo = StationRepository(applicationContext)
        repo.load {}
        val list = repo.stations
        if (list.isEmpty()) return
        val idx = list.indexOfFirst { it.uuid == current.uuid }
        if (idx < 0) {
            playStation(list.first())
            return
        }
        val next = list[(idx + delta + list.size) % list.size]
        playStation(next)
    }

    /** 自动切台时找下一个台（按台单顺序，循环）；找不到返回 null。 */
    private fun nextStationAfter(current: Station?): Station? {
        val repo = StationRepository(applicationContext)
        repo.load {}
        val list = repo.stations
        if (list.isEmpty()) return null
        if (current == null) return list.first()
        val idx = list.indexOfFirst { it.uuid == current.uuid }
        if (idx < 0) return list.first()
        return list[(idx + 1) % list.size]
    }

    /** 媒体卡片渠道：低重要度不响铃，锁屏公开显示。 */
    private fun ensureMediaChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                MEDIA_CHANNEL_ID, "播放器", NotificationManager.IMPORTANCE_LOW
            ).apply {
                setShowBadge(false)
                lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
            }
            nm.createNotificationChannel(channel)
        }
    }

    /**
     * 自建媒体通知（1.0.27）：MediaSessionService 在播放状态/元数据变化时调用，
     * 返回的通知由系统渲染成下拉大卡片 + 锁屏播放器。
     */
    @OptIn(UnstableApi::class)
    private val mediaNotificationProvider = object : MediaNotification.Provider {
        override fun createNotification(
            mediaSession: MediaSession,
            customLayout: ImmutableList<CommandButton>,
            actionFactory: MediaNotification.ActionFactory,
            onNotificationChangedCallback: MediaNotification.Provider.Callback,
        ): MediaNotification {
            ensureMediaChannel()
            val sessionPlayer = mediaSession.player
            val metadata = sessionPlayer.mediaMetadata
            val title = metadata.title?.toString()?.takeIf { it.isNotEmpty() }
                ?: currentStation?.name ?: "MX"
            val artist = metadata.artist?.toString()?.takeIf { it.isNotEmpty() }
                ?: currentStation?.let { "${it.category} · MX" } ?: "MX"
            val artwork = metadata.artworkData?.let {
                try { BitmapFactory.decodeByteArray(it, 0, it.size) } catch (e: Exception) { null }
            }
            val sessionIntent = PendingIntent.getActivity(
                this@RadioService, 0, Intent(this@RadioService, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val playing = sessionPlayer.playWhenReady
            val builder = NotificationCompat.Builder(this@RadioService, MEDIA_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_radio_tile)
                .setContentTitle(title)
                .setContentText(artist)
                .setContentIntent(sessionIntent)
                .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setOngoing(playing)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .addAction(actionFactory.createMediaAction(
                    mediaSession,
                    IconCompat.createWithResource(this@RadioService, R.drawable.ic_skip_previous),
                    "上一台", Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM))
                .addAction(actionFactory.createMediaAction(
                    mediaSession,
                    IconCompat.createWithResource(
                        this@RadioService,
                        if (playing) R.drawable.ic_pause else R.drawable.ic_play),
                    if (playing) "暂停" else "播放", Player.COMMAND_PLAY_PAUSE))
                .addAction(actionFactory.createMediaAction(
                    mediaSession,
                    IconCompat.createWithResource(this@RadioService, R.drawable.ic_skip_next),
                    "下一台", Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM))
                .setStyle(
                    // Media3 自带 MediaStyle 直接吃 MediaSession；
                    // androidx.media 的 setMediaSession 要 MediaSessionCompat.Token，
                    // 传 platformToken 会 Argument type mismatch（1.0.27 编译报错修）
                    MediaStyleNotificationHelper.MediaStyle(mediaSession)
                        .setShowActionsInCompactView(0, 1, 2)
                )
            if (artwork != null) builder.setLargeIcon(artwork)
            return MediaNotification(NOTIFY_ID_FOREGROUND, builder.build())
        }

        override fun handleCustomCommand(
            mediaSession: MediaSession,
            action: String,
            extras: android.os.Bundle,
        ): Boolean = false
    }

    /**
     * 立刻进前台（冷启动保护）：
     * startForegroundService 起服务后，系统只给约 5 秒让服务调 startForeground；
     * 原来全靠 Media3 在播放器出声后才发媒体通知来转前台——冷启动 + 慢流 + 起播缓冲 5 秒
     * 很容易超时，服务直接被系统杀掉。这里一进来就先占一个前台通知，
     * 等播放器 READY、Media3 的媒体通知接手后，再把这个占位通知撤掉。
     */
    @OptIn(UnstableApi::class)
    private fun promoteToForegroundNow(title: String) {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "播放状态", NotificationManager.IMPORTANCE_DEFAULT)
                )
            }
            // 通知上写清正在播哪个台：传入的台名优先，其次用当前台，最后才用 MX
            val name = title.takeIf { it.isNotEmpty() && it != "MX" }
                ?: currentStation?.name?.takeIf { it.isNotEmpty() }
                ?: "MX"
            val intent = Intent(this, MainActivity::class.java)
            val pi = PendingIntent.getActivity(
                this, 0, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            ensureMediaChannel()
            val builder = NotificationCompat.Builder(this, MEDIA_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_radio_tile)
                .setContentTitle(name)
                .setContentText("正在播放")
                .setContentIntent(pi)
                .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
            mediaSession?.let {
                builder.setStyle(MediaStyleNotificationHelper.MediaStyle(it))
            }
            startForeground(NOTIFY_ID_FOREGROUND, builder.build())
        } catch (e: Exception) {
            Log.w(TAG, "promote to foreground failed: ${e.message}")
        }
    }

    /** 播放已结束的通知（整张台单都播不了时发；点通知回到主界面）。 */
    private fun notifyPlaybackEnded() {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "播放状态", NotificationManager.IMPORTANCE_DEFAULT)
                )
            }
            val intent = Intent(this, MainActivity::class.java)
            val pi = PendingIntent.getActivity(
                this, 0, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val n = NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle("MX")
                .setContentText("全部电台都播不了，播放已结束")
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            nm.notify(NOTIFY_ID_ENDED, n)
        } catch (e: Exception) {
            Log.w(TAG, "notify playback ended failed: ${e.message}")
        }
    }

    /**
     * 恢复播放（1.0.30 修长暂停不播）：短暂停直接 play() 用缓冲续；
     * 暂停超过 20 秒、或播放器已 IDLE/ENDED（连接被服务端/代理掐了），
     * 旧源 play() 只会无限缓冲或报错，必须重连当前源。
     */
    private fun resumePlayback(p: Player) {
        val pausedForMs = if (pausedAtMs > 0L) SystemClock.elapsedRealtime() - pausedAtMs else 0L
        pausedAtMs = 0L
        val stale = p.playbackState == Player.STATE_IDLE || p.playbackState == Player.STATE_ENDED
        if ((pausedForMs > 20_000L || stale) && currentStation != null && candidates.isNotEmpty()) {
            Log.i(TAG, "Resume after ${pausedForMs}ms pause (state=${p.playbackState}), reconnecting source")
            sourceRetryCount = 0
            reloadingAfterPause = true
            trySource(candidateIndex)
            reloadingAfterPause = false
        } else {
            p.play()
        }
    }

    fun togglePlayPause() {
        // 整单失败等自动重试时按了播放：不等了，立刻从用户选的台重试。
        if (waitingForRestart) {
            cancelRestart()
            waitingForRestart = false
            preferredStation?.let { playStation(it) }
            return
        }
        // 等待网络时按了播放/暂停：有网就立刻续播，没网就当用户主动停掉（之后不自动续）。
        if (waitingForNetwork) {
            if (isNetworkAvailable()) {
                resumeFromWaiting()
            } else {
                cancelWaiting()
                PlayerState.update { it.copy(isPlaying = false, isBuffering = false) }
            }
            return
        }
        val p = player ?: return
        // 1.0.23：按 playWhenReady 判断，不按 isPlaying——缓冲时 isPlaying=false，
        // 以前这时按暂停会走进 play()，等于暂停不了。
        if (p.playWhenReady) {
            userPaused = true
            focusPaused = false
            cancelFocusResumePoll()
            cancelRestart()
            resumeOnReconnect = false
            cancelReadyTimeout()
            cancelRetryAndWatchdog()
            p.pause()
            PlayerState.update { it.copy(isPlaying = false, isBuffering = false) }
        } else if (currentStation != null) {
            userPaused = false
            focusPaused = false
            cancelFocusResumePoll()
            cancelRestart()
            resumePlayback(p)
        }
    }

    /** 实际音量 = 音量均衡增益 × 定时淡出增益（两样都默认开、都没有单独设置项）。 */
    private fun applyVolume() {
        player?.volume = (loudnessNormalizer.gain * fadeGain).coerceIn(0f, 1f)
    }

    fun stop() {
        cancelReadyTimeout()
        cancelRetryAndWatchdog()
        cancelWaitingPoll()
        cancelFocusResumePoll()
        cancelRestart()
        sourceRetryCount = 0
        cancelSleepTimer()
        loudnessNormalizer.reset()
        waitingForNetwork = false
        resumeOnReconnect = false
        waitingForRestart = false
        player?.stop()
        userPaused = false
        focusPaused = false
        currentStation = null
        canonicalMetadata = null
        PlayerState.update {
            it.copy(
                station = null, isPlaying = false, isBuffering = false,
                trackTitle = null, trackArtist = null, waitingForNetwork = false
            )
        }
        RadioWidgetProvider.updateAll(this)
    }

    /**
     * 定时关闭（晚上听着入睡用）：到点彻底停播。倒计时跑在 Service 的主线程 Handler 上，
     * 屏幕关了、APP 切后台了照样到点停；进程被系统杀了定时也跟着没了（可接受）。
     * 定时停播算用户停播：resumeOnReconnect 置 false，之后网络回来也不续播。
     */
    fun setSleepTimer(minutes: Int) {
        cancelSleepTimer()
        sleepTimerEndMs = SystemClock.elapsedRealtime() + minutes * 60_000L
        val endMs = sleepTimerEndMs
        val expiry = Runnable { stopBySleepTimer() }
        sleepTimerRunnable = expiry
        mainHandler.postDelayed(expiry, minutes * 60_000L)
        // 定时淡出（默认开）：最后 30 秒每 250ms 把音量按剩余比例降一点，到点正好为 0。
        val fadeStartDelay = (minutes * 60_000L - SLEEP_FADE_MS).coerceAtLeast(0L)
        val fade = object : Runnable {
            override fun run() {
                if (sleepTimerEndMs == 0L) return
                val remaining = sleepTimerEndMs - SystemClock.elapsedRealtime()
                fadeGain = (remaining.toFloat() / SLEEP_FADE_MS).coerceIn(0f, 1f)
                applyVolume()
                if (remaining > 0) {
                    sleepFadeRunnable = this
                    mainHandler.postDelayed(this, 250L)
                }
            }
        }
        sleepFadeRunnable = fade
        mainHandler.postDelayed(fade, fadeStartDelay)
        // 每 30 秒推一次状态，让详情页的剩余时间刷新。
        val tick = object : Runnable {
            override fun run() {
                if (sleepTimerEndMs == 0L) return
                PlayerState.update { it.copy(sleepTimerEndMs = endMs) }
                sleepTimerTickRunnable = this
                mainHandler.postDelayed(this, 30_000L)
            }
        }
        sleepTimerTickRunnable = tick
        mainHandler.postDelayed(tick, 30_000L)
        PlayerState.update { it.copy(sleepTimerEndMs = endMs) }
        Log.i(TAG, "Sleep timer set: $minutes min")
    }

    fun cancelSleepTimer() {
        sleepTimerRunnable?.let { mainHandler.removeCallbacks(it) }
        sleepTimerRunnable = null
        sleepFadeRunnable?.let { mainHandler.removeCallbacks(it) }
        sleepFadeRunnable = null
        if (fadeGain != 1f) {
            fadeGain = 1f // 淡出中途取消定时：音量立刻恢复
            applyVolume()
        }
        sleepTimerTickRunnable?.let { mainHandler.removeCallbacks(it) }
        sleepTimerTickRunnable = null
        if (sleepTimerEndMs != 0L) {
            sleepTimerEndMs = 0L
            PlayerState.update { it.copy(sleepTimerEndMs = 0L) }
        }
    }

    private fun stopBySleepTimer() {
        Log.i(TAG, "Sleep timer expired, stopping playback")
        // 定时停播 = 用户停播：网络回来也不续播；正在等网也一并取消。
        resumeOnReconnect = false
        waitingForNetwork = false
        stop()
    }

    /** 规范元数据：标题永远是台名（不让流里的 ICY 标题盖掉），封面是台 logo 或 APP 图标。 */
    private fun buildMetadata(station: Station, artworkBytes: ByteArray?): MediaMetadata {
        val builder = MediaMetadata.Builder()
            .setTitle(station.name)
            .setArtist("${station.category} · MX")
        if (artworkBytes != null) {
            builder.setArtworkData(artworkBytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
        }
        return builder.build()
    }

    /**
     * 流标题是不是像文件标签的垃圾（如 ADWTAG_165000）：
     * 无空格、全大写字母/数字/下划线/连字符/点、且含数字、长度 ≥ 6。
     * 正常歌名（带空格、中文、大小写混合）一律放行。
     */
    private fun looksLikeFileTag(title: String): Boolean {
        if (title.contains(' ') || title.length < 6) return false
        if (!title.matches(Regex("[A-Z0-9_\\-.]+" ))) return false
        return title.any { it.isDigit() }
    }

    /**
     * 把流标题解析成（歌手，歌名）；解析不出或明显是广告/台内通知时返回 null。
     * 常见格式：
     * - "Artist - Title"（绝大多数台，如 Only Hits、SomaFM、Capital）
     * - "Title ~ Artist ~ Album ~ ..."（Virgin Radio Italy 的 ~ 分隔格式）
     * - "ADWTAG_155000 - Artist - Title"（Only Hits 在标题前加的广告标签，先去掉）
     * - "Title - Artist"（少数古典/公共台是这个顺序）。
     * 只有歌名、没有歌手时返回 (null, 歌名)。
     */
    private fun parseTrackTitle(raw: String): Pair<String?, String>? {
        var title = raw.trim()
        if (title.isEmpty()) return null
        // 去掉开头的广告标签：ADWTAG_155000 - ...
        title = title.replace(Regex("^[A-Z]{2,}_\\d+\\s*-\\s*"), "")
        // 广告/链接/台内通知不是歌：直接不要
        val lower = title.lowercase()
        if (title.contains("http://") || title.contains("https://") || title.contains("www.")) return null
        if (lower.startsWith("tracklist:") || lower.startsWith("listen live") ||
            lower.startsWith("advertisement") || lower.startsWith("ad break")
        ) return null
        // 多段用 " | " 拼在一起时只取第一段（如 Frisky 的 "A - B | C - D | ..."）
        title = title.split(" | ").firstOrNull()?.trim().orEmpty()
        if (title.isEmpty()) return null
        val dash = title.split(" - ", limit = 2)
        if (dash.size == 2 && dash[0].isNotBlank() && dash[1].isNotBlank()) {
            val artist = dash[0].trim()
            val track = dash[1].trim()
            // 歌手看起来像域名（discover.com 这种广告）就不要
            if (artist.matches(Regex("(?i)[a-z0-9\\-]+\\.(com|fm|net|org|de|it|nl|fr|co|io)\\b.*"))) return null
            return artist to track
        }
        val tilde = title.split("~").map { it.trim() }.filter { it.isNotEmpty() }
        if (tilde.size >= 2) return tilde[0] to tilde[1]
        return null to title
    }

    /** 缓存里已有的封面图字节（没有则 null；下载是异步的，由 ArtworkLoader.load 回填）。 */
    private fun cachedArtworkBytes(station: Station): ByteArray? {
        val bmp = ArtworkLoader.getCached(this, station) ?: return null
        return bitmapToPngBytes(bmp)
    }

    /** APP 图标的 PNG 字节（兜底封面）。 */
    @Volatile
    private var cachedAppIconBytes: ByteArray? = null

    private fun appIconBytes(): ByteArray? {
        // 1.0.33：APP 图标 PNG 字节只压一次，别每次切台都在主线程解码+压缩
        cachedAppIconBytes?.let { return it }
        val bmp = ArtworkLoader.appIconBitmap(this) ?: return null
        return bitmapToPngBytes(bmp)?.also { cachedAppIconBytes = it }
    }

    private fun bitmapToPngBytes(bmp: Bitmap): ByteArray? {
        return try {
            ByteArrayOutputStream().use { out ->
                bmp.compress(Bitmap.CompressFormat.PNG, 90, out)
                out.toByteArray()
            }
        } catch (e: Exception) {
            Log.w(TAG, "bitmap to bytes failed: ${e.message}")
            null
        }
    }

    /**
     * 同源退避重连：代理抖动/断流时先在同一地址重连（2/5/10 秒），
     * 次数用完才换下一个源。以前一报错就换源、源尽就换台，代理一抖就断流切台。
     */
    private fun retryOrNextSource(reason: String) {
        if (userPaused || focusPaused) return // 焦点暂停期间不重连抢焦点，焦点回来再续
        if (!isNetworkAvailable() && currentStation != null) {
            enterWaitingForNetwork()
            return
        }
        // 未校验就续播后很快又失败、且仍未校验：网还没真通，回等待态，
        // 别在假网络上一路换源换台把整张台单烧掉最后停住。
        if (unvalidatedResumeAtMs > 0L && !isNetworkValidated() &&
            SystemClock.elapsedRealtime() - unvalidatedResumeAtMs < WAITING_UNVALIDATED_MS &&
            currentStation != null
        ) {
            enterWaitingForNetwork()
            return
        }
        if (sourceRetryCount < MAX_SOURCE_RETRIES) {
            sourceRetryCount++
            val delayMs = when (sourceRetryCount) { 1 -> 1_000L; 2 -> 3_000L; else -> 6_000L } // 1.0.33 退避缩短：抖动恢复快，静默更短
            Log.w(TAG, "$reason; retrying same source ${candidateIndex + 1} " +
                "($sourceRetryCount/$MAX_SOURCE_RETRIES) in ${delayMs}ms")
            PlayerState.update { it.copy(isBuffering = true) }
            cancelRetryAndWatchdog()
            val r = Runnable {
                retryRunnable = null
                if (!userPaused && !focusPaused && currentStation != null) trySource(candidateIndex)
            }
            retryRunnable = r
            mainHandler.postDelayed(r, delayMs)
        } else {
            Log.w(TAG, "$reason; retries exhausted, trying next source")
            sourceRetryCount = 0
            trySource(candidateIndex + 1)
        }
    }

    private fun cancelRetryAndWatchdog() {
        retryRunnable?.let { mainHandler.removeCallbacks(it) }
        retryRunnable = null
        bufferingWatchdog?.let { mainHandler.removeCallbacks(it) }
        bufferingWatchdog = null
    }

    /** 连续缓冲太久（连接假死、不报错）：主动同源重连，别无限转圈。
     *  1.0.31：缓冲还在涨就不杀——1.0.30 重缓冲要攒 20 秒，慢代理 30 秒内攒不满很正常，
     *  以前到点就重连把已攒的缓冲全丢掉，反复重连永远播不出来，看起来就是暂停了。 */
    private fun scheduleBufferingWatchdog() {
        bufferingWatchdog?.let { mainHandler.removeCallbacks(it) }
        val bufferedAtStart = player?.totalBufferedDuration ?: 0L
        val r = Runnable {
            bufferingWatchdog = null
            val p = player ?: return@Runnable
            if (userPaused || focusPaused || !p.playWhenReady) return@Runnable
            if (p.playbackState == Player.STATE_BUFFERING) {
                if (p.totalBufferedDuration > bufferedAtStart + 2_000L) {
                    Log.i(TAG, "Buffering but progressing (${bufferedAtStart}ms -> " +
                        "${p.totalBufferedDuration}ms), watchdog extended")
                    scheduleBufferingWatchdog()
                } else {
                    retryOrNextSource("Buffering watchdog ${BUFFERING_WATCHDOG_MS}ms no progress")
                }
            }
        }
        bufferingWatchdog = r
        mainHandler.postDelayed(r, BUFFERING_WATCHDOG_MS)
    }

    private fun trySource(index: Int) {
        val p = player ?: return
        if (index >= candidates.size) {
            // 一个台的全部候选都失败：断网了就停住等网，别继续切台、别报“全部播不了”。
            if (!isNetworkAvailable() && currentStation != null) {
                enterWaitingForNetwork()
                return
            }
            // 自动切到列表里的下一个台继续播；
            // 整张台单都试过一遍才停，并在通知栏提示。
            // （全在 Service 里跑：onPlayerError / 8 秒 READY 超时都挂在 Service 的
            // 播放器上，后台、锁屏、切到别的 APP 时照样触发，不依赖界面。）
            cancelReadyTimeout()
            waitingForRestart = true // 先立标记：stop() 触发的暂停不算用户暂停
            p.stop()
            val failed = currentStation
            if (failed != null) autoFailChain.add(failed.uuid)
            val next = nextStationAfter(failed)
            if (next == null || autoFailChain.contains(next.uuid)) {
                // 1.0.31：整单都失败不再直接停掉等手动（多半是代理/网络还没恢复），
                // 60 秒后从用户选的台自动再来一轮；用户暂停/选台/定时停都会取消。
                Log.w(TAG, "All stations failed (${autoFailChain.size} tried), " +
                    "auto-retry in ${RESTART_AFTER_ALL_FAILED_MS}ms")
                autoFailChain.clear()
                PlayerState.update {
                    it.copy(isPlaying = false, isBuffering = true, error = null)
                }
                cancelRestart()
                val r = Runnable {
                    restartRunnable = null
                    waitingForRestart = false
                    if (userPaused || focusPaused) return@Runnable
                    val target = preferredStation ?: failed ?: return@Runnable
                    Log.i(TAG, "Auto-retrying ${target.name} after all-stations failure")
                    playStation(target, auto = true)
                }
                restartRunnable = r
                mainHandler.postDelayed(r, RESTART_AFTER_ALL_FAILED_MS)
                return
            }
            Log.i(TAG, "All ${candidates.size} sources failed for ${failed?.name}, auto-advancing to ${next.name}")
            playStation(next, auto = true)
            return
        }
        candidateIndex = index
        val url = candidates[index]
        Log.i(TAG, "Trying source ${index + 1}/${candidates.size}: $url")
        PlayerState.update { it.copy(sourceIndex = index, sourceCount = candidates.size, isBuffering = true) }
        val mediaItem = MediaItem.Builder()
            .setUri(url)
            // HLS 直播偏移放宽（1.0.30）：默认贴着直播边缘，前面攒不了多少缓冲；
            // 目标落后直播 60 秒，代理抖动时有得吃。MP3/AAC 直播流不受此项影响。
            .setLiveConfiguration(
                MediaItem.LiveConfiguration.Builder()
                    .setTargetOffsetMs(60_000)
                    .setMinOffsetMs(30_000)
                    .setMaxOffsetMs(180_000)
                    .build()
            )
            .setMediaMetadata(canonicalMetadata ?: MediaMetadata.Builder().setTitle(currentStation?.name).build())
            .build()
        val httpFactory = DefaultHttpDataSource.Factory()
            .setUserAgent("MusicRadio/1.0")
            .setConnectTimeoutMs(10_000)
            .setReadTimeoutMs(25_000) // 读超时 25 秒（1.0.33：45 秒太久，连接假死时静默太长；看门狗 15 秒无进展会先重连）
            .setAllowCrossProtocolRedirects(true)
        val source = if (url.contains(".m3u8", ignoreCase = true)) {
            HlsMediaSource.Factory(httpFactory).createMediaSource(mediaItem)
        } else {
            ProgressiveMediaSource.Factory(httpFactory).createMediaSource(mediaItem)
        }
        startTimeMs = System.currentTimeMillis()
        p.setMediaSource(source)
        p.prepare()
        if (userPaused || focusPaused) p.pause() else p.play() // 用户/焦点暂停中重挂源也不能自动播
        scheduleReadyTimeout()
    }

    private var readyTimeoutExtensions = 0

    private fun scheduleReadyTimeout() {
        cancelReadyTimeout()
        readyTimeoutExtensions = 0
        scheduleReadyTimeoutInternal()
    }

    private fun scheduleReadyTimeoutInternal() {
        val bufferedAtStart = player?.totalBufferedDuration ?: 0L
        val r = Runnable {
            val p = player ?: return@Runnable
            if (userPaused || focusPaused || !p.playWhenReady) return@Runnable // 暂停中不换源、不顶播
            if (p.playbackState != Player.STATE_READY) {
                // 1.0.31：缓冲还在涨就多等一轮（最多 2 次）——起播要攒 10 秒，
                // 慢代理 20 秒没攒满不等于源死了，杀掉重连只会永远起不来。
                if (p.playbackState == Player.STATE_BUFFERING &&
                    p.totalBufferedDuration > bufferedAtStart + 2_000L &&
                    readyTimeoutExtensions < 2
                ) {
                    readyTimeoutExtensions++
                    Log.i(TAG, "Not READY yet but buffering progressing, extending ready timeout")
                    scheduleReadyTimeoutInternal()
                    return@Runnable
                }
                // 8 秒没 READY：断网了就停住等网，别换源。
                if (!isNetworkAvailable() && currentStation != null) {
                    Log.w(TAG, "Source ${candidateIndex + 1} not READY and network down, waiting")
                    enterWaitingForNetwork()
                    return@Runnable
                }
                retryOrNextSource("Source ${candidateIndex + 1} not READY in ${READY_TIMEOUT_MS}ms")
            }
        }
        readyTimeout = r
        mainHandler.postDelayed(r, READY_TIMEOUT_MS)
    }

    private fun cancelReadyTimeout() {
        readyTimeout?.let { mainHandler.removeCallbacks(it) }
        readyTimeout = null
    }

    /**
     * 播放/暂停的意图跟踪：通知栏、详情页、锁屏的播放暂停都走 MediaSession，
     * 以 COMMAND_PLAY_PAUSE 命令进来。等待网络时按了播放：有网就立刻从同一源续播；
     * 没网就留在等待态（播放器停着，按暂停没有意义——按钮显示的就是播放）。
     * 用户自己按暂停的“不再续播”由 onIsPlayingChanged 里记（见下）。
     */
    private val sessionCallback = object : MediaSession.Callback {
        @OptIn(UnstableApi::class)
        override fun onConnect(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
        ): MediaSession.ConnectionResult {
            val result = super.onConnect(session, controller)
            // 系统下拉卡片/锁屏按这里给的命令排按钮：补上一台/下一台，去掉直播用不上的快退/快进。
            val playerCommands = result.availablePlayerCommands.buildUpon()
                .add(Player.COMMAND_SEEK_TO_PREVIOUS)
                .add(Player.COMMAND_SEEK_TO_NEXT)
                .add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
                .add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
                .remove(Player.COMMAND_SEEK_BACK)
                .remove(Player.COMMAND_SEEK_FORWARD)
                .build()
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailableSessionCommands(result.availableSessionCommands)
                .setAvailablePlayerCommands(playerCommands)
                .build()
        }

        override fun onPlayerCommandRequest(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            playerCommand: Int,
        ): Int {
            if (playerCommand == Player.COMMAND_PLAY_PAUSE && waitingForNetwork) {
                if (isNetworkAvailable()) {
                    // 推迟一帧再续：命令随后还会落到播放器上执行一次 play/pause 切换，
                    // 立刻续播会被那次切换又暂停回去（通知栏按播放没反应）。
                    mainHandler.post { if (waitingForNetwork) resumeFromWaiting() }
                }
            }
            return super<MediaSession.Callback>.onPlayerCommandRequest(
                session, controller, playerCommand
            )
        }
    }

    private val playerListener = object : Player.Listener {
        override fun onPlaybackStateChanged(state: Int) {
            val p = player ?: return
            when (state) {
                Player.STATE_READY -> {
                    cancelReadyTimeout()
                    sourceRetryCount = 0 // 播起来了，同源重连次数清零
                    unvalidatedResumeAtMs = 0L
                    bufferingWatchdog?.let { mainHandler.removeCallbacks(it) }
                    bufferingWatchdog = null
                    // 占位通知与媒体通知同 ID：Media3 已原地替换成大播放器卡片，不能再 cancel，
                    // 否则会把系统媒体卡片一起撤掉（1.0.20 修）。
                    PlayerState.update { it.copy(isPlaying = p.isPlaying, isBuffering = false) }
                    Log.i(TAG, "READY source ${candidateIndex + 1}/${candidates.size} in ${System.currentTimeMillis() - startTimeMs}ms")
                }
                Player.STATE_BUFFERING -> {
                    PlayerState.update { it.copy(isBuffering = true) }
                    if (!userPaused && p.playWhenReady) scheduleBufferingWatchdog()
                }
                Player.STATE_IDLE, Player.STATE_ENDED -> {
                    if (state == Player.STATE_ENDED) {
                        // 直播流不该结束；当作断流，换源重试（断网了就等网，不换源）
                        if (userPaused || focusPaused) return // 用户/焦点暂停后流结束不自动续播
                        retryOrNextSource("Stream ended unexpectedly")
                    }
                }
            }
            RadioWidgetProvider.updateAll(this@RadioService)
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            // 1.0.31 修“播着播着暂停、要手动再开”：以前不分原因，任何暂停都记成用户暂停，
            // 自动逻辑就再也不敢续了。实际上暂停分三种：
            // - 用户/遥控/耳机拔出：真暂停，不自动续（1.0.23 的意图跟踪保留）；
            // - 音频焦点被抢 / 抑制太久被系统暂停：不是用户意思，焦点空出来自动续；
            // - 流结束等内部原因：走换源重连。
            if (currentStation != null) {
                if (!playWhenReady) {
                    when (reason) {
                        Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS,
                        Player.PLAY_WHEN_READY_CHANGE_REASON_SUPPRESSED_TOO_LONG -> {
                            if (!userPaused && !waitingForNetwork) {
                                focusPaused = true
                                cancelReadyTimeout(); cancelRetryAndWatchdog()
                                if (pausedAtMs == 0L) pausedAtMs = SystemClock.elapsedRealtime()
                                Log.i(TAG, "Paused by audio focus (reason=$reason), will auto-resume")
                                scheduleFocusResumePoll()
                            }
                        }
                        Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM -> {
                            // 流结束：STATE_ENDED 那条路会换源重连，这里只别记成用户暂停
                            Log.i(TAG, "Paused at end of media item, stream-end retry will handle")
                        }
                        else -> {
                            // 用户请求 / 遥控 / 耳机拔出。
                            // 等网/等重试时内部 stop() 也走这个原因，不算用户暂停。
                            if (!waitingForNetwork && !waitingForRestart) {
                                userPaused = true
                                focusPaused = false
                                cancelFocusResumePoll()
                                cancelRestart()
                                resumeOnReconnect = false
                                cancelReadyTimeout(); cancelRetryAndWatchdog()
                                if (pausedAtMs == 0L) pausedAtMs = SystemClock.elapsedRealtime()
                            }
                        }
                    }
                } else {
                    val wasPaused = userPaused || focusPaused
                    userPaused = false
                    focusPaused = false
                    cancelFocusResumePoll()
                    when {
                        waitingForNetwork -> {
                            // 界面/通知按了播放：有网立刻从同一源续（光 play() 救不回已 stop 的源）
                            if (isNetworkAvailable()) resumeFromWaiting()
                        }
                        waitingForRestart -> {
                            cancelRestart()
                            waitingForRestart = false
                            preferredStation?.let { playStation(it, auto = true) }
                        }
                        wasPaused && !reloadingAfterPause -> {
                            // 通知/锁屏/媒体卡恢复也走这里：长暂停同样重连，别只 play() 卡死
                            player?.let { resumePlayback(it) }
                        }
                    }
                }
            }
            PlayerState.update {
                it.copy(isPlaying = playWhenReady && player?.isPlaying == true,
                    isBuffering = playWhenReady && player?.playbackState == Player.STATE_BUFFERING)
            }
            RadioWidgetProvider.updateAll(this@RadioService)
            RadioTileService.requestUpdate(this@RadioService)
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            // 1.0.31：这里以前一律清 resumeOnReconnect、isBuffering=false——
            // 缓冲/断流时 isPlaying 也是 false，等于把断网自动续播标记清掉、
            // 界面还显示成已暂停。用户暂停的清理由 onPlayWhenReadyChanged 按原因处理。
            val p = player
            PlayerState.update {
                it.copy(
                    isPlaying = isPlaying,
                    isBuffering = !isPlaying && p?.playWhenReady == true &&
                        p.playbackState == Player.STATE_BUFFERING
                )
            }
            RadioWidgetProvider.updateAll(this@RadioService)
            RadioTileService.requestUpdate(this@RadioService)
        }

        override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
            // 流里的 ICY 标题（如 ADWTAG_165000...）会盖掉台名：只处理像文件标签的
            // 垃圾标题（无空格、全大写/数字/下划线、带数字），正常歌名放行（有用信息）。
            // Media3 没有直接改元数据的 API，只能重挂当前源；同一垃圾标题 120 秒内
            // 只处理一次，避免流反复送同一个标签时不停重启。
            val station = currentStation ?: return
            val title = mediaMetadata.title?.toString().orEmpty()
            if (title.isNotEmpty() && title != station.name && looksLikeFileTag(title)) {
                val now = android.os.SystemClock.elapsedRealtime()
                if (title == lastIcyRevertTitle && now - lastIcyRevertMs < ICY_REVERT_COOLDOWN_MS) return
                lastIcyRevertTitle = title
                lastIcyRevertMs = now
                Log.i(TAG, "ICY file-tag title '$title' replaced with station name '${station.name}'")
                // 1.0.30：播着时不为 ICY 垃圾标题重挂源（丢缓冲断流）；没播起来时才重挂纠正标题
                if (!userPaused && player?.playbackState != Player.STATE_READY) trySource(candidateIndex)
                return
            }
            // 当前曲目识别（免费路径：流的 ICY/ID3 标题，不用付费指纹服务）：
            // 标题是台名说明流没送曲名——不清除已识别的曲目（重挂源时标题会短暂变回台名；
            // 曲目只在切台/停止时清除）。
            if (title.isEmpty() || title == station.name) return
            val parsed = parseTrackTitle(title) ?: return
            val current = PlayerState.state.value
            if (current.trackTitle != parsed.second || current.trackArtist != parsed.first) {
                Log.i(TAG, "Now playing: ${parsed.first} - ${parsed.second}")
                PlayerState.update {
                    it.copy(
                        trackArtist = parsed.first,
                        trackTitle = parsed.second
                    )
                }
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            Log.w(TAG, "Player error on source ${candidateIndex + 1}: ${error.message}")
            if (userPaused || focusPaused) return // 暂停中报错不自动换源续播
            // 先同源退避重连（代理抖动多半能自己回来），用完才换源；
            // 断网则停住等网，不一路换源换台耗掉整张台单。
            retryOrNextSource("Player error")
        }
    }

    /**
     * 会话层播放器包装：直播流是单条目，ExoPlayer 不报 next/previous 命令，
     * 系统下拉大卡片就只有播放/暂停。这里把上一台/下一台映射到台单切台，
     * 并同步修正监听器收到的可用命令（不修正的话会话侧命令会被旧回调覆盖）。
     */
    private inner class StationForwardingPlayer(player: Player) : ForwardingPlayer(player) {
        private val listenerMap = IdentityHashMap<Player.Listener, Player.Listener>()

        private fun patched(commands: Player.Commands): Player.Commands =
            commands.buildUpon()
                .add(Player.COMMAND_SEEK_TO_PREVIOUS)
                .add(Player.COMMAND_SEEK_TO_NEXT)
                .add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
                .add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
                .remove(Player.COMMAND_SEEK_BACK)
                .remove(Player.COMMAND_SEEK_FORWARD)
                .build()

        override fun getAvailableCommands(): Player.Commands = patched(super.getAvailableCommands())

        override fun isCommandAvailable(command: Int): Boolean = when (command) {
            Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_NEXT,
            Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM -> true
            Player.COMMAND_SEEK_BACK, Player.COMMAND_SEEK_FORWARD -> false
            else -> super.isCommandAvailable(command)
        }

        override fun addListener(listener: Player.Listener) {
            val wrapped = object : Player.Listener by listener {
                override fun onAvailableCommandsChanged(availableCommands: Player.Commands) {
                    listener.onAvailableCommandsChanged(patched(availableCommands))
                }
            }
            listenerMap[listener] = wrapped
            super.addListener(wrapped)
        }

        override fun removeListener(listener: Player.Listener) {
            super.removeListener(listenerMap.remove(listener) ?: listener)
        }

        override fun hasNextMediaItem(): Boolean = true
        override fun hasPreviousMediaItem(): Boolean = true
        override fun seekToNext() = playAdjacent(1)
        override fun seekToNextMediaItem() = playAdjacent(1)
        override fun seekToPrevious() = playAdjacent(-1)
        override fun seekToPreviousMediaItem() = playAdjacent(-1)
    }

    override fun onDestroy() {
        cancelReadyTimeout()
        cancelRetryAndWatchdog()
        cancelWaitingPoll()
        cancelFocusResumePoll()
        cancelRestart()
        cancelSleepTimer()
        unregisterNetworkCallback()
        mediaSession?.release()
        player?.release()
        mediaSession = null
        player = null
        super.onDestroy()
    }
}
