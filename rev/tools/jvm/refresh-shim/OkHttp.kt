package okhttp3

import java.io.Closeable

class MediaType { companion object { fun String.toMediaType() = MediaType() } }
open class RequestBody { companion object { fun ByteArray.toRequestBody(type: MediaType) = RequestBody() } }
class FormBody : RequestBody() {
    class Builder { fun add(key: String, value: String) = this; fun build() = FormBody() }
}
class Request(val url: String) {
    class Builder {
        private var url = ""
        fun url(value: String) = apply { url = value }
        fun post(body: RequestBody) = this
        fun header(name: String, value: String) = this
        fun build() = Request(url)
    }
}
class ResponseBody(private val content: ByteArray) {
    fun string() = content.toString(Charsets.UTF_8)
    fun bytes() = content
}
class Response(val code: Int, val body: ResponseBody?) : Closeable {
    val isSuccessful get() = code in 200..299
    override fun close() {}
}
class OkHttpClient(val handler: (Request) -> Response) {
    fun newCall(request: Request) = Call(request, handler)
}
class Call(private val request: Request, private val handler: (Request) -> Response) {
    fun execute() = handler(request)
}
