package com.mm.radio

import android.content.ComponentName
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.mm.radio.data.ArtworkLoader
import com.mm.radio.data.StationRepository
import com.mm.radio.player.PlayerState
import com.mm.radio.ui.StationAdapter
import kotlinx.coroutines.launch

/**
 * 播放详情页：点电台 / 点底部播放条进入。
 * 大封面 + 台名 + 播放控制（上一台/播放暂停/下一台）+ 喜欢 + 定时关闭
 * （2026-12-09 1.0.10：闹钟拿掉，定时关闭放回详情页，喜欢行下面）。
 * 定时逻辑在 RadioService 里（倒计时跑在 Service，黑屏/后台也生效），这里只负责
 * 读 PlayerState.state 里的 sleepTimerEndMs 显示、发设定/取消的 Intent。
 */
class PlayerDetailActivity : AppCompatActivity() {

    companion object {
        /** 定时关闭可选时长（分钟），与原来定时页一致。 */
        private val SLEEP_TIMER_PRESETS = intArrayOf(15, 30, 60, 90)
    }

    private lateinit var repository: StationRepository
    private var mediaController: MediaController? = null

    private lateinit var artworkView: ImageView
    private lateinit var iconView: TextView
    private lateinit var nameView: TextView
    private lateinit var subtitleView: TextView
    private lateinit var sourceView: TextView
    private lateinit var playPauseBtn: ImageButton
    private lateinit var favIconView: ImageView
    private lateinit var favTextView: TextView

    private lateinit var timerStatusRow: View
    private lateinit var timerStatusText: TextView
    private val timerChipViews = ArrayList<TimerChip>()

    private class TimerChip(
        val minutes: Int,
        val root: FrameLayout,
        val label: TextView,
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_player_detail)
        repository = StationRepository(applicationContext)

        artworkView = findViewById(R.id.detail_artwork)
        iconView = findViewById(R.id.detail_icon)
        nameView = findViewById(R.id.detail_name)
        subtitleView = findViewById(R.id.detail_subtitle)
        sourceView = findViewById(R.id.detail_source)
        playPauseBtn = findViewById(R.id.detail_play_pause)
        favIconView = findViewById(R.id.detail_fav_icon)
        favTextView = findViewById(R.id.detail_fav_text)

        buildTimerChips()
        timerStatusRow = findViewById(R.id.timer_status_row)
        timerStatusText = findViewById(R.id.timer_status_text)
        findViewById<View>(R.id.timer_cancel_text).setOnClickListener { cancelTimer() }

        playPauseBtn.setOnClickListener {
            mediaController?.let { if (it.playWhenReady) it.pause() else it.play() } // 缓冲时也能暂停（1.0.23）
        }
        findViewById<View>(R.id.detail_prev).setOnClickListener {
            sendServiceAction(RadioService.ACTION_PREV_STATION)
        }
        findViewById<View>(R.id.detail_next).setOnClickListener {
            sendServiceAction(RadioService.ACTION_NEXT_STATION)
        }
        findViewById<View>(R.id.detail_fav_row).setOnClickListener { toggleFavorite() }

