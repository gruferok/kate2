// Standalone JVM probe against LibraryLayout.kt from fix commit 18262ed.
// The first two checks show K-43's dot-component defense; the last shows that
// distinct playlist names map to the same path, not Android runtime behavior.
// kotlinc <fix-tree>/app/src/main/java/com/katplus/app/data/storage/LibraryLayout.kt \
//   rev/tools/FixReviewPlaylistCheck.kt -include-runtime -d /tmp/kate2-fix-layout.jar
// java -jar /tmp/kate2-fix-layout.jar
import com.katplus.app.data.storage.LibraryLayout
import java.io.File

fun main() {
    check(LibraryLayout.sanitize(".") == "_")
    check(LibraryLayout.sanitize("..") == "_")
    val names = listOf(".", "..", "...", "_")
    val mapping = names.associateWith { LibraryLayout.sanitize(it) }
    check(mapping.values.toSet() == setOf("_"))
    check(File("EMO/Playlists", mapping.getValue("..")).path ==
        File("EMO/Playlists", mapping.getValue("_")).path)
    println("PASS: special components blocked; COLLISION: $mapping")
    println("Production sanitizer on JVM/Linux, not an Android playlist test")
}
