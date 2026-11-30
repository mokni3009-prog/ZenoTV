package com.zenotv.app.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.zenotv.app.R
import com.zenotv.app.data.LibraryItemEntity
import com.zenotv.app.data.PlaylistSourceEntity
import java.util.Locale
import kotlin.math.abs

/**
 * Row adapters — rows show the NAME only (UI_SPEC §2): no quality
 * badges, no counters, no "EN LECTURE", no "Masqué" tag. Long names
 * marquee on the selected / active row only (rule 28). Touch target
 * ≥ 48dp, 8dp gaps (rule 24).
 */
class PackageAdapter(
    private var names: List<String>,
    private var selected: String?,
    var hidden: Set<String> = emptySet(),
    var locked: Set<String> = emptySet(),
    private val onClick: (String) -> Unit,
    private val onLongPress: ((String) -> Unit)? = null
) : RecyclerView.Adapter<PackageAdapter.Holder>() {

    fun submit(list: List<String>, selectedName: String?) {
        names = list
        selected = selectedName
        notifyDataSetChanged()
    }

    fun updateMeta(hiddenSet: Set<String>, lockedSet: Set<String>) {
        hidden = hiddenSet
        locked = lockedSet
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_package_row, parent, false)
        return Holder(view)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(names[position])
    override fun getItemCount(): Int = names.size

    inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
        private val name: TextView = view.findViewById(R.id.packageName)
        private val lock: View = view.findViewById(R.id.packageLock)

        fun bind(packageName: String) {
            name.text = packageName
            val isSelected = packageName == selected
            name.isSelected = isSelected
            if (isSelected) {
                UiTheme.applyActiveBackground(itemView, itemView.context)
                name.setTextColor(UiTheme.darkTextInt)
            } else {
                itemView.background = itemView.context
                    .getDrawable(R.drawable.bg_card)
                name.setTextColor(UiTheme.textInt)
            }
            itemView.alpha = if (packageName in hidden) 0.45f else 1f
            lock.visibility = if (packageName in locked) View.VISIBLE else View.GONE
            itemView.setOnClickListener { onClick(packageName) }
            // Long-press progress ring (rule 13) around the row.
            LongPressRing.attach(itemView) {
                onLongPress?.invoke(packageName)
                onLongPress != null
            }
        }
    }
}

class ChannelRowAdapter(
    private var items: List<LibraryItemEntity>,
    private var selectedId: String?,
    var hiddenIds: Set<String> = emptySet(),
    private val onClick: (LibraryItemEntity, Int) -> Unit,
    private val onStar: (LibraryItemEntity) -> Unit,
    private val onLongPress: ((LibraryItemEntity) -> Unit)? = null
) : RecyclerView.Adapter<ChannelRowAdapter.Holder>() {

    /** Paged mode (v1.0.5): the adapter's count is the window's
     *  total; unloaded positions bind as placeholders and ask the
     *  activity for their page. Null = list mode ([submit]). */
    private var pagedWindow: PagedWindow<LibraryItemEntity>? = null
    private var onNeedPage: ((Int) -> Unit)? = null

    fun submit(
        list: List<LibraryItemEntity>,
        selected: String?,
        hidden: Set<String>? = null
    ) {
        pagedWindow = null
        onNeedPage = null
        items = list
        selectedId = selected
        if (hidden != null) hiddenIds = hidden
        notifyDataSetChanged()
    }

    fun submitPaged(
        window: PagedWindow<LibraryItemEntity>,
        selected: String?,
        hidden: Set<String>? = null,
        onNeedPage: (Int) -> Unit
    ) {
        pagedWindow = window
        this.onNeedPage = onNeedPage
        items = emptyList()
        selectedId = selected
        if (hidden != null) hiddenIds = hidden
        notifyDataSetChanged()
    }

    /** Selection change without re-submitting the list. */
    fun updateSelection(selected: String?) {
        selectedId = selected
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_channel_row, parent, false)
        return Holder(view)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val window = pagedWindow
        if (window != null) {
            val item = window.cachedAt(position)
            if (item == null) {
                holder.bindPlaceholder()
                onNeedPage?.invoke(position / ContentStore.PAGE_SIZE)
            } else {
                holder.bind(item)
            }
            return
        }
        holder.bind(items[position])
    }

    override fun getItemCount(): Int = pagedWindow?.totalCount ?: items.size

    inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
        private val name: TextView = view.findViewById(R.id.channelName)
        private val star: ImageButton = view.findViewById(R.id.channelStar)

        /** Unloaded page: a quiet row that keeps its height; the
         *  page load is already requested by onBindViewHolder. */
        fun bindPlaceholder() {
            name.text = "…"
            name.isSelected = false
            itemView.background = itemView.context.getDrawable(R.drawable.bg_card)
            name.setTextColor(UiTheme.textInt)
            itemView.alpha = 1f
            star.visibility = View.INVISIBLE
            star.setOnClickListener(null)
            itemView.setOnClickListener(null)
            // A recycled row keeps its previous long-press ring:
            // clear it, or a hold on a placeholder would open the
            // manage sheet for a stale channel.
            itemView.setOnLongClickListener(null)
            itemView.setOnTouchListener(null)
        }

        fun bind(item: LibraryItemEntity) {
            name.text = item.title
            val isSelected = item.id == selectedId
            name.isSelected = isSelected
            if (isSelected) {
                UiTheme.applyActiveBackground(itemView, itemView.context)
                name.setTextColor(UiTheme.darkTextInt)
            } else {
                itemView.background = itemView.context.getDrawable(R.drawable.bg_card)
                name.setTextColor(UiTheme.textInt)
            }
            itemView.alpha = if (item.id in hiddenIds) 0.45f else 1f
            star.visibility = View.VISIBLE
            star.setColorFilter(
                if (item.favorite) UiTheme.goldInt else UiTheme.muted2Int
            )
            // The star is excluded from long-press (rule 6.1).
            star.setOnClickListener { onStar(item) }
            itemView.setOnClickListener { onClick(item, bindingAdapterPosition) }
            // Long-press progress ring (rule 13) around the row.
            LongPressRing.attach(itemView) {
                onLongPress?.invoke(item)
                onLongPress != null
            }
        }
    }
}

