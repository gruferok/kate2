package com.katplus.app.utils

import android.util.Log
import java.io.BufferedReader
import java.io.InputStreamReader

object RootUtils {
    private const val TAG = "RootUtils"

    fun executeAsRoot(command: String): String? {
        return try {
            // Never echo the command itself — callers can pass paths or other
            // values that shouldn't appear in logcat / app_log.txt.
            Log.d(TAG, "Executing root command (redacted)")
            val process = ProcessBuilder("su", "-c", command)
                .redirectErrorStream(true)
                .start()

            val output = StringBuilder()
            BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    output.append(line).append("\n")
                }
            }

            val exitValue = process.waitFor()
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

        val copyCmd = "cp $sourcePath $tempPath && chmod 666 $tempPath"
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
