package com.google.gson

import com.google.gson.annotations.SerializedName
import java.lang.reflect.Field
import java.lang.reflect.Modifier
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Type
import java.lang.reflect.WildcardType

/**
 * A small, self-contained implementation of the `com.google.gson` API surface that
 * this repository uses.
 *
 * WHY THIS EXISTS
 * ---------------
 * `rev/tools/jvm/run-jvm-tests.sh` compiles real project sources, which import
 * `com.google.gson.*`. The real gson jar cannot be downloaded here (Maven Central
 * and every GitHub release asset host are unreachable) and cannot be built from
 * source either — that needs a Java compiler, and only a JRE is obtainable in this
 * sandbox (see rev/report/1_V15.md for the full list of what was tried).
 *
 * The copy of gson embedded in the Kotlin compiler distribution is not usable as a
 * substitute: JetBrains ships it shaded *and shrunken* — `Gson` has no public
 * constructor and no `toJson`, `JsonObject` has no public constructor and no
 * `addProperty`/`getAsString`.
 *
 * So parsing, the element tree, JSON writing and reflective data-class binding are
 * implemented here. This is a **harness shim, not the library**: it must never be
 * added to the app's source set. Behaviour was cross-checked against gson's own
 * tokenizer wherever the shipped copy still had it (see `GsonCompatSelfTest.kt`),
 * and the project's own tests are the second check — they were written against the
 * real gson 2.8.5.
 *
 * Deliberate simplifications, all in areas the repository does not use:
 * lenient parsing, `TypeAdapter`s, `@Since`/`@Until`, `@Expose`, custom naming
 * policies, `serializeNulls`, HTML-safe escaping, `LazilyParsedNumber` identity.
 */

// ─────────────────────────────────────────────────────────────── exceptions

open class JsonParseException(msg: String?, cause: Throwable? = null) : RuntimeException(msg, cause)
class JsonSyntaxException(msg: String?, cause: Throwable? = null) : JsonParseException(msg, cause)
class JsonIOException(msg: String?, cause: Throwable? = null) : JsonParseException(msg, cause)

// ─────────────────────────────────────────────────────────────── element tree

abstract class JsonElement {

    /**
     * Kotlin sees `getX()`/`isX()` as properties, which is how the project uses the
     * real gson API (`el.isJsonObject`, `el.asString`, `el.asLong`), so these are
     * declared as properties rather than functions.
     */
    open val isJsonArray: Boolean get() = false
    open val isJsonObject: Boolean get() = false
    open val isJsonPrimitive: Boolean get() = false
    open val isJsonNull: Boolean get() = false

    open val asJsonArray: JsonArray get() = throw IllegalStateException("Not a JSON Array: ${javaClass.simpleName}")
    open val asJsonObject: JsonObject get() = throw IllegalStateException("Not a JSON Object: ${javaClass.simpleName}")
    open val asJsonPrimitive: JsonPrimitive get() = throw IllegalStateException("Not a JSON Primitive: ${javaClass.simpleName}")

    open val asBoolean: Boolean get() = throw UnsupportedOperationException(javaClass.simpleName)
    open val asNumber: Number get() = throw UnsupportedOperationException(javaClass.simpleName)
    open val asString: String get() = throw UnsupportedOperationException(javaClass.simpleName)
    open val asDouble: Double get() = throw UnsupportedOperationException(javaClass.simpleName)
    open val asInt: Int get() = throw UnsupportedOperationException(javaClass.simpleName)
    open val asLong: Long get() = throw UnsupportedOperationException(javaClass.simpleName)

    /** Compact JSON, same shape gson's `toString()` produces. */
    override fun toString(): String = JsonText.write(this)
}

class JsonObject : JsonElement(), Iterable<Map.Entry<String, JsonElement>> {

    private val members = LinkedHashMap<String, JsonElement>()

    override val isJsonObject: Boolean get() = true

    fun add(property: String, value: JsonElement?): JsonObject {
        members[property] = value ?: JsonNull.INSTANCE
        return this
    }

    fun remove(property: String): JsonElement? = members.remove(property)

