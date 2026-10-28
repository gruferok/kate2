package org.junit

import kotlin.math.abs

/**
 * Minimal stand-in for `org.junit.Assert` (see `Test.kt` for why it exists).
 *
 * Only the members the repository's tests actually import are implemented:
 * `assertEquals` (Object / String / Int / Long / Double / Boolean overloads,
 * including the `delta` form), `assertTrue`, `assertFalse`, `assertNull`,
 * `assertNotNull`, `fail`. Behaviour matches JUnit 4: the message comes FIRST
 * when two args are passed, the failure is an [AssertionError], and doubles are
 * compared exactly unless a delta is supplied.
 *
 * Not implemented on purpose: `assertArrayEquals`, `assertSame`, `assertThat`,
 * `@Before`/`@After`/`@Ignore`/`@RunWith`. A test that needs them must not be run
 * through this shim — the runner reports that instead of silently passing.
 */
object Assert {

    /** Thrown for assertion failures; same type JUnit uses, so `catch (AssertionError)` works. */
    private fun boom(msg: String?): Nothing = throw AssertionError(msg ?: "assertion failed")

    @JvmStatic
    fun fail(message: String): Nothing = boom(message)

    // ---------------------------------------------------------------- assertEquals

    @JvmStatic
    fun assertEquals(expected: Any?, actual: Any?) = assertEquals(null, expected, actual)

    @JvmStatic
    fun assertEquals(message: String?, expected: Any?, actual: Any?) {
        if (expected == actual) return
        boom(format(message, expected, actual))
    }

    @JvmStatic
    fun assertEquals(expected: Long, actual: Long) = assertEquals(null as String?, expected, actual)

    @JvmStatic
    fun assertEquals(message: String?, expected: Long, actual: Long) {
        if (expected == actual) return
        boom(format(message, expected, actual))
    }

    @JvmStatic
    fun assertEquals(expected: Int, actual: Int) = assertEquals(null as String?, expected, actual)

    @JvmStatic
    fun assertEquals(message: String?, expected: Int, actual: Int) {
        if (expected == actual) return
        boom(format(message, expected, actual))
    }

    @JvmStatic
    fun assertEquals(expected: Double, actual: Double, delta: Double) =
        assertEquals(null, expected, actual, delta)

    @JvmStatic
    fun assertEquals(message: String?, expected: Double, actual: Double, delta: Double) {
        if (expected.isNaN() && actual.isNaN()) return
        if (abs(expected - actual) <= delta) return
        boom(format(message, expected, actual))
    }

    @JvmStatic
    fun assertEquals(expected: Boolean, actual: Boolean) = assertEquals(null as String?, expected, actual)

    @JvmStatic
    fun assertEquals(message: String?, expected: Boolean, actual: Boolean) {
        if (expected == actual) return
        boom(format(message, expected, actual))
    }

    // ---------------------------------------------------------------- predicates

    @JvmStatic
    fun assertTrue(condition: Boolean) = assertTrue(null as String?, condition)

    @JvmStatic
    fun assertTrue(message: String?, condition: Boolean) {
        if (!condition) fail(message ?: "expected: <true> but was: <false>")
    }

    @JvmStatic
    fun assertFalse(condition: Boolean) = assertFalse(null as String?, condition)

    @JvmStatic
    fun assertFalse(message: String?, condition: Boolean) {
        if (condition) fail(message ?: "expected: <false> but was: <true>")
    }

    @JvmStatic
    fun assertNull(actual: Any?) = assertNull(null as String?, actual)

    @JvmStatic
    fun assertNull(message: String?, actual: Any?) {
        if (actual != null) fail(message ?: "expected: <null> but was: <$actual>")
    }

    @JvmStatic
    fun assertNotNull(actual: Any?) = assertNotNull(null as String?, actual)

    @JvmStatic
    fun assertNotNull(message: String?, actual: Any?) {
        if (actual == null) fail(message ?: "expected: not <null>")
    }

    // ---------------------------------------------------------------- internals

    private fun format(message: String?, expected: Any?, actual: Any?): String {
        val head = if (message.isNullOrBlank()) "" else "$message "
        return "${head}expected: <$expected> but was: <$actual>"
    }
}
