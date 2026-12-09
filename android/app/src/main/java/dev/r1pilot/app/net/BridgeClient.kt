package dev.r1pilot.app.net

import android.os.Build
import android.util.Base64
import dev.r1pilot.app.data.SettingsStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Battery-aware HTTP + WebSocket client for R1 Pilot Bridge.
 *
 * Key battery design for Rabbit R1 (1,000 mAh + 4G LTE):
 * - No polling timers while idle.
 * - Cleanly closes the WebSocket when the screen sleeps in ULTRA power mode so the LTE modem
 *   returns to RRC_IDLE (~8 mA instead of ~180 mA RRC_CONNECTED tail drain).
 * - Automatically fails over between Primary (4G LTE / Tailscale / Tunnel) and Fallback LAN URL.
 */
class BridgeClient(private val store: SettingsStore) {

    @Volatile
    private var activeBaseUrl: String? = null

    @Volatile
    private var webSocket: WebSocket? = null

    private var client: OkHttpClient = buildHttpClient(store.powerProfile.pingSeconds)

    fun rebuildForPowerProfile() {
        client = buildHttpClient(store.powerProfile.pingSeconds)
    }

    private fun buildHttpClient(pingSec: Long): OkHttpClient {
        return OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .pingInterval(pingSec, TimeUnit.SECONDS)
            .build()
    }

    private fun candidateUrls(): List<String> {
        val urls = mutableListOf<String>()
        activeBaseUrl?.takeIf { it.isNotBlank() }?.let { urls.add(it) }
        store.primaryUrl.takeIf { it.isNotBlank() && !urls.contains(it) }?.let { urls.add(it) }
        store.fallbackUrl.takeIf { it.isNotBlank() && !urls.contains(it) }?.let { urls.add(it) }
        return urls
    }

    private fun authRequestBuilder(url: String): Request.Builder {
        return Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${store.authToken}")
    }

    private class ServerHttpException(val code: Int, message: String) : IOException(message)

