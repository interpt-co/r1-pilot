package dev.r1pilot.app.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

enum class PowerProfile(val label: String, val disconnectOnScreenOff: Boolean, val pingSeconds: Long) {
    ULTRA("POWER: ULTRA (LTE SLEEP)", true, 120L),
    BALANCED("POWER: BALANCED (90s)", false, 90L),
    LIVE("POWER: LIVE (30s)", false, 30L);

    fun next(): PowerProfile = when (this) {
        ULTRA -> BALANCED
        BALANCED -> LIVE
        LIVE -> ULTRA
    }
}

data class MachineProfile(
    val id: String,
    val name: String,
    val primaryUrl: String,
    val fallbackUrl: String = "",
    val authToken: String = "",
    val deviceId: String = "",
)

class SettingsStore(context: Context) {
    private val prefs = context.getSharedPreferences("r1_pilot_prefs", Context.MODE_PRIVATE)

    init {
        migrateLegacyMachineIfNeeded()
    }

    private fun migrateLegacyMachineIfNeeded() {
        val encList = prefs.getString("machines_enc", "") ?: ""
        if (encList.isNotEmpty()) return
        val legacyUrl = prefs.getString("primary_url", "")?.trim().orEmpty()
        val legacyTok = readLegacyToken()
        if (legacyUrl.isNotBlank() && legacyTok.isNotBlank()) {
            val legacy = MachineProfile(
                id = "m-default",
                name = prefs.getString("bridge_name", "R1 PILOT") ?: "R1 PILOT",
                primaryUrl = legacyUrl.trimEnd('/'),
                fallbackUrl = (prefs.getString("fallback_url", "") ?: "").trim().trimEnd('/'),
                authToken = legacyTok,
                deviceId = prefs.getString("device_id", "") ?: "",
            )
            saveMachines(listOf(legacy))
            activeMachineId = legacy.id
        }
    }

    private fun readLegacyToken(): String {
        val enc = prefs.getString("auth_token_enc", "") ?: ""
        if (enc.isNotEmpty()) return SecureKeystore.decrypt(enc)
        return prefs.getString("auth_token", "") ?: ""
    }

