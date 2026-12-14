package com.skullcane.app

import android.content.Context

/** Remembers which sites have the shield switched OFF. Everything else is protected. */
class ShieldStore(context: Context) {
    private val prefs = context.getSharedPreferences("shield", Context.MODE_PRIVATE)

    @Volatile
    private var off: Set<String> = HashSet(prefs.getStringSet("off", emptySet()) ?: emptySet())

    fun isOn(site: String): Boolean = site !in off

    /** Flips the shield for a site and returns true if it is now ON. */
    fun toggle(site: String): Boolean {
        val next = HashSet(off)
        val nowOn: Boolean
        if (site in next) {
            next.remove(site)
            nowOn = true
        } else {
            next.add(site)
            nowOn = false
        }
        off = next
        prefs.edit().putStringSet("off", HashSet(next)).apply()
        return nowOn
    }
}
