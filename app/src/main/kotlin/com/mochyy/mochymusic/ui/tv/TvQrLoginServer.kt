// TvQrLoginServer.kt

package com.mochyy.mochymusic.ui.tv

import android.content.Context
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.datastore.preferences.core.edit
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.mochyy.mochymusic.backend.CatalogBackend
import com.mochyy.mochymusic.constants.AccountChannelHandleKey
import com.mochyy.mochymusic.constants.AccountEmailKey
import com.mochyy.mochymusic.constants.AccountNameKey
import com.mochyy.mochymusic.constants.AuthUserKey
import com.mochyy.mochymusic.constants.DataSyncIdKey
import com.mochyy.mochymusic.constants.InnerTubeCookieKey
import com.mochyy.mochymusic.constants.PageIdKey
import com.mochyy.mochymusic.constants.VisitorDataKey
import com.mochyy.mochymusic.importer.ImportOptions
import com.mochyy.mochymusic.importer.LinkImporter
import com.mochyy.mochymusic.importer.MusicImportService
import com.mochyy.mochymusic.importer.YouTubeSyncManager
import com.mochyy.mochymusic.link.LinkHttpServer
import com.mochyy.mochymusic.link.LinkRequest
import com.mochyy.mochymusic.link.LinkResponse
import com.mochyy.mochymusic.module.catalog.extractBrandPageId
import com.mochyy.mochymusic.module.catalog.hasYouTubeAuthCookie
import com.mochyy.mochymusic.module.catalog.normalizeDataSyncId
import com.mochyy.mochymusic.utils.LanHttpClient
import com.mochyy.mochymusic.utils.dataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.MessageDigest
import java.security.SecureRandom

internal data class TvQrSession(
    val url: String?,
    val statusMessage: String? = null,
    val isError: Boolean = false,
    val busy: Boolean = false,
    val starting: Boolean = true,
)

/**
 * Temporary token-guarded LAN HTTP bridge started while the TV QR sign-in screen is open.
 * Lets a phone browser on the same Wi-Fi/Ethernet either import a YouTube/music playlist link directly
 * or push a signed-in YouTube Music session cookie without typing on the TV remote.
 */
