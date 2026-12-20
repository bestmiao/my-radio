package com.mm.radio

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.lifecycle.lifecycleScope
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.mm.radio.data.AppUpdateChecker
import com.mm.radio.data.StationRepository
import com.mm.radio.model.Station
import com.mm.radio.player.PlayerState
import com.mm.radio.ui.StationAdapter
import kotlinx.coroutines.launch

/**
 * 主界面：分类 chips（喜欢/中文/日韩/欧美/其他，默认中文）
 * + 电台列表 + 底部播放条。没有搜索功能（用户要求取消）。
 * 码率筛选已取消（2026-12-06 用户不再要求码率）；台行里仍显示码率。
 */
class MainActivity : AppCompatActivity() {

    private lateinit var repository: StationRepository
    private lateinit var adapter: StationAdapter
    private var mediaController: MediaController? = null

    // 台单每 6 小时整点更新：前台一直开着跨过整点也要刷，定时到下一个整点复查
    private val refreshHandler = Handler(Looper.getMainLooper())
    private val refreshCheck = object : Runnable {
        override fun run() {
            repository.refreshIfDue { runOnUiThread { applyFilter() } }
            refreshHandler.postDelayed(this, repository.millisUntilNextBoundary())
        }
    }

    private var currentCategory = Station.CAT_FAVORITE

    /** 一个分类 chip：标题居中（2026-12-10 1.0.11 彩色字体：每个分类自带颜色，选中加粗）。 */
    private class ChipView(
        val cat: String,
        val root: FrameLayout,
        val label: TextView,
    )
    private val chipViews = ArrayList<ChipView>()

    private lateinit var nowPlayingBar: View
    private lateinit var nowPlayingName: TextView
    private lateinit var nowPlayingSub: TextView
    private lateinit var nowPlayingArtwork: android.widget.ImageView
    private lateinit var playPauseBtn: ImageButton
    private lateinit var favBtn: ImageButton

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { _ -> }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        repository = StationRepository(applicationContext)
        requestNotificationPermission()

