// Standalone JVM regression probe, not an Android/Room/device test.
// From the repository root, with kotlinc and java installed:
//   kotlinc app/src/main/java/com/katplus/app/data/storage/LibraryLayout.kt \
//     rev/tools/LibraryLayoutPathCheck.kt -include-runtime -d /tmp/kate2-layout-check.jar
//   java -jar /tmp/kate2-layout-check.jar
import com.katplus.app.data.storage.LibraryLayout
import java.io.File
import java.nio.file.Files

fun main() {
    val root = Files.createTempDirectory("kate2-layout-check-").toFile()
    try {
        // ASCII fixture name avoids assumptions about the host filesystem encoding.
        val playlists = File(root, "EMO/Playlists").also { check(it.mkdirs()) }
        for (input in listOf(".", "..", "  ..  ", "Artist/name", "ordinary")) {
            val sanitized = LibraryLayout.sanitize(input)
            val destination = File(playlists, sanitized).canonicalFile
            println("name=$input sanitize=$sanitized canonical=${destination.relativeTo(root.canonicalFile)}")
        }
        check(LibraryLayout.sanitize("..") == "..")
        check(LibraryLayout.sanitize("  ..  ") == "..")
        check(File(playlists, LibraryLayout.sanitize("..")).canonicalFile == playlists.parentFile.canonicalFile)
        check(File(playlists, LibraryLayout.sanitize(".")).canonicalFile == playlists.canonicalFile)
        check(LibraryLayout.sanitize("Artist/name") == "Artist_name")
        println("PASS: production LibraryLayout.sanitize; JVM filesystem, not Android")
    } finally {
        root.deleteRecursively()
    }
}
