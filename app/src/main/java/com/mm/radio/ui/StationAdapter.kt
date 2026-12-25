package com.mm.radio.ui

import android.content.Context
import android.graphics.Color
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.OvershootInterpolator
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.mm.radio.R
import com.mm.radio.data.ArtworkLoader
import com.mm.radio.model.Station

/**
 * 电台列表。正在播的那行高亮 + 声波动画。
 */
class StationAdapter(
    private val onClick: (Station) -> Unit,
) : RecyclerView.Adapter<StationAdapter.VH>() {

    var stations: List<Station> = emptyList()
        set(value) {
            field = value
            notifyDataSetChanged()
        }

    // 1.0.33 卡顿优化：播放状态变化只刷新受影响的那一行，不再整表 notifyDataSetChanged
    // （整表重绑会把可见行台标全部重走一遍，播放/暂停瞬间列表明显卡一下）
    var playingUuid: String? = null
        set(value) {
            if (field != value) {
                val old = field
                field = value
                notifyRow(old)
                notifyRow(value)
            }
        }

    var isPlaying: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                notifyRow(playingUuid)
            }
        }

    private fun notifyRow(uuid: String?) {
        if (uuid == null) return
        val idx = stations.indexOfFirst { it.uuid == uuid }
        if (idx >= 0) notifyItemChanged(idx)
    }

    /** 图标配色（按台名 hash 取，固定几种柔和色）。 */
    companion object {
        private val COLORS = intArrayOf(
            Color.parseColor("#E63946"), // 红
            Color.parseColor("#2A9D8F"), // 青
            Color.parseColor("#E9C46A"), // 黄
            Color.parseColor("#4361EE"), // 蓝
            Color.parseColor("#7209B7"), // 紫
            Color.parseColor("#F3722C"), // 橙
            Color.parseColor("#43AA8B"), // 绿
            Color.parseColor("#577590"), // 灰蓝
        )
        fun colorFor(name: String): Int {
            val h = name.hashCode().let { if (it < 0) -it else it }
            return COLORS[h % COLORS.size]
        }
    }

    inner class VH(view: View) : RecyclerView.ViewHolder(view) {
        val icon: TextView = view.findViewById(R.id.station_icon)
        val logo: ImageView = view.findViewById(R.id.station_logo)
        val name: TextView = view.findViewById(R.id.station_name)
        val subtitle: TextView = view.findViewById(R.id.station_subtitle)
        val equalizer: EqualizerView = view.findViewById(R.id.station_equalizer)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_station, parent, false)
        return VH(view)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val station = stations[position]
        val isCurrent = station.uuid == playingUuid
        holder.icon.text = station.iconChar
        holder.icon.setBackgroundColor(colorFor(station.name))
        // 封面：有台 logo 就显示 logo，没有（或还没下载好）就显示彩色字块
        val cached = ArtworkLoader.peekMemory(station) // 主线程只看内存，解码走 load 后台（1.0.33）
        if (cached != null) {
            holder.logo.setImageBitmap(cached)
            holder.logo.visibility = View.VISIBLE
            holder.icon.visibility = View.INVISIBLE
        } else {
            holder.logo.visibility = View.GONE
            holder.icon.visibility = View.VISIBLE
            if (station.favicon.isNotEmpty()) {
                ArtworkLoader.load(holder.itemView.context, station, maxDim = 128, fallbackToAppIcon = false) { bmp ->
                    // 防止复用错位：回调时这行还显示同一个台才换
                    if (bmp != null && holder.bindingAdapterPosition == position &&
                        stations.getOrNull(position)?.uuid == station.uuid
                    ) {
                        holder.logo.setImageBitmap(bmp)
                        holder.logo.visibility = View.VISIBLE
                        holder.icon.visibility = View.INVISIBLE
                    }
                }
            }
        }
        holder.name.text = station.name
        holder.subtitle.text = if (isCurrent && isPlaying) {
            station.subtitle + " · 正在播放"
        } else {
            station.subtitle
        }
        if (isCurrent) {
            holder.itemView.setBackgroundResource(R.drawable.bg_glass_playing)
            holder.equalizer.visibility = View.VISIBLE
            holder.equalizer.setAnimating(isPlaying)
        } else {
            holder.itemView.setBackgroundResource(R.drawable.bg_glass_card)
            holder.equalizer.visibility = View.GONE
            holder.equalizer.setAnimating(false)
        }
        // 液态玻璃按压：轻按时整行微微缩小（0.97），松开带一点回弹，模拟玻璃的柔软感
        holder.itemView.setOnTouchListener { v, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    v.animate().scaleX(0.97f).scaleY(0.97f).setDuration(100).start()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate().scaleX(1f).scaleY(1f)
                        .setDuration(220)
                        .setInterpolator(OvershootInterpolator(2f))
                        .start()
                }
            }
            false // 不消费事件，点按照常触发
        }
        holder.itemView.setOnClickListener { onClick(station) }
    }

    override fun getItemCount(): Int = stations.size
}
