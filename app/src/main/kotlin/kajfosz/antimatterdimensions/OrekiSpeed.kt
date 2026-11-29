package kajfosz.antimatterdimensions

import android.content.Context
import kajfosz.antimatterdimensions.celestials.pelle.c
import kajfosz.antimatterdimensions.oreki.OrekiAchAudit
import kajfosz.antimatterdimensions.oreki.OrekiAutomationScheduler
import kajfosz.antimatterdimensions.oreki.OrekiGamePace
import kajfosz.antimatterdimensions.oreki.OrekiSpeedPolicy
import kajfosz.antimatterdimensions.oreki.StageAssist
import kajfosz.antimatterdimensions.player.Player

/** 游戏速度倍率、记录归一化与相关 UI 格式化。 */
object OrekiSpeed {
    private var context: Context? = null
    private var loaded = false
    private var recordsNormalized = false
    private val defaultSpeed = OrekiGamePace.defaultSpeed()
    private const val KEY_MANUAL_SPEED = "speed_multiplier"
    private const val KEY_STAGE_MODE = "speed_pacing_managed"
    private data class SpeedSettings(val stageMode: Boolean, val manualMultiplier: Double)
    @Volatile private var settings = SpeedSettings(true, defaultSpeed)

    @JvmStatic
    fun apply(delta: Double): Double {
        StageAssist.onTick()
        OrekiAchAudit.tick()
        return delta * mult()
    }

    @JvmStatic
    fun effectiveMult(): Double = if (c.q()) kotlin.math.sqrt(mult()) else mult()

    @JvmStatic
    fun format(value: Double): String {
        val integer = value.toLong()
        return if (integer.toDouble() == value) integer.toString() else value.toString()
    }

    @JvmStatic
    fun frameMs(): Long {
        var value = mult()
        if (value <= 1.0) return 25L
        value = minOf(value, 8.0)
        val frame = 25.0 / value
        return if (frame < 3.0) 3L else frame.toLong()
    }

    @JvmStatic
    fun init(context: Context?) {
        if (loaded) return
        if (context == null) return
        loaded = true
        this.context = context
        StageAssist.init(context)
        OrekiAutomationScheduler.init(context)
        try {
            val preferences = context.getSharedPreferences("oreki_prefs", 0)
            val stored = preferences.all
            val storedSpeed = stored[KEY_MANUAL_SPEED] as? Float ?: Float.NaN
            val stageMode = if (preferences.contains(KEY_STAGE_MODE)) {
                stored[KEY_STAGE_MODE] as? Boolean ?: true
            } else {
                !OrekiGamePace.isValidStoredSpeed(storedSpeed) || stored["speed_dynamic"] == 1
            }
            settings = SpeedSettings(stageMode, OrekiSpeedPolicy.sanitize(storedSpeed.toDouble()))
            recordsNormalized = preferences.getInt("records_norm", 0) == 1
        } catch (_: Exception) {
            // 配置读取失败时保留已初始化的安全默认值。
        }
    }

    @JvmStatic
    fun isDynamic(): Boolean = settings.stageMode

    fun manualMultiplier(): Double = settings.manualMultiplier

    @JvmStatic
    fun migrateBest(record: Any?) {
        if (context == null || recordsNormalized || record == null) return
        recordsNormalized = true
        persistRecordsNormalized()
        try {
            val time = record.javaClass.getField("a")
            val value = time.getDouble(record)
            if (value == Player.c || value <= 0.0) return
            val player = Player.a ?: return
            val previousMax = player.R().j().f().a
            if (previousMax <= 0.0 || value > previousMax * mult() * 0.5) {
                time.setDouble(record, unscale(value))
            }
        } catch (_: Exception) {
            // 记录对象形状不符时不写任何值，保持迁移标记已持久化的幂等语义。
        }
    }

    @JvmStatic
    fun modeLabel(): String =
        if (isDynamic()) "阶段自动" else "手动固定"

    @JvmStatic
    fun mul(left: Double, right: Double): Double {
        val value = left * right * mult()
        return if (value.isNaN()) 0.0 else value
    }

    @JvmStatic
    fun mult(): Double {
        val current = settings
        return if (current.stageMode) {
            OrekiGamePace.currentStageSpeed() ?: defaultSpeed
        } else {
            current.manualMultiplier
        }
    }

    private fun persistRecordsNormalized() {
        try {
            context?.getSharedPreferences("oreki_prefs", 0)
                ?.edit()
                ?.putInt("records_norm", 1)
                ?.apply()
        } catch (_: Exception) {
            // 下次加载会再次尝试迁移。
        }
    }

    @JvmStatic
    fun rampCount(): Int = 0

    @JvmStatic
    fun set(value: Double): Boolean {
        if (!OrekiSpeedPolicy.isValidInput(value)) return false
        updateSettings(SpeedSettings(false, value))
        return true
    }

    @JvmStatic
    fun setDynamic(enabled: Boolean): Boolean {
        updateSettings(settings.copy(stageMode = enabled))
        return true
    }

    private fun updateSettings(next: SpeedSettings) {
        settings = next
        try {
            context?.getSharedPreferences("oreki_prefs", 0)
                ?.edit()
                ?.putBoolean(KEY_STAGE_MODE, next.stageMode)
                ?.putFloat(KEY_MANUAL_SPEED, next.manualMultiplier.toFloat())
                ?.apply()
        } catch (_: Exception) {
            // 内存值已生效。
        }
    }

    @JvmStatic
    fun unscale(value: Double): Double {
        if (value.isNaN()) return value
        val multiplier = mult()
        return if (multiplier.isNaN() || multiplier.isInfinite() || multiplier <= 0.0) {
            value
        } else {
            value / multiplier
        }
    }

    @JvmStatic
    fun unscaleBy(value: Double, divisor: Double): Double =
        if (!divisor.isNaN() && divisor > 0.0) value / divisor else value

    @JvmStatic
    fun waitingText(action: String, line: String): String {
        val seconds = try {
            val waitStart = Class.forName("rq").getMethod("waitStart").invoke(null)
            ((System.currentTimeMillis() - waitStart as Long) / 1000L).coerceAtLeast(0L)
        } catch (error: ReflectiveOperationException) {
            throw IllegalStateException(error)
        }
        return "等待中：$action（第 $line 行，已等待 $seconds 秒）"
    }
}