    fun addProperty(property: String, value: String?): JsonObject = add(property, value?.let(::JsonPrimitive) ?: JsonNull.INSTANCE)
    fun addProperty(property: String, value: Number?): JsonObject = add(property, value?.let(::JsonPrimitive) ?: JsonNull.INSTANCE)
    fun addProperty(property: String, value: Boolean?): JsonObject = add(property, value?.let(::JsonPrimitive) ?: JsonNull.INSTANCE)

    /**
     * Absent members yield [JsonNull] rather than `null`.
     *
     * The real gson is Java, so `JsonObject.get` is a *platform* type there: callers
     * legitimately write `obj.get("t").asString` without a null check (the tests do),
     * and also `obj.get("x") ?: fallback` (the app code does). A Kotlin-declared
     * method has to pick one; returning `JsonNull` keeps the first form compiling and
     * keeps the second form correct, because every consumer in this repository tests
     * `isJsonNull` before using a member.
     */
    operator fun get(memberName: String): JsonElement = members[memberName] ?: JsonNull.INSTANCE

    /** Raw lookup that can still tell "absent" apart from "explicit null". */
    internal fun peek(memberName: String): JsonElement? = members[memberName]

    fun getAsJsonObject(memberName: String): JsonObject =
        peek(memberName)?.asJsonObject ?: throw IllegalStateException("No member '$memberName'")

    fun getAsJsonArray(memberName: String): JsonArray =
        peek(memberName)?.asJsonArray ?: throw IllegalStateException("No member '$memberName'")

    fun getAsJsonPrimitive(memberName: String): JsonPrimitive =
        peek(memberName)?.asJsonPrimitive ?: throw IllegalStateException("No member '$memberName'")

    fun has(memberName: String): Boolean = members.containsKey(memberName)
    fun keySet(): Set<String> = members.keys
    fun entrySet(): Set<Map.Entry<String, JsonElement>> = members.entries
    fun size(): Int = members.size
    fun isEmpty(): Boolean = members.isEmpty()

    override val asJsonObject: JsonObject get() = this
    override fun iterator(): Iterator<Map.Entry<String, JsonElement>> = members.entries.iterator()

    override fun equals(other: Any?): Boolean = this === other || (other is JsonObject && other.members == members)
    override fun hashCode(): Int = members.hashCode()
}

class JsonArray : JsonElement(), Iterable<JsonElement> {

    private val elements = ArrayList<JsonElement>()

    override val isJsonArray: Boolean get() = true

    fun add(element: JsonElement?): JsonArray {
        elements.add(element ?: JsonNull.INSTANCE)
        return this
    }

    fun add(value: String?): JsonArray = add(value?.let(::JsonPrimitive))
    fun add(value: Number?): JsonArray = add(value?.let(::JsonPrimitive))
    fun add(value: Boolean?): JsonArray = add(value?.let(::JsonPrimitive))

    operator fun get(i: Int): JsonElement = elements[i]
    operator fun set(i: Int, element: JsonElement): JsonElement = elements.set(i, element)
    fun size(): Int = elements.size
    fun isEmpty(): Boolean = elements.isEmpty()
    fun remove(index: Int): JsonElement = elements.removeAt(index)

    override val asJsonArray: JsonArray get() = this
    override fun iterator(): Iterator<JsonElement> = elements.iterator()

    override fun equals(other: Any?): Boolean = this === other || (other is JsonArray && other.elements == elements)
    override fun hashCode(): Int = elements.hashCode()
}

class JsonPrimitive : JsonElement {

    private val value: Any
    /** Raw text of a parsed number, kept so `10` stays `10` and `1.0` stays `1.0`. */
    private val numberText: String?

    constructor(value: Boolean) { this.value = value; numberText = null }
    constructor(value: Number) { this.value = value; numberText = null }
    constructor(value: String) { this.value = value; numberText = null }
    internal constructor(raw: String, isNumber: Boolean) {
        value = if (isNumber) LazilyParsedNumber(raw) else raw
        numberText = if (isNumber) raw else null
    }

    override val isJsonPrimitive: Boolean get() = true