class PosterAdapter(
    private var items: List<LibraryItemEntity>,
    private var selectedId: String?,
    private val onClick: (LibraryItemEntity, Int) -> Unit,
    private val onLongPress: ((LibraryItemEntity) -> Unit)? = null
) : RecyclerView.Adapter<PosterAdapter.Holder>() {

    /** Paged mode (v1.0.5) — same contract as [ChannelRowAdapter]:
     *  total count from the window, placeholders for unloaded
     *  positions, page loads requested on bind. */
    private var pagedWindow: PagedWindow<LibraryItemEntity>? = null
    private var onNeedPage: ((Int) -> Unit)? = null

    fun submit(list: List<LibraryItemEntity>, selected: String?) {
        pagedWindow = null
        onNeedPage = null
        items = list
        selectedId = selected
        notifyDataSetChanged()
    }

    fun submitPaged(
        window: PagedWindow<LibraryItemEntity>,
        selected: String?,
        onNeedPage: (Int) -> Unit
    ) {
        pagedWindow = window
        this.onNeedPage = onNeedPage
        items = emptyList()
        selectedId = selected
        notifyDataSetChanged()
    }

    /** Selection change without re-submitting the list. */
    fun updateSelection(selected: String?) {
        selectedId = selected
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_poster, parent, false)
        return Holder(view)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val window = pagedWindow
        if (window != null) {
            val item = window.cachedAt(position)
            if (item == null) {
                holder.bindPlaceholder()
                onNeedPage?.invoke(position / ContentStore.PAGE_SIZE)
            } else {
                holder.bind(item)
            }
            return
        }
        holder.bind(items[position])
    }

    override fun getItemCount(): Int = pagedWindow?.totalCount ?: items.size

    inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
        private val frame: View = view.findViewById(R.id.posterFrame)
        private val art: ImageView = view.findViewById(R.id.posterArt)
        private val initials: TextView = view.findViewById(R.id.posterInitials)
        private val badge: TextView = view.findViewById(R.id.posterBadge)
        private val progress: View = view.findViewById(R.id.posterProgress)
        private val title: TextView = view.findViewById(R.id.posterTitle)

        /** Unloaded page: an empty poster frame, same size. */
        fun bindPlaceholder() {
            title.text = "…"
            art.setImageDrawable(null)
            initials.text = ""
            badge.visibility = View.GONE
            progress.visibility = View.GONE
            frame.background = itemView.context.getDrawable(R.drawable.bg_poster)
            itemView.scaleX = 1f
            itemView.scaleY = 1f
            itemView.setOnClickListener(null)
            // See ChannelRowAdapter.bindPlaceholder: a recycled
            // row must not keep its previous long-press handler.
            itemView.setOnLongClickListener(null)
            itemView.setOnTouchListener(null)
        }

        fun bind(item: LibraryItemEntity) {
            title.text = item.title
            // Prototype poster: hue art + big serif initials.
            val hue = PosterArt.hueFor(item.title, item.category)
            art.setImageDrawable(PosterArt.artDrawable(itemView.context, hue, 192, 288))
            initials.text = PosterArt.initialsFor(item.title, item.category)
            // Rating badge (bottom-left, blue): only when the
            // metadata carries a rating — never an invented score.
            val rating = PosterArt.metaFor(item.title)?.rating
            if (rating != null) {
                badge.visibility = View.VISIBLE
                badge.text = String.format(Locale.getDefault(), "★ %.1f", rating)
            } else {
                badge.visibility = View.GONE
            }
            if (item.resumePositionMs > 0 && item.durationMs > 0) {
                progress.visibility = View.VISIBLE
                (progress as? android.widget.ProgressBar)?.progress =
                    ((item.resumePositionMs * 100) / item.durationMs).toInt()
            } else {
                progress.visibility = View.GONE
            }
            if (item.id == selectedId) {
                frame.background = UiTheme.gradientDrawable(11f, itemView.context)
                itemView.scaleX = 1.015f
                itemView.scaleY = 1.015f
            } else {
                frame.background = itemView.context.getDrawable(R.drawable.bg_poster)
                itemView.scaleX = 1f
                itemView.scaleY = 1f
            }
            itemView.setOnClickListener { onClick(item, bindingAdapterPosition) }
            // Long-press progress ring (rule 13) around the poster.
            LongPressRing.attach(itemView) {
                onLongPress?.invoke(item)
                onLongPress != null
            }
        }
    }
}

