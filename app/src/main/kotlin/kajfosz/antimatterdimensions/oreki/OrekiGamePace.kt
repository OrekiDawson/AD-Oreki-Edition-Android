package kajfosz.antimatterdimensions.oreki

import kajfosz.antimatterdimensions.player.Player

internal class StageSpeedMemory {
    private var owner: java.lang.ref.WeakReference<Any>? = null
    private var lastSpeed = OrekiGamePace.DEFAULT_SPEED

    @Synchronized
    fun resolve(player: Any?, speed: Double?): Double {
        if (player == null || owner?.get() !== player) {
            owner = if (player == null) null else java.lang.ref.WeakReference(player)
            lastSpeed = OrekiGamePace.DEFAULT_SPEED
        }
        if (player != null && speed != null) lastSpeed = speed
        return lastSpeed
    }
}

/** 与 Web 阶段倍率候选保持一致。 */
object OrekiGamePace {
    const val DEFAULT_SPEED: Double = 32.0
    const val POST_FIRST_BOOST_SPEED: Double = 40.0
    const val POST_INFINITY_SPEED: Double = 400.0
    const val POST_BREAK_SPEED: Double = 40.0
    const val POST_ETERNITY_SPEED: Double = 7.0
    const val POST_REALITY_SPEED: Double = 6000.0
    const val MAX_SPEED: Double = 100000.0

    @JvmStatic
    fun defaultSpeed(): Double = DEFAULT_SPEED

    @JvmStatic
    fun isValidStoredSpeed(value: Float): Boolean = value.isFinite() && value > 0f

    private val speedMemory = StageSpeedMemory()

    @Synchronized
    internal fun currentStageSpeed(): Double {
        val player = try { Player.a } catch (_: Exception) { null } catch (_: LinkageError) { null }
        return speedMemory.resolve(player, readStageSpeed(player))
    }

    private fun readStageSpeed(player: Player?): Double? = try {
        if (player == null) null
        else if (player.P().compareTo(0) > 0) POST_REALITY_SPEED
        // x() is the eternity currency, including passive gains; f() counts actual resets.
        else if (player.x().compareTo(0) > 0) POST_ETERNITY_SPEED
        else {
            val broken = GameApi.isBrokenOrNull(player)
            if (broken == true) POST_BREAK_SPEED
            else if (broken == null) null
            else if (player.C().compareTo(0) > 0) POST_INFINITY_SPEED
            else stageTargetSpeed(false, false, false, false, player.u() > 0.0, player.A() > 0L)
        }
    } catch (_: Exception) {
        null
    } catch (_: LinkageError) {
        null
    }

    /**
     * 基于真实游戏阶段的默认速度目标；null 表示状态不可读。
     *
     * 不读取墙钟，也不改变解锁条件：无限、Break、永恒与现实状态决定速度档，
     * 让前期保留理解与体验时间，而现实后继续使用原高效速度。
     */
    @JvmStatic
    fun stageTargetSpeed(
        hasInfinity: Boolean?,
        broken: Boolean?,
        hasEternity: Boolean?,
        hasReality: Boolean?,
        hasBoost: Boolean?,
        hasGalaxy: Boolean?,
    ): Double? = when {
        hasReality == null -> null
        hasReality -> POST_REALITY_SPEED
        hasEternity == null -> null
        hasEternity -> POST_ETERNITY_SPEED
        broken == null -> null
        broken -> POST_BREAK_SPEED
        hasInfinity == null -> null
        hasInfinity -> POST_INFINITY_SPEED
        hasBoost == true || hasGalaxy == true -> POST_FIRST_BOOST_SPEED
        hasBoost == null || hasGalaxy == null -> null
        else -> DEFAULT_SPEED
    }
}
