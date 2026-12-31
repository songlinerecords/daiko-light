package jp.songlinerecords.daikolight

import android.content.Context

data class LightState(
    val on: Boolean = true,
    val brightness: Int = 100,
    val warmth: Int = 50,
    val night: Int = 0
)

data class FavoriteScene(
    val brightness: Int,
    val warmth: Int
)

/**
 * 端末内ローカル設定の永続化（セキュリティコード・照明MACアドレス・状態・お気に入り）
 */
class AppPrefs(context: Context) {
    private val prefs = context.getSharedPreferences("daiko_light_prefs", Context.MODE_PRIVATE)

    var sid: String
        get() = (prefs.getString(KEY_SID, "") ?: "").trim()
        set(value) {
            prefs.edit().putString(KEY_SID, value.trim()).apply()
        }

    var namePrefix: String
        get() = (prefs.getString(KEY_PREFIX, "DAIKO") ?: "DAIKO").trim().ifEmpty { "DAIKO" }
        set(value) {
            prefs.edit().putString(KEY_PREFIX, value.trim().ifEmpty { "DAIKO" }).apply()
        }

    var deviceAddress: String?
        get() = prefs.getString(KEY_DEVICE_ADDRESS, null)?.trim()?.ifEmpty { null }
        set(value) {
            prefs.edit().putString(KEY_DEVICE_ADDRESS, value?.trim()).apply()
        }

    var deviceName: String?
        get() = prefs.getString(KEY_DEVICE_NAME, null)?.trim()?.ifEmpty { null }
        set(value) {
            prefs.edit().putString(KEY_DEVICE_NAME, value?.trim()).apply()
        }

    fun clearSavedDevice() {
        prefs.edit()
            .remove(KEY_DEVICE_ADDRESS)
            .remove(KEY_DEVICE_NAME)
            .apply()
    }

    fun loadLightState(): LightState = LightState(
        on = prefs.getBoolean(KEY_STATE_ON, true),
        brightness = prefs.getInt(KEY_STATE_BRIGHTNESS, 100).coerceIn(0, 100),
        warmth = prefs.getInt(KEY_STATE_WARMTH, 50).coerceIn(0, 100),
        night = prefs.getInt(KEY_STATE_NIGHT, 0).coerceIn(0, 10)
    )

    fun saveLightState(state: LightState) {
        prefs.edit()
            .putBoolean(KEY_STATE_ON, state.on)
            .putInt(KEY_STATE_BRIGHTNESS, state.brightness.coerceIn(0, 100))
            .putInt(KEY_STATE_WARMTH, state.warmth.coerceIn(0, 100))
            .putInt(KEY_STATE_NIGHT, state.night.coerceIn(0, 10))
            .apply()
    }

    fun loadFavorite(index: Int): FavoriteScene? {
        if (!prefs.getBoolean("fav_${index}_set", false)) return null
        val b = prefs.getInt("fav_${index}_b", 100).coerceIn(0, 100)
        val w = prefs.getInt("fav_${index}_w", 50).coerceIn(0, 100)
        return FavoriteScene(b, w)
    }

    fun saveFavorite(index: Int, scene: FavoriteScene) {
        prefs.edit()
            .putBoolean("fav_${index}_set", true)
            .putInt("fav_${index}_b", scene.brightness.coerceIn(0, 100))
            .putInt("fav_${index}_w", scene.warmth.coerceIn(0, 100))
            .apply()
    }

    companion object {
        private const val KEY_SID = "sid"
        private const val KEY_PREFIX = "name_prefix"
        private const val KEY_DEVICE_ADDRESS = "device_address"
        private const val KEY_DEVICE_NAME = "device_name"
        private const val KEY_STATE_ON = "state_on"
        private const val KEY_STATE_BRIGHTNESS = "state_brightness"
        private const val KEY_STATE_WARMTH = "state_warmth"
        private const val KEY_STATE_NIGHT = "state_night"
    }
}
