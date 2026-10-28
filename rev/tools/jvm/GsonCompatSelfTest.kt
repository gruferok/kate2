// Checks the hand-written `com.google.gson` in ../compat/ against gson's OWN parser.
//
// The Kotlin compiler distribution ships a shaded copy of gson 2.13.2 whose public
// API was shrunk away, but whose *tokenizer* and `Streams` helper survived intact.
// `Streams.parse(JsonReader)` is exactly what the real `JsonParser` did internally,
// so it is a genuine oracle: parse the same document with real gson and with the
// compat layer, serialise both, and compare the bytes.
//
// Run: java -cp out:<kotlinc>/lib/kotlin-main-kts.jar GsonCompatSelfTestKt
// Exit code 0 = the compat layer agrees with gson on every case below.

import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.StringReader

private const val RELOCATED = "org.jetbrains.kotlin.com.google.gson"

/** Runs real gson's parser over [doc] and returns its compact serialisation. */
private fun realGsonText(doc: String): String {
    val reader = Class.forName("$RELOCATED.stream.JsonReader").getConstructor(java.io.Reader::class.java)
        .newInstance(StringReader(doc))
    val streams = Class.forName("$RELOCATED.internal.Streams")
    val parse = streams.getMethod("parse", Class.forName("$RELOCATED.stream.JsonReader"))
    val element = parse.invoke(null, reader)!!
    return element.toString()          // gson's JsonElement.toString = Streams.write
}

private val VALID = listOf(
    """{"id":"a1","count":7,"nested":["x","y"],"flag":true,"maybe":null}""",
    """{ "id" : "b2" , "count" : -3 , "nested" : [] , "flag" : false }""",
    """{"id":"esc\u0041\"q\"","count":0,"nested":["\\","\n","\u00e9"],"flag":true,"maybe":"m"}""",
    """{"id":"","count":2147483647,"nested":["n"],"flag":false,"maybe":null}""",
    """{"id":"uni","count":1,"nested":["Привет","🎵"],"flag":true,"maybe":"ok"}""",
    """[1,2,3]""",
    """[]""",
    """{}""",
    """0""",
    """-0.5e10""",
    """1.0""",
    """true""",
    """null""",
    """"just a string"""",
    """{"a":{"b":{"c":[{"d":[1,[2,[3]]]}]}}}""",
    """{"n":1e-7,"m":-12.3456789,"big":123456789012345678901234567890}""",
    """{"tab":"a\tb","cr":"a\rb","bs":"a\\b","slash":"a\/b"}""",
    """{"emoji":"\ud83d\ude00","zero":"\u0000"}""",
    """{"dup":1,"dup":2}""",
    """{" ": "space key", "": "empty key"}""",
    """  {  "lead" : [ 1 , 2 ] , "trail" : { }  }  """,
)

private val INVALID = listOf(
    "{",
    "[1,",
    "{\"a\":}",
    "\"unterminated",
    "{'single':1}",
    "01",
    "+1",
    "nul",
)

