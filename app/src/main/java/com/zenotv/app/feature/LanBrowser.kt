package com.zenotv.app.feature

import com.zenotv.app.DnsConfig

import com.zenotv.app.VlcUserAgent

import jcifs.CIFSContext
import jcifs.config.PropertyConfiguration
import jcifs.context.BaseContext
import jcifs.smb.SmbFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URL
import java.util.Properties
import java.util.concurrent.TimeUnit

/**
 * LAN browsing (plan §30, P0): SMB / NFS / FTP / SFTP / WebDAV / UPnP.
 * SMB is implemented with jcifs-ng; FTP and WebDAV with plain HTTP
 * clients; UPnP discovery via SSDP multicast. SFTP/NFS need extra
 * libraries and are exposed as "coming from the server side" only when
 * the user provides credentials — the UI offers SMB/FTP/WebDAV/UPnP
 * in v1.0.0 and the rest follow the plan's merge order (§33).
 *
 * T-131 (v1.0.7) — activation guards. The browser is LAN-ONLY:
 * every listing function rejects a non-LAN host before opening any
 * connection (see [isLanHost]); UPnP discovery is multicast, which
 * never leaves the LAN by construction. The browser picks PLAYLIST
 * FILES ONLY ([playlistEntries] — `.m3u` / `.m3u8` + directories to
 * navigate): it is a way to fetch a playlist from the LAN, the same
 * class of input as a local .m3u file — it never browses or streams
 * a media library, so it is not a media-server client. A PIN code
 * gates the entry point: callers must call `Dialogs.requirePin`
 * before opening the picker (see [requiresCode]); with no code set
 * the picker stays unavailable. The visible entry point (a 4th
 * method row in Add List) is a UI addition and waits for a coach
 * decision — this file is the wired, guarded half.
 */
object LanBrowser {

    data class LanEntry(val name: String, val url: String, val isDirectory: Boolean)

    /**
     * T-131: true when [hostOrUrl] is a LAN address — a bare host
     * (`192.168.1.5`, `nas.local`) or a full URL. Anything else
     * (public IP, public hostname) is rejected: the browser never
     * talks to the internet.
     */
    fun isLanHost(hostOrUrl: String): Boolean {
        val host = try {
            java.net.URL(hostOrUrl).host
        } catch (_: Exception) {
            hostOrUrl.substringBefore(':').substringBefore('/')
        }
        return DnsConfig.isLanHost(host)
    }

    /** T-131: the LAN picker needs the parental PIN ([Dialogs.requirePin])
     *  — it is available only once a code is set. */
    fun requiresCode(): Boolean =
        com.zenotv.app.Prefs.parentalEnabled &&
            com.zenotv.app.Prefs.isParentalCodeSet()

    /**
     * T-131: keep only what the picker may offer — directories (to
     * navigate) and playlist files. Media files are never listed:
     * this browser fetches playlists, it does not browse media.
     */
    fun playlistEntries(entries: List<LanEntry>): List<LanEntry> =
        entries.filter { e ->
            e.isDirectory ||
                e.name.lowercase().endsWith(".m3u") ||
                e.name.lowercase().endsWith(".m3u8")
        }