internal class TvQrLoginServer(
    private val context: Context,
    private val importService: MusicImportService,
    private val youTubeSync: YouTubeSyncManager,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val random = SecureRandom()
    private val serverLock = Any()
    private var server: LinkHttpServer? = null
    private var startGeneration = 0

    @Volatile
    private var token: String = ""

    private val _session = MutableStateFlow(TvQrSession(url = null, starting = true))
    val session: StateFlow<TvQrSession> = _session.asStateFlow()

    fun start() {
        val gen: Int
        synchronized(serverLock) {
            stopServerOnlyLocked()
            gen = ++startGeneration
        }
        _session.value = TvQrSession(url = null, starting = true)
        scope.launch {
            val ip = findLanIpv4(context)
            if (ip == null) {
                synchronized(serverLock) {
                    if (gen != startGeneration) return@launch
                    _session.value = TvQrSession(url = null, starting = false)
                }
                return@launch
            }
            val newTok = newToken()
            val http = LinkHttpServer("TvYouTubeQr", ::route)
            val port = runCatching { http.start(0) }.getOrElse { e ->
                Timber.w(e, "TvYouTubeQr failed to bind HTTP server")
                synchronized(serverLock) {
                    if (gen == startGeneration) {
                        _session.value = TvQrSession(url = null, statusMessage = e.message, isError = true, starting = false)
                    }
                }
                return@launch
            }
            synchronized(serverLock) {
                if (gen != startGeneration) {
                    http.stop()
                    return@launch
                }
                server = http
                token = newTok
                _session.value = TvQrSession(url = "http://$ip:$port/?token=$newTok", starting = false)
            }
        }
    }

    fun refresh() = start()

    fun stop() {
        synchronized(serverLock) {
            startGeneration++
            stopServerOnlyLocked()
        }
    }

    fun destroy() {
        stop()
        scope.cancel()
    }

    private fun stopServerOnlyLocked() {
        server?.stop()
        server = null
        token = ""
    }

    private fun newToken(): String {
        val alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        return buildString(8) {
            repeat(8) { append(alphabet[random.nextInt(alphabet.length)]) }
        }
    }

    private fun validToken(given: String?): Boolean {
        val expected = token
        if (expected.isBlank() || given.isNullOrBlank()) return false
        return MessageDigest.isEqual(given.trim().toByteArray(Charsets.UTF_8), expected.toByteArray(Charsets.UTF_8))
    }

    private fun route(request: LinkRequest): LinkResponse {
        if (!validToken(request.query["token"])) {
            return LinkResponse.status(403, "Invalid or expired QR session. Refresh the QR code on your TV.")
        }
        return when {
            request.method == "GET" && request.path == "/" ->
                LinkResponse.bytes(buildMobilePage(token).toByteArray(Charsets.UTF_8), "text/html; charset=utf-8")
            request.method == "GET" && request.path == "/api/status" ->
                handleStatus()
            request.method == "POST" && request.path == "/api/playlist" ->
                handlePlaylistImport(request)
            request.method == "POST" && request.path == "/api/login" ->
                handleCookieLogin(request)
            else -> LinkResponse.status(404)
        }
    }

    private fun handleStatus(): LinkResponse {
        val imp = importService.progress.value
        val yt = youTubeSync.state.value
        val sess = _session.value
        val running = imp.isRunning || yt.running || sess.busy
        val message = when {
            imp.isRunning -> {
                val total = imp.totalTracks.coerceAtLeast(1)
                val done = imp.processedTracks.coerceAtMost(total)
                val label = imp.currentLabel.ifBlank { "Importing playlist" }
                "$label ($done/$total)…"
            }
            yt.running -> yt.label.ifBlank { "Syncing YouTube Music library…" }
            !imp.error.isNullOrBlank() -> imp.error
            imp.isDone && imp.matchedTracks > 0 -> "Added ${imp.matchedTracks} tracks to TV library!"
            !yt.message.isNullOrBlank() -> yt.message
            else -> sess.statusMessage.orEmpty()
        }
        val payload = JSONObject()
            .put("running", running)
            .put("error", sess.isError || !imp.error.isNullOrBlank())
            .put("message", message)
        return LinkResponse.json(payload.toString())
    }

    private fun handlePlaylistImport(request: LinkRequest): LinkResponse {
        val json = runCatching { JSONObject(request.bodyText()) }.getOrNull()
            ?: return LinkResponse.json("""{"ok":false,"message":"Invalid request"}""", 400)
        val url = normalizePlaylistInput(json.optString("url"))
        if (url.isBlank()) {
            return LinkResponse.json("""{"ok":false,"message":"Paste a YouTube, YTM, Spotify, or playlist link/ID."}""", 400)
        }
        _session.value = _session.value.copy(busy = true, isError = false, statusMessage = "Reading playlist from link…")
        return runBlocking(Dispatchers.IO) {
            try {
                if (!CatalogBackend.isAvailable.value) {
                    withTimeoutOrNull(8_000L) { CatalogBackend.isAvailable.first { it } }
                }
                val parsed = LinkImporter.fetch(url)
                val started = importService.startImport(parsed, ImportOptions(mirrorToYouTube = false))
                val msg = if (started) {
                    "Importing ${parsed.totalSongs} tracks (${parsed.totalPlaylists} playlist) to TV library…"
                } else {
                    "Another import is already running on TV."
                }
                _session.value = _session.value.copy(busy = false, isError = !started, statusMessage = msg)
                LinkResponse.json(JSONObject().put("ok", started).put("message", msg).toString(), if (started) 200 else 409)
            } catch (e: Exception) {
                Timber.w(e, "TV QR playlist import failed")
                val err = e.message ?: "Could not read that playlist link."
                _session.value = _session.value.copy(busy = false, isError = true, statusMessage = err)
                LinkResponse.json(JSONObject().put("ok", false).put("message", err).toString(), 400)
            }
        }
    }

    private fun handleCookieLogin(request: LinkRequest): LinkResponse {
        val json = runCatching { JSONObject(request.bodyText()) }.getOrNull()
            ?: return LinkResponse.json("""{"ok":false,"message":"Invalid request"}""", 400)
        val cookie = parseCookieInput(json.optString("cookie"))
        val visitorData = json.optString("visitorData").trim().takeIf { it.isNotBlank() && it != "null" }
        val rawDataSyncId = json.optString("dataSyncId").trim().takeIf { it.isNotBlank() && it != "null" }
        val explicitPageId = json.optString("delegatedSessionId").trim().takeIf { it.isNotBlank() && it != "null" }
        val authUser = json.optString("sessionIndex").trim().takeIf { it.isNotBlank() && it.all(Char::isDigit) }

        if (!hasYouTubeAuthCookie(cookie)) {
            val msg = "Missing YouTube Music auth cookies (SAPISID/SID). Paste a Cookie header, cURL command, or JSON cookie export from music.youtube.com, or use 'Sign in on TV browser' directly on your TV."
            _session.value = _session.value.copy(busy = false, isError = true, statusMessage = msg)
            return LinkResponse.json(JSONObject().put("ok", false).put("message", msg).toString(), 400)
        }

        _session.value = _session.value.copy(busy = true, isError = false, statusMessage = "Verifying YouTube Music account…")
        return runBlocking(Dispatchers.IO) {
            try {
                if (!CatalogBackend.isAvailable.value) {
                    withTimeoutOrNull(8_000L) { CatalogBackend.isAvailable.first { it } }
                }
                val pageId = extractBrandPageId(explicitPageId, rawDataSyncId)
                val normalizedDataSyncId = pageId ?: normalizeDataSyncId(rawDataSyncId)
                CatalogBackend.cookie = cookie
                visitorData?.let { CatalogBackend.visitorData = it }
                CatalogBackend.dataSyncId = normalizedDataSyncId
                CatalogBackend.authUser = authUser
                CatalogBackend.pageId = pageId

                val info = CatalogBackend.accountInfo().getOrNull() ?: run {
                    delay(500)
                    CatalogBackend.accountInfo().getOrNull()
                }

                context.dataStore.edit { settings ->
                    settings[InnerTubeCookieKey] = cookie
                    visitorData?.let { settings[VisitorDataKey] = it }
                    if (rawDataSyncId != null) settings[DataSyncIdKey] = rawDataSyncId else settings.remove(DataSyncIdKey)
                    if (authUser != null) settings[AuthUserKey] = authUser else settings.remove(AuthUserKey)
                    if (pageId != null) settings[PageIdKey] = pageId else settings.remove(PageIdKey)
                    settings[AccountNameKey] = info?.name.orEmpty()
                    settings[AccountEmailKey] = info?.email.orEmpty()
                    settings[AccountChannelHandleKey] = info?.channelHandle.orEmpty()
                }
                scope.launch { youTubeSync.syncNow() }
                val who = info?.name?.takeIf { it.isNotBlank() } ?: "YouTube Music"
                val msg = "Signed in as $who! Syncing your playlists…"
                _session.value = _session.value.copy(busy = false, isError = false, statusMessage = msg)
                LinkResponse.json(JSONObject().put("ok", true).put("message", msg).toString())
            } catch (e: Exception) {
                Timber.e(e, "TV QR YouTube sign-in failed")
                val err = e.message ?: "Failed to save YouTube Music session."
                _session.value = _session.value.copy(busy = false, isError = true, statusMessage = err)
                LinkResponse.json(JSONObject().put("ok", false).put("message", err).toString(), 500)
            }
        }
    }

    private fun buildMobilePage(sessionToken: String): String = """
<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>Mochy TV · YouTube Music</title>
<style>
  body { font-family: system-ui, -apple-system, sans-serif; background:#0b0b0d; color:#f5f5f7; margin:0; padding:20px; }
  .wrap { max-width:480px; margin:0 auto; }
  h1 { font-size:22px; margin:0 0 6px; }
  p.sub { color:#9ca3af; font-size:14px; margin:0 0 18px; line-height:1.45; }
  .card { background:#17171b; border:1px solid #2a2a32; border-radius:16px; padding:16px; margin-bottom:16px; }
  .card h2 { font-size:16px; margin:0 0 6px; }
  .hint { color:#9ca3af; font-size:13px; margin:0 0 10px; line-height:1.4; }
  input, textarea { width:100%; box-sizing:border-box; background:#0f0f13; color:#fff; border:1px solid #32323d; border-radius:10px; padding:10px 12px; font-size:14px; margin-bottom:10px; }
  textarea { min-height:84px; resize:vertical; }
  button { width:100%; background:#fff; color:#000; border:0; border-radius:999px; padding:12px; font-weight:700; font-size:14px; cursor:pointer; }
  button:disabled { opacity:0.5; }
  .msg { margin-top:10px; font-size:13px; min-height:18px; }
  .ok { color:#4ade80; }
  .err { color:#f87171; }
</style>
</head>
<body>
<div class="wrap">
  <h1>Mochy TV</h1>
  <p class="sub">Send a YouTube playlist directly to your Jio STB, or link your YouTube Music account.</p>

  <div class="card">
    <h2>1. Send Any Playlist or Album to TV</h2>
    <p class="hint">Works instantly without login! Paste any YouTube, YouTube Music, Spotify, Apple Music, Deezer, or Tidal link (or playlist ID).</p>
    <input id="plUrl" type="text" placeholder="https://music.youtube.com/playlist?list=... or Spotify link">
    <button id="plBtn" onclick="sendPlaylist()">Send Playlist to TV</button>
    <div id="plMsg" class="msg"></div>
  </div>

  <div class="card">
    <h2>2. Link Full YouTube Music Account</h2>
    <p class="hint">Paste a <b>Cookie header</b>, <b>cURL command</b>, or <b>JSON cookies</b> from signed-in <b>music.youtube.com</b>. Tip: For 1-click Google login without copying cookies, press <b>Sign in on TV browser</b> on your TV screen.</p>
    <textarea id="ytCookie" placeholder="Paste Cookie header, cURL, or JSON cookies..."></textarea>
    <input id="ytVisitor" type="text" placeholder="Optional: VISITOR_DATA">
    <input id="ytSyncId" type="text" placeholder="Optional: DATASYNC_ID">
    <button id="lgBtn" onclick="sendLogin()">Sign In on TV</button>
    <div id="lgMsg" class="msg"></div>
  </div>
</div>
<script>
const TOKEN = "$sessionToken";
let pollTimer = null;
function startStatusPoll(msgId) {
  if (pollTimer) clearInterval(pollTimer);
  const msg = document.getElementById(msgId);
  let ticks = 0;
  pollTimer = setInterval(async () => {
    if (++ticks > 45) { clearInterval(pollTimer); return; }
    try {
      const r = await fetch("/api/status?token=" + encodeURIComponent(TOKEN));
      if (!r.ok) return;
      const s = await r.json();
      if (s.message) {
        msg.className = "msg " + (s.error ? "err" : "ok");
        msg.textContent = s.message;
      }
      if (!s.running) clearInterval(pollTimer);
    } catch (_) {}
  }, 1200);
}
async function post(path, payload, btnId, msgId) {
  const btn = document.getElementById(btnId);
  const msg = document.getElementById(msgId);
  btn.disabled = true;
  msg.className = "msg";
  msg.textContent = "Sending to TV...";
  try {
    const r = await fetch(path + "?token=" + encodeURIComponent(TOKEN), {
      method: "POST",
      headers: {"Content-Type": "application/json"},
      body: JSON.stringify(payload)
    });
    const d = await r.json().catch(() => ({ok:false, message:"Unexpected response"}));
    msg.className = "msg " + (d.ok ? "ok" : "err");
    msg.textContent = d.message || (d.ok ? "Done!" : "Failed");
    if (d.ok) startStatusPoll(msgId);
  } catch (e) {
    msg.className = "msg err";
    msg.textContent = "Connection error — make sure phone and STB are on the same Wi-Fi.";
  } finally {
    btn.disabled = false;
  }
}
function sendPlaylist() {
  post("/api/playlist", { url: document.getElementById("plUrl").value }, "plBtn", "plMsg");
}
function sendLogin() {
  post("/api/login", {
    cookie: document.getElementById("ytCookie").value,
    visitorData: document.getElementById("ytVisitor").value,
    dataSyncId: document.getElementById("ytSyncId").value
  }, "lgBtn", "lgMsg");
}
</script>
</body>
</html>
""".trimIndent()
}

