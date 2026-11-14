package com.katplus.app.data.log
class AppLogger {
    fun i(tag: String, message: String) {}
    fun w(tag: String, message: String, e: Throwable? = null) {}
    fun e(tag: String, message: String, e: Throwable? = null) {}
}
