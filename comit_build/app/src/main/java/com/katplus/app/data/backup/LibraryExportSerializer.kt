package com.katplus.app.data.backup

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive

/**
 * JSON (de)serialization of [ExportPackage] for `/sdcard/EMO/.emo/export/
 * v1-export.json`. Pure Gson — unit-testable without Android, including the
 * round-trip and the no-token-leak guarantees (K-24).
 */
object LibraryExportSerializer {

    /** Gson marker for BLOB columns: {"$hex": "<hex>"} objects (pure-JVM, minSdk-safe). */
    private const val HEX = "\$hex"
    // Prefs type markers: SharedPreferences is typed (getInt vs getLong would
    // throw after a naive numeric round-trip), so each numeric keeps its class.
    private const val T_INT = "\$i"
    private const val T_LONG = "\$l"
    private const val T_FLOAT = "\$f"
    private const val T_DOUBLE = "\$d"
    private const val T_SET = "\$set"
    private val gson = Gson()

    private fun bytesToHex(b: ByteArray): String {
        val sb = StringBuilder(b.size * 2)
        for (x in b) {
            val v = x.toInt() and 0xff
            sb.append("0123456789abcdef"[v ushr 4]).append("0123456789abcdef"[v and 0x0f])
        }
        return sb.toString()
    }