internal fun renderQrBitmap(content: String, sizePx: Int = 512): ImageBitmap? = runCatching {
    val hints = mapOf(
        EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
        EncodeHintType.MARGIN to 1,
    )
    val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
    val width = matrix.width
    val height = matrix.height
    val pixels = IntArray(width * height)
    for (y in 0 until height) {
        val offset = y * width
        for (x in 0 until width) {
            pixels[offset + x] = if (matrix.get(x, y)) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
        }
    }
    Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
        setPixels(pixels, 0, width, 0, 0, width, height)
    }.asImageBitmap()
}.getOrNull()

private fun normalizePlaylistInput(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return ""
    if (trimmed.contains("http://", ignoreCase = true) || trimmed.contains("https://", ignoreCase = true) || trimmed.startsWith("spotify:", ignoreCase = true)) {
        return trimmed
    }
    if (Regex("""^(PL|OLAK5uy_|RDCLAK5uy_|UU)[A-Za-z0-9_-]{8,}$""").matches(trimmed)) {
        return "https://music.youtube.com/playlist?list=$trimmed"
    }
    return trimmed
}

private fun parseCookieInput(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return ""
    // JSON array from Cookie-Editor browser extensions
    if (trimmed.startsWith("[")) {
        runCatching {
            val arr = JSONArray(trimmed)
            val pairs = buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val name = obj.optString("name").trim()
                    val value = obj.optString("value").trim()
                    if (name.isNotBlank()) add("$name=$value")
                }
            }
            if (pairs.isNotEmpty()) return sanitizeHeaderCookie(pairs.joinToString("; "))
        }
    }
    // JSON object wrapper
    if (trimmed.startsWith("{")) {
        runCatching {
            val obj = JSONObject(trimmed)
            val inner = obj.optString("cookie").ifBlank { obj.optString("Cookie") }
            if (inner.isNotBlank()) return sanitizeHeaderCookie(inner)
            val pairs = buildList {
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = obj.optString(k)
                    if (k.isNotBlank() && v.isNotBlank()) add("$k=$v")
                }
            }
            if (pairs.isNotEmpty()) return sanitizeHeaderCookie(pairs.joinToString("; "))
        }
    }
    // Chrome/Firefox "Copy as cURL" snippet
    Regex("""(?:-H|--header|-b|--cookie)\s+(['"])(?:cookie\s*:\s*)?([^'"]+)\1""", RegexOption.IGNORE_CASE)
        .findAll(trimmed)
        .forEach { match ->
            val candidate = match.groupValues[2]
            if (candidate.contains("SAPISID", ignoreCase = true) || candidate.contains("SID=", ignoreCase = true)) {
                return sanitizeHeaderCookie(candidate)
            }
        }
    // Netscape cookies.txt tab-separated lines
    val nonComments = trimmed.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
    if (nonComments.isNotEmpty() && nonComments.all { it.split('\t').size >= 7 }) {
        val pairs = nonComments.mapNotNull { line ->
            val cols = line.split('\t')
            val name = cols.getOrNull(5)?.trim().orEmpty()
            val value = cols.getOrNull(6)?.trim().orEmpty()
            if (name.isNotBlank()) "$name=$value" else null
        }
        if (pairs.isNotEmpty()) return sanitizeHeaderCookie(pairs.joinToString("; "))
    }
    // Raw Cookie header or multiline pairs
    val stripped = trimmed.replace(Regex("""^cookie\s*:\s*""", RegexOption.IGNORE_CASE), "")
    return sanitizeHeaderCookie(stripped)
}