/** Favorite poster grid (88px, rating bottom-left, gold star top-right). */
class FavPosterAdapter(
    private var items: List<LibraryItemEntity>,
    private val onClick: (LibraryItemEntity) -> Unit
) : RecyclerView.Adapter<FavPosterAdapter.Holder>() {

    fun submit(list: List<LibraryItemEntity>) {
        items = list
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_poster_fav, parent, false)
        return Holder(view)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(items[position])
    override fun getItemCount(): Int = items.size

    inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
        private val art: ImageView = view.findViewById(R.id.favPosterArt)
        private val initials: TextView = view.findViewById(R.id.favPosterInitials)
        private val badge: TextView = view.findViewById(R.id.favPosterBadge)
        private val title: TextView = view.findViewById(R.id.favPosterTitle)

        fun bind(item: LibraryItemEntity) {
            title.text = item.title
            val hue = PosterArt.hueFor(item.title, item.category)
            art.setImageDrawable(PosterArt.artDrawable(itemView.context, hue, 176, 264))
            initials.text = PosterArt.initialsFor(item.title, item.category)
            val rating = PosterArt.metaFor(item.title)?.rating
            if (rating != null) {
                badge.visibility = View.VISIBLE
                badge.text = String.format(Locale.getDefault(), "★ %.1f", rating)
            } else {
                badge.visibility = View.GONE
            }
            itemView.setOnClickListener { onClick(item) }
        }
    }
}

/** Similar titles (168px cards, 16:9 thumbs, rating overlay). */
class SimilarAdapter(
    private var items: List<LibraryItemEntity>,
    private val onClick: (LibraryItemEntity) -> Unit
) : RecyclerView.Adapter<SimilarAdapter.Holder>() {

    fun submit(list: List<LibraryItemEntity>) {
        items = list
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_similar, parent, false)
        return Holder(view)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(items[position])
    override fun getItemCount(): Int = items.size

    inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
        private val art: ImageView = view.findViewById(R.id.simArt)
        private val ini: TextView = view.findViewById(R.id.simIni)
        private val rate: TextView = view.findViewById(R.id.simRate)
        private val title: TextView = view.findViewById(R.id.simTitle)

        fun bind(item: LibraryItemEntity) {
            title.text = item.title
            val hue = PosterArt.hueFor(item.title, item.category)
            art.setImageDrawable(PosterArt.artDrawable(itemView.context, hue, 336, 190))
            ini.text = PosterArt.initialsFor(item.title, item.category)
            val rating = PosterArt.metaFor(item.title)?.rating
            if (rating != null) {
                rate.visibility = View.VISIBLE
                rate.text = String.format(Locale.getDefault(), "★ %.1f", rating)
            } else {
                rate.visibility = View.GONE
            }
            itemView.setOnClickListener { onClick(item) }
        }
    }
}

