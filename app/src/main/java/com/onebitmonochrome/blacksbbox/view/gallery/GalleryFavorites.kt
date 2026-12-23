package com.onebitmonochrome.blacksbbox.view.gallery

import android.content.Context

object GalleryFavorites {
    private fun prefs(c: Context) = c.getSharedPreferences("lainbox_gallery", Context.MODE_PRIVATE)
    fun ids(c: Context, userId: Int): Set<Long> =
        prefs(c).getStringSet("fav_$userId", emptySet())?.mapNotNull { it.toLongOrNull() }?.toSet() ?: emptySet()
    fun toggle(c: Context, userId: Int, id: Long): Boolean {
        val cur = ids(c, userId).toMutableSet()
        val now = if (id in cur) { cur.remove(id); false } else { cur.add(id); true }
        prefs(c).edit().putStringSet("fav_$userId", cur.map { it.toString() }.toSet()).apply()
        return now
    }
}
