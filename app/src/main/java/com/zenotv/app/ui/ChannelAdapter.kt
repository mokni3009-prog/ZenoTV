package com.zenotv.app.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.zenotv.app.R
import com.zenotv.app.data.LibraryItemEntity

/**
 * Channel rows (prototype §3): logo, name, category, favourite.
 * The second line shows the channel's category — the app shows
 * no guide data.
 */
class ChannelAdapter(
    private val onClick: (LibraryItemEntity) -> Unit
) : RecyclerView.Adapter<ChannelAdapter.Holder>() {

    private var items: List<LibraryItemEntity> = emptyList()

    fun submit(list: List<LibraryItemEntity>) {
        items = list
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_channel, parent, false)
        return Holder(view)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.bind(items[position])
    }

    override fun getItemCount(): Int = items.size

    inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
        private val logo: ImageView = view.findViewById(R.id.channelLogo)
        private val name: TextView = view.findViewById(R.id.channelName)
        private val now: TextView = view.findViewById(R.id.channelNow)
        private val next: TextView = view.findViewById(R.id.channelNext)
        private val fav: ImageView = view.findViewById(R.id.channelFav)

        fun bind(item: LibraryItemEntity) {
            name.text = item.title
            now.text = item.category ?: "EN DIRECT"
            next.text = ""
            fav.visibility = if (item.favorite) View.VISIBLE else View.GONE
            logo.setImageResource(R.drawable.ic_tv)
            itemView.setOnClickListener { onClick(item) }
        }
    }
}