    val isBoolean: Boolean get() = value is Boolean
    val isNumber: Boolean get() = value is Number
    val isString: Boolean get() = value is String

    override val asJsonPrimitive: JsonPrimitive get() = this
    override val asNumber: Number get() = if (value is Number) value else throw NumberFormatException(text())
    override val asString: String get() = text()
    override val asBoolean: Boolean get() = if (value is Boolean) value else java.lang.Boolean.parseBoolean(text())
    override val asDouble: Double get() = if (value is Number) value.toDouble() else text().toDouble()
    override val asLong: Long get() = if (value is Number && value !is Double) value.toLong() else text().toLong()
    override val asInt: Int get() = asLong.toInt()

    private fun text(): String = numberText ?: value.toString()

    internal fun rawText(): String = text()

    override fun equals(other: Any?): Boolean = this === other || (other is JsonPrimitive && other.value == value && other.numberText == numberText)
    override fun hashCode(): Int = value.hashCode()
}

class JsonNull : JsonElement() {

    override val isJsonNull: Boolean get() = true

    companion object {
        @JvmField
        val INSTANCE: JsonNull = JsonNull()
    }

    override fun equals(other: Any?): Boolean = this === other || other is JsonNull
    override fun hashCode(): Int = javaClass.hashCode()
}

/** Marker for numbers kept as their original text (gson's `LazilyParsedNumber`). */
internal class LazilyParsedNumber(private val text: String) : Number() {
    override fun toByte(): Byte = text.toByte()
    override fun toShort(): Short = text.toShort()
    override fun toInt(): Int = text.toInt()
    override fun toLong(): Long = text.toLong()
    override fun toFloat(): Float = text.toFloat()
    override fun toDouble(): Double = text.toDouble()
    override fun toString(): String = text
}

// ─────────────────────────────────────────────────────────────── text codec

internal object JsonText {

    fun parse(text: String): JsonElement {
        val reader = ChatParser(text)
        reader.skipWhitespace()
        val value = reader.readValue()
        reader.skipWhitespace()
        if (!reader.exhausted()) throw JsonSyntaxException("Unexpected trailing characters at ${reader.position}")
        return value
    }

    fun write(element: JsonElement): String {
        val out = StringBuilder()
        write(element, out)
        return out.toString()
    }

    private fun write(element: JsonElement, out: StringBuilder) {
        when {
            element.isJsonNull -> out.append("null")
            element.isJsonObject -> {
                out.append('{')
                var first = true
                for ((name, value) in element.asJsonObject) {
                    if (!first) out.append(',')
                    first = false
                    writeString(name, out); out.append(':'); write(value, out)
                }
                out.append('}')
            }
            element.isJsonArray -> {
                out.append('[')
                var first = true
                for (value in element.asJsonArray) {
                    if (!first) out.append(',')
                    first = false
                    write(value, out)
                }
                out.append(']')
            }
            else -> {
                val primitive = element.asJsonPrimitive
                when {
                    primitive.isBoolean -> out.append(primitive.asBoolean)
                    primitive.isNumber -> out.append(primitive.rawText())
                    else -> writeString(primitive.asString, out)
                }
            }
        }
    }

