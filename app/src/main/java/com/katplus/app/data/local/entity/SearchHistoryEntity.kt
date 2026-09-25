package com.katplus.app.data.local.entity

import androidx.room.Entity
import androidx.room.Index

/**
 * One remembered search term, per search field.
 *
 * [scope] separates the histories that shouldn't bleed into each other — what
 * you typed into VK search is a different kind of thing from what you typed
 * into the library filter — see `SearchScope`.
 *
 * [normalized] is the lowercased term and is half of the primary key: it is
 * what dedupes "Кино" against "кино" and what the suggestion lookup matches
 * against. SQLite's LIKE only folds case for ASCII, so Cyrillic matching has
 * to run against a column we lowercased ourselves in Kotlin. [term] keeps the
 * most recent spelling for display.
 *
 * Ranked by [useCount] first (the user asked for "по частоте запросов"), with
 * [lastUsedAt] breaking ties so equally-frequent terms surface most-recent
 * first.
 */
@Entity(
    tableName = "search_history",
    primaryKeys = ["scope", "normalized"],
    indices = [Index(value = ["scope", "useCount"])]
)
data class SearchHistoryEntity(
    val scope: String,
    val normalized: String,
    val term: String,
    val useCount: Int,
    val lastUsedAt: Long
)
