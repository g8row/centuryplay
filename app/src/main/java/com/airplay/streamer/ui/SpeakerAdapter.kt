package com.airplay.streamer.ui

import android.content.res.ColorStateList
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.airplay.streamer.R
import com.airplay.streamer.discovery.AirPlayDevice
import com.airplay.streamer.engine.SinkError
import com.airplay.streamer.engine.SpeakerState
import com.airplay.streamer.engine.SpeakerStatus
import com.airplay.streamer.engine.Transport
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import com.google.android.material.progressindicator.CircularProgressIndicator
import com.google.android.material.slider.Slider

/** One row: a discovered speaker plus its live session state, if it is part of the stream. */
data class SpeakerRow(
    val device: AirPlayDevice,
    val state: SpeakerState?,
    val transport: Transport,
) {
    val supported: Boolean get() = transport != Transport.UNSUPPORTED
    val active: Boolean get() = state != null && state.status != SpeakerStatus.FAILED
}

class SpeakerAdapter(
    private val onClick: (SpeakerRow) -> Unit,
    private val onLongClick: (SpeakerRow) -> Unit,
    private val onVolume: (SpeakerRow, Float) -> Unit,
) : ListAdapter<SpeakerRow, SpeakerAdapter.ViewHolder>(Diff) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder =
        ViewHolder(LayoutInflater.from(parent.context).inflate(R.layout.item_speaker, parent, false))

    override fun onBindViewHolder(holder: ViewHolder, position: Int) = holder.bind(getItem(position))

    override fun onBindViewHolder(holder: ViewHolder, position: Int, payloads: MutableList<Any>) {
        if (payloads.isNotEmpty() && payloads.all { it == PAYLOAD_STATE }) holder.bindState(getItem(position))
        else holder.bind(getItem(position))
    }

    inner class ViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val card = itemView as MaterialCardView
        private val name: TextView = itemView.findViewById(R.id.speakerName)
        private val subtitle: TextView = itemView.findViewById(R.id.speakerSubtitle)
        private val icon: ImageView = itemView.findViewById(R.id.speakerIcon)
        private val iconFrame: View = itemView.findViewById(R.id.iconFrame)
        private val progress: CircularProgressIndicator = itemView.findViewById(R.id.speakerProgress)
        private val stateIcon: ImageView = itemView.findViewById(R.id.speakerStateIcon)
        private val volumeRow: LinearLayout = itemView.findViewById(R.id.volumeRow)
        private val volume: Slider = itemView.findViewById(R.id.speakerVolume)
        private var current: SpeakerRow? = null
        private var dragging = false

        init {
            card.setOnClickListener { current?.let(onClick) }
            card.setOnLongClickListener { current?.let(onLongClick); true }
            volume.addOnChangeListener { _, value, fromUser ->
                if (fromUser) current?.let { onVolume(it, value) }
            }
            volume.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
                override fun onStartTrackingTouch(slider: Slider) { dragging = true }
                override fun onStopTrackingTouch(slider: Slider) { dragging = false }
            })
        }

        fun bind(row: SpeakerRow) {
            current = row
            name.text = row.device.displayName.lowercase()
            icon.setImageResource(iconFor(row.device))
            bindState(row)
        }

        fun bindState(row: SpeakerRow) {
            current = row
            val ctx = itemView.context
            val st = row.state
            val active = row.active
            val primary = MaterialColors.getColor(itemView, com.google.android.material.R.attr.colorPrimary)
            card.strokeWidth = if (active) (2 * ctx.resources.displayMetrics.density).toInt() else 0
            card.strokeColor = primary
            card.setCardBackgroundColor(
                MaterialColors.getColor(
                    itemView,
                    if (active) com.google.android.material.R.attr.colorSecondaryContainer
                    else com.google.android.material.R.attr.colorSurfaceContainerHigh
                )
            )
            itemView.alpha = if (row.supported) 1f else 0.5f

            subtitle.text = when {
                st != null -> st.formatSummary(ctx) ?: ctx.getString(st.statusLabel())
                !row.supported -> ctx.getString(R.string.speaker_unsupported)
                else -> describe(row)
            }
            val busy = st?.status == SpeakerStatus.CONNECTING || st?.status == SpeakerStatus.RECONNECTING
            progress.visibility = if (busy) View.VISIBLE else View.GONE
            val stateRes = when (st?.status) {
                SpeakerStatus.PLAYING -> R.drawable.ic_check_circle
                SpeakerStatus.NEEDS_PASSWORD, SpeakerStatus.NEEDS_PIN -> R.drawable.ic_lock
                SpeakerStatus.NEEDS_ACCEPT, SpeakerStatus.FAILED -> R.drawable.ic_warning
                else -> 0
            }
            stateIcon.visibility = if (stateRes != 0 && !busy) View.VISIBLE else View.GONE
            if (stateRes != 0) {
                stateIcon.setImageResource(stateRes)
                val tint = if (st?.status == SpeakerStatus.PLAYING) primary
                else MaterialColors.getColor(itemView, com.google.android.material.R.attr.colorError)
                stateIcon.imageTintList = ColorStateList.valueOf(tint)
            }

            val showVolume = st != null && (st.status == SpeakerStatus.PLAYING || busy)
            volumeRow.visibility = if (showVolume) View.VISIBLE else View.GONE
            if (showVolume && !dragging) volume.value = st!!.volume.coerceIn(0f, 1f)
            iconFrame.isActivated = active
        }

        private fun describe(row: SpeakerRow): String {
            val model = row.device.features["am"] ?: row.device.features["model"]
            val kind = when (row.transport) {
                Transport.AIRPLAY2 -> itemView.context.getString(R.string.protocol_airplay2)
                else -> itemView.context.getString(R.string.tile_label)
            }
            return listOfNotNull(prettyModel(model), kind, row.device.host).joinToString(" · ")
        }
    }

    companion object {
        private const val PAYLOAD_STATE = "state"

        fun iconFor(device: AirPlayDevice): Int {
            val model = (device.features["am"] ?: device.features["model"] ?: "").lowercase()
            return when {
                model.startsWith("appletv") -> R.drawable.ic_tv
                model.startsWith("audioaccessory") -> R.drawable.ic_homepod
                model.startsWith("macbook") || model.startsWith("imac") || model.startsWith("mac") -> R.drawable.ic_computer
                else -> R.drawable.ic_speaker
            }
        }

        fun prettyModel(model: String?): String? {
            val m = model?.lowercase() ?: return null
            return when {
                m.startsWith("appletv") -> "apple tv"
                m.startsWith("audioaccessory1") -> "homepod"
                m.startsWith("audioaccessory5") -> "homepod mini"
                m.startsWith("audioaccessory6") -> "homepod"
                m.startsWith("airport") -> "airport express"
                m.startsWith("macbook") -> "macbook"
                m.startsWith("mac") || m.startsWith("imac") -> "mac"
                m.contains("shairport") -> "shairport-sync"
                m.contains("sonos") -> "sonos"
                else -> null
            }
        }

        private val Diff = object : DiffUtil.ItemCallback<SpeakerRow>() {
            override fun areItemsTheSame(a: SpeakerRow, b: SpeakerRow) = a.device.identity == b.device.identity
            override fun areContentsTheSame(a: SpeakerRow, b: SpeakerRow) = a == b
            override fun getChangePayload(a: SpeakerRow, b: SpeakerRow): Any? =
                if (a.device == b.device && a.transport == b.transport) PAYLOAD_STATE else null
        }
    }
}

