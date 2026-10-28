package org.junit

/**
 * Minimal stand-in for `org.junit.Test`.
 *
 * The sandbox has no access to Maven Central, so the real JUnit jar cannot be
 * resolved. This shim exists ONLY so that the repository's own test sources can
 * be compiled and executed unmodified; it implements nothing that JUnit does not
 * (an annotation with no members, and the assertion methods the tests call).
 * `TestRunner.kt` finds the annotated methods by reflection — same contract the
 * JUnit 4 runner uses.
 */
@Retention(AnnotationRetention.RUNTIME)
@Target(AnnotationTarget.FUNCTION)
annotation class Test
