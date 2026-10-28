// Model of the name/path interaction in removeCategoryLink, not Android code.
// It runs production LibraryLayout.sanitize/markedName but copies the predicate
// from ExternalStorageManager.kt:280-291. Only a temporary fixture is deleted.
// Use a UTF-8 locale for compiling and running (e.g. export LANG=C.UTF-8 LC_ALL=C.UTF-8).
// Run: kotlinc app/src/main/java/com/katplus/app/data/storage/LibraryLayout.kt \
//   rev/tools/PlaylistDotDotDeletionModel.kt -include-runtime -d /tmp/kate2-playlist-model.jar
//   java -jar /tmp/kate2-playlist-model.jar
import com.katplus.app.data.storage.LibraryLayout
import java.io.File
import java.nio.file.Files

fun main() {
    val root = Files.createTempDirectory("kate2-playlist-model-").toFile()
    try {
        val emo = File(root, "EMO").also { check(it.mkdirs()) }
        val playlists = File(emo, "Playlists").also { check(it.mkdirs()) }
        val base = LibraryLayout.sanitize("Artist - Title")
        val unrelatedRegularFile = File(emo, LibraryLayout.markedName("$base.mp3"))
        unrelatedRegularFile.writeText("temporary unrelated regular file")
        check(!Files.isSymbolicLink(unrelatedRegularFile.toPath()))

        val dir = File(playlists, LibraryLayout.sanitize(".."))
        check(dir.canonicalFile == emo.canonicalFile)
        val matches = dir.listFiles { f ->
            val n = f.nameWithoutExtension
            val nameMatches = n == base || n == LibraryLayout.markedName(base)
            nameMatches && (Files.isSymbolicLink(f.toPath()) || f.name.startsWith("\u2197 "))
        } ?: error("Fixture directory unavailable")
        check(matches.single().canonicalFile == unrelatedRegularFile.canonicalFile)
        check(matches.single().delete())
        check(!unrelatedRegularFile.exists())
        println("MODEL: dot-dot directory + marked-name predicate deletes a regular fixture in EMO")
        println("Only the predicate is modeled; Android / removeCategoryLink itself was not executed")
    } finally {
        root.deleteRecursively()
    }
}
