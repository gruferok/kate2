package com.katplus.app.data.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * K-12: `hasPermission()` used to answer `true` on every API < 30 without a
 * grant, and nothing ever asked for the runtime permission. These tests pin the
 * decision table that replaced the hardcoded `true`.
 */
class StorageAccessTest {

    private fun decide(
        sdkInt: Int,
        legacyGranted: Boolean = false,
        allFilesGranted: Boolean = false,
        runtimeAsked: Boolean = false,
        showRationale: Boolean = false,
    ) = StorageAccess.decide(
        sdkInt = sdkInt,
        legacyGranted = legacyGranted,
        allFilesGranted = allFilesGranted,
        runtimeAsked = runtimeAsked,
        showRationale = showRationale,
    )

    // ── API 30+: MANAGE_EXTERNAL_STORAGE, settings-only ───────────────────────

    @Test
    fun `api 34 with all-files access is granted`() {
        assertEquals(StorageAccess.Action.GRANTED, decide(sdkInt = 34, allFilesGranted = true))
    }

    @Test
    fun `api 34 without all-files access opens settings and never asks a dialog`() {
        assertEquals(StorageAccess.Action.OPEN_SETTINGS, decide(sdkInt = 34))
        // Even with the legacy grant and a prior request, API 30+ has no dialog.
        assertEquals(
            StorageAccess.Action.OPEN_SETTINGS,
            decide(sdkInt = 34, legacyGranted = true, runtimeAsked = true, showRationale = true),
        )
    }

    @Test
    fun `api 30 is the boundary of the all-files model`() {
        assertTrue(StorageAccess.usesAllFilesAccess(30))
        assertFalse(StorageAccess.usesAllFilesAccess(29))
        assertEquals(StorageAccess.Action.OPEN_SETTINGS, decide(sdkInt = 30))
    }

    // ── API 24–29: WRITE_EXTERNAL_STORAGE is a runtime permission ─────────────

    @Test
    fun `api 29 with legacy grant is granted`() {
        assertEquals(StorageAccess.Action.GRANTED, decide(sdkInt = 29, legacyGranted = true))
    }

    @Test
    fun `api 29 without grant asks the runtime dialog on first attempt`() {
        assertEquals(StorageAccess.Action.ASK_RUNTIME, decide(sdkInt = 29))
    }

    @Test
    fun `api 29 re-asks while the system still shows the rationale`() {
        assertEquals(
            StorageAccess.Action.ASK_RUNTIME,
            decide(sdkInt = 29, runtimeAsked = true, showRationale = true),
        )
    }

    @Test
    fun `api 29 permanently denied falls back to app settings`() {
        assertEquals(
            StorageAccess.Action.OPEN_SETTINGS,
            decide(sdkInt = 29, runtimeAsked = true, showRationale = false),
        )
    }

    @Test
    fun `api 24 minimum supported level behaves like api 29`() {
        assertEquals(StorageAccess.Action.ASK_RUNTIME, decide(sdkInt = 24))
        assertEquals(StorageAccess.Action.GRANTED, decide(sdkInt = 24, legacyGranted = true))
    }

    @Test
    fun `the runtime dialog only exists below api 30`() {
        assertTrue(StorageAccess.canAskAtRuntime(24))
        assertTrue(StorageAccess.canAskAtRuntime(29))
        assertFalse(StorageAccess.canAskAtRuntime(30))
        assertFalse(StorageAccess.canAskAtRuntime(34))
    }

    // ── Defensive / mixed inputs ──────────────────────────────────────────────

    @Test
    fun `pre-marshmallow install-time grants still count`() {
        assertEquals(StorageAccess.Action.GRANTED, decide(sdkInt = 22))
    }

    @Test
    fun `isGranted is true only for a real grant`() {
        assertTrue(StorageAccess.isGranted(sdkInt = 34, legacyGranted = false, allFilesGranted = true))
        assertTrue(StorageAccess.isGranted(sdkInt = 29, legacyGranted = true, allFilesGranted = false))
        assertFalse(StorageAccess.isGranted(sdkInt = 34, legacyGranted = false, allFilesGranted = false))
        assertFalse(StorageAccess.isGranted(sdkInt = 29, legacyGranted = false, allFilesGranted = false))
    }

    @Test
    fun `legacy permission name matches the platform constant`() {
        assertEquals("android.permission.WRITE_EXTERNAL_STORAGE", StorageAccess.LEGACY_PERMISSION)
    }
}