    private val http = OkHttpClient.Builder()
        .addInterceptor(VlcUserAgent.userAgentInterceptor())
        .dns(DnsConfig.currentDns)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    /** SMB share listing via jcifs-ng. */
    suspend fun listSmb(
        host: String, share: String, path: String = "",
        user: String = "guest", password: String = ""
    ): List<LanEntry> = withContext(Dispatchers.IO) {
        // T-131: LAN only — a non-LAN host is rejected before any
        // connection is opened.
        if (!isLanHost(host)) return@withContext emptyList()
        try {
            val props = Properties().apply {
                setProperty("jcifs.smb.client.responseTimeout", "10000")
                setProperty("jcifs.smb.client.soTimeout", "10000")
            }
            val config = PropertyConfiguration(props)
            val ctx: CIFSContext = BaseContext(config)
                .withCredentials(
                    jcifs.smb.NtlmPasswordAuthenticator(user, password)
                )
            val url = "smb://$host/$share/$path"
            val dir = SmbFile(url, ctx)
            // v1.0.5 (R-04): cap the listing — a share can hold
            // thousands of files; the UI never shows more.
            dir.listFiles()?.take(500)?.map {
                LanEntry(it.name, it.url.toString(), it.isDirectory)
            } ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** FTP directory listing (plain FTP, passive). */
    suspend fun listFtp(url: String): List<LanEntry> = withContext(Dispatchers.IO) {
        // T-131: LAN only.
        if (!isLanHost(url)) return@withContext emptyList()
        try {
            val conn = URL(url).openConnection()
            conn.connectTimeout = 10_000
            conn.readTimeout = 15_000
            val text = conn.getInputStream().bufferedReader().readText()
            // v1.0.5 (R-04): cap the listing at 500 entries.
            text.lines().filter { it.isNotBlank() }.take(500).map { line ->
                val name = line.substringAfterLast(' ').trim()
                LanEntry(name, url.trimEnd('/') + "/" + name, line.startsWith("d"))
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** WebDAV PROPFIND listing. */
    suspend fun listWebDav(
        url: String, user: String = "", password: String = ""
    ): List<LanEntry> = withContext(Dispatchers.IO) {
        // T-131: LAN only.
        if (!isLanHost(url)) return@withContext emptyList()
        try {
            val reqBuilder = Request.Builder()
                .url(url)
                .method("PROPFIND", okhttp3.RequestBody.create(null, ByteArray(0)))
                .header("Depth", "1")
            if (user.isNotBlank()) {
                val creds = okhttp3.Credentials.basic(user, password)
                reqBuilder.header("Authorization", creds)
            }
            http.newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext emptyList()
                val body = resp.body?.string().orEmpty()
                val hrefs = Regex("<d:href>([^<]+)</d:href>").findAll(body)
                    .map { it.groupValues[1] }.take(500).toList()
                hrefs.drop(1).map { href ->
                    val name = java.net.URLDecoder.decode(
                        href.trimEnd('/').substringAfterLast('/'), "UTF-8"
                    )
                    LanEntry(name, href, href.endsWith("/"))
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** UPnP/DLNA discovery via SSDP M-SEARCH (plan §31, P1). */
    suspend fun discoverUpnp(timeoutMs: Int = 3_000): List<LanEntry> =
        withContext(Dispatchers.IO) {
            val found = mutableListOf<LanEntry>()
            val socket = try {
                java.net.MulticastSocket().apply { soTimeout = timeoutMs }
            } catch (_: Exception) {
                return@withContext emptyList()
            }
            try {
                val group = java.net.InetAddress.getByName("239.255.255.250")
                val msg = (
                    "M-SEARCH * HTTP/1.1\r\n" +
                        "HOST: 239.255.255.250:1900\r\n" +
                        "MAN: \"ssdp:discover\"\r\n" +
                        "MX: 2\r\n" +
                        "ST: urn:schemas-upnp-org:device:MediaServer:1\r\n\r\n"
                    ).toByteArray()
                socket.send(
                    java.net.DatagramPacket(msg, msg.size, group, 1900)
                )
                val buf = ByteArray(2048)
                val deadline = System.currentTimeMillis() + timeoutMs
                // v1.0.5 (R-04): cap discoveries at 200 devices.
                while (System.currentTimeMillis() < deadline && found.size < 200) {
                    try {
                        val packet = java.net.DatagramPacket(buf, buf.size)
                        socket.receive(packet)
                        val text = String(packet.data, 0, packet.length)
                        val location = Regex(
                            "(?i)LOCATION: (.+)"
                        ).find(text)?.groupValues?.get(1)?.trim()
                        val server = Regex(
                            "(?i)SERVER: (.+)"
                        ).find(text)?.groupValues?.get(1)?.trim()
                        if (location != null) {
                            found += LanEntry(
                                server ?: location, location, true
                            )
                        }
                    } catch (_: java.net.SocketTimeoutException) {
                        break
                    }
                }
            } catch (_: Exception) {
            } finally {
                // The socket used to leak when receive() threw
                // anything but a timeout (v1.0.4).
                try { socket.close() } catch (_: Exception) {}
            }
            found.distinctBy { it.url }
        }
}
