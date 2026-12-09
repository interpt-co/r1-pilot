package dev.r1pilot.app.net

import android.os.Build
import android.util.Base64
import android.util.Log
import dev.r1pilot.app.data.MachineProfile
import dev.r1pilot.app.data.SettingsStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

data class FleetSnapshot(
    val machines: List<MachineMenuItem>,
    val agents: List<AgentSummary>,
)

/**
 * Multi-machine, battery-aware HTTP + WebSocket client for R1 Pilot Bridge.
 *
 * - Supports multiple directly-paired machines (e.g. Mac + Linux over 4G Cloudflare Tunnel / Tailscale / LAN)
 *   as well as federated peer bridges.
 * - Cleanly closes the WebSocket when the screen sleeps in ULTRA power mode so the LTE modem
 *   returns to RRC_IDLE (~8 mA instead of ~180 mA RRC_CONNECTED tail drain).
 * - Automatically fails over between Primary (4G LTE / HTTPS Tunnel) and Fallback LAN URL per machine.
 */
class BridgeClient(private val store: SettingsStore) {

    private val activeBaseUrlByMachine = ConcurrentHashMap<String, String>()

    @Volatile
    private var webSocket: WebSocket? = null

    @Volatile
    private var webSocketMachineId: String? = null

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

    private fun resolveMachine(profileId: String? = null): MachineProfile {
        if (!profileId.isNullOrBlank()) {
            store.getMachineById(profileId)?.let { return it }
        }
        return store.getActiveMachine() ?: throw IOException("Bridge not paired")
    }

    private fun candidateUrls(machine: MachineProfile): List<String> {
        val urls = mutableListOf<String>()
        activeBaseUrlByMachine[machine.id]?.takeIf { it.isNotBlank() }?.let { urls.add(it) }
        machine.primaryUrl.takeIf { it.isNotBlank() && !urls.contains(it) }?.let { urls.add(it) }
        machine.fallbackUrl.takeIf { it.isNotBlank() && !urls.contains(it) }?.let { urls.add(it) }
        return urls
    }

    private fun authRequestBuilder(url: String, token: String): Request.Builder {
        return Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
    }

    private class ServerHttpException(val code: Int, message: String) : IOException(message)

    private fun executeWithFailover(
        path: String,
        machine: MachineProfile,
        builderTransform: (Request.Builder) -> Request.Builder,
    ): String {
        val candidates = candidateUrls(machine)
        if (candidates.isEmpty()) throw IOException("Bridge not paired")
        var lastError: Exception? = null
        for (base in candidates) {
            val req = builderTransform(authRequestBuilder("$base$path", machine.authToken)).build()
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
                    activeBaseUrlByMachine[machine.id] = base
                    return bodyStr
                }
            } catch (e: ServerHttpException) {
                throw e
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw lastError ?: IOException("Bridge unreachable")
    }

    suspend fun fetchAgents(profileId: String? = null): List<AgentSummary> = withContext(Dispatchers.IO) {
        val machine = resolveMachine(profileId)
        val raw = executeWithFailover("/api/agents", machine) { it.get() }
        ProtocolParser.parseAgents(raw).map { a ->
            val isPeer = a.id.startsWith("peer:")
            a.copy(
                machineId = if (isPeer) "${machine.id}::${a.machineId}" else machine.id,
                machineName = if (isPeer) a.machineName else machine.name,
                sourceProfileId = machine.id,
            )
        }
    }

