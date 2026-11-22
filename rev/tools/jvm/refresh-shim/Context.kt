package android.content

open class Context {
    companion object { const val MODE_PRIVATE = 0 }
    private val preferences = mutableMapOf<String, SharedPreferences>()
    open fun getSharedPreferences(name: String, mode: Int): SharedPreferences = preferences.getOrPut(name) { SharedPreferences() }
}
class SharedPreferences {
    private val values = mutableMapOf<String, Any>()
    fun getString(key: String, default: String?): String? = values[key] as? String ?: default
    fun getLong(key: String, default: Long): Long = values[key] as? Long ?: default
    fun edit() = Editor()
    inner class Editor {
        fun remove(key: String) = apply { values.remove(key) }
        fun putString(key: String, value: String?) = apply { if (value == null) values.remove(key) else values[key] = value }
        fun putLong(key: String, value: Long) = apply { values[key] = value }
        fun apply() {}
    }
}
