package app.koreshok.ui.catalog

import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * The phone's own DNS first; when it cannot find a host, Cloudflare's DNS over HTTPS. Cloudflare
 * is reached by its IP address, so it works even when the network's DNS hides the site.
 */
object FallbackDns : Dns {
    private val resolvers = listOf("https://1.1.1.1/dns-query", "https://1.0.0.1/dns-query")
    private val cache = ConcurrentHashMap<String, List<InetAddress>>()
    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .build()

    override fun lookup(hostname: String): List<InetAddress> {
        val system = try {
            Dns.SYSTEM.lookup(hostname)
        } catch (e: UnknownHostException) {
            null
        }
        // Blocking DNS often answers with 0.0.0.0 or 127.0.0.1 instead of failing.
        if (system != null && system.none { it.isAnyLocalAddress || it.isLoopbackAddress }) return system
        cache[hostname]?.let { return it }
        for (resolver in resolvers) {
            val found = runCatching { ask(resolver, hostname) }.getOrNull()
            if (!found.isNullOrEmpty()) {
                cache[hostname] = found
                return found
            }
        }
        throw UnknownHostException("$hostname: адрес не нашёлся ни в DNS телефона, ни в Cloudflare")
    }

    private fun ask(resolver: String, hostname: String): List<InetAddress> {
        val request = Request.Builder()
            .url("$resolver?name=$hostname&type=A")
            .header("Accept", "application/dns-json")
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return emptyList()
            val answers = JSONObject(response.body!!.string()).optJSONArray("Answer") ?: return emptyList()
            return (0 until answers.length()).map { answers.getJSONObject(it) }
                .filter { it.optInt("type") == 1 }
                .mapNotNull { runCatching { InetAddress.getByName(it.getString("data")) }.getOrNull() }
                .map { InetAddress.getByAddress(hostname, it.address) }
        }
    }
}
