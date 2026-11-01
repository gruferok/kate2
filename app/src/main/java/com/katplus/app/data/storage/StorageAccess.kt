package com.katplus.app.data.storage

/**
 * K-12 — "do we have write access to `/sdcard/EMO`, and if not, what exactly
 * should the UI do about it?".
 *
 * Pulled out of [ExternalStorageManager] as pure arithmetic over plain inputs,
 * so the decision can be unit-tested on a JVM (the manager itself touches
 * `android.os.Build` / `Environment` / `Context` and is CI-only by nature).
 *
 * Two completely different permission models sit behind one boolean:
 *
 * * **API 30+** — `MANAGE_EXTERNAL_STORAGE` is a *special* permission. There is
 *   no runtime dialog for it; the only way to grant it is the "All files
 *   access" system settings screen. So the action is always [Action.OPEN_SETTINGS]
 *   while it is missing.
 * * **API 24–29** — `WRITE_EXTERNAL_STORAGE` is a *dangerous* runtime
 *   permission. The pre-K-12 code returned `true` unconditionally here with the
 *   comment "granted at install time", which has been false since API 23: the
 *   permission has to be requested from an Activity via
 *   `requestPermissions`/`RequestPermission` contract, and until it is, every
 *   `mkdirs()` under `/sdcard/EMO` silently fails and the app falls back to the
 *   invisible internal cache while claiming storage was ready.
 *
 * So on the legacy branch the decision needs two extra facts that only the UI
 * has: whether the runtime dialog was ever shown, and whether the system still
 * allows showing it (`shouldShowRequestPermissionRationale` == true means "yes,
 * re-asking is possible"; `false` after a previous request means "the user
 * checked *don't ask again*", and the only remaining path is app settings).
 */
object StorageAccess {

    /** First API level where `MANAGE_EXTERNAL_STORAGE` replaces the legacy/ALL access model. */
    const val API_R = 30

    /** First API level where dangerous permissions are granted at runtime, not at install. */
    private const val API_M = 23

    /**
     * Platform permission name for the legacy storage grant. Kept as a literal
     * (not `Manifest.permission.*`) so this file stays android-free and testable.
     */
    const val LEGACY_PERMISSION = "android.permission.WRITE_EXTERNAL_STORAGE"

    /** What the caller should do next. */
    enum class Action {
        /** Writes into `/sdcard/EMO` will work right now. */
        GRANTED,

        /** API 24–29 only: show the system runtime dialog for [LEGACY_PERMISSION]. */
        ASK_RUNTIME,

        /** Open the matching system settings screen to flip the grant by hand. */
        OPEN_SETTINGS
    }

    /** True on API 30+, where the grant is the special "All files access" one. */
    fun usesAllFilesAccess(sdkInt: Int): Boolean = sdkInt >= API_R

    /**
     * True when the OS can still show a runtime permission dialog for legacy
     * storage — i.e. API 24–29 (on API 30+ the dialog does not exist at all).
     */
    fun canAskAtRuntime(sdkInt: Int): Boolean = !usesAllFilesAccess(sdkInt)

    /**
     * The single decision point. All arguments are observed facts, so the
     * function has no side effects and no Android dependencies.
     *
     * @param sdkInt `Build.VERSION.SDK_INT`
     * @param legacyGranted `WRITE_EXTERNAL_STORAGE` currently granted
     * @param allFilesGranted `Environment.isExternalStorageManager()`
     * @param runtimeAsked the runtime dialog was shown at least once before
     * @param showRationale `shouldShowRequestPermissionRationale(...)` right now
     */
    fun decide(
        sdkInt: Int,
        legacyGranted: Boolean,
        allFilesGranted: Boolean,
        runtimeAsked: Boolean,
        showRationale: Boolean
    ): Action {
        if (usesAllFilesAccess(sdkInt)) {
            // Special permission: no dialog, only the Settings toggle.
            return if (allFilesGranted) Action.GRANTED else Action.OPEN_SETTINGS
        }
        if (sdkInt < API_M) {
            // API 22 and below grant storage at install time. Unreachable today
            // (minSdk 24) but keeps the table total instead of silently wrong.
            return Action.GRANTED
        }
        if (legacyGranted) return Action.GRANTED
        // Not granted yet. Ask once; afterwards a refresh of the rationale flag
        // tells us whether the dialog can still be displayed.
        if (!runtimeAsked) return Action.ASK_RUNTIME
        return if (showRationale) Action.ASK_RUNTIME else Action.OPEN_SETTINGS
    }

    /**
     * Convenience wrapper for "is storage writable *now*", ignoring the
     * follow-up action: only an actual grant counts.
     */
    fun isGranted(sdkInt: Int, legacyGranted: Boolean, allFilesGranted: Boolean): Boolean =
        decide(
            sdkInt = sdkInt,
            legacyGranted = legacyGranted,
            allFilesGranted = allFilesGranted,
            runtimeAsked = true,
            showRationale = true
        ) == Action.GRANTED
}
