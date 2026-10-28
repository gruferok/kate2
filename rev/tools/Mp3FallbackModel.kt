// Deterministic model of Mp3Transcoder.kt:209-223 and ensureMp3:799-805.
// Injects rename failure and partial-copy IOException; does NOT run Android code.
// Run: kotlinc rev/tools/Mp3FallbackModel.kt -include-runtime -d /tmp/kate2-mp3-model.jar
//      java -jar /tmp/kate2-mp3-model.jar
import java.io.File
import java.io.IOException
import java.nio.file.Files

fun main() {
    val dir = Files.createTempDirectory("kate2-mp3-model-").toFile()
    try {
        val original = File(dir, "original.m4a").apply { writeBytes(ByteArray(30_000)) }
        val part = File(dir, "converted.mp3.part").apply { writeBytes(ByteArray(40_000)) }
        val dest = File(dir, "converted.mp3").apply { writeBytes(ByteArray(30_000)) }
        val minOutputBytes = 10 * 1024L
        check(part.length() >= minOutputBytes)

        // Same decision sequence as production, but the failures are injected.
        runCatching { if (dest.exists()) dest.delete() }
        val injectedRenameSucceeded = false
        if (!injectedRenameSucceeded) {
            runCatching {
                dest.outputStream().use { out ->
                    out.write(ByteArray(12 * 1024))
                    throw IOException("injected copy failure after partial output")
                }
            }
            runCatching { part.delete() }
        }
        val converted = dest.exists() && dest.length() >= minOutputBytes
        if (converted) runCatching { original.delete() } // ensureMp3 success branch

        check(converted)
        check(!part.exists())
        check(!original.exists())
        check(dest.length() == 12 * 1024L)
        println("MODEL: returned success, part and original deleted, partial dest=${dest.length()} bytes")
        println("Injected failure model only; actual Android transcoding not executed")
    } finally {
        dir.deleteRecursively()
    }
}
