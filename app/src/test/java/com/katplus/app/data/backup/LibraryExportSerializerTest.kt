package com.katplus.app.data.backup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * K-24: the v1-export.json serializer must round-trip faithfully, preserve
 * SharedPreferences types, and NEVER emit a credential — not even if a caller
 * smuggles a secret file or key into the package (the Android-Keystore trap:
 * the file is plaintext by design, so secrets must simply not be there).
 */
class LibraryExportSerializerTest {

    private fun samplePackage() = ExportPackage(
        exportFormatVersion = BackupSpec.EXPORT_FORMAT_VERSION,
        dbSchemaVersion = BackupSpec.DB_SCHEMA_VERSION,
        roomIdentityHash = BackupSpec.ROOM_IDENTITY_HASH,
        exportedAtMs = 1_700_000_000_000L,
        appVersion = "1.0",
        tables = listOf(
            TableDump(
                "tracks",
                listOf(
                    mapOf("id" to "-2001_10", "title" to "Believer", "duration" to 204L, "position" to 1.5, "blob" to byteArrayOf(1, 2, 3), "offline" to null),
                    mapOf("id" to "7", "title" to "x", "duration" to 0L, "position" to 0.0, "blob" to null, "offline" to null)
                )
            ),
            TableDump("playlists", listOf(mapOf("id" to "p1", "title" to "Медляки", "createdAt" to 12L)))
        ),
        prefs = mapOf(
            "app_settings" to mapOf(
                "volume" to 70,                       // Int — must survive as Int
                "currentTrackId" to "123_456",
                "positionMs" to 987654321L,           // Long
                "isPlaying" to true,
                "crossfade" to 2.5f,                  // Float
                "tags" to setOf("a", "b"),            // Set<String>
                // A caller-sneaked secret key — must not be emitted:
                "vk_access_token" to "SECRETTOKENVALUE",
                "auth_blob" to "SECRETAUTHVALUE"
            ),
            "playback_state" to mapOf("currentTrackId" to "", "queueIds" to listOf("1", "2").toString()),
            // A caller-sneaked secret FILE — must not be emitted at all:
            "user_session" to mapOf("vk_access_token" to "BIGSECRET"),
            "lan_sync" to mapOf("lan_key" to "LANKEYSECRET")
        )
    )

    @Test fun roundTripPreservesTablesAndPrefTypes() {
        val json = LibraryExportSerializer.toJson(samplePackage())
        val back = LibraryExportSerializer.fromJson(json)!!
        assertEquals(BackupSpec.EXPORT_FORMAT_VERSION, back.exportFormatVersion)
        assertEquals(BackupSpec.DB_SCHEMA_VERSION, back.dbSchemaVersion)
        assertEquals(2, back.tables.size)
        val t0 = back.tables[0]
        assertEquals("tracks", t0.name)
        assertEquals("-2001_10", t0.rows[0]["id"])
        assertEquals(204L, t0.rows[0]["duration"])
        assertEquals(1.5, (t0.rows[0]["position"] as Double), 1e-9)
        assertTrue((t0.rows[0]["blob"] as ByteArray).contentEquals(byteArrayOf(1, 2, 3)))
        assertNull(t0.rows[0]["offline"])
        val app = back.prefs["app_settings"]!!
        assertEquals(70, app["volume"])                 // Int stays Int (getInt-safe)
        assertEquals(987654321L, app["positionMs"])     // Long stays Long (getLong-safe)
        assertEquals(true, app["isPlaying"])
        assertEquals(2.5, (app["crossfade"] as Float).toDouble(), 1e-6)
        assertEquals(setOf("a", "b"), app["tags"])
        assertEquals("", back.prefs["playback_state"]!!["currentTrackId"])
    }

    @Test fun noSecretsEverAppearInJson() {
        val json = LibraryExportSerializer.toJson(samplePackage())
        // Secret VALUES must not leak through any path:
        assertFalse(json.contains("SECRETTOKENVALUE"))
        assertFalse(json.contains("SECRETAUTHVALUE"))
        assertFalse(json.contains("BIGSECRET"))
        assertFalse(json.contains("LANKEYSECRET"))
        // Secret FILES and KEYS must not be present either:
        assertFalse(json.contains("user_session"))
        assertFalse(json.contains("lan_sync"))
        assertFalse(json.contains("vk_access_token"))
        assertFalse(json.contains("auth_blob"))
    }

    @Test fun parseDropsForeignTablesPrefsAndSecretKeys() {
        val evil = """
            {"exportFormatVersion":1,"dbSchemaVersion":14,
             "roomIdentityHash":"${BackupSpec.ROOM_IDENTITY_HASH}",
             "exportedAtMs":1,"appVersion":"x",
             "tables":[{"name":"user_session","rows":[{"vk_access_token":"T"}]},
                       {"name":"tracks","rows":[{"id":"1"}]}],
             "prefs":{"user_session":{"vk_access_token":"T"},
                      "app_settings":{"volume":5,"vk_access_token":"T2"}}}
        """.trimIndent()
        val pkg = LibraryExportSerializer.fromJson(evil)!!
        assertEquals(listOf("tracks"), pkg.tables.map { it.name })       // user_session table dropped
        assertNull(pkg.prefs["user_session"])                             // secret file dropped
        assertNull(pkg.prefs["app_settings"]!!["vk_access_token"])        // secret key dropped
        // Plain (unmarked) JSON numbers parse to Long — only our typed
        // markers round-trip SharedPreferences classes exactly.
        assertEquals(5L, pkg.prefs["app_settings"]!!["volume"])
    }

    @Test fun wrongVersionOrHashIsRejected() {
        val base = samplePackage()
        val bad1 = LibraryExportSerializer.toJson(base.copy(dbSchemaVersion = 13))
        assertNull(LibraryExportSerializer.fromJson(bad1))
        val bad2 = LibraryExportSerializer.toJson(base.copy(roomIdentityHash = "deadbeef"))
        assertNull(LibraryExportSerializer.fromJson(bad2))
        val bad3 = LibraryExportSerializer.toJson(base.copy(exportFormatVersion = 2))
        assertNull(LibraryExportSerializer.fromJson(bad3))
        assertNull(LibraryExportSerializer.fromJson("not json at all {{{"))
        assertNull(LibraryExportSerializer.fromJson(""))
    }

    @Test fun secretNamePatternCatchesCredentialKeys() {
        assertTrue(BackupSpec.isSecretKeyName("vk_access_token"))
        assertTrue(BackupSpec.isSecretKeyName("auth_blob"))
        assertTrue(BackupSpec.isSecretKeyName("lan_private_key"))
        assertTrue(BackupSpec.isSecretKeyName("password"))
        assertFalse(BackupSpec.isSecretKeyName("volume"))
        assertFalse(BackupSpec.isSecretKeyName("currentTrackId"))
        // storage_migration's *_done flags must never be filtered:
        assertFalse(BackupSpec.isSecretKeyName("recovery_v1_done"))
        assertFalse(BackupSpec.isSecretKeyName("named_layout_done"))
    }
}
