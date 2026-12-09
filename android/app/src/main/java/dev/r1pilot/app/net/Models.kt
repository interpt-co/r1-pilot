package dev.r1pilot.app.net

import org.json.JSONArray
import org.json.JSONObject

data class PendingApproval(
    val id: String,
    val agentId: String,
    val title: String,
    val detail: String,
)

data class MediaAttachment(
    val id: String,
    val kind: String, // image | audio | video | pdf | file
    val name: String,
    val mime: String,
    val url: String,
    val thumbUrl: String?,
)

data class ToolActivity(
    val name: String,
    val title: String,
    val detail: String,
    val running: Boolean,
    val output: String = "",
)

data class AgentSummary(
    val id: String,
    val provider: String,
    val name: String,
    val subtitle: String,
    val status: String,
    val lastMessage: String,
    val activeCommand: String?,
    val recentTools: List<ToolActivity>,
    val pendingApproval: PendingApproval?,
    val machineId: String = "local",
    val machineName: String = "Local",
    val sourceProfileId: String = "",
)

data class MachineMenuItem(
    val id: String,
    val profileId: String,
    val name: String,
    val subtitle: String,
    val online: Boolean,
    val runningCount: Int,
    val totalSessions: Int,
    val providers: List<String>,
)

data class ProviderMenuItem(
    val machineId: String,
    val machineName: String,
    val provider: String,
    val displayName: String,
    val accentColor: Int,
    val runningCount: Int,
    val totalSessions: Int,
    val preview: String,
)

data class AgentMessage(
    val id: String,
    val role: String,
    val text: String,
    val hasImage: Boolean,
    val media: List<MediaAttachment>,
    val tools: List<ToolActivity>,
    val isRunning: Boolean,
)

data class PromptResponse(
    val agentId: String,
    val userText: String,
    val replyText: String,
    val status: String,
    val audioUrl: String?,
)

data class PairingPayload(
    val version: Int,
    val url: String,
    val token: String?,
    val pairId: String?,
    val secret: String?,
    val name: String,
    val fallbackUrl: String?,
)

data class ClaimedPairing(
    val deviceId: String,
    val token: String,
    val bridgeName: String,
    val zeroKeyMode: Boolean,
    val apiKeys: Map<String, String>,
)

object ProtocolParser {
    private fun JSONObject.optNullableString(key: String): String? {
        if (isNull(key)) return null
        return optString(key, "").ifBlank { null }
    }

    fun parseAgents(raw: String): List<AgentSummary> {
        val arr = JSONArray(raw)
        val out = ArrayList<AgentSummary>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val aprObj = o.optJSONObject("pending_approval")
            val approval = aprObj?.let {
                PendingApproval(
                    id = it.optString("id"),
                    agentId = it.optString("agent_id"),
                    title = it.optString("title", "APPROVAL REQUIRED"),
                    detail = it.optString("detail", ""),
                )
            }
            val recentTools = mutableListOf<ToolActivity>()
            val rtArr = o.optJSONArray("recent_tools")
            if (rtArr != null) {
                for (j in 0 until rtArr.length()) {
                    val t = rtArr.getJSONObject(j)
                    recentTools.add(
                        ToolActivity(
                            name = t.optString("name"),
                            title = t.optString("title", t.optString("name")),
                            detail = t.optString("detail", ""),
                            running = t.optBoolean("running", false),
                            output = t.optString("output", ""),
                        )
                    )
                }
            }
            val meta = o.optJSONObject("metadata")
            val mId = meta?.optString("machine_id", "")?.ifBlank { null }
                ?: meta?.optString("peer_id", "")?.ifBlank { null }
                ?: "local"
            val mName = meta?.optString("machine_name", "")?.ifBlank { null }
                ?: meta?.optString("peer_name", "")?.ifBlank { null }
                ?: "Local"
            out.add(
                AgentSummary(
                    id = o.optString("id"),
                    provider = o.optString("provider"),
                    name = o.optString("name", "Agent"),
                    subtitle = o.optString("subtitle", ""),
                    status = o.optString("status", "idle"),
                    lastMessage = o.optString("last_message", ""),
                    activeCommand = o.optNullableString("active_command"),
                    recentTools = recentTools,
                    pendingApproval = approval,
                    machineId = mId,
                    machineName = mName,
                )
            )
        }
        return out
    }

    fun parseMessages(raw: String): List<AgentMessage> {
        val arr = JSONArray(raw)
        val out = ArrayList<AgentMessage>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val mediaList = mutableListOf<MediaAttachment>()
            val mArr = o.optJSONArray("media")
            if (mArr != null) {
                for (j in 0 until mArr.length()) {
                    val m = mArr.getJSONObject(j)
                    mediaList.add(
                        MediaAttachment(
                            id = m.optString("id"),
                            kind = m.optString("kind", "file"),
                            name = m.optString("name", "media"),
                            mime = m.optString("mime", "application/octet-stream"),
                            url = m.optString("url"),
                            thumbUrl = m.optNullableString("thumb_url"),
                        )
                    )
                }
            }
            val toolList = mutableListOf<ToolActivity>()
            val tArr = o.optJSONArray("tools")
            if (tArr != null) {
                for (j in 0 until tArr.length()) {
                    val t = tArr.getJSONObject(j)
                    toolList.add(
                        ToolActivity(
                            name = t.optString("name"),
                            title = t.optString("title", t.optString("name")),
                            detail = t.optString("detail", ""),
                            running = t.optBoolean("running", false),
                            output = t.optString("output", ""),
                        )
                    )
                }
            }
            out.add(
                AgentMessage(
                    id = o.optString("id"),
                    role = o.optString("role", "assistant"),
                    text = o.optString("text", ""),
                    hasImage = o.optBoolean("has_image", false),
                    media = mediaList,
                    tools = toolList,
                    isRunning = o.optBoolean("is_running", false),
                )
            )
        }
        return out
    }

    fun parsePromptResponse(raw: String): PromptResponse {
        val o = JSONObject(raw)
        return PromptResponse(
            agentId = o.optString("agent_id"),
            userText = o.optString("user_text"),
            replyText = o.optString("reply_text"),
            status = o.optString("status", "idle"),
            audioUrl = o.optNullableString("audio_url"),
        )
    }

    fun parsePairing(raw: String): PairingPayload? {
        return runCatching {
            val o = JSONObject(raw)
            val v = o.optInt("v", 1)
            val url = o.optString("url")
            if (url.isBlank()) return null
            if (v == 2) {
                val pairId = o.optString("pair_id")
                val secret = o.optString("secret")
                if (pairId.isBlank() || secret.isBlank()) return null
                PairingPayload(
                    version = 2,
                    url = url,
                    token = null,
                    pairId = pairId,
                    secret = secret,
                    name = o.optString("name", "R1 Bridge"),
                    fallbackUrl = o.optString("fallback_url", "").ifBlank { null },
                )
            } else {
                val token = o.optString("token")
                if (token.isBlank()) return null
                PairingPayload(
                    version = 1,
                    url = url,
                    token = token,
                    pairId = null,
                    secret = null,
                    name = o.optString("name", "R1 Bridge"),
                    fallbackUrl = o.optString("fallback_url", "").ifBlank { null },
                )
            }
        }.getOrNull()
    }
}
