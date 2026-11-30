package com.zenotv.app

import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.dnsoverhttps.DnsOverHttps
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

/**
 * Configurable DNS (plan rule 12-ج, user decision 2026-11-29).
 *
 * Two providers: Google (8.8.8.8 / 8.8.4.4, DEFAULT — coach's order
 * 2026-11-30) and Cloudflare (1.1.1.1 / 1.0.0.1). The user switches
 * between them in Settings ("DNS"); the choice persists and applies
 * to the next request without a restart.
 *
 * STRICT RULE (user's own words): the app NEVER uses the network's
 * default DNS (the DNS of the user's internet connection) for its
 * own requests. It ALWAYS uses the selected DNS. Resolution is
 * done over HTTPS (DNS-over-HTTPS, DoH) to the selected provider:
 *  - the DoH server's own hostname is resolved from HARDCODED IPs
 *    (bootstrap DNS below) — never from the system resolver;
 *  - if the selected provider cannot resolve, the OTHER approved
 *    provider is tried (Google if Cloudflare fails, and vice versa)
 *    — never the network DNS;
 *  - if BOTH providers fail, lookup() throws UnknownHostException
 *    with an honest message (the caller shows an honest error).
 *
 * Scope: the app's own HTTP client (m3u/m3u8 lists,
 * subtitles, TMDb, updater, error reports, LAN/WebDAV, self-test)
 * and ExoPlayer's HTTP data source (via OkHttpDataSource + this
 * Dns). HONEST LIMIT: the VLC engine resolves hostnames through
 * the system DNS (libVLC has no app-level DNS override) — the
 * selected DNS does not change the VLC engine's resolution.
 * ExoPlayer stays the default engine, so the selected DNS covers
 * the normal playback path and VLC is fallback-only.
 */
object DnsConfig {

    enum class Provider(
        val key: String,
        val label: String,
        val dohHost: String,
        val dohUrl: String,
        val ips: List<String>
    ) {
        CLOUDFLARE(
            "cloudflare", "Cloudflare",
            "cloudflare-dns.com", "https://cloudflare-dns.com/dns-query",
            listOf("1.1.1.1", "1.0.0.1")
        ),
        GOOGLE(
            "google", "Google",
            "dns.google", "https://dns.google/dns-query",
            listOf("8.8.8.8", "8.8.4.4")
        );

        companion object {
            fun fromKey(key: String): Provider =
                values().firstOrNull { it.key == key } ?: GOOGLE
        }
    }

    /** The provider currently selected in Settings (default Google). */
    fun selectedProvider(): Provider = Provider.fromKey(Prefs.dnsProvider)

    /** The provider that answered the last successful lookup (self-test). */
    @Volatile
    var lastAnsweringProvider: Provider? = null
        private set

    /**
     * Bootstrap DNS: resolves ONLY the DoH server's hostname, to its
     * hardcoded IPs. Any other hostname throws — the system/network
     * resolver is never consulted, not even to bootstrap DoH.
     */
    private class BootstrapDns(private val provider: Provider) : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            if (!hostname.equals(provider.dohHost, ignoreCase = true)) {
                // Privacy (v1.0.4): the hostname is NEVER embedded
                // in an exception message — another caller (e.g. an
                // engine) could log or send it verbatim.
                throw UnknownHostException(
                    "DNS : résolution système interdite"
                )
            }
            return provider.ips.map { ip ->
                val bytes = ip.split('.').map { it.toInt().toByte() }.toByteArray()
                InetAddress.getByAddress(hostname, bytes)
            }
        }
    }

    /** One DoH client per provider, built once and reused. */
    private val dohByProvider: Map<Provider, DnsOverHttps> by lazy {
        Provider.values().associateWith { provider ->
            val bootstrapClient = OkHttpClient.Builder()
                .dns(BootstrapDns(provider))
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .build()
            DnsOverHttps.Builder()
                .client(bootstrapClient)
                .url(provider.dohUrl.toHttpUrl())
                .build()
        }
    }

    /** T-125: DoH answer cache — DnsOverHttps exposes no per-record
     *  TTL, so answers are cached with a fixed 5 min TTL (one DoH
     *  round-trip per hostname per 5 min, not per request). The
     *  value also remembers which provider answered (self-test).
     *  Cap 256 entries, access-ordered. Failures are never cached. */
    private val dohCache =
        object : LinkedHashMap<String, Triple<List<InetAddress>, Provider, Long>>(
            256, 0.75f, true
        ) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<String, Triple<List<InetAddress>, Provider, Long>>
            ): Boolean = size > 256
        }
    private const val DOH_CACHE_TTL_MS = 5L * 60 * 1000

    /** T-125: LAN hostnames bypass DoH — the providers cannot
     *  resolve them at all. `.local` / `.lan` / `.home` /
     *  `.internal`, single-label names (mDNS / NetBIOS) and private
     *  IP literals are answered by the system resolver instead; the
     *  query never leaves the LAN. Pure, unit-tested. */
    fun isLanHost(hostname: String): Boolean {
        val h = hostname.lowercase().trimEnd('.')
        if (h.isEmpty()) return false
        if (h.matches(Regex("^\\d+\\.\\d+\\.\\d+\\.\\d+$"))) {
            val parts = h.split('.').mapNotNull { it.toIntOrNull() }
            if (parts.size == 4) {
                if (parts[0] == 10) return true
                if (parts[0] == 172 && parts[1] in 16..31) return true
                if (parts[0] == 192 && parts[1] == 168) return true
                if (parts[0] == 127) return true
            }
            return false
        }
        if (!h.contains('.')) return true
        return h.endsWith(".local") || h.endsWith(".lan") ||
            h.endsWith(".home") || h.endsWith(".internal")
    }

    /**
     * The DNS every HTTP client in the app uses. Reads the selected
     * provider from Prefs on EVERY lookup, so a switch in Settings
     * applies to the next request without a restart (plan 12-ج
     * acceptance). Tries the selected provider first, then the other
     * approved provider. NEVER the system/network DNS — except for
     * LAN hostnames (T-125), which DoH cannot resolve at all.
     */
    val currentDns: Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            // T-125: LAN bypass (see isLanHost).
            if (isLanHost(hostname)) {
                return InetAddress.getAllByName(hostname).toList()
            }
            // T-125: TTL cache hit (also restores the answering
            // provider for the self-test).
            synchronized(dohCache) {
                val hit = dohCache[hostname]
                if (hit != null) {
                    if (System.currentTimeMillis() < hit.third) {
                        lastAnsweringProvider = hit.second
                        return hit.first
                    }
                    dohCache.remove(hostname)
                }
            }
            val selected = selectedProvider()
            val ordered = listOf(selected) + Provider.values().filter { it != selected }
            for (provider in ordered) {
                try {
                    val addresses = dohByProvider.getValue(provider).lookup(hostname)
                    if (addresses.isNotEmpty()) {
                        lastAnsweringProvider = provider
                        synchronized(dohCache) {
                            dohCache[hostname] = Triple(
                                addresses, provider,
                                System.currentTimeMillis() + DOH_CACHE_TTL_MS
                            )
                        }
                        return addresses
                    }
                } catch (e: Exception) {
                    // Try the other provider; the final error stays
                    // generic (no hostname, no cause — privacy).
                }
            }
            throw UnknownHostException(
                "DNS : les deux fournisseurs (Google et Cloudflare) " +
                    "n'ont pas répondu — vérifiez la connexion."
            )
        }
    }
}
