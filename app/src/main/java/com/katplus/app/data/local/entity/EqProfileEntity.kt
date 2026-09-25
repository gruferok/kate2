package com.katplus.app.data.local.entity

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * A user-defined equalizer profile. `bandsJson` is a JSON array of
 * `{freq:Float, gainDb:Float, qFactor:Float}` objects so users can add /
 * remove / move bands to any frequency they want — not just the fixed 10
 * we ship as the default. Persisted as JSON instead of a child table
 * because reads happen on every track change and a single string lookup
 * is cheaper than a join.
 *
 * `isActive` marks which profile feeds [EqualizerEngine] when no
 * per-track override applies. Exactly one row should ever be active;
 * [EqProfileDao.setActive] enforces it via a transaction.
 */
@Entity(tableName = "eq_profiles")
data class EqProfileEntity(
    @PrimaryKey val id: String,
    val name: String,
    val bandsJson: String,
    val isActive: Boolean = false,
    val updatedAt: Long
)