/** Episode cards (2-column grid): 16:9 thumb + title + «S01E01 • 42 min • 4K». */
class EpisodeCardAdapter(
    private var items: List<LibraryItemEntity>,
    private val seriesHue: Int,
    private val seriesQuality: String?,
    private val onClick: (LibraryItemEntity) -> Unit
) : RecyclerView.Adapter<EpisodeCardAdapter.Holder>() {

    fun submit(list: List<LibraryItemEntity>) {
        items = list
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_episode_card, parent, false)
        return Holder(view)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(items[position])
    override fun getItemCount(): Int = items.size

    inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
        private val thumbArt: ImageView = view.findViewById(R.id.epThumbArt)
        private val title: TextView = view.findViewById(R.id.epTitle)
        private val meta: TextView = view.findViewById(R.id.epMeta)

        fun bind(item: LibraryItemEntity) {
            title.text = item.title
            val epNum = item.episode ?: 1
            val season = item.season ?: 1
            // Prototype thumb hue: (series hue + episode * 14) % 360.
            val hue = (seriesHue + epNum * 14) % 360
            thumbArt.setImageDrawable(
                PosterArt.artDrawable(itemView.context, hue, 152, 86)
            )
            val dur = if (item.durationMs > 0) {
                val m = item.durationMs / 60000
                "$m ${itemView.context.getString(R.string.ui_min)}"
            } else ""
            val code = "S%02dE%02d".format(season, epNum)
            meta.text = listOf(code, dur, seriesQuality)
                .filterNotNull().filter { it.isNotBlank() }.joinToString(" • ")
            itemView.setOnClickListener { onClick(item) }
        }
    }
}

/** Cast track (104px cards, circular avatars with initials). The role
 *  is null when the playlist carries no role for the actor — the
 *  role line hides instead of showing an invented role (v1.0.4). */
data class CastMember(val name: String, val role: String?)

class CastAdapter(
    private var members: List<CastMember>
) : RecyclerView.Adapter<CastAdapter.Holder>() {

    fun submit(list: List<CastMember>) {
        members = list
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_cast, parent, false)
        return Holder(view)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(members[position])
    override fun getItemCount(): Int = members.size

    inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
        private val avatar: ImageView = view.findViewById(R.id.castAvatar)
        private val avatarIni: TextView = view.findViewById(R.id.castAvatarIni)
        private val name: TextView = view.findViewById(R.id.castName)
        private val role: TextView = view.findViewById(R.id.castRole)

        fun bind(member: CastMember) {
            name.text = member.name
            if (member.role == null) {
                role.visibility = View.GONE
            } else {
                role.visibility = View.VISIBLE
                role.text = member.role
            }
            val hue = abs(member.name.hashCode()) % 360
            avatar.setImageDrawable(PosterArt.avatarDrawable(itemView.context, hue, 104))
            val parts = member.name.split(" ").filter { it.isNotBlank() }
            avatarIni.text = when {
                parts.size >= 2 -> (parts.first().first().toString() + parts.last().first().toString()).uppercase()
                parts.size == 1 -> parts.first().take(2).uppercase()
                else -> "?"
            }
        }
    }
}

/** Add-list method cards (2-line: icon + bold name + muted description). */
data class MethodItem(val icon: String, val name: String, val desc: String)

class MethodAdapter(
    private var methods: List<MethodItem>,
    private var selected: Int,
    private val onSelect: (Int) -> Unit
) : RecyclerView.Adapter<MethodAdapter.Holder>() {

    fun select(index: Int) {
        selected = index
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_method_card, parent, false)
        return Holder(view)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(methods[position], position)
    override fun getItemCount(): Int = methods.size

    inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
        private val icon: TextView = view.findViewById(R.id.methodIcon)
        private val name: TextView = view.findViewById(R.id.methodName)
        private val desc: TextView = view.findViewById(R.id.methodDesc)

        fun bind(method: MethodItem, position: Int) {
            icon.text = method.icon
            name.text = method.name
            desc.text = method.desc
            itemView.background = itemView.context.getDrawable(
                if (position == selected) R.drawable.bg_method_selected else R.drawable.bg_card
            )
            itemView.setOnClickListener {
                if (position != selected) {
                    select(position)
                    onSelect(position)
                }
            }
        }
    }
}

