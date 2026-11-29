package com.zenotv.app.ui

import android.content.Context

/**
 * Management state (§41) — hidden / reordered / locked / moved
 * packages and channels, user-created packages, "Ma liste".
 *
 * INTEGRATION (v1.0.0) — why this store still exists: the UI reads
 * content through the legacy projection (LibraryItemEntity, see
 * AppDatabase header), which does not surface the Room management
 * columns (hidden / locked / sortOrder / packageId on
 * Package/Channel/Movie/Series) — so the UI cannot be pointed at
 * ManagementRepository without rewriting every list screen to the
 * new model (LiveTvActivity, VodActivity, ManageDialog,
 * ContentStore). That rewrite is out of scope for this pass: the
 * live §41 store stays here, and the Room columns stay the
 * persistence target for that future migration. The two stores
 * cannot disagree at runtime today — nothing writes the Room
 * columns from the UI — and "Réinitialiser les listes"
 * (SettingsActivity) now clears BOTH stores, so a reset can never
 * leave one behind. Content itself stays in Room; these overrides
 * only filter / reorder / relabel it at display time.
 */
object ManageStore {
    private const val NAME = "zeno_tv_manage"
    private const val SEP = "\u0001"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    private fun getSet(context: Context, key: String): MutableSet<String> =
        prefs(context).getStringSet(key, emptySet())?.toMutableSet() ?: mutableSetOf()

    private fun putSet(context: Context, key: String, value: Set<String>) {
        prefs(context).edit().putStringSet(key, value).apply()
    }

    private fun getList(context: Context, key: String): MutableList<String> {
        val raw = prefs(context).getString(key, "") ?: ""
        return if (raw.isEmpty()) mutableListOf() else raw.split(SEP).toMutableList()
    }

    private fun putList(context: Context, key: String, value: List<String>) {
        prefs(context).edit().putString(key, value.joinToString(SEP)).apply()
    }

    // --- hidden ---
    fun hiddenPackages(context: Context): Set<String> = getSet(context, "hidden_packages")
    fun setPackageHidden(context: Context, name: String, hidden: Boolean) {
        val s = getSet(context, "hidden_packages")
        if (hidden) s += name else s -= name
        putSet(context, "hidden_packages", s)
    }

    fun hiddenChannels(context: Context): Set<String> = getSet(context, "hidden_channels")
    fun setChannelHidden(context: Context, id: String, hidden: Boolean) {
        val s = getSet(context, "hidden_channels")
        if (hidden) s += id else s -= id
        putSet(context, "hidden_channels", s)
    }

    // --- locked (parental) ---
    fun lockedPackages(context: Context): Set<String> = getSet(context, "locked_packages")
    fun setPackageLocked(context: Context, name: String, locked: Boolean) {
        val s = getSet(context, "locked_packages")
        if (locked) s += name else s -= name
        putSet(context, "locked_packages", s)
    }

    // --- user-created packages ---
    fun userPackages(context: Context): List<String> = getList(context, "user_packages")
    fun addUserPackage(context: Context, name: String) {
        val list = getList(context, "user_packages")
        if (name !in list) list += name
        putList(context, "user_packages", list)
    }

    fun removeUserPackage(context: Context, name: String) {
        val list = getList(context, "user_packages")
        list.remove(name)
        putList(context, "user_packages", list)
        // Channels of the deleted package return to their origin
        // package: drop their moves.
        val moves = channelMoves(context).toMutableMap()
        moves.entries.removeIf { it.value == name }
        putMoves(context, moves)
    }

    // --- channel moves: channelId -> target package name ---
    fun channelMoves(context: Context): Map<String, String> {
        val raw = prefs(context).getString("channel_moves", "") ?: ""
        if (raw.isEmpty()) return emptyMap()
        return raw.split(SEP).mapNotNull {
            val parts = it.split("=", limit = 2)
            if (parts.size == 2) parts[0] to parts[1] else null
        }.toMap()
    }

    fun moveChannel(context: Context, channelId: String, targetPackage: String?) {
        val moves = channelMoves(context).toMutableMap()
        if (targetPackage == null) moves.remove(channelId) else moves[channelId] = targetPackage
        putMoves(context, moves)
    }

    private fun putMoves(context: Context, moves: Map<String, String>) {
        prefs(context).edit()
            .putString("channel_moves", moves.entries.joinToString(SEP) { "${it.key}=${it.value}" })
            .apply()
    }

    // --- package order (user order; hidden return at the bottom) ---
    fun packageOrder(context: Context): List<String> = getList(context, "package_order")
    fun setPackageOrder(context: Context, order: List<String>) =
        putList(context, "package_order", order)

    // --- channel order inside one package (user order) ---
    fun channelOrder(context: Context, packageName: String): List<String> =
        getList(context, "ch_order_$packageName")

    fun setChannelOrder(context: Context, packageName: String, order: List<String>) =
        putList(context, "ch_order_$packageName", order)

    // --- "Ma liste" (+) — prototype only: a saved set, no screen yet
    // (open point in UI_SPEC §3.6: keep / remove / merge into Favori?).
    fun myList(context: Context): Set<String> = getSet(context, "my_list")
    fun toggleMyList(context: Context, id: String): Boolean {
        val s = getSet(context, "my_list")
        val added = if (id in s) { s -= id; false } else { s += id; true }
        putSet(context, "my_list", s)
        return added
    }

    /** "Réinitialiser les listes": back to the source layout. */
    fun resetAll(context: Context) {
        prefs(context).edit().clear().apply()
    }
}