fun main() {
    var checks = 0
    var differences = 0

    fun fail(label: String, expected: Any?, actual: Any?) {
        differences++
        println("  DIFF  $label\n        real gson: $expected\n        compat   : $actual")
    }

    // gson 2.8.5 (the version this app compiles against) returns JsonNull for an empty
    // document and rejects trailing content; gson 2.13's `Streams.parse` — the only
    // oracle available here — differs on both. These two cases are pinned explicitly
    // instead of being compared against the oracle.
    checks++
    if (!JsonParser().parse("").isJsonNull) fail("empty document", "JsonNull", "not JsonNull")
    checks++
    if (runCatching { JsonParser().parse("""{"a":1}x""") }.isSuccess) {
        fail("trailing content", "JsonSyntaxException", "accepted")
    }

    for ((index, doc) in VALID.withIndex()) {
        val expected = runCatching { realGsonText(doc) }
        val actual = runCatching { JsonParser().parse(doc).toString() }
        checks++
        if (expected.isFailure || actual.isFailure) {
            fail("valid #$index ${doc.take(50)}", expected.exceptionOrNull() ?: expected.getOrNull(), actual.exceptionOrNull() ?: actual.getOrNull())
        } else if (expected.getOrNull() != actual.getOrNull()) {
            fail("valid #$index ${doc.take(50)}", expected.getOrNull(), actual.getOrNull())
        }

        // toJson(element) must produce the same bytes as element.toString()
        checks++
        if (actual.isSuccess) {
            val viaGson = runCatching { Gson().toJson(JsonParser().parse(doc)) }.getOrNull()
            if (viaGson != actual.getOrNull()) fail("toJson(element) #$index", actual.getOrNull(), viaGson)
        }
    }

    for ((index, doc) in INVALID.withIndex()) {
        val real = runCatching { realGsonText(doc) }
        val compat = runCatching { JsonParser().parse(doc) }
        checks++
        if (real.isSuccess != compat.isSuccess) {
            fail("invalid #$index ${doc.take(30)} (agree on rejection)", real.isFailure, compat.isFailure)
        }
    }

    // Round trip through the tree: parse -> write -> parse must be stable.
    for (doc in VALID) {
        checks++
        val once = runCatching { JsonParser().parse(doc).toString() }.getOrElse { continue }
        val twice = runCatching { JsonParser().parse(once).toString() }.getOrElse { "threw" }
        if (once != twice) fail("round trip ${doc.take(40)}", once, twice)
    }

    // ── data-class binding (the part with no oracle: gson's reflective adapter was
    //    shrunk away, so these are checked for self-consistency instead) ──────────
    val json = """{"id":"-2001_10","title":"Believer","duration":204,"nested":[{"id":"n1","title":"t"}],"flag":true}"""
    checks++
    val parsed = Gson().fromJson(json, BindingProbe::class.java)
    if (parsed?.id != "-2001_10" || parsed.title != "Believer" || parsed.duration != 204L ||
        parsed.nested?.single()?.id != "n1" || parsed.flag != true || parsed.absent != null ||
        parsed.defaultMustNotApply != 0
    ) {
        fail("binding probe", "id=-2001_10 title=Believer duration=204 nested=[n1] flag=true absent=null default=0 (no initialiser ran)", parsed)
    }

    checks++
    val rewritten = Gson().toJson(parsed)
    if (rewritten != """{"id":"-2001_10","title":"Believer","duration":204,"flag":true,"nested":[{"id":"n1","title":"t"}]}""") {
        fail("serialise probe", """{"id":"-2001_10","title":"Believer","duration":204,"flag":true,"nested":[{"id":"n1","title":"t"}]}""", rewritten)
    }

    checks++
    if (JsonParser().parse(json).asJsonObject.size() != 5) fail("JsonObject.size", 5, JsonParser().parse(json).asJsonObject.size())

    checks++
    val element: JsonElement = JsonParser().parse("""{"a":1}""")
    if (!element.asJsonObject.has("a") || element.asJsonObject.peek("b") != null) fail("has/peek", "a present, b absent", element)

    checks++
    if (JsonObject().addProperty("k", 1).toString() != """{"k":1}""") fail("addProperty", """{"k":1}""", "mismatch")

    println("gson compat self-test: checks=$checks differences=$differences")
    if (differences != 0) kotlin.system.exitProcess(1)
    println("RESULT: MATCHES REAL GSON TOKENIZER")
}

/**
 * Probe for the reflective binder. `defaultMustNotApply` is the important one: real
 * gson allocates with Unsafe and never runs constructors, so a Kotlin default value
 * (99) must NOT appear — the field stays at the JVM default, and the value below is
 * the initialiser's, proving which of the two happened.
 */
private class BindingProbe(
    val id: String? = null,
    val title: String? = null,
    val duration: Long? = null,
    val flag: Boolean = false,
    val nested: List<BindingProbeNested>? = null,
    val absent: String? = null,
) {
    @Transient
    @JvmField
    var defaultMustNotApply: Int = 99
}

private class BindingProbeNested(val id: String? = null, val title: String? = null)
