// TvQrLoginServer.kt

package com.mochyy.mochymusic.ui.tv

import android.content.Context
import android.graphics.Bitmap
import android.net.ConnectivityManager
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
import com.mochyy.mochymusic.utils.dataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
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
)

/**
 * Temporary token-guarded LAN HTTP bridge started while the TV QR sign-in screen is open.
 * Lets a phone browser on the same Wi-Fi/Ethernet either import a YouTube playlist URL directly
 * or push a signed-in YouTube Music session cookie without typing on the TV remote.
 */
internal class TvQrLoginServer(
    private val context: Context,
    private val importService: MusicImportService,
    private val youTubeSync: YouTubeSyncManager,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val random = SecureRandom()
    private var server: LinkHttpServer? = null

    @Volatile
    private var token: String = ""

    private val _session = MutableStateFlow(TvQrSession(url = null))
    val session: StateFlow<TvQrSession> = _session.asStateFlow()

    @Synchronized
    fun start() {
        stopServerOnly()
        val ip = findLanIpv4(context)
        if (ip == null) {
            _session.value = TvQrSession(url = null)
            return
        }
        token = newToken()
        val http = LinkHttpServer("TvYouTubeQr", ::route)
        val port = http.start(0)
        server = http
        _session.value = TvQrSession(url = "http://$ip:$port/?token=$token")
    }

    @Synchronized
    fun refresh() = start()

    @Synchronized
    fun stop() {
        stopServerOnly()
    }

    @Synchronized
    fun destroy() {
        stopServerOnly()
        scope.cancel()
    }

    private fun stopServerOnly() {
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
            request.method == "POST" && request.path == "/api/playlist" ->
                handlePlaylistImport(request)
            request.method == "POST" && request.path == "/api/login" ->
                handleCookieLogin(request)
            else -> LinkResponse.status(404)
        }
    }

    private fun handlePlaylistImport(request: LinkRequest): LinkResponse {
        val json = runCatching { JSONObject(request.bodyText()) }.getOrNull()
            ?: return LinkResponse.json("""{"ok":false,"message":"Invalid request"}""", 400)
        val url = json.optString("url").trim()
        if (url.isBlank()) {
            return LinkResponse.json("""{"ok":false,"message":"Paste a YouTube or YouTube Music playlist link."}""", 400)
        }
        _session.value = _session.value.copy(busy = true, isError = false, statusMessage = "Reading playlist from link…")
        return runBlocking(Dispatchers.IO) {
            try {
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
        val cookie = json.optString("cookie").trim()
        val visitorData = json.optString("visitorData").trim().takeIf { it.isNotBlank() && it != "null" }
        val rawDataSyncId = json.optString("dataSyncId").trim().takeIf { it.isNotBlank() && it != "null" }
        val explicitPageId = json.optString("delegatedSessionId").trim().takeIf { it.isNotBlank() && it != "null" }
        val authUser = json.optString("sessionIndex").trim().takeIf { it.isNotBlank() && it.all(Char::isDigit) }

        if (!hasYouTubeAuthCookie(cookie)) {
            val msg = "Missing YouTube Music auth cookies (make sure you copied cookies from music.youtube.com while signed in)."
            return LinkResponse.json(JSONObject().put("ok", false).put("message", msg).toString(), 400)
        }

        _session.value = _session.value.copy(busy = true, isError = false, statusMessage = "Verifying YouTube Music account…")
        return runBlocking(Dispatchers.IO) {
            try {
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
    <h2>1. Import YouTube / YTM Playlist Link</h2>
    <p class="hint">Paste any public or unlisted playlist link from YouTube or YouTube Music.</p>
    <input id="plUrl" type="url" placeholder="https://music.youtube.com/playlist?list=...">
    <button id="plBtn" onclick="sendPlaylist()">Send Playlist to TV</button>
    <div id="plMsg" class="msg"></div>
  </div>

  <div class="card">
    <h2>2. Sign In to YouTube Music Account</h2>
    <p class="hint">Open <b>music.youtube.com</b> signed in, copy your Cookie header (contains SAPISID), and paste below to sync all personal playlists &amp; likes.</p>
    <textarea id="ytCookie" placeholder="Paste music.youtube.com Cookie header..."></textarea>
    <input id="ytVisitor" type="text" placeholder="Optional: VISITOR_DATA">
    <input id="ytSyncId" type="text" placeholder="Optional: DATASYNC_ID">
    <button id="lgBtn" onclick="sendLogin()">Sign In on TV</button>
    <div id="lgMsg" class="msg"></div>
  </div>
</div>
<script>
const TOKEN = "$sessionToken";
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

private fun findLanIpv4(context: Context): String? {
    val fromConnectivity = runCatching {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val props = cm?.getLinkProperties(cm.activeNetwork)
        props?.linkAddresses?.map { it.address }
            ?.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
            ?.hostAddress
    }.getOrNull()
    if (!fromConnectivity.isNullOrBlank()) return fromConnectivity

    return runCatching {
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
            ?.hostAddress
    }.getOrNull()
}