    /** Fetch agents across ALL paired machines in parallel and group into top-level MachineMenuItems. */
    suspend fun fetchFleetSnapshot(): FleetSnapshot = withContext(Dispatchers.IO) {
        val profiles = store.getMachines()
        if (profiles.isEmpty()) return@withContext FleetSnapshot(emptyList(), emptyList())

        val results = coroutineScope {
            profiles.map { profile ->
                async {
                    try {
                        val agents = fetchAgents(profile.id)
                        Triple(profile, true, agents)
                    } catch (_: Exception) {
                        Triple(profile, false, emptyList<AgentSummary>())
                    }
                }
            }.awaitAll()
        }

        val allAgents = mutableListOf<AgentSummary>()
        val machineItems = mutableListOf<MachineMenuItem>()
        val seenMachineIds = HashSet<String>()

        for ((profile, online, agents) in results) {
            allAgents.addAll(agents)
            val localAgents = agents.filter { !it.id.startsWith("peer:") }
            val activeUrl = activeBaseUrlByMachine[profile.id] ?: profile.primaryUrl
            val via = if (activeUrl.startsWith("https://")) "4G HTTPS" else "LAN"
            val providers = localAgents.map { it.provider }.distinct()

            if (seenMachineIds.add(profile.id)) {
                machineItems.add(
                    MachineMenuItem(
                        id = profile.id,
                        profileId = profile.id,
                        name = profile.name,
                        subtitle = if (online) "$via · ${localAgents.size} sessions" else "Offline · tap to retry",
                        online = online,
                        runningCount = localAgents.count { it.status == "running" },
                        totalSessions = localAgents.size,
                        providers = providers,
                    )
                )
            }

            // Also surface any federated peer bridges hosted behind this machine
            val peerGroups = agents.filter { it.id.startsWith("peer:") }.groupBy { it.machineId }
            for ((peerMachineId, pAgents) in peerGroups) {
                if (!seenMachineIds.add(peerMachineId)) continue
                val pName = pAgents.firstOrNull()?.machineName ?: "Remote"
                machineItems.add(
                    MachineMenuItem(
                        id = peerMachineId,
                        profileId = profile.id,
                        name = pName,
                        subtitle = "Peer via ${profile.name} · ${pAgents.size} sessions",
                        online = true,
                        runningCount = pAgents.count { it.status == "running" },
                        totalSessions = pAgents.size,
                        providers = pAgents.map { it.provider }.distinct(),
                    )
                )
            }
        }

        FleetSnapshot(machines = machineItems, agents = allAgents)
    }

    suspend fun fetchMessages(agentId: String, profileId: String? = null, limit: Int = 25): List<AgentMessage> =
        withContext(Dispatchers.IO) {
            val machine = resolveMachine(profileId)
            val enc = URLEncoder.encode(agentId, "UTF-8")
            val raw = executeWithFailover("/api/agents/$enc/messages?limit=$limit", machine) { it.get() }
            ProtocolParser.parseMessages(raw)
        }

    suspend fun sendTextPrompt(
        agentId: String,
        text: String,
        profileId: String? = null,
        imageJpeg: ByteArray? = null,
        speakReply: Boolean = true,
    ): PromptResponse = withContext(Dispatchers.IO) {
        val machine = resolveMachine(profileId)
        val enc = URLEncoder.encode(agentId, "UTF-8")
        val json = JSONObject()
            .put("text", text)
            .put("speak_reply", speakReply)
        if (imageJpeg != null) {
            json.put("image_base64", Base64.encodeToString(imageJpeg, Base64.NO_WRAP))
            json.put("image_mime", "image/jpeg")
        }
        val body = json.toString().toRequestBody("application/json".toMediaType())
        val raw = executeWithFailover("/api/agents/$enc/prompt", machine) { it.post(body) }
        ProtocolParser.parsePromptResponse(raw)
    }

    suspend fun sendVoice(
        agentId: String,
        wavBytes: ByteArray,
        profileId: String? = null,
        imageJpeg: ByteArray? = null,
        speakReply: Boolean = true,
    ): PromptResponse = withContext(Dispatchers.IO) {
        val machine = resolveMachine(profileId)
        val enc = URLEncoder.encode(agentId, "UTF-8")
        val mp = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart(
                "audio",
                "ptt.wav",
                wavBytes.toRequestBody("audio/wav".toMediaType())
            )
            .addFormDataPart("speak_reply", speakReply.toString())
        if (imageJpeg != null) {
            mp.addFormDataPart(
                "image",
                "r1_eye.jpg",
                imageJpeg.toRequestBody("image/jpeg".toMediaType())
            )
        }
        val body = mp.build()
        val raw = executeWithFailover("/api/agents/$enc/voice", machine) { it.post(body) }
        ProtocolParser.parsePromptResponse(raw)
    }