    private fun executeWithFailover(path: String, builderTransform: (Request.Builder) -> Request.Builder): String {
        val candidates = candidateUrls()
        if (candidates.isEmpty()) throw IOException("Bridge not paired")
        var lastError: Exception? = null
        for (base in candidates) {
            val req = builderTransform(authRequestBuilder("$base$path")).build()
            try {
                client.newCall(req).execute().use { resp ->
                    val bodyStr = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        val isTunnelDown = resp.code in setOf(502, 521, 522, 523, 524, 530) ||
                            (resp.code == 503 && !bodyStr.trimStart().startsWith("{"))
                        if (isTunnelDown) {
                            throw IOException("Tunnel unreachable (HTTP ${resp.code})")
                        }
                        val detail = runCatching { JSONObject(bodyStr).optString("detail", "") }
                            .getOrDefault("")
                            .ifBlank { bodyStr.take(120) }
                        throw ServerHttpException(resp.code, "HTTP ${resp.code}: $detail")
                    }
                    activeBaseUrl = base
                    return bodyStr
                }
            } catch (e: ServerHttpException) {
                // Real application error from our bridge: surface it directly without trying dead URLs
                throw e
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw lastError ?: IOException("Failed to contact bridge")
    }

    suspend fun fetchAgents(): List<AgentSummary> = withContext(Dispatchers.IO) {
        val raw = executeWithFailover("/api/agents") { it.get() }
        ProtocolParser.parseAgents(raw)
    }

    suspend fun fetchMessages(agentId: String, limit: Int = 25): List<AgentMessage> = withContext(Dispatchers.IO) {
        val enc = URLEncoder.encode(agentId, "UTF-8")
        val raw = executeWithFailover("/api/agents/$enc/messages?limit=$limit") { it.get() }
        ProtocolParser.parseMessages(raw)
    }

    suspend fun sendVoice(
        agentId: String,
        wavBytes: ByteArray,
        imageJpeg: ByteArray?,
        speakReply: Boolean,
    ): PromptResponse = withContext(Dispatchers.IO) {
        val enc = URLEncoder.encode(agentId, "UTF-8")
        val multipart = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart(
                "audio",
                "ptt.wav",
                wavBytes.toRequestBody("audio/wav".toMediaType())
            )
            .addFormDataPart("speak_reply", speakReply.toString())

        if (imageJpeg != null) {
            multipart.addFormDataPart(
                "image",
                "r1-eye.jpg",
                imageJpeg.toRequestBody("image/jpeg".toMediaType())
            )
        }
        val body = multipart.build()
        val raw = executeWithFailover("/api/agents/$enc/voice") { it.post(body) }
        ProtocolParser.parsePromptResponse(raw)
    }

    suspend fun sendTextPrompt(
        agentId: String,
        text: String,
        speakReply: Boolean,
        imageJpeg: ByteArray? = null,
    ): PromptResponse = withContext(Dispatchers.IO) {
        val enc = URLEncoder.encode(agentId, "UTF-8")
        val jsonObj = JSONObject()
            .put("text", text)
            .put("speak_reply", speakReply)
        if (imageJpeg != null) {
            jsonObj.put("image_base64", Base64.encodeToString(imageJpeg, Base64.NO_WRAP))
            jsonObj.put("image_mime", "image/jpeg")
        }
        val body = jsonObj.toString().toRequestBody("application/json".toMediaType())
        val raw = executeWithFailover("/api/agents/$enc/prompt") { it.post(body) }
        ProtocolParser.parsePromptResponse(raw)
    }

    suspend fun downloadMedia(mediaPath: String): ByteArray = withContext(Dispatchers.IO) {
        val candidates = candidateUrls()
        var lastError: Exception? = null
        for (base in candidates) {
            val url = if (mediaPath.startsWith("http")) mediaPath else "$base$mediaPath"
            val req = authRequestBuilder(url).get().build()
            try {
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) throw IOException("Media HTTP ${resp.code}")
                    activeBaseUrl = base
                    return@withContext resp.body?.bytes() ?: ByteArray(0)
                }
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw lastError ?: IOException("Media download failed")
    }

    fun authenticatedMediaUrl(mediaPath: String): String {
        val base = activeBaseUrl ?: store.primaryUrl
        val sep = if (mediaPath.contains("?")) "&" else "?"
        val encToken = URLEncoder.encode(store.authToken, "UTF-8")
        return "$base$mediaPath${sep}token=$encToken"
    }

    suspend fun cancelAgent(agentId: String): Boolean = withContext(Dispatchers.IO) {
        val enc = URLEncoder.encode(agentId, "UTF-8")
        val raw = executeWithFailover("/api/agents/$enc/cancel") {
            it.post("{}".toRequestBody("application/json".toMediaType()))
        }
        JSONObject(raw).optBoolean("cancelled", false)
    }

    suspend fun resolveApproval(approvalId: String, approved: Boolean): Boolean = withContext(Dispatchers.IO) {
        val json = JSONObject().put("approved", approved).toString()
        val body = json.toRequestBody("application/json".toMediaType())
        val raw = executeWithFailover("/api/approvals/$approvalId") { it.post(body) }
        JSONObject(raw).optBoolean("resolved", false)
    }

    suspend fun downloadAudio(audioPath: String): ByteArray = withContext(Dispatchers.IO) {
        val base = activeBaseUrl ?: store.primaryUrl
        val url = if (audioPath.startsWith("http")) audioPath else "$base$audioPath"
        val req = authRequestBuilder(url).get().build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("Audio download HTTP ${resp.code}")
            resp.body?.bytes() ?: ByteArray(0)
        }
    }