private fun sanitizeHeaderCookie(cookie: String): String = cookie
    .replace("\r", "")
    .replace("\n", "; ")
    .replace(Regex("""[;\s]+;\s*"""), "; ")
    .filter { it >= ' ' && it != '\u007F' }
    .trim()
    .trimEnd(';')

private fun findLanIpv4(context: Context): String? {
    val active = runCatching {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val network = cm?.activeNetwork
        val caps = cm?.getNetworkCapabilities(network)
        val isLanTransport = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true ||
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true
        if (network != null && (isLanTransport || caps == null)) {
            cm?.getLinkProperties(network)?.linkAddresses
                ?.mapNotNull { it.address as? Inet4Address }
                ?.firstOrNull { LanHttpClient.isPrivateLanAddress(it) }
                ?.hostAddress
        } else null
    }.getOrNull()
    if (!active.isNullOrBlank()) return active

    val candidates = runCatching {
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            .filter { it.isUp && !it.isLoopback && !it.isVirtual }
            .filterNot { iface ->
                val n = iface.name.lowercase()
                n.startsWith("tun") || n.startsWith("ppp") || n.startsWith("rmnet") || n.startsWith("ccmni")
            }
            .flatMap { iface ->
                val ifaceScore = when {
                    iface.name.startsWith("eth", true) || iface.name.startsWith("wlan", true) -> 0
                    else -> 2
                }
                iface.inetAddresses.toList()
                    .filterIsInstance<Inet4Address>()
                    .filter { LanHttpClient.isPrivateLanAddress(it) }
                    .map { addr ->
                        val b0 = addr.address[0].toInt() and 0xFF
                        val rangeScore = if (b0 == 192) 0 else 1
                        (ifaceScore + rangeScore) to addr.hostAddress
                    }
            }
    }.getOrDefault(emptyList())

    return candidates.minByOrNull { it.first }?.second
}
