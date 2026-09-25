package com.katplus.app.data.eq

import android.content.Context
import android.content.SharedPreferences
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.katplus.app.data.local.dao.EqProfileDao
import com.katplus.app.data.local.entity.EqProfileEntity
import com.katplus.app.data.local.entity.TrackEqOverrideEntity
import com.katplus.app.data.log.AppLogger
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The one place UI/ViewModels and the playback service both go for
 * everything EQ-related. Owns:
 *  - the master on/off (`vk_eq_master_enabled` in app prefs)
 *  - the active profile selection (Room flag on [EqProfileEntity.isActive])
 *  - per-track overrides keyed by trackId
 *  - resolution rule: per-track override > active profile > flat
 *
 * Writes flow through to [EqualizerEngine] immediately; reads are Room-backed
 * Flows so the UI updates reactively when another part of the app edits a
 * profile.
 */
@Singleton
class EqRepository @Inject constructor(
    @ApplicationContext context: Context,
    private val dao: EqProfileDao,
    private val engine: EqualizerEngine,
    private val appLogger: AppLogger
) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("eq_prefs", Context.MODE_PRIVATE)
    private val gson = Gson()
    private val bandsType = object : TypeToken<List<EqBand>>() {}.type

    private val _masterEnabled = MutableStateFlow(prefs.getBoolean(KEY_MASTER, true))
    val masterEnabled: StateFlow<Boolean> = _masterEnabled.asStateFlow()

    fun setMasterEnabled(on: Boolean) {
        _masterEnabled.value = on
        prefs.edit().putBoolean(KEY_MASTER, on).apply()
        engine.setEnabled(on)
    }

    fun observeProfiles(): Flow<List<EqProfileEntity>> = dao.observeAll()
    fun observeActiveProfile(): Flow<EqProfileEntity?> = dao.observeActive()

    suspend fun getActiveProfile(): EqProfileEntity? = dao.getActive()
    suspend fun getOverrideFor(trackId: String): TrackEqOverrideEntity? =
        dao.getOverride(trackId)

    /**
     * Snapshot to apply when a track starts. Resolution order:
     *   1. master toggle off → empty (engine bypasses)
     *   2. per-track override exists → use its bands
     *   3. active global profile exists → use its bands
     *   4. nothing configured → flat (empty)
     */
    suspend fun resolveFor(trackId: String?): EqSnapshot {
        if (!_masterEnabled.value) return EqSnapshot(emptyList())
        if (trackId != null) {
            dao.getOverride(trackId)?.let { return EqSnapshot(parseBands(it.bandsJson)) }
        }
        val active = dao.getActive() ?: return EqSnapshot(emptyList())
        return EqSnapshot(parseBands(active.bandsJson))
    }

    /** Apply [bands] to the live engine without persisting (use for live preview). */
    fun previewLive(bands: List<EqBand>) {
        if (!_masterEnabled.value) return
        engine.apply(EqSnapshot(bands))
    }

    suspend fun createProfile(name: String, bands: List<EqBand>): EqProfileEntity {
        val entity = EqProfileEntity(
            id = UUID.randomUUID().toString(),
            name = name,
            bandsJson = gson.toJson(bands),
            isActive = false,
            updatedAt = System.currentTimeMillis()
        )
        dao.upsert(entity)
        return entity
    }

    suspend fun updateProfileBands(id: String, bands: List<EqBand>) {
        val existing = dao.getAll().firstOrNull { it.id == id } ?: return
        dao.upsert(
            existing.copy(
                bandsJson = gson.toJson(bands),
                updatedAt = System.currentTimeMillis()
            )
        )
    }

    suspend fun renameProfile(id: String, name: String) {
        val existing = dao.getAll().firstOrNull { it.id == id } ?: return
        dao.upsert(
            existing.copy(name = name, updatedAt = System.currentTimeMillis())
        )
    }

    suspend fun deleteProfile(id: String) = dao.deleteById(id)

    suspend fun setActiveProfile(id: String) {
        dao.setActive(id)
    }

    /**
     * Seed a per-track override from the currently-active global profile so
     * the user customises a copy rather than a flat curve. If no active
     * profile, seeds with [EqBand.DEFAULT_BANDS] at 0 dB so users get the
     * 10-band template they'd expect.
     */
    suspend fun seedOverrideFor(trackId: String): List<EqBand> {
        val existing = dao.getOverride(trackId)
        if (existing != null) return parseBands(existing.bandsJson)
        val seed = dao.getActive()?.bandsJson?.let { parseBands(it) } ?: EqBand.DEFAULT_BANDS
        dao.upsertOverride(
            TrackEqOverrideEntity(
                trackId = trackId,
                bandsJson = gson.toJson(seed),
                updatedAt = System.currentTimeMillis()
            )
        )
        return seed
    }

    suspend fun saveOverride(trackId: String, bands: List<EqBand>) {
        dao.upsertOverride(
            TrackEqOverrideEntity(
                trackId = trackId,
                bandsJson = gson.toJson(bands),
                updatedAt = System.currentTimeMillis()
            )
        )
    }

    suspend fun clearOverride(trackId: String) = dao.deleteOverride(trackId)

    suspend fun resetAllOverrides() = dao.deleteAllOverrides()

    suspend fun ensureDefaultProfile() {
        // First-run: create a flat 10-band profile and mark it active so the
        // EQ screen has something to show without the user having to "create".
        if (dao.getAll().isNotEmpty()) return
        val seed = createProfile(name = "По умолчанию", bands = EqBand.DEFAULT_BANDS)
        dao.setActive(seed.id)
        appLogger.i(TAG, "seeded default 10-band EQ profile")
    }

    private fun parseBands(json: String): List<EqBand> = try {
        gson.fromJson<List<EqBand>>(json, bandsType).orEmpty()
    } catch (_: Exception) {
        EqBand.DEFAULT_BANDS
    }

    private companion object {
        const val TAG = "EqRepository"
        const val KEY_MASTER = "eq_master_enabled"
    }
}