class EpisodeAdapter(
    private var items: List<LibraryItemEntity>,
    private val onClick: (LibraryItemEntity, Int) -> Unit
) : RecyclerView.Adapter<EpisodeAdapter.Holder>() {

    fun submit(list: List<LibraryItemEntity>) {
        items = list
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_episode, parent, false)
        return Holder(view)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(items[position], position)
    override fun getItemCount(): Int = items.size

    inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
        private val number: TextView = view.findViewById(R.id.episodeNumber)
        private val title: TextView = view.findViewById(R.id.episodeTitle)
        private val duration: TextView = view.findViewById(R.id.episodeDuration)

        fun bind(item: LibraryItemEntity, position: Int) {
            val epNum = item.episode ?: (position + 1)
            number.text = itemView.context.getString(R.string.ui_episode, epNum)
            title.text = item.title
            title.isSelected = false
            duration.text = if (item.durationMs > 0) {
                val s = item.durationMs / 1000
                "%02d:%02d".format(s / 60, s % 60)
            } else ""
            itemView.setOnClickListener { onClick(item, position) }
        }
    }
}

class ProfileAdapter(
    private var sources: List<PlaylistSourceEntity>,
    private var packageCounts: Map<String, Int> = emptyMap(),
    private val onToggle: (PlaylistSourceEntity, Boolean) -> Unit,
    private val onEdit: (PlaylistSourceEntity) -> Unit,
    private val onDelete: (PlaylistSourceEntity) -> Unit,
    private val onLongPress: ((PlaylistSourceEntity) -> Unit)? = null
) : RecyclerView.Adapter<ProfileAdapter.Holder>() {

    fun submit(list: List<PlaylistSourceEntity>) {
        sources = list
        notifyDataSetChanged()
    }

    fun submit(list: List<PlaylistSourceEntity>, counts: Map<String, Int>) {
        sources = list
        packageCounts = counts
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_profile_card, parent, false)
        return Holder(view)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(sources[position])
    override fun getItemCount(): Int = sources.size

    inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
        private val avatar: ImageView = view.findViewById(R.id.profileAvatar)
        private val avatarIni: TextView = view.findViewById(R.id.profileAvatarIni)
        private val name: TextView = view.findViewById(R.id.profileName)
        private val state: TextView = view.findViewById(R.id.profileState)
        private val switch: android.widget.Switch = view.findViewById(R.id.profileSwitch)
        private val type: TextView = view.findViewById(R.id.profileType)
        private val srcBadge: TextView = view.findViewById(R.id.profileSrcBadge)
        private val counts: TextView = view.findViewById(R.id.profileCounts)

        fun bind(source: PlaylistSourceEntity) {
            name.text = source.name
            val ctx = itemView.context
            // Prototype .prof-card: avatar (initials) + URL meta + src-badge.
            val hue = abs(source.name.hashCode()) % 360
            avatar.setImageDrawable(PosterArt.avatarDrawable(ctx, hue, 96))
            val words = source.name.split(" ").filter { it.isNotBlank() }
            avatarIni.text = when {
                words.size >= 2 -> (words.first().first().toString() + words.last().first().toString()).uppercase()
                words.size == 1 -> words.first().take(2).uppercase()
                else -> "?"
            }
            type.text = source.url
            srcBadge.text = when (source.kind) {
                "M3U8_URL" -> "M3U8"
                "M3U_FILE" -> ctx.getString(R.string.ui_profile_type_file)
                else -> "M3U"
            }
            counts.text = ctx.getString(
                R.string.ui_profile_counts,
                packageCounts[source.id] ?: 0, source.channelCount, source.filmCount, source.seriesCount
            )
            state.text = ctx.getString(
                if (source.enabled) R.string.ui_active else R.string.ui_inactive
            )
            if (source.enabled) {
                state.background = ctx.getDrawable(R.drawable.bg_chip_selected)
                state.setTextColor(UiTheme.darkTextInt)
            } else {
                state.background = ctx.getDrawable(R.drawable.bg_chip)
                state.setTextColor(UiTheme.mutedInt)
            }
            switch.isChecked = source.enabled
            // Disabled card stays, dimmed, re-enableable (UI_SPEC §3.11).
            itemView.alpha = if (source.enabled) 1f else 0.5f
            switch.setOnCheckedChangeListener { _, checked -> onToggle(source, checked) }
            itemView.findViewById<View>(R.id.btnEditProfile).setOnClickListener { onEdit(source) }
            itemView.findViewById<View>(R.id.btnDeleteProfile).setOnClickListener { onDelete(source) }
            // Long-press progress ring (rule 13) around the card.
            LongPressRing.attach(itemView) {
                onLongPress?.invoke(source)
                onLongPress != null
            }
        }
    }
}

