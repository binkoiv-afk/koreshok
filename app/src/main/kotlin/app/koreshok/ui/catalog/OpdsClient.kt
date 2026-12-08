package app.koreshok.ui.catalog

import app.koreshok.core.format.readAtMost
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.util.concurrent.TimeUnit
import java.net.URL
import java.net.URLDecoder

/**
 * Minimal HTTP for catalogs. When the phone's DNS cannot find a library's address (providers and
 * networks often hide book sites), the address is asked from Cloudflare over HTTPS instead.
 */
object OpdsClient {
    private const val USER_AGENT = "Koreshok/1.0 (Android; OPDS)"

    /** Hosts of one library: when the first does not answer, the same path is tried on the next. */
    private val mirrors = listOf(listOf("flibusta.is", "flibusta.site"))

    private val client: OkHttpClient = OkHttpClient.Builder()
        .dns(FallbackDns)
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private fun open(url: String, book: Boolean = false): Response {
        val host = runCatching { URL(url).host }.getOrNull()
        val alternates = mirrors.firstOrNull { host in it }?.filter { it != host }.orEmpty()
        var failure: IOException? = null
        for (candidate in listOf(url) + alternates.map { url.replaceFirst("//$host", "//$it") }) {
            try {
                val response = client.newCall(Request.Builder().url(candidate).header("User-Agent", USER_AGENT).build()).execute()
                if (!response.isSuccessful) {
                    response.close()
                    throw IOException("Сервер ответил ${response.code}")
                }
                // A book link that answers with a web page is a block or error page, not the book.
                if (book && response.header("Content-Type").orEmpty().startsWith("text/html")) {
                    response.close()
                    throw IOException("Сайт отдал страницу вместо книги")
                }
                return response
            } catch (e: IOException) {
                // The main address's error is the one worth showing; a mirror's is secondary.
                if (failure == null) failure = e
            } catch (e: IllegalArgumentException) {
                if (failure == null) failure = IOException("Неверный адрес: $candidate")
            }
        }
        throw failure ?: IOException("Нет связи")
    }

    suspend fun fetch(url: String): Pair<ByteArray, String> = withContext(Dispatchers.IO) {
        open(url).use { response ->
            val bytes = response.body!!.byteStream().use { it.readAtMost(16 * 1024 * 1024) } ?: throw IOException("Ответ слишком большой")
            bytes to response.request.url.toString()
        }
    }

    /** Saves a book into [dir], named after the server's file name or [fallbackName]. */
    suspend fun download(url: String, dir: File, fallbackName: String, onProgress: (Float) -> Unit): File =
        withContext(Dispatchers.IO) {
            open(url, book = true).use { response ->
                val name = fileName(response.header("Content-Disposition")) ?: fallbackName
                val target = uniqueFile(dir, sanitize(name))
                val body = response.body!!
                val total = body.contentLength().takeIf { it > 0 }
                val partial = File(dir, target.name + ".part")
                body.byteStream().use { input ->
                    partial.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var done = 0L
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            output.write(buffer, 0, read)
                            done += read
                            if (total != null) onProgress(done.toFloat() / total)
                        }
                    }
                }
                if (!partial.renameTo(target)) throw IOException("Не удалось сохранить файл")
                target
            }
        }

    private fun fileName(disposition: String?): String? {
        if (disposition == null) return null
        Regex("filename\\*=(?:UTF-8'')?([^;]+)", RegexOption.IGNORE_CASE).find(disposition)?.let {
            return URLDecoder.decode(it.groupValues[1].trim('"', ' '), "UTF-8")
        }
        return Regex("filename=\"?([^\";]+)\"?", RegexOption.IGNORE_CASE).find(disposition)?.groupValues?.get(1)?.trim()
    }

    private fun sanitize(name: String): String =
        name.replace(Regex("[\\\\/:*?\"<>|\\n\\r]"), "_").take(150).ifBlank { "book" }

    private fun uniqueFile(dir: File, name: String): File {
        var candidate = File(dir, name)
        var n = 2
        val stem = name.substringBefore('.')
        val ext = name.substringAfter('.', "")
        while (candidate.exists()) {
            candidate = File(dir, if (ext.isEmpty()) "$stem ($n)" else "$stem ($n).$ext")
            n++
        }
        return candidate
    }
}