    fun getMachines(): List<MachineProfile> {
        val enc = prefs.getString("machines_enc", "") ?: ""
        if (enc.isEmpty()) return emptyList()
        return runCatching {
            val arr = JSONArray(SecureKeystore.decrypt(enc))
            val out = ArrayList<MachineProfile>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out.add(
                    MachineProfile(
                        id = o.optString("id").ifBlank { UUID.randomUUID().toString().take(8) },
                        name = o.optString("name", "Machine"),
                        primaryUrl = o.optString("primary_url", "").trimEnd('/'),
                        fallbackUrl = o.optString("fallback_url", "").trimEnd('/'),
                        authToken = o.optString("auth_token", ""),
                        deviceId = o.optString("device_id", ""),
                    )
                )
            }
            out
        }.getOrDefault(emptyList())
    }

    private fun saveMachines(list: List<MachineProfile>) {
        if (list.isEmpty()) {
            prefs.edit().remove("machines_enc").apply()
            return
        }
        val arr = JSONArray()
        for (m in list) {
            arr.put(
                JSONObject()
                    .put("id", m.id)
                    .put("name", m.name)
                    .put("primary_url", m.primaryUrl.trim().trimEnd('/'))
                    .put("fallback_url", m.fallbackUrl.trim().trimEnd('/'))
                    .put("auth_token", m.authToken.trim())
                    .put("device_id", m.deviceId)
            )
        }
        prefs.edit().putString("machines_enc", SecureKeystore.encrypt(arr.toString())).apply()
    }

    var activeMachineId: String
        get() = prefs.getString("active_machine_id", "") ?: ""
        set(value) = prefs.edit().putString("active_machine_id", value).apply()

    fun getActiveMachine(): MachineProfile? {
        val all = getMachines()
        if (all.isEmpty()) return null
        return all.find { it.id == activeMachineId } ?: all.first()
    }

    fun getMachineById(id: String): MachineProfile? = getMachines().find { it.id == id }

    /** Add a new paired machine or update an existing one with the same name or LAN/primary URL. */
    fun upsertMachine(
        name: String,
        primaryUrl: String,
        fallbackUrl: String,
        authToken: String,
        deviceId: String = "",
    ): MachineProfile {
        val cleanPrimary = primaryUrl.trim().trimEnd('/')
        val cleanFallback = fallbackUrl.trim().trimEnd('/')
        val cleanName = name.trim().ifBlank { "Machine" }
        val existing = getMachines().toMutableList()
        val matchIdx = existing.indexOfFirst { m ->
            m.name.equals(cleanName, ignoreCase = true) ||
                (cleanFallback.isNotBlank() && m.fallbackUrl == cleanFallback) ||
                (cleanPrimary.isNotBlank() && m.primaryUrl == cleanPrimary)
        }
        val profile = if (matchIdx >= 0) {
            existing[matchIdx].copy(
                name = cleanName,
                primaryUrl = cleanPrimary,
                fallbackUrl = cleanFallback.ifBlank { existing[matchIdx].fallbackUrl },
                authToken = authToken.trim(),
                deviceId = deviceId.ifBlank { existing[matchIdx].deviceId },
            ).also { existing[matchIdx] = it }
        } else {
            MachineProfile(
                id = "m-${UUID.randomUUID().toString().take(6)}",
                name = cleanName,
                primaryUrl = cleanPrimary,
                fallbackUrl = cleanFallback,
                authToken = authToken.trim(),
                deviceId = deviceId,
            ).also { existing.add(it) }
        }
        saveMachines(existing)
        activeMachineId = profile.id
        return profile
    }

    fun removeMachine(id: String) {
        val next = getMachines().filterNot { it.id == id }
        saveMachines(next)
        if (activeMachineId == id) {
            activeMachineId = next.firstOrNull()?.id.orEmpty()
        }
    }

    // Convenience accessors mapped to the active machine for backward compatibility
    var primaryUrl: String
        get() = getActiveMachine()?.primaryUrl ?: (prefs.getString("primary_url", "") ?: "")
        set(value) {
            val clean = value.trim().trimEnd('/')
            prefs.edit().putString("primary_url", clean).apply()
            val cur = getActiveMachine()
            if (cur != null) {
                upsertMachine(cur.name, clean, cur.fallbackUrl, cur.authToken, cur.deviceId)
            }
        }

    var fallbackUrl: String
        get() = getActiveMachine()?.fallbackUrl ?: (prefs.getString("fallback_url", "") ?: "")
        set(value) {
            val clean = value.trim().trimEnd('/')
            prefs.edit().putString("fallback_url", clean).apply()
            val cur = getActiveMachine()
            if (cur != null) {
                upsertMachine(cur.name, cur.primaryUrl, clean, cur.authToken, cur.deviceId)
            }
        }

    /** Revocable device bearer token encrypted with hardware-backed AndroidKeyStore AES-256-GCM. */
    var authToken: String
        get() = getActiveMachine()?.authToken ?: readLegacyToken()
        set(value) {
            val trimmed = value.trim()
            val enc = if (trimmed.isEmpty()) "" else SecureKeystore.encrypt(trimmed)
            prefs.edit().putString("auth_token_enc", enc).remove("auth_token").apply()
            val cur = getActiveMachine()
            if (cur != null) {
                upsertMachine(cur.name, cur.primaryUrl, cur.fallbackUrl, trimmed, cur.deviceId)
            } else if (primaryUrl.isNotBlank() && trimmed.isNotBlank()) {
                upsertMachine(bridgeName, primaryUrl, fallbackUrl, trimmed, deviceId)
            }
        }

    var deviceId: String
        get() = getActiveMachine()?.deviceId ?: (prefs.getString("device_id", "") ?: "")
        set(value) = prefs.edit().putString("device_id", value).apply()

    var zeroKeyMode: Boolean
        get() = prefs.getBoolean("zero_key_mode", true)
        set(value) = prefs.edit().putBoolean("zero_key_mode", value).apply()

    fun saveProviderKeys(keys: Map<String, String>) {
        if (keys.isEmpty()) {
            prefs.edit().remove("provider_keys_enc").apply()
            return
        }
        val json = JSONObject()
        for ((k, v) in keys) json.put(k, v)
        prefs.edit().putString("provider_keys_enc", SecureKeystore.encrypt(json.toString())).apply()
    }

    fun getProviderKey(name: String): String? {
        val enc = prefs.getString("provider_keys_enc", "") ?: ""
        if (enc.isEmpty()) return null
        return runCatching {
            val obj = JSONObject(SecureKeystore.decrypt(enc))
            obj.optString(name, "").ifBlank { null }
        }.getOrNull()
    }

    var bridgeName: String
        get() = getActiveMachine()?.name ?: (prefs.getString("bridge_name", "R1 PILOT") ?: "R1 PILOT")
        set(value) = prefs.edit().putString("bridge_name", value).apply()

    var ttsEnabled: Boolean
        get() = prefs.getBoolean("tts_enabled", true)
        set(value) = prefs.edit().putBoolean("tts_enabled", value).apply()

    var customPttKeyCode: Int
        get() = prefs.getInt("ptt_keycode", -1)
        set(value) = prefs.edit().putInt("ptt_keycode", value).apply()

    var powerProfile: PowerProfile
        get() {
            val raw = prefs.getString("power_profile", PowerProfile.ULTRA.name)
            return runCatching { PowerProfile.valueOf(raw ?: PowerProfile.ULTRA.name) }
                .getOrDefault(PowerProfile.ULTRA)
        }
        set(value) = prefs.edit().putString("power_profile", value.name).apply()

    /** Display brightness percentage (5..100). */
    var brightnessPercent: Int
        get() = prefs.getInt("brightness_pct", 35).coerceIn(5, 100)
        set(value) = prefs.edit().putInt("brightness_pct", value.coerceIn(5, 100)).apply()

    /** Display timeout preset index: 0=5s, 1=10s, 2=15s, 3=20s, 4=30s, 5=1m, 6=2m, 7=5m, 8=ALWAYS ON. */
    var screenTimeoutIndex: Int
        get() = prefs.getInt("screen_timeout_idx", 3).coerceIn(0, 8)
        set(value) = prefs.edit().putInt("screen_timeout_idx", value.coerceIn(0, 8)).apply()

    /** UI font scale percentage (75..150, default 100%). */
    var fontSizePercent: Int
        get() = prefs.getInt("font_size_pct", 100).coerceIn(75, 150)
        set(value) = prefs.edit().putInt("font_size_pct", value.coerceIn(75, 150)).apply()

    fun isPaired(): Boolean = getMachines().isNotEmpty() || (primaryUrl.isNotBlank() && authToken.isNotBlank())
}
