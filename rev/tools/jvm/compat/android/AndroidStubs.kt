// Minimal declarations of the two Android framework types that leak into files this
// harness compiles. They are NOT under test — `SyncPlayerBridge` only calls
// `SystemClock.elapsedRealtime()` inside a `catch (Throwable)` fallback that is
// never taken on the JVM, and `android.net.Uri` appears in one signature of the
// `MusicRepository` interface (the implementation is not compiled here).
//
// Declaring them (instead of excluding the files) keeps `SyncClock`, `TrackDto` and
// the rest of the real sources in the build. Nothing from the Android SDK is
// emulated: these two types have no behaviour to emulate.

package android.os

object SystemClock {
    @JvmStatic
    fun elapsedRealtime(): Long = System.nanoTime() / 1_000_000L
}