    suspend fun setWebcamMode(
        active: Boolean,
        agentId: String? = null,
        profileId: String? = null,
        notifyAgent: Boolean = true,
    ): Boolean = withContext(Dispatchers.IO) {
        val machine = resolveMachine(profileId)
        val json = JSONObject()
            .put("active", active)
            .put("notify_agent", notifyAgent)
        if (!agentId.isNullOrBlank()) json.put("agent_id", agentId)
        val body = json.toString().toRequestBody("application/json".toMediaType())
        val raw = executeWithFailover("/api/webcam/mode", machine) { it.post(body) }
        JSONObject(raw).optBoolean("notified_agent", false)
    }

    suspend fun uploadWebcamFrame(
        jpegBytes: ByteArray,
        angle: Int,
        width: Int,
        height: Int,
        profileId: String? = null,
    ): Int = withContext(Dispatchers.IO) {
        val machine = resolveMachine(profileId)
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("frame", "frame.jpg", jpegBytes.toRequestBody("image/jpeg".toMediaType()))
            .addFormDataPart("angle", angle.toString())
            .addFormDataPart("width", width.toString())
            .addFormDataPart("height", height.toString())
            .build()
        val raw = executeWithFailover("/api/webcam/frame", machine) { it.post(body) }
        JSONObject(raw).optInt("frame_count", 0)
    }

