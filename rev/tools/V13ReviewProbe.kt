import com.katplus.app.data.log.LogRedaction
import com.katplus.app.data.storage.CacheStitch

/** Probe the production pure Kotlin helpers at b97798e. No Android / Room / cache.
 * Compile this file together with LogRedaction.kt and CacheStitch.kt using kotlinc.
 * Secrets are synthetic strings, not real credentials. Assertions document the
 * observed defects so a successful run means the counterexamples were reproduced.
 */
fun main() {
    val sensitiveJson = """{"password":"alpha beta,gamma&delta"}"""
    val redactedJson = LogRedaction.redact(sensitiveJson)
    check(redactedJson.contains("beta,gamma&delta"))
    println("LogRedaction: quoted password tail remains: $redactedJson")

    val shortToken = "vk1.a." + "testtoken"
    val redactedToken = LogRedaction.redact("failure $shortToken")
    check(redactedToken.contains(shortToken))
    val oldUploadRegex = Regex("""vk1\.a\.[A-Za-z0-9_\-]+""")
    check(!oldUploadRegex.replace("failure $shortToken", "[REDACTED]").contains(shortToken))
    println("LogRedaction: short standalone synthetic VK token survives")

    val n = 512L * 1024
    val prefix = CacheStitch.plan(listOf(CacheStitch.Span(0, n, n)))
    check(prefix.complete && CacheStitch.accepts(prefix, n))
    // The API gets no expected end of the resource. The same values can mean
    // either a complete 512 KiB object or the prefix of a 2 MiB object.
    println("CacheStitch: contiguous 512 KiB prefix accepted without expected EOF")
    val gap = CacheStitch.plan(listOf(CacheStitch.Span(0, n, n), CacheStitch.Span(n + 1, n, n)))
    val short = CacheStitch.plan(listOf(CacheStitch.Span(0, n, n - 1)))
    check(!gap.complete && !short.complete)
    println("Controls: gap and known short backing file rejected")
}