    private fun writeString(value: String, out: StringBuilder) {
        out.append('"')
        for (ch in value) {
            when (ch) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                '\b' -> out.append("\\b")
                '\u000C' -> out.append("\\f")
                else -> if (ch < ' ') {
                    out.append("\\u").append(String.format("%04x", ch.code))
                } else {
                    out.append(ch)
                }
            }
        }
        out.append('"')
    }

    /** Recursive-descent reader for one JSON value; RFC 8259, no lenient extras. */
    private class ChatParser(private val text: String) {

        var position = 0
            private set

        fun exhausted(): Boolean = position >= text.length

        fun skipWhitespace() {
            while (position < text.length) {
                when (text[position]) {
                    ' ', '\t', '\n', '\r' -> position++
                    else -> return
                }
            }
        }

        fun readValue(): JsonElement {
            if (exhausted()) throw JsonSyntaxException("End of input where a value was expected")
            return when (val ch = text[position]) {
                '{' -> readObject()
                '[' -> readArray()
                '"' -> JsonPrimitive(readString())
                't' -> readLiteral("true", JsonPrimitive(true))
                'f' -> readLiteral("false", JsonPrimitive(false))
                'n' -> readLiteral("null", JsonNull.INSTANCE)
                else -> if (ch == '-' || ch in '0'..'9') readNumber()
                else throw JsonSyntaxException("Unexpected character '$ch' at $position")
            }
        }

        private fun readObject(): JsonObject {
            val result = JsonObject()
            position++                     // '{'
            skipWhitespace()
            if (peek() == '}') { position++; return result }
            while (true) {
                skipWhitespace()
                if (peek() != '"') throw JsonSyntaxException("Expected a name at $position")
                val name = readString()
                skipWhitespace()
                if (peek() != ':') throw JsonSyntaxException("Expected ':' at $position")
                position++
                skipWhitespace()
                result.add(name, readValue())
                skipWhitespace()
                when (peek()) {
                    ',' -> { position++; continue }
                    '}' -> { position++; return result }
                    else -> throw JsonSyntaxException("Expected ',' or '}' at $position")
                }
            }
        }

        private fun readArray(): JsonArray {
            val result = JsonArray()
            position++                     // '['
            skipWhitespace()
            if (peek() == ']') { position++; return result }
            while (true) {
                skipWhitespace()
                result.add(readValue())
                skipWhitespace()
                when (peek()) {
                    ',' -> { position++; continue }
                    ']' -> { position++; return result }
                    else -> throw JsonSyntaxException("Expected ',' or ']' at $position")
                }
            }
        }

        private fun readLiteral(literal: String, value: JsonElement): JsonElement {
            if (!text.startsWith(literal, position)) throw JsonSyntaxException("Expected '$literal' at $position")
            position += literal.length
            return value
        }

        private fun readString(): String {
            position++                     // opening quote
            val out = StringBuilder()
            while (true) {
                if (exhausted()) throw JsonSyntaxException("Unterminated string")
                val ch = text[position++]
                when (ch) {
                    '"' -> return out.toString()
                    '\\' -> {
                        if (exhausted()) throw JsonSyntaxException("Unterminated escape")
                        when (val esc = text[position++]) {
                            '"' -> out.append('"')
                            '\\' -> out.append('\\')
                            '/' -> out.append('/')
                            'b' -> out.append('\b')
                            'f' -> out.append('\u000C')
                            'n' -> out.append('\n')
                            'r' -> out.append('\r')
                            't' -> out.append('\t')
                            'u' -> {
                                if (position + 4 > text.length) throw JsonSyntaxException("Truncated \\u escape")
                                val hex = text.substring(position, position + 4)
                                position += 4
                                val code = hex.toIntOrNull(16)
                                    ?: throw JsonSyntaxException("Bad \\u escape '$hex'")
                                out.append(code.toChar())
                            }
                            else -> throw JsonSyntaxException("Bad escape '\\$esc' at ${position - 1}")
                        }
                    }
                    else -> out.append(ch)
                }
            }
        }

        private fun readNumber(): JsonPrimitive {
            val start = position
            if (peek() == '-') position++
            if (peek() == '0') position++
            else {
                if (peek() !in '1'..'9') throw JsonSyntaxException("Malformed number at $position")
                while (peek() in '0'..'9') position++
            }
            if (peek() == '.') {
                position++
                if (peek() !in '0'..'9') throw JsonSyntaxException("Malformed fraction at $position")
                while (peek() in '0'..'9') position++
            }
            if (peek() == 'e' || peek() == 'E') {
                position++
                if (peek() == '+' || peek() == '-') position++
                if (peek() !in '0'..'9') throw JsonSyntaxException("Malformed exponent at $position")
                while (peek() in '0'..'9') position++
            }
            return JsonPrimitive(text.substring(start, position), isNumber = true)
        }

        private fun peek(): Char = if (position < text.length) text[position] else '\u0000'
    }
}

// ─────────────────────────────────────────────────────────────── binding

