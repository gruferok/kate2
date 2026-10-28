// JVM model for review of 18262ed StorageMigration.kt:124-204,220-247.
// Synthetic, deliberately incomplete mdat: this is not an Android/Room test,
// and the bytes are not a playable MP3. It copies the relevant decision logic,
// injects a successful matching Room update, and deletes only temporary files.
// kotlinc rev/tools/FixReviewMdatProbe.kt -include-runtime -d /tmp/kate2-mdat-probe.jar
// java -jar /tmp/kate2-mdat-probe.jar
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files

// Copied unchanged (except visibility) from 18262ed StorageMigration.locateMdat.
fun locateMdat(file: File): Pair<Long, Long>? {
    RandomAccessFile(file, "r").use { raf ->
        val fileSize = raf.length()
        var pos = 0L
        while (pos + 8 <= fileSize) {
            raf.seek(pos)
            val sizeHi = (raf.readInt().toLong()) and 0xFFFFFFFFL
            val typeBytes = ByteArray(4)
            raf.readFully(typeBytes)
            val type = String(typeBytes, Charsets.ISO_8859_1)
            val (boxSize, headerLen) = when (sizeHi) {
                1L -> {
                    val ext = raf.readLong()
                    ext to 16L
                }
                0L -> (fileSize - pos) to 8L
                else -> sizeHi to 8L
            }
            if (type == "mdat") {
                val payloadStart = pos + headerLen
                val payloadEnd = pos + boxSize
                return Pair(payloadStart, payloadEnd.coerceAtMost(fileSize))
            }
            pos += boxSize
            if (boxSize <= 0) break
        }
    }
    return null
}

fun main() {
    val root = Files.createTempDirectory("kate2-mdat-probe-").toFile()
    try {
        val m4a = File(root, "42.m4a")
        val existing = File(root, "42.mp3").apply { writeBytes(ByteArray(8192) { 7 }) }
        val part = File(root, "42.mp3.part")
        RandomAccessFile(m4a, "rw").use { out ->
            out.writeInt(8192) // declared box size > 2056 actual bytes
            out.writeBytes("mdat")
            out.write(byteArrayOf(0xff.toByte(), 0xfb.toByte(), 0, 0))
            out.write(ByteArray(2044))
        }
        val (start, end) = requireNotNull(locateMdat(m4a))
        val payloadLen = (end - start).coerceAtLeast(0)
        check(payloadLen >= 1024)
        RandomAccessFile(m4a, "r").use { src ->
            src.seek(start)
            val first = ByteArray(4).also { src.readFully(it) }
            check((first[0].toInt() and 0xff) == 0xff &&
                (first[1].toInt() and 0xe0) == 0xe0 &&
                ((first[1].toInt() and 0x06) == 0x02 || (first[1].toInt() and 0x06) == 0x04))
            src.seek(start)
            part.outputStream().use { out ->
                val buf = ByteArray(64 * 1024)
                var remaining = payloadLen
                while (remaining > 0) {
                    val n = src.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    remaining -= n
                }
            }
        }
        check(part.length() >= payloadLen) // new K-07 guard passes
        check(part.renameTo(existing)) // JVM/Linux: overwrites previous fixture
        val simulatedRoomUpdateSucceeded = true
        if (simulatedRoomUpdateSucceeded) check(m4a.delete())
        check(existing.length() == 2048L && !m4a.exists())
        println("MODEL: declared box=8192, actual file=2056, payload=2048; guard passes")
        println("MODEL: prior dest replaced and source deleted after simulated Room success")
        println("JVM/Linux fixture only; no actual Android, Room or playable audio executed")
    } finally {
        root.deleteRecursively()
    }
}
