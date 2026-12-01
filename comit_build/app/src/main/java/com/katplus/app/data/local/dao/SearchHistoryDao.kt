package com.katplus.app.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.katplus.app.data.local.entity.SearchHistoryEntity

@Dao
interface SearchHistoryDao {

    /**
     * Terms in this [scope] containing [needle], most-used first.
     *
     * [needle] must already be lowercased by the caller — it is matched against
     * the `normalized` column, which is the only case-folded thing we have for
     * Cyrillic (SQLite's LIKE folds ASCII only). An empty [needle] gives
     * `'%%'`, which matches everything: that's deliberate, so focusing an empty
     * field shows the user's top searches.
     *
     * The leading wildcard means no index is usable, which is fine — this table
     * holds at most [MAX_TERMS_PER_SCOPE] rows per scope.
     */
    @Query(
        "SELECT * FROM search_history WHERE scope = :scope " +
        "AND normalized LIKE '%' || :needle || '%' " +
        "ORDER BY useCount DESC, lastUsedAt DESC LIMIT :limit"
    )
    suspend fun suggest(scope: String, needle: String, limit: Int): List<SearchHistoryEntity>

    @Query(
        "UPDATE search_history SET useCount = useCount + 1, lastUsedAt = :now, term = :term " +
        "WHERE scope = :scope AND normalized = :normalized"
    )
    suspend fun bump(scope: String, normalized: String, term: String, now: Long): Int

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIfAbsent(row: SearchHistoryEntity)

    /**
     * Count one use of [term]. Increment-or-insert rather than REPLACE, because
     * REPLACE would reset `useCount` to 1 on every repeat — which is exactly
     * the number the ranking is built on.
     */
    @Transaction
    suspend fun record(scope: String, term: String) {
        val trimmed = term.trim()
        if (trimmed.isBlank()) return
        val normalized = trimmed.lowercase()
        val now = System.currentTimeMillis()
        if (bump(scope, normalized, trimmed, now) == 0) {
            insertIfAbsent(
                SearchHistoryEntity(
                    scope = scope,
                    normalized = normalized,
                    term = trimmed,
                    useCount = 1,
                    lastUsedAt = now
                )
            )
            trimScope(scope)
        }
    }

    @Query("DELETE FROM search_history WHERE scope = :scope AND normalized = :normalized")
    suspend fun forget(scope: String, normalized: String)

    @Query("DELETE FROM search_history WHERE scope = :scope")
    suspend fun clearScope(scope: String)

    /**
     * Drop the least-used tail so a scope's history can't grow without bound.
     * Only runs after an actual insert — repeats just bump an existing row.
     */
    // LIMIT is a literal, not a bound parameter: Room compiles this SQL at
    // build time and SQLite will not take a placeholder here.
    @Query(
        "DELETE FROM search_history WHERE scope = :scope AND normalized NOT IN (" +
        "SELECT normalized FROM search_history WHERE scope = :scope " +
        "ORDER BY useCount DESC, lastUsedAt DESC LIMIT 100)"
    )
    suspend fun trimScope(scope: String)
}

/**
 * Which search field a remembered term came from. Histories are kept apart so
 * a VK-search artist name doesn't clutter the offline library filter (and vice
 * versa) — the two are used to find different things.
 */
object SearchScope {
    /** VK track search (SearchScreen). */
    const val VK = "vk"
    /** Live filter over the user's library (LibraryScreen). */
    const val LIBRARY = "library"
    /** Live filter over downloaded tracks (CachedAudioScreen). */
    const val CACHED = "cached"
    /** Friend-name filter (FriendsScreen). */
    const val FRIENDS = "friends"
}
