package com.katplus.app.utils

import android.util.Log
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

object RootUtils {
    private const val TAG = "RootUtils"

    // K-29: a wedged Magisk prompt must never hang the calling thread
    // forever — give su a deadline and kill it on timeout.
    private const val ROOT_TIMEOUT_SECONDS = 15L

    fun executeAsRoot(command: String): String? {
        return try {
            // Never echo the command itself — callers can pass paths or other
            // values that shouldn't appear in logcat / app_log.txt.
            Log.d(TAG, "Executing root command (redacted)")
            val process = ProcessBuilder("su", "-c", command)
                .redirectErrorStream(true)
                .start()

            // Drain the pipe on a side thread: reading on THIS thread would
            // block on a hung su prompt and make the waitFor timeout useless.
            val output = StringBuilder()
            val reader = Thread {
                try {
                    BufferedReader(InputStreamReader(process.inputStream)).use { br ->
                        var line: String?
                        while (br.readLine().also { line = it } != null) {
                            synchronized(output) { output.append(line).append("\n") }
                        }
                    }
                } catch (_: Exception) { /* stream closed by destroyForcibly */ }
            }
            reader.start()

            if (!process.waitFor(ROOT_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                Log.e(TAG, "Root command timed out after ${ROOT_TIMEOUT_SECONDS}s — killing su")
                process.destroyForcibly()
                reader.join(1_000)
                return null
            }
            reader.join(2_000)
            val exitValue = process.exitValue()
            Log.d(TAG, "Command exited with code: $exitValue")
            if (exitValue == 0) {
                output.toString().trim()
            } else {
                Log.e(TAG, "Root command failed: ${output.toString().trim()}")
                null
            }
        } catch (e: Exception) {
            Log.e(TAG, "Exception during root execution", e)
            null
        }
    }

    fun extractVkToken(): String? {
        Log.d(TAG, "Starting token extraction...")

        val publicPaths = arrayOf("/sdcard/vk_token.xml", "/storage/emulated/0/vk_token.xml")
        for (path in publicPaths) {
            Log.d(TAG, "Checking public path: $path")
            val content = executeAsRoot("cat $path")
            if (content != null) {
                Log.d(TAG, "Found token file at $path!")
                val token = parseTokenFromContent(content)
                if (token != null) return token
            }
        }

        Log.d(TAG, "Public path not found, trying official app directory...")
        val sourcePath = "/data/data/com.vkontakte.android/shared_prefs/single_file_pref.xml"
        val tempPath = "/data/local/tmp/vk_token_temp.xml"

        // K-29: 600, not 666 — the temp file holds an access token and lives in
        // a world-readable directory; every app on the device could read 666.
        // Root can still read it for the `cat` below.
        val copyCmd = "cp $sourcePath $tempPath && chmod 600 $tempPath"
        val copyResult = executeAsRoot(copyCmd)

        if (copyResult != null) {
            val content = executeAsRoot("cat $tempPath")
            executeAsRoot("rm $tempPath")
            if (content != null) {
                return parseTokenFromContent(content)
            }
        }

        Log.e(TAG, "All extraction methods failed.")
        return null
    }

    private fun parseTokenFromContent(content: String): String? {
        val regex = """ "token":\{"value":"([^"]+)"""".toRegex()
        val matchResult = regex.find(content)
        return if (matchResult != null) {
            Log.d(TAG, "Token successfully extracted!")
            matchResult.groupValues[1]
        } else {
            Log.e(TAG, "Token not found in content. Regex failed.")
            null
        }
    }
}