    private fun hexToBytes(s: String): ByteArray? {
        if (s.length % 2 != 0) return null
        val out = ByteArray(s.length / 2)
        for (i in out.indices) {
            val hi = Character.digit(s[i * 2], 16)
            val lo = Character.digit(s[i * 2 + 1], 16)
            if (hi < 0 || lo < 0) return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    fun toJson(pkg: ExportPackage): String {
        val root = JsonObject()
        root.addProperty("exportFormatVersion", pkg.exportFormatVersion)
        root.addProperty("dbSchemaVersion", pkg.dbSchemaVersion)
        root.addProperty("roomIdentityHash", pkg.roomIdentityHash)
        root.addProperty("exportedAtMs", pkg.exportedAtMs)
        root.addProperty("appVersion", pkg.appVersion)
        val tables = JsonArray()
        for (t in pkg.tables) {
            val to = JsonObject()
            to.addProperty("name", t.name)
            val rows = JsonArray()
            for (row in t.rows) {
                val ro = JsonObject()
                for ((k, v) in row) ro.add(k, toJsonValue(v))
                rows.add(ro)
            }
            to.add("rows", rows)
            tables.add(to)
        }
        root.add("tables", tables)
        val prefs = JsonObject()
        for ((file, kv) in pkg.prefs) {
            // File whitelist: `user_session`/`vk_auth_cache`/`lan_sync` can
            // never be written even if a caller passes them in (K-24).
            if (file !in BackupSpec.NON_SECRET_PREF_FILES) continue
            val po = JsonObject()
            for ((k, v) in kv) {
                // Belt and braces: never emit a secret-looking key (K-24).
                if (BackupSpec.isSecretKeyName(k)) continue
                po.add(k, prefsToJson(v))
            }
            prefs.add(file, po)
        }
        root.add("prefs", prefs)
        return gson.toJson(root)
    }

    private fun prefsToJson(v: Any?): JsonElement = when (v) {
        null -> com.google.gson.JsonNull.INSTANCE
        is Boolean -> JsonPrimitive(v)
        is String -> JsonPrimitive(v)
        is Int -> JsonObject().also { it.addProperty(T_INT, v) }
        is Long -> JsonObject().also { it.addProperty(T_LONG, v) }
        is Float -> JsonObject().also { it.addProperty(T_FLOAT, v.toDouble()) }
        is Double -> JsonObject().also { it.addProperty(T_DOUBLE, v) }
        is Set<*> -> JsonObject().also { o ->
            o.add(T_SET, JsonArray().also { arr -> for (s in v) arr.add(JsonPrimitive(s.toString())) })
        }
        else -> JsonPrimitive(v.toString())
    }

    private fun prefsFromJson(e: JsonElement): Any? = when {
        e.isJsonNull -> null
        e.isJsonPrimitive -> {
            val p = e.asJsonPrimitive
            when {
                p.isBoolean -> p.asBoolean
                p.isNumber -> p.asLong
                else -> p.asString
            }
        }
        e.isJsonObject -> {
            val o = e.asJsonObject
            when {
                o.has(T_INT) -> o.get(T_INT).asLong.toInt()
                o.has(T_LONG) -> o.get(T_LONG).asLong
                o.has(T_FLOAT) -> o.get(T_FLOAT).asDouble.toFloat()
                o.has(T_DOUBLE) -> o.get(T_DOUBLE).asDouble
                o.has(T_SET) -> o.get(T_SET).asJsonArray.map { it.asString }.toSet()
                else -> null
            }
        }
        else -> null
    }

    /**
     * Parse + validate. Returns null on ANY structural problem, unknown
     * format version, or a mismatch of the Room identity hash — a restore
     * must never half-apply a file built for a different schema.
     */
    fun fromJson(json: String): ExportPackage? {
        val root = try {
            gson.fromJson(json, JsonElement::class.java) as? JsonObject ?: return null
        } catch (e: Exception) {
            return null
        }
        val fmt = root.get("exportFormatVersion")?.let { asLong(it) } ?: return null
        if (fmt != BackupSpec.EXPORT_FORMAT_VERSION.toLong()) return null
        val schema = root.get("dbSchemaVersion")?.let { asLong(it) } ?: return null
        if (schema != BackupSpec.DB_SCHEMA_VERSION.toLong()) return null
        val hash = root.get("roomIdentityHash")?.let { asString(it) } ?: return null
        if (hash != BackupSpec.ROOM_IDENTITY_HASH) return null
        val exportedAt = root.get("exportedAtMs")?.let { asLong(it) } ?: return null
        val appVersion = root.get("appVersion")?.let { asString(it) } ?: ""

        val tables = mutableListOf<TableDump>()
        val tablesEl = root.get("tables") as? JsonArray ?: return null
        for (tEl in tablesEl) {
            val to = tEl as? JsonObject ?: return null
            val name = to.get("name")?.let { asString(it) } ?: return null
            // Only known tables are restored — a foreign name must not reach
            // the import writer.
            if (name !in BackupSpec.EXPORTED_TABLES) continue
            val rows = mutableListOf<Map<String, Any?>>()
            val rowsEl = to.get("rows") as? JsonArray ?: return null
            for (rEl in rowsEl) {
                val ro = rEl as? JsonObject ?: return null
                val row = LinkedHashMap<String, Any?>()
                for ((k, v) in ro.entrySet()) row[k] = fromJsonValue(v)
                rows.add(row)
            }
            tables.add(TableDump(name, rows))
        }

        val prefs = LinkedHashMap<String, Map<String, Any?>>()
        val prefsEl = root.get("prefs") as? JsonObject ?: JsonObject()
        for ((file, pEl) in prefsEl.entrySet()) {
            if (file !in BackupSpec.NON_SECRET_PREF_FILES) continue
            val po = pEl as? JsonObject ?: continue
            val kv = LinkedHashMap<String, Any?>()
            for ((k, v) in po.entrySet()) {
                if (BackupSpec.isSecretKeyName(k)) continue
                kv[k] = prefsFromJson(v)
            }
            prefs[file] = kv
        }

        return ExportPackage(
            exportFormatVersion = fmt.toInt(),
            dbSchemaVersion = schema.toInt(),
            roomIdentityHash = hash,
            exportedAtMs = exportedAt,
            appVersion = appVersion,
            tables = tables,
            prefs = prefs
        )
    }

    private fun toJsonValue(v: Any?): JsonElement = when (v) {
        null -> com.google.gson.JsonNull.INSTANCE
        is Boolean -> JsonPrimitive(v)
        is Long -> JsonPrimitive(v)
        is Int -> JsonPrimitive(v)
        is Double -> JsonPrimitive(v)
        is Float -> JsonPrimitive(v.toDouble())
        is ByteArray -> JsonObject().also { it.addProperty(HEX, bytesToHex(v)) }
        else -> JsonPrimitive(v.toString())
    }

    private fun fromJsonValue(e: JsonElement): Any? = when {
        e.isJsonNull -> null
        e.isJsonPrimitive -> {
            val p = e.asJsonPrimitive
            when {
                p.isBoolean -> p.asBoolean
                p.isNumber -> {
                    val s = p.asString
                    if (s.contains('.') || s.contains('e') || s.contains('E')) p.asDouble else p.asLong
                }
                else -> p.asString
            }
        }
        e.isJsonObject -> {
            val o = e.asJsonObject
            val hex = o.get(HEX)
            if (hex != null && o.size() == 1) {
                try {
                    hexToBytes(hex.asString)
                } catch (ex: Exception) {
                    null
                }
            } else null
        }
        else -> null
    }

    private fun asLong(e: JsonElement): Long? = try {
        if (e.isJsonPrimitive && e.asJsonPrimitive.isNumber) e.asLong else null
    } catch (ex: Exception) {
        null
    }

    private fun asString(e: JsonElement): String? = try {
        if (e.isJsonPrimitive) e.asString else null
    } catch (ex: Exception) {
        null
    }
}
