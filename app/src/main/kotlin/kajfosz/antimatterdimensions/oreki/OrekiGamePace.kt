package kajfosz.antimatterdimensions.oreki

import kajfosz.antimatterdimensions.player.Player

/** Android 阶段倍率沿用 R132 的校准候选。 */
object OrekiGamePace {
    const val DEFAULT_SPEED: Double = 500.0
    const val POST_INFINITY_PRE_BREAK_SPEED: Double = 1800.0
    const val POST_BREAK_SPEED: Double = 70.0
    const val POST_REALITY_SPEED: Double = 3000.0
    const val MAX_SPEED: Double = 100000.0

    @JvmStatic
    fun defaultSpeed(): Double = DEFAULT_SPEED

    @JvmStatic
    fun isValidStoredSpeed(value: Float): Boolean = value.isFinite() && value > 0f

    internal fun currentStageSpeed(): Double? {
        val player = Player.a ?: return null
        if (player.P().compareTo(0) > 0) return POST_REALITY_SPEED
        val postBreak = player.m() || player.f() > 0 || player.x().compareTo(0) > 0
        val hasInfinity = postBreak || player.C().compareTo(0) > 0 || player.D().compareTo(0) > 0
        return stageTargetSpeed(hasInfinity, postBreak, false)
    }

    /**
     * 基于真实游戏阶段的默认速度目标；null 表示状态不可读，调用方必须不写。
     *
     * 不读取墙钟，也不改变解锁条件：无限→Break→Reality 的真实进度决定速度档，
     * 让前期保留理解与体验时间，而现实后继续使用原高效速度。
     */
    @JvmStatic
    @JvmOverloads
    fun stageTargetSpeed(
        hasInfinity: Boolean?,
        broken: Boolean?,
        hasReality: Boolean?,
        normalChallengeCurrent: Int? = null,
    ): Double? = when {
        hasReality == null || hasInfinity == null || broken == null -> null
        hasReality -> POST_REALITY_SPEED
        !hasInfinity -> DEFAULT_SPEED
        !broken -> POST_INFINITY_PRE_BREAK_SPEED
        else -> POST_BREAK_SPEED
    }
}
