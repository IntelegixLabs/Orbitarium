package com.orbitarium.data.repository

import android.content.Context

/** Persists the best star rating earned per mission. */
interface ProgressRepository {
    fun loadBestStars(): Map<String, Int>

    fun saveStars(missionId: String, stars: Int)
}

class SharedPrefsProgressRepository(context: Context) : ProgressRepository {
    private val prefs = context.getSharedPreferences("orbitarium_progress", Context.MODE_PRIVATE)

    override fun loadBestStars(): Map<String, Int> =
        prefs.all.mapNotNull { (k, v) -> (v as? Int)?.let { k to it } }.toMap()

    override fun saveStars(missionId: String, stars: Int) {
        val best = prefs.getInt(missionId, 0)
        if (stars > best) prefs.edit().putInt(missionId, stars).apply()
    }
}

/** In-memory implementation used by tests and as a safe default before Application init. */
class InMemoryProgressRepository : ProgressRepository {
    private val map = HashMap<String, Int>()

    override fun loadBestStars(): Map<String, Int> = HashMap(map)

    override fun saveStars(missionId: String, stars: Int) {
        if (stars > (map[missionId] ?: 0)) map[missionId] = stars
    }
}