    /**
     * Protocol v2 single-use encrypted QR pairing handshake:
     * 1. Computes HMAC-SHA256 proof using ephemeral 256-bit secret from the 60s QR code.
     * 2. Calls POST /api/pair/claim (burns pair_id on server immediately).
     * 3. Decrypts the AES-256-GCM envelope to recover the revocable device token and optional keys.
     */
    suspend fun claimSecurePairing(qr: PairingPayload): ClaimedPairing = withContext(Dispatchers.IO) {
        val pairId = qr.pairId ?: throw IOException("Missing pair_id")
        val secretB64u = qr.secret ?: throw IOException("Missing ephemeral secret")
        val secretBytes = decodeBase64Url(secretB64u)
        try {
            val deviceName = "Rabbit R1 (${Build.MODEL ?: "r1"})"
            val mac = Mac.getInstance("HmacSHA256").apply {
                init(SecretKeySpec(secretBytes, "HmacSHA256"))
            }
            val proofBytes = mac.doFinal("$pairId:$deviceName".toByteArray(Charsets.UTF_8))
            val proofB64u = encodeBase64Url(proofBytes)

            val bodyJson = JSONObject()
                .put("pair_id", pairId)
                .put("device_name", deviceName)
                .put("proof", proofB64u)
                .toString()

            val candidates = listOfNotNull(
                qr.url.trimEnd('/').takeIf { it.isNotBlank() },
                qr.fallbackUrl?.trimEnd('/')?.takeIf { it.isNotBlank() }
            )
            var rawResp: String? = null
            var lastErr: Exception? = null
            for (base in candidates) {
                val req = Request.Builder()
                    .url("$base/api/pair/claim")
                    .post(bodyJson.toRequestBody("application/json".toMediaType()))
                    .build()
                try {
                    client.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) {
                            throw IOException("Claim failed HTTP ${resp.code}: ${resp.body?.string().orEmpty()}")
                        }
                        activeBaseUrl = base
                        rawResp = resp.body?.string().orEmpty()
                    }
                    break
                } catch (e: Exception) {
                    lastErr = e
                }
            }
            val envelopeStr = rawResp ?: throw (lastErr ?: IOException("Bridge unreachable"))
            val env = JSONObject(envelopeStr)
            val nonce = decodeBase64Url(env.getString("nonce"))
            val ciphertext = decodeBase64Url(env.getString("ciphertext"))

            val digest = MessageDigest.getInstance("SHA-256")
            digest.update(secretBytes)
            digest.update("r1-pilot-pair-v2".toByteArray(Charsets.UTF_8))
            val aesKey = digest.digest()

            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(aesKey, "AES"), GCMParameterSpec(128, nonce))
            cipher.updateAAD(pairId.toByteArray(Charsets.UTF_8))
            val plain = String(cipher.doFinal(ciphertext), Charsets.UTF_8)

            val inner = JSONObject(plain)
            val keysMap = mutableMapOf<String, String>()
            inner.optJSONObject("api_keys")?.let { obj ->
                val iter = obj.keys()
                while (iter.hasNext()) {
                    val k = iter.next()
                    val v = obj.optString(k, "")
                    if (v.isNotBlank()) keysMap[k] = v
                }
            }
            ClaimedPairing(
                deviceId = inner.optString("device_id", ""),
                token = inner.getString("token"),
                bridgeName = inner.optString("bridge_name", qr.name),
                zeroKeyMode = inner.optBoolean("zero_key_mode", true),
                apiKeys = keysMap,
            )
        } finally {
            secretBytes.fill(0)
        }
    }

    private fun decodeBase64Url(input: String): ByteArray {
        val flags = Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
        return Base64.decode(input, flags)
    }

    private fun encodeBase64Url(bytes: ByteArray): String {
        val flags = Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
        return Base64.encodeToString(bytes, flags)
    }

    fun connectWebSocket(
        onEvent: (String) -> Unit,
        onStateChange: (Boolean) -> Unit,
    ) {
        disconnectWebSocket()
        val candidates = candidateUrls()
        if (candidates.isEmpty() || store.authToken.isBlank()) return
        connectWebSocketAtIndex(candidates, 0, onEvent, onStateChange)
    }

    private fun connectWebSocketAtIndex(
        candidates: List<String>,
        index: Int,
        onEvent: (String) -> Unit,
        onStateChange: (Boolean) -> Unit,
    ) {
        val base = candidates.getOrNull(index) ?: run {
            onStateChange(false)
            return
        }
        val wsBase = base.replaceFirst("https://", "wss://").replaceFirst("http://", "ws://")
        val encToken = URLEncoder.encode(store.authToken, "UTF-8")
        val req = Request.Builder().url("$wsBase/ws?token=$encToken").build()

        var opened = false
        webSocket = client.newWebSocket(
            req,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    opened = true
                    activeBaseUrl = base
                    onStateChange(true)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (text != "pong") onEvent(text)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    onStateChange(false)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (!opened && index + 1 < candidates.size) {
                        // Seamlessly fail over WebSocket from primary URL to LAN fallback URL!
                        connectWebSocketAtIndex(candidates, index + 1, onEvent, onStateChange)
                    } else {
                        onStateChange(false)
                    }
                }
            }
        )
    }

    fun disconnectWebSocket() {
        webSocket?.close(1000, "R1 sleep")
        webSocket = null
    }
}
