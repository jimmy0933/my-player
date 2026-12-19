package com.jimmy0933.myplayer

import android.content.Context

/**
 * String-set queue kept in SharedPreferences. Every change is a single
 * read-modify-write under one process-wide lock and is written with commit(),
 * so a worker removing finished items can never overwrite items the UI added
 * at the same moment (or the other way round).
 */
object QueueStore {
    private val lock = Any()

    private fun prefs(context: Context) =
        context.getSharedPreferences("my_player_preferences", Context.MODE_PRIVATE)

    fun read(context: Context, key: String): Set<String> = synchronized(lock) {
        prefs(context).getStringSet(key, emptySet()).orEmpty().toSet()
    }

    fun add(context: Context, key: String, values: Collection<String>) = update(context, key) { it + values }

    fun remove(context: Context, key: String, values: Collection<String>) = update(context, key) { it - values.toSet() }

    fun clear(context: Context, key: String) = synchronized(lock) {
        prefs(context).edit().remove(key).commit(); Unit
    }

    private fun update(context: Context, key: String, change: (Set<String>) -> Set<String>) {
        synchronized(lock) {
            val current = prefs(context).getStringSet(key, emptySet()).orEmpty().toSet()
            // Always store a new set instance: SharedPreferences must never be handed its own set.
            prefs(context).edit().putStringSet(key, HashSet(change(current))).commit()
        }
    }
}
