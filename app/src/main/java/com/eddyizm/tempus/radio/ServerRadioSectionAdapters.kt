package com.eddyizm.tempus.radio

import android.content.Context
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.annotation.DrawableRes
import androidx.recyclerview.widget.RecyclerView
import com.eddyizm.tempus.R
import com.eddyizm.tempus.databinding.ItemHomeInternetRadioEmptyBinding
import com.eddyizm.tempus.databinding.ItemHomeInternetRadioHeaderBinding
import com.eddyizm.tempus.databinding.ItemHomeServerRadioHeaderBinding
import com.eddyizm.tempus.databinding.ItemHomeServerRadioStationBinding

class ServerRadioHeaderAdapter(
    private val onLongClick: () -> Unit,
) : RecyclerView.Adapter<ServerRadioHeaderAdapter.ViewHolder>() {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemHomeServerRadioHeaderBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.binding.serverRadioStationTitleTextView.setOnLongClickListener {
            onLongClick()
            true
        }
    }

    override fun getItemCount(): Int = 1

    class ViewHolder(val binding: ItemHomeServerRadioHeaderBinding) :
        RecyclerView.ViewHolder(binding.root)
}

class ServerRadioStationAdapter(
    private val onStationClick: (ServerRadioStation) -> Unit,
) : RecyclerView.Adapter<ServerRadioStationAdapter.ViewHolder>() {

    private var stations: List<ServerRadioStation> = emptyList()

    fun setItems(items: List<ServerRadioStation>) {
        stations = items
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemHomeServerRadioStationBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val station = stations[position]
        val context = holder.itemView.context
        holder.binding.serverRadioStationTitleTextView.text = titleFor(context, station.kind)
        holder.binding.serverRadioStationSubtitleTextView.text = subtitleFor(context, station.kind)
        holder.binding.serverRadioStationIconImageView.setImageResource(iconFor(station.kind))
        holder.itemView.setOnClickListener {
            val adapterPos = holder.bindingAdapterPosition
            if (adapterPos != RecyclerView.NO_POSITION && adapterPos < stations.size) {
                onStationClick(stations[adapterPos])
            }
        }
    }

    override fun getItemCount(): Int = stations.size

    class ViewHolder(val binding: ItemHomeServerRadioStationBinding) :
        RecyclerView.ViewHolder(binding.root)

    companion object {
        fun titleFor(context: Context, kind: ServerRadioStation.Kind): String = when (kind) {
            is ServerRadioStation.Kind.SomethingNew ->
                context.getString(R.string.server_radio_something_new_title)
            is ServerRadioStation.Kind.Library ->
                context.getString(R.string.server_radio_library_title)
            is ServerRadioStation.Kind.RandomAlbum ->
                context.getString(R.string.server_radio_random_album_title)
            is ServerRadioStation.Kind.Genre ->
                context.getString(R.string.server_radio_genre_title, kind.name)
            is ServerRadioStation.Kind.Decade ->
                context.getString(R.string.server_radio_decade_title, kind.label)
        }

        fun subtitleFor(context: Context, kind: ServerRadioStation.Kind): String = when (kind) {
            is ServerRadioStation.Kind.SomethingNew ->
                context.getString(R.string.server_radio_something_new_subtitle)
            is ServerRadioStation.Kind.Library ->
                context.getString(R.string.server_radio_library_subtitle)
            is ServerRadioStation.Kind.RandomAlbum ->
                context.getString(R.string.server_radio_random_album_subtitle)
            is ServerRadioStation.Kind.Genre ->
                context.getString(R.string.server_radio_genre_subtitle, kind.name)
            is ServerRadioStation.Kind.Decade ->
                context.getString(R.string.server_radio_decade_subtitle, kind.label)
        }

        @DrawableRes
        fun iconFor(kind: ServerRadioStation.Kind): Int = when (kind) {
            is ServerRadioStation.Kind.SomethingNew -> R.drawable.ic_play_for_work
            is ServerRadioStation.Kind.Library -> R.drawable.ic_shuffle
            is ServerRadioStation.Kind.RandomAlbum -> R.drawable.ic_albums
            is ServerRadioStation.Kind.Genre -> R.drawable.ic_genres
            is ServerRadioStation.Kind.Decade -> R.drawable.ic_history
        }
    }
}

class InternetRadioHeaderAdapter(
    private val onAddClick: () -> Unit,
    private val onTitleLongClick: () -> Unit,
) : RecyclerView.Adapter<InternetRadioHeaderAdapter.ViewHolder>() {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemHomeInternetRadioHeaderBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.binding.internetRadioStationPreTextView.setOnClickListener { onAddClick() }
        holder.binding.internetRadioStationTitleTextView.setOnLongClickListener {
            onTitleLongClick()
            true
        }
    }

    override fun getItemCount(): Int = 1

    class ViewHolder(val binding: ItemHomeInternetRadioHeaderBinding) :
        RecyclerView.ViewHolder(binding.root)
}

class InternetRadioEmptyAdapter(
    private val onHideSectionClick: () -> Unit,
) : RecyclerView.Adapter<InternetRadioEmptyAdapter.ViewHolder>() {

    private var visible: Boolean = false

    fun setVisible(isVisible: Boolean) {
        if (visible == isVisible) return
        visible = isVisible
        if (visible) {
            notifyItemInserted(0)
        } else {
            notifyItemRemoved(0)
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemHomeInternetRadioEmptyBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.binding.hideSectionButton.setOnClickListener { onHideSectionClick() }
    }

    override fun getItemCount(): Int = if (visible) 1 else 0

    class ViewHolder(val binding: ItemHomeInternetRadioEmptyBinding) :
        RecyclerView.ViewHolder(binding.root)
}
