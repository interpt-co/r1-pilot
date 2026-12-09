package dev.r1pilot.app.data

import android.content.Context
import org.json.JSONObject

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

class SettingsStore(context: Context) {
    private val prefs = context.getSharedPreferences("r1_pilot_prefs", Context.MODE_PRIVATE)

    var primaryUrl: String
        get() = prefs.getString("primary_url", "") ?: ""
        set(value) = prefs.edit().putString("primary_url", value.trim().trimEnd('/')).apply()

    var fallbackUrl: String
        get() = prefs.getString("fallback_url", "") ?: ""
        set(value) = prefs.edit().putString("fallback_url", value.trim().trimEnd('/')).apply()

    /** Revocable device bearer token encrypted with hardware-backed AndroidKeyStore AES-256-GCM. */
    var authToken: String
        get() {
            val enc = prefs.getString("auth_token_enc", "") ?: ""
            if (enc.isNotEmpty()) return SecureKeystore.decrypt(enc)
            return prefs.getString("auth_token", "") ?: ""
        }
        set(value) {
            val trimmed = value.trim()
            val enc = if (trimmed.isEmpty()) "" else SecureKeystore.encrypt(trimmed)
            prefs.edit()
                .putString("auth_token_enc", enc)
                .remove("auth_token")
                .apply()
        }

    var deviceId: String
        get() = prefs.getString("device_id", "") ?: ""
        set(value) = prefs.edit().putString("device_id", value).apply()

    var zeroKeyMode: Boolean
        get() = prefs.getBoolean("zero_key_mode", true)
        set(value) = prefs.edit().putBoolean("zero_key_mode", value).apply()

    /** Optional encrypted provider fallback keys (only populated if user explicitly opted in during QR pairing). */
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
        get() = prefs.getString("bridge_name", "R1 PILOT") ?: "R1 PILOT"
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

    fun isPaired(): Boolean = primaryUrl.isNotBlank() && authToken.isNotBlank()
}