internal fun SpeakerState.formatSummary(context: android.content.Context): String? {
    val output = stats ?: return null
    val input = captureFormat ?: return null
    val formats = context.getString(
        R.string.info_formats, context.getString(input.labelRes), output.codec, context.getString(output.format.labelRes)
    )
    val tier = quality?.let { context.getString(R.string.speaker_quality, context.getString(it.labelRes)) }
    val bitrate = context.getString(R.string.speaker_bitrate, output.bitrateKbps?.toString() ?: "—")
    return listOfNotNull(tier, formats, bitrate).joinToString("\n")
}

internal fun SpeakerState.statusLabel(): Int = when (status) {
    SpeakerStatus.CONNECTING -> R.string.speaker_status_connecting
    SpeakerStatus.RECONNECTING -> R.string.speaker_status_reconnecting
    SpeakerStatus.PLAYING -> R.string.speaker_status_playing
    SpeakerStatus.NEEDS_PASSWORD -> R.string.speaker_status_password
    SpeakerStatus.NEEDS_PIN -> R.string.speaker_status_pin
    SpeakerStatus.NEEDS_ACCEPT -> R.string.speaker_status_accept
    SpeakerStatus.FAILED -> when (error) {
        SinkError.UNREACHABLE -> R.string.error_network
        SinkError.BUSY -> R.string.error_busy
        SinkError.AUTH_REQUIRED -> R.string.speaker_status_password
        SinkError.AUTH_FAILED -> R.string.error_auth
        SinkError.NEEDS_ACCEPT -> R.string.speaker_status_accept
        SinkError.NEEDS_PIN -> R.string.speaker_status_pin
        SinkError.UNSUPPORTED -> R.string.info_unsupported
        SinkError.PROTOCOL -> R.string.error_protocol
        SinkError.DISCONNECTED -> R.string.error_disconnected
        null -> R.string.error_failed
    }
}