        // 列表：点一个台就只播，不进详情页（详情页从底部播放条点进去）
        adapter = StationAdapter { station ->
            playStation(station)
        }
        findViewById<RecyclerView>(R.id.station_list).apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            adapter = this@MainActivity.adapter
        }

        // 顶栏版本号：跟随构建版本，不写死
        findViewById<TextView>(R.id.app_version).text = BuildConfig.VERSION_NAME

        // 分类 chips：喜欢 / 中文 / 日韩 / 欧美 / 其他（没有“全部”，默认中文）
        // 2026-12-07 1.0.10：收藏改名“喜欢”，移到第一个
        // 2026-12-07：5 个标题等宽铺满，左右两端与下方电台列表对齐，不超出白框
        // 标题必须各自居中：2026-12-07 1.0.9 取消了选中勾（勾会挤到标题上把字往右顶，
        // 真机截图确认）；2026-12-10 1.0.11 彩色字体：字永远是本分类颜色，选中加粗；
        // 标题 TextView 在 FrameLayout 里居中。
        // 2026-12-10 1.0.11 美化：includeFontPadding=false 去掉字体上下多余空白，
        // 字形才真正落在框正中间（不然看着偏上）。
        val chipGroup = findViewById<LinearLayout>(R.id.category_chips)
        val categories = listOf(
            Station.CAT_FAVORITE, Station.CAT_MANDARIN, Station.CAT_JP_KR,
            Station.CAT_WESTERN, Station.CAT_OTHER
        )
        val density = resources.displayMetrics.density
        for ((i, cat) in categories.withIndex()) {
            val frame = FrameLayout(this).apply {
                minimumHeight = (40 * density).toInt()
                // 等宽：各占 1/5 宽度；chip 间 8dp 间距，首尾两端不留边距
                val halfGap = (4 * density).toInt()
                layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                ).apply {
                    marginStart = if (i == 0) 0 else halfGap
                    marginEnd = if (i == categories.size - 1) 0 else halfGap
                }
                isClickable = true
                val outValue = TypedValue()
                theme.resolveAttribute(android.R.attr.selectableItemBackground, outValue, true)
                foreground = ContextCompat.getDrawable(this@MainActivity, outValue.resourceId)
                setOnClickListener { selectCategory(cat) }
            }
            val label = TextView(this).apply {
                text = cat
                gravity = Gravity.CENTER
                includeFontPadding = false
                textSize = 14f
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER
                )
            }
            frame.addView(label)
            chipGroup.addView(frame)
            chipViews.add(ChipView(cat, frame, label))
        }
        updateChipSelection()

        // 底部播放条（点一下进播放详情页）
        nowPlayingBar = findViewById(R.id.now_playing_bar)
        nowPlayingName = findViewById(R.id.now_playing_name)
        nowPlayingSub = findViewById(R.id.now_playing_sub)
        nowPlayingArtwork = findViewById(R.id.now_playing_artwork)
        playPauseBtn = findViewById(R.id.now_playing_play_pause)
        favBtn = findViewById(R.id.now_playing_fav)
        playPauseBtn.setOnClickListener { togglePlayPause() }
        favBtn.setOnClickListener { toggleFavorite() }
        nowPlayingBar.setOnClickListener {
            if (PlayerState.state.value.station != null) {
                startActivity(Intent(this, PlayerDetailActivity::class.java))
            }
        }

        // 播放状态订阅
        lifecycleScope.launch {
            PlayerState.state.collect { state ->
                adapter.playingUuid = state.station?.uuid
                adapter.isPlaying = state.isPlaying
                updateNowPlayingBar(state)
                state.error?.let {
                    Toast.makeText(this@MainActivity, it, Toast.LENGTH_SHORT).show()
                    PlayerState.clearError()
                }
            }
        }

        // 加载台单（内置 + 缓存，过期则后台自动更新）
        repository.load { runOnUiThread { applyFilter() } }
        connectMediaController()

        // 检查新版本（每天最多一次，失败静默）
        AppUpdateChecker.check(this)
    }

    override fun onStart() {
        super.onStart()
        applyFilter() // 从喜欢回来刷新
        // 后台放过 6 小时整点再回来，Activity 没重建、load() 不走，这里补查台单更新
        repository.refreshIfDue { runOnUiThread { applyFilter() } }
        refreshHandler.removeCallbacks(refreshCheck)
        refreshHandler.postDelayed(refreshCheck, repository.millisUntilNextBoundary())
    }

    override fun onStop() {
        refreshHandler.removeCallbacks(refreshCheck)
        super.onStop()
    }

    private fun connectMediaController() {
        val token = SessionToken(this, ComponentName(this, RadioService::class.java))
        val future = MediaController.Builder(this, token).buildAsync()
        future.addListener({ mediaController = future.get() }, ContextCompat.getMainExecutor(this))
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    /** 分类颜色（2026-12-10 1.0.11 彩色字体，v8 图）：字色 + 浅底。 */
    private fun categoryColors(cat: String): Pair<Int, Int> = when (cat) {
        Station.CAT_FAVORITE -> R.color.accent to R.color.accent_pale
        Station.CAT_MANDARIN -> R.color.cat_orange to R.color.cat_orange_pale
        Station.CAT_JP_KR -> R.color.cat_teal to R.color.cat_teal_pale
        Station.CAT_WESTERN -> R.color.cat_blue to R.color.cat_blue_pale
        else -> R.color.cat_purple to R.color.cat_purple_pale
    }

    /** 圆角药丸底：浅底 + 本色描边，选中描边更深。 */
    private fun pillDrawable(cat: String, selected: Boolean): GradientDrawable {
        val density = resources.displayMetrics.density
        val (colorRes, paleRes) = categoryColors(cat)
        val color = ContextCompat.getColor(this, colorRes)
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 20 * density
            setColor(ContextCompat.getColor(this@MainActivity, paleRes))
            setStroke(
                (1 * density).toInt(),
                ColorUtils.setAlphaComponent(color, if (selected) 170 else 70)
            )
        }
    }

    /** 按当前分类刷新 5 个 chips：字永远是本分类颜色，选中加粗。 */
    private fun updateChipSelection() {
        for (cv in chipViews) {
            val selected = cv.cat == currentCategory
            cv.root.background = pillDrawable(cv.cat, selected)
            cv.label.setTextColor(
                ContextCompat.getColor(this, categoryColors(cv.cat).first)
            )
            cv.label.paint.isFakeBoldText = selected
        }
    }

    private fun selectCategory(cat: String) {
        currentCategory = cat
        updateChipSelection()
        // 切分类时列表轻微淡入，平滑过渡
        val list = findViewById<RecyclerView>(R.id.station_list)
        list.animate().alpha(0.35f).setDuration(120).withEndAction {
            applyFilter()
            list.animate().alpha(1f).setDuration(200).start()
        }.start()
    }

    private fun applyFilter() {
        val all = repository.stations
        val favs = repository.favorites()
        val list = when (currentCategory) {
            Station.CAT_FAVORITE -> all.filter { favs.contains(it.uuid) }
            else -> all.filter { it.category == currentCategory }
        }
        adapter.stations = list
        findViewById<TextView>(R.id.empty_hint).visibility =
            if (list.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun playStation(station: Station) {
        val intent = Intent(this, RadioService::class.java).apply {
            action = RadioService.ACTION_PLAY_STATION
            putExtra(RadioService.EXTRA_UUID, station.uuid)
            putExtra(RadioService.EXTRA_NAME, station.name)
            putExtra(RadioService.EXTRA_CATEGORY, station.category)
            putStringArrayListExtra(RadioService.EXTRA_URLS, ArrayList(station.urls))
            putExtra(RadioService.EXTRA_BITRATE, station.bitrate)
            putExtra(RadioService.EXTRA_CODEC, station.codec)
            putExtra(RadioService.EXTRA_FAVICON, station.favicon)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }

    private fun togglePlayPause() {
        mediaController?.let {
            if (it.playWhenReady) it.pause() else it.play() // 缓冲时也能暂停（1.0.23）
        }
    }

    private fun toggleFavorite() {
        val station = PlayerState.state.value.station ?: return
        val fav = !repository.isFavorite(station.uuid)
        repository.setFavorite(station.uuid, fav)
        updateFavIcon(station.uuid)
        if (currentCategory == Station.CAT_FAVORITE) applyFilter()
        Toast.makeText(this, if (fav) "已加入喜欢" else "已取消喜欢", Toast.LENGTH_SHORT).show()
    }

    private fun updateFavIcon(uuid: String) {
        favBtn.setImageResource(
            if (repository.isFavorite(uuid)) R.drawable.ic_heart_filled else R.drawable.ic_heart_outline
        )
    }

    private fun updateNowPlayingBar(state: PlayerState.State) {
        val station = state.station
        if (station == null) {
            nowPlayingBar.visibility = View.GONE
            return
        }
        nowPlayingBar.visibility = View.VISIBLE
        nowPlayingName.text = station.name
        // 播放条封面：有台 logo 就显示 logo，没有就显示 APP 图标
        val cachedArt = com.mm.radio.data.ArtworkLoader.getCached(this, station)
        if (cachedArt != null) {
            nowPlayingArtwork.setImageBitmap(cachedArt)
        } else {
            nowPlayingArtwork.setImageResource(R.mipmap.ic_launcher)
            com.mm.radio.data.ArtworkLoader.load(this, station) { bmp ->
                if (bmp != null && PlayerState.state.value.station?.uuid == station.uuid) {
                    nowPlayingArtwork.setImageBitmap(bmp)
                }
            }
        }
        val sourceText = if (state.sourceCount > 1) {
            "源 ${state.sourceIndex + 1}/${state.sourceCount}"
        } else {
            "源 1/1"
        }
        val playingText = when {
            state.waitingForNetwork -> "等待网络恢复… · $sourceText"
            state.isBuffering -> "正在连接… · $sourceText"
            state.isPlaying -> "正在播放 · $sourceText"
            else -> "已暂停 · $sourceText"
        }
        // 识别到当前曲目就显示曲目（歌手 - 歌名），否则显示播放状态/源
        nowPlayingSub.text = state.trackText?.let { "♪ $it" }
            ?: "$playingText · ${RadioService.updatedText(repository.lastUpdated)}"
        playPauseBtn.setImageResource(
            if (state.isPlaying) R.drawable.ic_pause else R.drawable.ic_play
        )
        updateFavIcon(station.uuid)
    }

    override fun onDestroy() {
        mediaController?.release()
        super.onDestroy()
    }
}
