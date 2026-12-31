package jp.songlinerecords.daikolight

import java.util.Calendar
import java.util.UUID
import kotlin.math.roundToInt

/**
 * DAIKO Bluetooth シーリングライト (DCL-38577) 20バイト固定プロトコル
 */
object DaikoProtocol {
    val SERVICE_UUID: UUID = UUID.fromString("0000ffb0-0000-1000-8000-00805f9b34fb")
    val CHAR_WRITE_UUID: UUID = UUID.fromString("0000ffb2-0000-1000-8000-00805f9b34fb")

    const val CTRL_NORMAL = 0xC0
    const val CTRL_TIMER = 0x40

    const val TIMER_OFF = 0x01
    const val TIMER_30 = 0x02
    const val TIMER_60 = 0x04

    /** 明るさ 0〜100% -> 230(最暗5%)〜13(最明100%) */
    fun pctToLight(pct: Int): Int {
        val p = pct.coerceIn(0, 100)
        return (230.0 - (p / 100.0) * 217.0).roundToInt()
    }

    /** 暖かさ 0(昼光色/白)〜50(昼白色)〜100(電球色/暖) -> 13〜230 */
    fun pctToColor(pct: Int): Int {
        val p = pct.coerceIn(0, 100)
        return (13.0 + (p / 100.0) * 217.0).roundToInt()
    }

    fun warmthLabel(warmth: Int): String = when {
        warmth <= 20 -> "昼光色 ($warmth%)"
        warmth >= 80 -> "電球色 ($warmth%)"
        warmth in 42..58 -> "昼白色 ($warmth%)"
        warmth < 50 -> "やや白色 ($warmth%)"
        else -> "やや暖色 ($warmth%)"
    }

    /** 5桁の半角 ASCII セキュリティコードか検証 */
    fun isValidSid(sid: String): Boolean {
        val trimmed = sid.trim()
        return trimmed.length == 5 && trimmed.all { it.code in 0x20..0x7E }
    }

    fun buildPacket(
        sid: String,
        ctrl: Int,
        color: Int,
        light: Int,
        sub: Int = 0,
        timerBits: Int = 0
    ): ByteArray {
        val trimmed = sid.trim()
        require(isValidSid(trimmed)) {
            "先に初期設定で5桁の半角セキュリティコードを入力してください"
        }
        val cal = Calendar.getInstance()
        val buf = ByteArray(20)
        for (i in 0 until 5) {
            buf[i] = (trimmed[i].code and 0xFF).toByte()
        }
        buf[5] = (ctrl and 0xFF).toByte()
        buf[6] = (color and 0xFF).toByte()
        buf[7] = (light and 0xFF).toByte()
        buf[8] = (sub and 0xFF).toByte()
        // buf[9..13] = 0x00
        buf[14] = (timerBits and 0xFF).toByte()
        buf[15] = (cal.get(Calendar.HOUR_OF_DAY) and 0xFF).toByte()
        buf[16] = (cal.get(Calendar.MINUTE) and 0xFF).toByte()
        // buf[17..19] = 0x00
        return buf
    }

    fun packetFull(sid: String) = buildPacket(sid, CTRL_NORMAL, 128, 13, 0)
    fun packetOff(sid: String) = buildPacket(sid, CTRL_NORMAL, 13, 255, 0)
    fun packetWhite(sid: String) = buildPacket(sid, CTRL_NORMAL, 13, 13, 0)
    fun packetWarm(sid: String) = buildPacket(sid, CTRL_NORMAL, 230, pctToLight(70), 0)
    fun packetDim(sid: String) = buildPacket(sid, CTRL_NORMAL, 230, 230, 0)
    fun packetNight(sid: String, level: Int = 1) =
        buildPacket(sid, CTRL_NORMAL, 13, 255, level.coerceIn(1, 10))

    fun packetSet(sid: String, brightness: Int, warmth: Int) =
        buildPacket(sid, CTRL_NORMAL, pctToColor(warmth), pctToLight(brightness), 0)

    fun packetTimer(sid: String, timerBits: Int) =
        buildPacket(sid, CTRL_TIMER, 0, 0, 0, timerBits)
}