/**
 * Reflection binding, mirroring what gson does: instances are allocated with
 * `Unsafe.allocateInstance` (so constructor bodies and Kotlin default values do
 * NOT run, exactly like gson's `UnsafeAllocator`), then fields are set directly.
 */
internal object Binder {

    private val unsafe: Any? = runCatching {
        val cls = Class.forName("sun.misc.Unsafe")
        val field = cls.getDeclaredField("theUnsafe")
        field.isAccessible = true
        field.get(null)
    }.getOrNull()

    private val allocateInstance = runCatching {
        Class.forName("sun.misc.Unsafe").getMethod("allocateInstance", Class::class.java)
    }.getOrNull()

    private val reflectFields = HashMap<Class<*>, List<Field>>()

    // ------------------------------------------------------------ deserialize

    fun deserialize(element: JsonElement, type: Type): Any? = when (type) {
        is Class<*> -> deserializeClass(element, type)
        is ParameterizedType -> deserializeParameterized(element, type)
        is WildcardType -> deserialize(element, type.upperBounds.first())
        else -> throw JsonSyntaxException("Unsupported type $type")
    }

    private fun deserializeClass(element: JsonElement, cls: Class<*>): Any? = when {
        JsonElement::class.java.isAssignableFrom(cls) -> {
            if (cls.isInstance(element)) element
            else throw JsonSyntaxException("Expected ${cls.simpleName} but was ${element.javaClass.simpleName}: $element")
        }
        element.isJsonNull -> null
        cls == String::class.java || cls == CharSequence::class.java -> element.asString
        cls == Int::class.javaPrimitiveType || cls == Integer::class.java -> element.asInt
        cls == Long::class.javaPrimitiveType || cls == java.lang.Long::class.java -> element.asLong
        cls == Double::class.javaPrimitiveType || cls == java.lang.Double::class.java -> element.asDouble
        cls == Float::class.javaPrimitiveType || cls == java.lang.Float::class.java -> element.asDouble.toFloat()
        cls == Boolean::class.javaPrimitiveType || cls == java.lang.Boolean::class.java -> element.asBoolean
        cls == Number::class.java -> element.asNumber
        cls == Any::class.java || cls == Object::class.java -> plainValue(element)
        cls.isEnum -> {
            val name = element.asString
            cls.enumConstants?.firstOrNull { (it as Enum<*>).name == name }
                ?: throw JsonSyntaxException("Unknown enum value '$name' for ${cls.simpleName}")
        }
        element.isJsonObject -> instantiate(element.asJsonObject, cls)
        else -> throw JsonSyntaxException("Cannot bind ${element.javaClass.simpleName} to ${cls.simpleName}")
    }

    private fun deserializeParameterized(element: JsonElement, type: ParameterizedType): Any? {
        val raw = type.rawType as? Class<*> ?: throw JsonSyntaxException("Unsupported raw type ${type.rawType}")
        val arguments = type.actualTypeArguments
        return when {
            Collection::class.java.isAssignableFrom(raw) -> {
                val items = ArrayList<Any?>()
                if (!element.isJsonNull) {
                    for (child in element.asJsonArray) items.add(deserialize(child, arguments.first()))
                }
                if (raw.isAssignableFrom(ArrayList::class.java)) items else newMutable(raw) as MutableCollection<Any?>
            }
            Map::class.java.isAssignableFrom(raw) -> {
                val result = LinkedHashMap<String, Any?>()
                if (!element.isJsonNull) {
                    for ((name, child) in element.asJsonObject) result[name] = deserialize(child, arguments[1])
                }
                result
            }
            else -> deserializeClass(element, raw)
        }
    }

    private fun instantiate(obj: JsonObject, cls: Class<*>): Any {
        val instance = newInstance(cls)
        for (field in fieldsOf(cls)) {
            val name = jsonName(field) ?: continue
            val child = obj.peek(name) ?: continue       // absent -> leave the default (null / 0)
            if (child.isJsonNull && field.type.isPrimitive) continue
            val value = deserialize(child, field.genericType)
            field.set(instance, value)
        }
        return instance
    }

