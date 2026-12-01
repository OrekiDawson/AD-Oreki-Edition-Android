package kajfosz.antimatterdimensions.oreki

import kajfosz.antimatterdimensions.player.Player

/** 与 Web 阶段倍率候选保持一致。 */
object OrekiGamePace {
    const val DEFAULT_SPEED: Double = 40.0
    const val POST_INFINITY_SPEED: Double = 500.0
    const val POST_BREAK_SPEED: Double = 40.0
    const val POST_ETERNITY_SPEED: Double = 7.0
    const val POST_REALITY_SPEED: Double = 6000.0
    const val MAX_SPEED: Double = 100000.0

    @JvmStatic
    fun defaultSpeed(): Double = DEFAULT_SPEED

    @JvmStatic
    fun isValidStoredSpeed(value: Float): Boolean = value.isFinite() && value > 0f

    internal fun currentStageSpeed(): Double? {
        val player = Player.a ?: return null
        if (player.P().compareTo(0) > 0) return POST_REALITY_SPEED
        if (player.f() > 0) return POST_ETERNITY_SPEED
        val hasInfinity = player.C().compareTo(0) > 0
        return stageTargetSpeed(hasInfinity, GameApi.isBroken(), false, false)
    }

    /**
     * 基于真实游戏阶段的默认速度目标；null 表示状态不可读，调用方必须不写。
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
    ): Double? = when {
        hasReality == null || hasEternity == null || hasInfinity == null || broken == null -> null
        hasReality -> POST_REALITY_SPEED
        hasEternity -> POST_ETERNITY_SPEED
        broken -> POST_BREAK_SPEED
        hasInfinity -> POST_INFINITY_SPEED
        else -> DEFAULT_SPEED
    }
}