enum class TestStatus { NOT_RUN, RUNNING, PASS, FAIL, SKIP }

data class SelfTestRow(val name: String, var detail: String, var status: TestStatus)

class SelfTestAdapter(
    private var rows: List<SelfTestRow>
) : RecyclerView.Adapter<SelfTestAdapter.Holder>() {

    fun submit(list: List<SelfTestRow>) {
        rows = list
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_self_test_row, parent, false)
        return Holder(view)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(rows[position])
    override fun getItemCount(): Int = rows.size

    inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
        private val name: TextView = view.findViewById(R.id.testName)
        private val detail: TextView = view.findViewById(R.id.testDetail)
        private val status: TextView = view.findViewById(R.id.testStatus)

        fun bind(row: SelfTestRow) {
            val ctx = itemView.context
            name.text = row.name
            detail.text = row.detail
            val (label, color) = when (row.status) {
                TestStatus.NOT_RUN -> ctx.getString(R.string.ui_test_not_run) to UiTheme.mutedInt
                TestStatus.RUNNING -> ctx.getString(R.string.ui_test_running) to UiTheme.goldInt
                TestStatus.PASS -> ctx.getString(R.string.ui_test_pass) to UiTheme.cyanInt
                TestStatus.FAIL -> ctx.getString(R.string.ui_test_fail) to UiTheme.dangerInt
                TestStatus.SKIP -> ctx.getString(R.string.ui_test_skip) to UiTheme.mutedInt
            }
            status.text = label
            status.setTextColor(color)
        }
    }
}

/** Simple text row adapter (methods list, manage lists).
 *  [selected] highlights one row; [selectedSet] (when non-null)
 *  highlights a whole grabbed block (manage reorder, §41). */
class TextRowAdapter(
    private var items: List<String>,
    private var selected: String? = null,
    private var selectedSet: Set<String>? = null,
    private val onClick: (String, Int) -> Unit
) : RecyclerView.Adapter<TextRowAdapter.Holder>() {

    fun submit(
        list: List<String>,
        selectedItem: String? = null,
        selectedItems: Set<String>? = null
    ) {
        items = list
        selected = selectedItem
        if (selectedItems != null) selectedSet = selectedItems
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_package_row, parent, false)
        return Holder(view)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(items[position], position)
    override fun getItemCount(): Int = items.size

    inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
        private val name: TextView = view.findViewById(R.id.packageName)
        fun bind(text: String, position: Int) {
            name.text = text
            val isSel = if (selectedSet != null) text in selectedSet!!
            else text == selected
            name.isSelected = isSel
            if (isSel) {
                UiTheme.applyActiveBackground(itemView, itemView.context)
                name.setTextColor(UiTheme.darkTextInt)
            } else {
                itemView.background = itemView.context.getDrawable(R.drawable.bg_card)
                name.setTextColor(UiTheme.textInt)
            }
            itemView.setOnClickListener { onClick(text, position) }
        }
    }
}

/** One row of the manage sheet's multi-select: a stable id (what is
 *  stored) and a display label (what the user sees). Matching by
 *  label alone applied hide/move to the WRONG channel when two
 *  channels in one package shared a title (v1.0.4). */
data class CheckItem(val id: String, val label: String)

/** Checkbox row used by the manage sheet (multi-select). */
class CheckRowAdapter(
    private val items: List<CheckItem>,
    private val checked: MutableSet<String>,
    private val onToggle: (String, Boolean) -> Unit
) : RecyclerView.Adapter<CheckRowAdapter.Holder>() {
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val box = CheckBox(parent.context).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                UiTheme.dp(parent.context, 48)
            )
            setTextColor(UiTheme.textInt)
            textSize = 15f
        }
        return Holder(box)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(items[position])
    override fun getItemCount(): Int = items.size

    inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
        fun bind(item: CheckItem) {
            val box = itemView as CheckBox
            box.text = item.label
            // Clear the previous listener BEFORE setting the state:
            // on rebind, setChecked fires the listener left by the
            // previous row (a stale closure over the previous name)
            // and corrupts the selection (v1.0.1 bug).
            box.setOnCheckedChangeListener(null)
            box.isChecked = item.id in checked
            box.setOnCheckedChangeListener { _, isChecked -> onToggle(item.id, isChecked) }
        }
    }
}