        lifecycleScope.launch {
            PlayerState.state.collect { state ->
                updateUi(state)
                updateTimerUi(state.sleepTimerEndMs)
                state.error?.let {
                    Toast.makeText(this@PlayerDetailActivity, it, Toast.LENGTH_SHORT).show()
                    PlayerState.clearError()
                }
            }
        }
        connectMediaController()
    }

    private fun connectMediaController() {
        val token = SessionToken(this, ComponentName(this, RadioService::class.java))
        val future = MediaController.Builder(this, token).buildAsync()
        future.addListener({ mediaController = future.get() }, ContextCompat.getMainExecutor(this))
    }

    private fun sendServiceAction(action: String) {
        val intent = Intent(this, RadioService::class.java).apply { this.action = action }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }

    /** 定时关闭选项：4 个等宽药丸，选中浅红底 + 红字，未选中玻璃底。 */
    private fun buildTimerChips() {
        val group = findViewById<LinearLayout>(R.id.timer_options)
        val density = resources.displayMetrics.density
        for ((i, minutes) in SLEEP_TIMER_PRESETS.withIndex()) {
            val frame = FrameLayout(this).apply {
                minimumHeight = (38 * density).toInt()
                val halfGap = (4 * density).toInt()
                layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                ).apply {
                    marginStart = if (i == 0) 0 else halfGap
                    marginEnd = if (i == SLEEP_TIMER_PRESETS.size - 1) 0 else halfGap
                }
                isClickable = true
                setOnClickListener { setTimer(minutes) }
            }
            val label = TextView(this).apply {
                text = "$minutes 分钟"
                gravity = Gravity.CENTER
                textSize = 15f
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER
                )
            }
            frame.addView(label)
            group.addView(frame)
            timerChipViews.add(TimerChip(minutes, frame, label))
        }
    }

    private fun updateTimerChips(selectedMinutes: Int) {
        for (chip in timerChipViews) {
            val selected = chip.minutes == selectedMinutes
            chip.root.background = timerPillDrawable(selected)
            chip.label.setTextColor(
                if (selected) ContextCompat.getColor(this, R.color.accent)
                else ContextCompat.getColor(this, R.color.text_primary)
            )
            chip.label.paint.isFakeBoldText = selected
        }
    }

    private fun timerPillDrawable(selected: Boolean): GradientDrawable {
        val density = resources.displayMetrics.density
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 19 * density
            setColor(
                ContextCompat.getColor(
                    this@PlayerDetailActivity,
                    if (selected) R.color.accent_pale else R.color.glass_fill
                )
            )
            setStroke(
                (1 * density).toInt(),
                ContextCompat.getColor(this@PlayerDetailActivity, R.color.glass_stroke)
            )
        }
    }

    /**
     * 按 Service 里的到期时间刷新定时区：有定时就显示“还剩 X 分钟”+ 取消定时，
     * 没定时就不显示倒计时行。选项高亮只在剩余分钟正好等于某个档位时亮（刚定上时）；
     * 时间走过去、剩余分钟不再等于档位时，倒计时行是唯一准数，不再硬亮某个选项。
     */
    private fun updateTimerUi(sleepTimerEndMs: Long) {
        val remainingMs = sleepTimerEndMs - SystemClock.elapsedRealtime()
        if (sleepTimerEndMs > 0L && remainingMs > 0L) {
            val remainingMin = ((remainingMs + 59_999L) / 60_000L).toInt()
            timerStatusText.text = "还剩 $remainingMin 分钟"
            timerStatusRow.visibility = View.VISIBLE
            val match = SLEEP_TIMER_PRESETS.firstOrNull { it == remainingMin } ?: -1
            updateTimerChips(match)
        } else {
            timerStatusRow.visibility = View.GONE
            updateTimerChips(-1)
        }
    }

    private fun setTimer(minutes: Int) {
        val intent = Intent(this, RadioService::class.java).apply {
            action = RadioService.ACTION_SET_SLEEP_TIMER
            putExtra(RadioService.EXTRA_SLEEP_MINUTES, minutes)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        Toast.makeText(this, "已设置 ${minutes}分钟后停止", Toast.LENGTH_SHORT).show()
    }

    private fun cancelTimer() {
        val intent = Intent(this, RadioService::class.java).apply {
            action = RadioService.ACTION_CANCEL_SLEEP_TIMER
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        Toast.makeText(this, "已取消定时", Toast.LENGTH_SHORT).show()
    }

    private fun updateUi(state: PlayerState.State) {
        val station = state.station ?: run {
            finish()
            return
        }
        nameView.text = station.name
        // 副标题：识别到当前曲目就显示曲目（歌手 - 歌名），否则显示台的分类/格式/码率
        subtitleView.text = state.trackText ?: station.subtitle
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
        sourceView.text = "$playingText · ${RadioService.updatedText(repository.lastUpdated)}"
        playPauseBtn.setImageResource(
            if (state.isPlaying) R.drawable.ic_pause else R.drawable.ic_play
        )
        // 大封面：有台 logo 就显示 logo，没有就显示彩色字块
        iconView.text = station.iconChar
        iconView.setBackgroundColor(StationAdapter.colorFor(station.name))
        val cached = ArtworkLoader.peekMemory(station)
        if (cached != null) {
            artworkView.setImageBitmap(cached)
            artworkView.visibility = View.VISIBLE
            iconView.visibility = View.INVISIBLE
        } else {
            artworkView.visibility = View.GONE
            iconView.visibility = View.VISIBLE
            if (station.favicon.isNotEmpty()) {
                ArtworkLoader.load(this, station, fallbackToAppIcon = false) { bmp ->
                    if (bmp != null && PlayerState.state.value.station?.uuid == station.uuid) {
                        artworkView.setImageBitmap(bmp)
                        artworkView.visibility = View.VISIBLE
                        iconView.visibility = View.INVISIBLE
                    }
                }
            }
        }
        // 喜欢状态
        val fav = repository.isFavorite(station.uuid)
        favIconView.setImageResource(
            if (fav) R.drawable.ic_heart_filled else R.drawable.ic_heart_outline
        )
        favIconView.setColorFilter(
            if (fav) ContextCompat.getColor(this, R.color.accent)
            else ContextCompat.getColor(this, R.color.text_secondary)
        )
        favTextView.text = if (fav) "已加入喜欢" else "加入喜欢"
    }

    private fun toggleFavorite() {
        val station = PlayerState.state.value.station ?: return
        val fav = !repository.isFavorite(station.uuid)
        repository.setFavorite(station.uuid, fav)
        // 立即刷新红心图标和文字：只改仓库不发 PlayerState，updateUi 不会自动跑，不补这行红心就一直不变（2026-12-07 真机反馈）
        updateUi(PlayerState.state.value)
        Toast.makeText(this, if (fav) "已加入喜欢" else "已取消喜欢", Toast.LENGTH_SHORT).show()
    }

    override fun onDestroy() {
        mediaController?.release()
        super.onDestroy()
    }
}