    suspend fun downloadMedia(pathOrUrl: String, profileId: String? = null): ByteArray = withContext(Dispatchers.IO) {
        val machine = resolveMachine(profileId)
        if (pathOrUrl.startsWith("http://") || pathOrUrl.startsWith("https://")) {
            val req = authRequestBuilder(pathOrUrl, machine.authToken).get().build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw IOException("Media HTTP ${resp.code}")
                return@withContext resp.body?.bytes() ?: ByteArray(0)
            }
        }
        val candidates = candidateUrls(machine)
        var lastError: Exception? = null
        for (base in candidates) {
            val req = authRequestBuilder("$base$pathOrUrl", machine.authToken).get().build()
            try {
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) throw IOException("Media HTTP ${resp.code}")
                    activeBaseUrlByMachine[machine.id] = base
                    return@withContext resp.body?.bytes() ?: ByteArray(0)
                }
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw lastError ?: IOException("Media download failed")
    }

    suspend fun cancelAgent(agentId: String, profileId: String? = null): Boolean = withContext(Dispatchers.IO) {
        val machine = resolveMachine(profileId)
        val enc = URLEncoder.encode(agentId, "UTF-8")
        val raw = executeWithFailover("/api/agents/$enc/cancel", machine) {
            it.post("{}".toRequestBody("application/json".toMediaType()))
        }
        JSONObject(raw).optBoolean("cancelled", false)
    }

    suspend fun resolveApproval(approvalId: String, approved: Boolean, profileId: String? = null): Boolean =
        withContext(Dispatchers.IO) {
            val machine = resolveMachine(profileId)
            val json = JSONObject().put("approved", approved).toString()
            val body = json.toRequestBody("application/json".toMediaType())
            val raw = executeWithFailover("/api/approvals/$approvalId", machine) { it.post(body) }
            JSONObject(raw).optBoolean("resolved", false)
        }

    suspend fun downloadAudio(audioPath: String, profileId: String? = null): ByteArray = withContext(Dispatchers.IO) {
        val machine = resolveMachine(profileId)
        val base = activeBaseUrlByMachine[machine.id] ?: machine.primaryUrl
        val url = if (audioPath.startsWith("http")) audioPath else "$base$audioPath"
        val req = authRequestBuilder(url, machine.authToken).get().build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("Audio download HTTP ${resp.code}")
            resp.body?.bytes() ?: ByteArray(0)
        }
    }

    fun authenticatedMediaUrl(pathOrUrl: String, profileId: String? = null): String {
        val machine = runCatching { resolveMachine(profileId) }.getOrNull() ?: return pathOrUrl
        val base = activeBaseUrlByMachine[machine.id] ?: machine.primaryUrl
        val full = if (pathOrUrl.startsWith("http://") || pathOrUrl.startsWith("https://")) {
            pathOrUrl
        } else {
            "$base$pathOrUrl"
        }
        val sep = if (full.contains("?")) "&" else "?"
        val enc = URLEncoder.encode(machine.authToken, "UTF-8")
        return "$full${sep}token=$enc"
    }

    /**
     * Protocol v2 single-use encrypted QR pairing handshake with automatic retry
     * (handles Cloudflare Quick Tunnel DNS propagation + gives exact diagnostic error per URL).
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
                qr.fallbackUrl?.trimEnd('/')?.takeIf { it.isNotBlank() && it != qr.url.trimEnd('/') }
            )
            val pairClient = client.newBuilder()
                .connectTimeout(4, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .build()
            var rawResp: String? = null
            val errors = mutableListOf<String>()

            // Up to 2 attempts in case a freshly started Cloudflare Quick Tunnel is still propagating DNS
            outer@ for (attempt in 1..2) {
                for (base in candidates) {
                    Log.i("R1PilotPair", "Attempt $attempt claiming QR at $base/api/pair/claim")
                    val req = Request.Builder()
                        .url("$base/api/pair/claim")
                        .post(bodyJson.toRequestBody("application/json".toMediaType()))
                        .build()
                    try {
                        pairClient.newCall(req).execute().use { resp ->
                            val text = resp.body?.string().orEmpty()
                            if (!resp.isSuccessful) {
                                Log.w("R1PilotPair", "Claim HTTP ${resp.code} from $base: $text")
                                if (resp.code in 400..499) {
                                    throw ServerHttpException(resp.code, "HTTP ${resp.code}: $text")
                                }
                                throw IOException("HTTP ${resp.code}")
                            }
                            rawResp = text
                        }
                        break@outer
                    } catch (e: ServerHttpException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w("R1PilotPair", "Failed $base (attempt $attempt): ${e.javaClass.simpleName}: ${e.message}")
                        if (attempt == 2) {
                            val shortErr = e.javaClass.simpleName + ": " + (e.message?.take(60) ?: "failed")
                            errors.add("$base\n  -> $shortErr")
                        }
                    }
                }
                if (attempt == 1) Thread.sleep(1000L)
            }

            val envelopeStr = rawResp ?: throw IOException(
                "Could not reach bridge:\n${errors.joinToString("\n")}\n\nCheck that 4G LTE Tunnel is enabled (green) on that machine, or allow port 8765."
            )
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
        profileId: String? = null,
        onEvent: (String) -> Unit,
        onStateChange: (Boolean) -> Unit,
    ) {
        val machine = runCatching { resolveMachine(profileId) }.getOrNull() ?: return
        if (webSocket != null && webSocketMachineId == machine.id) return
        disconnectWebSocket()
        val candidates = candidateUrls(machine)
        if (candidates.isEmpty() || machine.authToken.isBlank()) return
        webSocketMachineId = machine.id
        connectWebSocketAtIndex(machine, candidates, 0, onEvent, onStateChange)
    }

    private fun connectWebSocketAtIndex(
        machine: MachineProfile,
        candidates: List<String>,
        index: Int,
        onEvent: (String) -> Unit,
        onStateChange: (Boolean) -> Unit,
    ) {
        val base = candidates.getOrNull(index) ?: run {
            webSocketMachineId = null
            onStateChange(false)
            return
        }
        val wsBase = base.replaceFirst("https://", "wss://").replaceFirst("http://", "ws://")
        val encToken = URLEncoder.encode(machine.authToken, "UTF-8")
        val req = Request.Builder().url("$wsBase/ws?token=$encToken").build()

        var opened = false
        webSocket = client.newWebSocket(
            req,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    opened = true
                    activeBaseUrlByMachine[machine.id] = base
                    onStateChange(true)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (text != "pong") onEvent(text)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    webSocketMachineId = null
                    onStateChange(false)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (!opened && index + 1 < candidates.size) {
                        connectWebSocketAtIndex(machine, candidates, index + 1, onEvent, onStateChange)
                    } else {
                        webSocketMachineId = null
                        onStateChange(false)
                    }
                }
            }
        )
    }

    fun disconnectWebSocket() {
        webSocket?.close(1000, "R1 sleep")
        webSocket = null
        webSocketMachineId = null
    }
}