    private fun newInstance(cls: Class<*>): Any {
        val allocator = unsafe
        val method = allocateInstance
        if (allocator != null && method != null) {
            return method.invoke(allocator, cls) ?: throw JsonIOException("allocateInstance returned null for ${cls.name}")
        }
        return cls.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
    }

    private fun newMutable(cls: Class<*>): Any = runCatching {
        cls.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
    }.getOrElse { throw JsonSyntaxException("Cannot instantiate collection ${cls.name}") }

    private fun plainValue(element: JsonElement): Any? = when {
        element.isJsonNull -> null
        element.isJsonPrimitive -> {
            val p = element.asJsonPrimitive
            when {
                p.isBoolean -> p.asBoolean
                p.isNumber -> p.asNumber
                else -> p.asString
            }
        }
        element.isJsonArray -> element.asJsonArray.map(::plainValue)
        else -> element.asJsonObject.entrySet().associate { (k, v) -> k to plainValue(v) }
    }

    // ------------------------------------------------------------ serialize

    fun serialize(value: Any?): JsonElement = when (value) {
        null -> JsonNull.INSTANCE
        is JsonElement -> value
        is String -> JsonPrimitive(value)
        is Boolean -> JsonPrimitive(value)
        is Number -> JsonPrimitive(value)
        is Char -> JsonPrimitive(value.toString())
        is Enum<*> -> JsonPrimitive(value.name)
        is Map<*, *> -> JsonObject().also { obj ->
            for ((k, v) in value) obj.add(k.toString(), serialize(v))
        }
        is Iterable<*> -> JsonArray().also { arr -> for (item in value) arr.add(serialize(item)) }
        is Array<*> -> JsonArray().also { arr -> for (item in value) arr.add(serialize(item)) }
        else -> serializeObject(value)
    }

    private fun serializeObject(value: Any): JsonObject {
        val obj = JsonObject()
        for (field in fieldsOf(value.javaClass)) {
            val name = jsonName(field) ?: continue
            val child = field.get(value) ?: continue    // gson omits nulls by default
            obj.add(name, serialize(child))
        }
        return obj
    }

    // ------------------------------------------------------------ field lookup

    private fun fieldsOf(cls: Class<*>): List<Field> = synchronized(reflectFields) {
        reflectFields.getOrPut(cls) {
            val out = ArrayList<Field>()
            var current: Class<*>? = cls
            while (current != null && current != Any::class.java && !current.name.startsWith("java.")) {
                for (field in current.declaredFields) {
                    if (Modifier.isStatic(field.modifiers) || Modifier.isTransient(field.modifiers) || field.isSynthetic) continue
                    field.isAccessible = true
                    out.add(field)
                }
                current = current.superclass
            }
            out
        }
    }

    private fun jsonName(field: Field): String? {
        val declared = field.getAnnotation(SerializedName::class.java) ?: return field.name
        return declared.value
    }
}

// ─────────────────────────────────────────────────────────────── public API

class Gson {

    fun <T> fromJson(json: String, classOfT: Class<T>): T? = fromJson(json, classOfT as Type) as T?

    fun <T> fromJson(json: String, typeOfT: Type): T? {
        val element = JsonText.parse(json)
        @Suppress("UNCHECKED_CAST")
        return Binder.deserialize(element, typeOfT) as T?
    }

    fun toJson(src: Any?): String = JsonText.write(Binder.serialize(src))

    fun toJson(src: Any?, typeOfT: Type): String = toJson(src)

    fun newBuilder(): GsonBuilder = GsonBuilder()
}

/** Only the `create()` shape the project could use; kept for API parity. */
class GsonBuilder {
    fun create(): Gson = Gson()
}

/**
 * `com.google.gson.JsonParser`. gson 2.13 removed it; `SyncProtocol` still uses the
 * instance form (`JsonParser().parse(line)`), so both shapes are provided here.
 */
class JsonParser {

    fun parse(json: String): JsonElement = if (json.isBlank()) JsonNull.INSTANCE else JsonText.parse(json)

    fun parse(reader: java.io.Reader): JsonElement = parse(reader.readText())

    companion object {
        @JvmStatic
        fun parseString(json: String): JsonElement = JsonParser().parse(json)
    }
}
