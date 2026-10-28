// Reflection runner for the repository's JUnit-4-style tests, used because the
// sandbox cannot resolve the real JUnit jar (no Maven Central). It mirrors the
// part of the JUnit 4 contract these tests rely on: every public method annotated
// with @org.junit.Test is invoked on a fresh instance of the class.
//
// Usage:  java -cp out:kotlin-stdlib.jar TestRunner <fully.qualified.ClassName> ...
// Exit code: 0 = all passed, 1 = at least one failure or error.

import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Modifier

private class Case(val cls: Class<*>, val name: String, val body: () -> Unit)

fun main(args: Array<String>) {
    if (args.isEmpty()) {
        println("usage: TestRunner <fully.qualified.ClassName>...")
        kotlin.system.exitProcess(2)
    }

    var passed = 0
    val failures = mutableListOf<String>()

    for (fqcn in args) {
        val cls = try {
            Class.forName(fqcn)
        } catch (e: Throwable) {
            failures += "$fqcn — cannot load: ${e::class.java.simpleName}: ${e.message}"
            continue
        }
        val methods = cls.declaredMethods
            .filter { m ->
                m.isAnnotationPresent(org.junit.Test::class.java) && !Modifier.isStatic(m.modifiers)
            }
            .sortedBy { it.name }

        if (methods.isEmpty()) {
            failures += "${cls.name} — no @Test methods found"
            continue
        }

        for (m in methods) {
            val label = "${cls.simpleName}.${m.name}"
            try {
                val instance = cls.getDeclaredConstructor().newInstance()
                m.isAccessible = true
                m.invoke(instance)
                passed++
                println("  PASS  $label")
            } catch (e: InvocationTargetException) {
                val cause = e.targetException
                failures += "$label — ${cause::class.java.simpleName}: ${cause.message}"
                println("  FAIL  $label — ${cause::class.java.simpleName}: ${cause.message}")
            } catch (e: Throwable) {
                failures += "$label — ${e::class.java.simpleName}: ${e.message}"
                println("  FAIL  $label — ${e::class.java.simpleName}: ${e.message}")
            }
        }
    }

    println()
    println("passed=$passed failed=${failures.size}")
    if (failures.isNotEmpty()) {
        println("FAILURES:")
        failures.forEach { println("  - $it") }
        kotlin.system.exitProcess(1)
    }
    println("RESULT: OK")
}
