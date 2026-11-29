package kajfosz.antimatterdimensions.oreki

import android.util.Log

/**
 * [R96] 智能大坍缩决策：阶段感知、目标驱动的「按需结算」。
 *
 * 玩家反馈：自动大坍缩在大部分时间只是打断成长。这里把「要不要坍缩」从
 * 固定节奏改成按真实目标判断；所有判据都来自原版真实状态（挑战 / ID 解锁门槛 /
 * 永恒前判据 / 已 Break），不写游戏内时间点、不以「重置了几次」作为性能依据。
 *
 * 规则优先级（与指令一致，[R96] 起按真实目标排序）：
 *   1. 挑战运行中 → 一律放行（挑战结算不能被普通收益策略拦截）
 *   2. 未 Break → 放行（坍缩是攒 IP 的唯一入口）
 *   3. 已进入永恒层 → 放行（由阶段层管理节奏）
 *   4. 首次永恒前：
 *      a. `canEternity` 为真（maxIP 已达永恒门槛）→ 放行，立刻让原版结算永恒；
 *      b. 一次坍缩至少让 IP 涨 10 倍 → 放行（`ip-jump`，**优先于等 ID 峰值**）；
 *      c. 下一个未解锁无限维度的反物质峰值已达标 → 放行（解锁不会被坍缩破坏）；
 *      d. IP 已够、只差反物质峰值 → 等待（带上限，防死锁）；
 *      e. 全部维度已解锁/已购买后收益仍不足 → 等待反物质成长（带上限再放行一次）。
 *
 * 决策只读状态，不改任何存档字段；实际模式/间隔仍由 OrekiStageAuto 应用到原版自动器。
 */
object OrekiCrunchPolicy {
    private const val TAG = "OREKI_CRUNCH_DEC"

    /** 上一次是否放行；仅用于节流日志（状态翻转才打印）。 */
    private var lastAllowed: Boolean? = null
    private var lastReason: String? = null

    /** 每类异常只打一次堆栈，避免每帧刷屏。 */
    private val warnedErrors = HashSet<String>()

    // ------------------------------------------------------------ [R96] 等待窗口计时
    //
    // 目标驱动策略在「等待成长」时暂停坍缩，但必须带**上限**：
    // 判据一旦误判（门槛读错、阶段判断错），无限等待会把通关永久卡死。
    // 这里用真实墙钟（System.nanoTime）而不是帧数：帧率与倍速都会变。

    /** 当前连续等待开始时刻（nanoTime）；0 表示没有在等待。 */
    private var waitStartedAt: Long = 0L

    private val ETERNITY_IP_LOG10: Double = Math.log10(Double.MAX_VALUE)
    private const val ETERNITY_GROW_WAIT_NS: Long = 300_000_000_000L

    /**
     * ID 峰值等待上限。
     *
     * [R101 修复] 原为 15 分钟。实测缺陷：策略在 `id-peak-wait`（暂停，写 TIME/3600）
     * 与 `id-peak-reached`（放行）之间反复翻转，而暂停上限长达 15 分钟 ⇒
     * **每 15 分钟只有十几秒在真正坍缩**，IP 因此冻结在 1e198，
     * 首次永恒门槛 1.797e308 永远达不到（长跑 17 分钟实测 maxAM 1e18567 但 infinities 恒 108）。
     *
     * 收紧到 60 秒：既保留「为 ID 峰值多攒一点」的意图，又保证
     * **任意 60 秒窗口内至少发生一次真实坍缩**，IP 不会长期停摆。
     */
    private const val PEAK_WAIT_LIMIT_NS: Long = 60_000_000_000L

    /** 收益等待上限：3 分钟（一次「收益 ≥ 10 倍 IP」的成长周期远短于此）。 */
    private const val GAIN_WAIT_LIMIT_NS: Long = 180_000_000_000L

    /**
     * 永恒层「让维度长起来」的等待上限：10 分钟。
     *
     * 永恒层不再无条件坍缩（见 evaluate() 内注释）；若维度数量/星系在 10 分钟内
     * 仍无起色（判据误判或真的卡住），到点仍放行一次，避免把 IP/EP 循环永久按住。
     */
    private const val ETERNITY_GROW_WAIT_LIMIT_NS: Long = 2_400_000_000_000L

    /**
     * [R99] 永恒层「成长窗口」自适应起点（秒）。
     *
     * 实测缺陷（R99 接手存档 bigE=1 / EP=6 / IP=6.46e157，×10000）：
     * 固定 30 秒窗口下 `maxAM` 冻在 1.587e24321，`thisEternity.maxAM` 冻在 2.834e25240，
     * 每次坍缩只加约 1.5e154 IP（相对余额 2.3e-4 倍），而第 2 次永恒要求
     * `maxIP ≥ 1.797e308` ⇒ 实测 60 秒只涨 0.02%，永久卡死。
     *
     * 根因是「窗口固定」本身：反物质在 30 秒内只长到 e24321，坍缩立刻把它清空，
     * 峰值永远停在同一个量级 ⇒ 单次坍缩收益恒定 ⇒ maxIP 不可能到 1.797e308。
     * 这里改为**自适应扩张**：窗口结束若 IP 没有翻倍，就把窗口翻倍（上限见下），
     * 让反物质真正长起来；一旦某次结算让 IP 翻倍以上，窗口立即回到起点。
     * 全部判定读原版真实状态，不改存档、不伪造资源。
     */
    // [R116-02-01] 真新档实测：60 秒窗口内反物质只长到 maxAM≈e1050（IP +35 数量级），
    // 到 1.8e308 需要 maxAM≈e9240 ⇒ 约 500-600 秒真实成长。起始窗口直接给 600 秒，
    // 让「一次坍缩 = 一次跨过永恒门槛」，而不是 60 秒一次慢慢爬（R114-01 通关路径等价）。
    private const val ETERNITY_GROW_START_SECONDS: Double = 600.0

    /** 成长窗口上限（秒）：30 分钟真墙钟；配合 2.4e12ns 的等待上限兜底。 */
    private const val ETERNITY_GROW_MAX_SECONDS: Double = 1800.0

    /** IP 翻倍判据（log10(2)）。 */
    private const val IP_DOUBLE_LOG10: Double = 0.3010299956639812

    /** 当前成长窗口（秒）；跨帧保留，成功跃升后回落到起点。 */
    private var eternityGrowSeconds: Double = ETERNITY_GROW_START_SECONDS


    /** 上一次窗口结算时的 IP log10；用于判断这一窗口是否「值得」。 */
    private var lastCycleIpLog10: Double? = null

    /** 上次永恒层周期结算/收益结算的时刻（nanoTime）；0 = 未初始化。 */
    private var lastEternityCycleAt: Long = 0L

    /** [R116-01 P0] canEternity hold 的上限：超时仍无结算就放行一次增长，避免无限停滞。 */
    private const val ETERNITY_HOLD_MAX_MS = 180_000L
    @Volatile private var eternityHoldStartedAt: Long = 0L

    /** [R99] 当前永恒层成长窗口（秒），供 `OrekiStageAuto` 写入坍缩间隔。 */
    @JvmStatic
    fun eternityWaitSeconds(): Double = eternityGrowSeconds

    /**
     * 挑战完成或现实重置使 Break 丢失，但当前坍缩投影已远超恢复
     * Break 所需的 32767 IP 时，不应继续空等完整的永恒成长窗口。
     *
     * 实际运行证据：EC3 完成后投影 `ipGainLog=16.31`，仍等待固定 600 秒窗口，
     * 每次挑战切换被额外拉长约 4～6 分钟。这里仍要求原版 `canBigCrunch()`、
     * 不在挑战中且不处于可永恒 hold；只提前“目标已经足够”的真实结算。
     */
    const val BREAK_RECOVERY_IP_LOG10: Double = 6.0

    @JvmStatic
    fun shouldSettleBreakRecovery(
        hasReachedEternityOrReality: Boolean,
        broken: Boolean,
        inChallenge: Boolean,
        canBigCrunch: Boolean,
        canEternity: Boolean,
        gainedIpLog10: Double?,
    ): Boolean =
        hasReachedEternityOrReality &&
            !broken &&
            !inChallenge &&
            canBigCrunch &&
            !canEternity &&
            gainedIpLog10 != null &&
            gainedIpLog10 >= BREAK_RECOVERY_IP_LOG10

    /** [R99] 诊断：当前窗口与上次结算 IP 量级。 */
    @JvmStatic
    fun eternityGrowDiagnostics(): String =
        "window=" + eternityGrowSeconds + "s lastIpLog=" + lastCycleIpLog10

    data class Decision(val allow: Boolean, val reason: String)

    /**
     * [R130 P0 五修] pre-break 单次坍缩的收益门槛。
     *
     * 旧判据只要求「≥10 IP」（`gainLog >= 1.0`）：16:11/16:14 实测两次真实坍缩都恰好给
     * 10 IP（`crunch detected … ip=1.0e1`），说明只要一达到 10 IP 就立刻清空维度，
     * 反物质永远长不到能产出更大收益的量级 ⇒ 每个循环收益都是最小值，
     * 32767 IP 的 Break 门槛依然不可达（换了形式的同一个死锁）。
     *
     * 现在要求每次坍缩至少比**历史最佳单次收益**再高一个数量级
     * （`max(10 IP, best + 1.0)`），让反物质在每个循环内继续成长，
     * 收益按 10 → 100 → 1000 … 递增，Break 只需数次坍缩。
     */
    @JvmStatic
    fun preBreakRiseReason(gainLog: Double?, bestGainLog: Double?): String? {
        if (gainLog == null || gainLog.isNaN() || gainLog.isInfinite()) return null
        val floor = PRE_BREAK_MIN_GAIN_LOG10
        val target = if (bestGainLog == null || bestGainLog.isNaN() ||
            bestGainLog == Double.NEGATIVE_INFINITY || bestGainLog == Double.POSITIVE_INFINITY
        ) {
            floor
        } else {
            // [R130 P0 七修] 门槛从「+1.0 dex（10 倍）」降到「+0.3 dex（约 2 倍）」：
            // 反物质上限 1.8e308，单次收益由 IP 乘数升级决定，10 IP 只能买到约 8 倍增益，
            // 要求 10 倍会在上限处永久 deny。2 倍既保证每次坍缩都有真实提升，又能按
            // 10→20→40… 的节奏推进到 32767 IP。
            kotlin.math.max(floor, bestGainLog + PRE_BREAK_RISE_STEP_LOG10)
        }
        return if (gainLog >= target) "pre-break-rise" else null
    }

    /** pre-break 单次坍缩的绝对收益下限：log10(IP) ≥ 1 即至少 10 IP。 */
    private const val PRE_BREAK_MIN_GAIN_LOG10: Double = 1.0

    /** pre-break 单次收益相对历史最佳的提升步长（0.3 dex ≈ 2 倍）。 */
    private const val PRE_BREAK_RISE_STEP_LOG10: Double = 0.3

    /** 反物质上限 log10(1.8e308)；到顶后收益已最大，继续等待没有意义。 */
    private const val AM_CAP_LOG10: Double = 308.2

    /** 历史最佳单次坍缩收益（log10 IP）；0 = 尚未坍缩。 */
    @Volatile private var preBreakBestGainLog: Double = 0.0

    /** pre-break 零收益自适应窗口：起始 60 秒，上限 900 秒。 */
    private const val PRE_BREAK_WAIT_START_NS: Long = 60_000_000_000L
    private const val PRE_BREAK_WAIT_MAX_NS: Long = 900_000_000_000L

    /** [R130 P0 四修] 放行保持窗口：一次放行后至少保持这么久，避免同一帧的第二次
     *  评估立刻改判等待，把 autobuyer 又按回暂停、放行永远换不来真实结算。
     *  取 8 秒 ≥ 原版「时间」模式 5 秒间隔，保证放行后 autobuyer 至少有一次触发机会。 */
    private const val PRE_BREAK_ALLOW_HOLD_NS: Long = 8_000_000_000L

    @Volatile private var preBreakWindowNs: Long = PRE_BREAK_WAIT_START_NS

    /** 上次放行时的 IP 量级；用于识别「放行但零收益」并延长窗口。 */
    private var preBreakLastIpLog: Double? = null

    /** 上次放行时刻（nanoTime）；0 = 尚未放行。 */
    private var preBreakLastAllowAt: Long = 0L

    /** 放行保持截止时刻（nanoTime）；此期间重复评估仍返回放行。 */
    @Volatile private var preBreakHoldUntilNs: Long = 0L

    /** 放行保持是否仍有效；纯函数便于单测固定。 */
    @JvmStatic
    fun preBreakHoldActive(holdUntilNs: Long, nowNs: Long): Boolean =
        holdUntilNs > 0L && nowNs < holdUntilNs

    /**
     * [R130 P0 六修 / Kody·medium] pre-break 硬超时判据：窗口已到期且投影仍读不到时放行一次，
     * 防止 `gainLog == null` 造成永久 deny（永远不再有真实坍缩）。纯函数便于单测。
     */
    @JvmStatic
    fun preBreakTimeoutAllow(gainLog: Double?, elapsedNs: Long, windowNs: Long): Boolean =
        (gainLog == null || gainLog.isNaN()) && elapsedNs >= windowNs

    /**
     * [R130 P0 六修 / Kody·medium] 供 `OrekiStageAuto` 接管分支使用的 pre-break 窗口毫秒数。
     *
     * 之前接管分支写死 `PRE_BREAK_CRUNCH_SECONDS = 60.0` 并在策略评估前 `return`，
     * 本文件的 `preBreakWindowNs` 在生产路径上从未生效（Kody 指出，实测吻合：
     * 坍缩恒约 50~60 秒一次）。现在两端共用同一窗口，策略窗口才是真正生效的那一个。
     */
    @JvmStatic
    fun preBreakWindowMs(): Long = (preBreakWindowNs / 1_000_000L).coerceAtLeast(60_000L)

    @JvmStatic
    fun decide(): Decision {
        val decision = try {
            evaluate()
        } catch (error: Throwable) {
            // fail-closed：判据异常时不允许额外重置，避免误伤成长窗口
            if (warnedErrors.add(error.javaClass.simpleName)) {
                Log.w(TAG, "decide error", error)
            }
            Decision(false, "exception:" + error.javaClass.simpleName)
        }
        logOnChange(decision)
        return decision
    }

    /**
     * [R116-01 P0] 是否已经完成过至少一次现实（`Player.realities > 0`）。
     *
     * 只读原版真实字段；读不到返回 false（fail-closed，退回改动前的行为）。
     * 用途：区分「真新档首次永恒之前」与「现实循环内的本现实 EP=0」——
     * 后者同样满足 `eternitiesZero()`，但绝不能按新档爬坡策略高频坍缩。
     */
    private fun hasReality(): Boolean {
        val realities = GameApi.realitiesValue()
        if (realities == null) {
            // fail-safe：读不到 realities 时按「已进入现实循环」处理，走永恒层收益驱动。
            // 新档走该分支不会死锁（仍会等待 maxAM 成长后放行），而退回高频坍缩分支
            // 正是本类要修的死锁路径，因此这里不能 fail-closed。
            logReadFailure("hasReality", "realities=null")
            return true
        }
        val cmp = GameApi.compareToDouble(realities, 0.0)
        if (cmp == null) {
            logReadFailure("hasReality", "compareToDouble=null realities=" + realities)
            return true
        }
        return cmp > 0
    }

    /** 读取失败限频日志：区分「API 读不到」与「值不达标」，便于线上排查。 */
    private fun logReadFailure(where: String, detail: String) {
        val now = System.nanoTime()
        if (now - lastReadFailureAt < 30_000_000_000L) return
        lastReadFailureAt = now
        Log.w(TAG, "read-failure " + where + " " + detail)
    }

    @Volatile private var lastReadFailureAt: Long = 0L

    private fun evaluate(): Decision {
        if (GameApi.inAnyChallenge()) {
            return Decision(true, "challenge-running")
        }
        // [R116-02-01 真新档实测修复] 永恒层必须跳过 pre-* 快路径：
        // Reality 会重置 Break（isBroken=false），于是 pre-infinity / pre-break-ip
        // 每帧无条件放行，实测 272 秒内 infinities +3000 万，把 600 秒成长窗口架空，
        // Reality 后 IP 只有约 2.5 数量级/分钟。
        // [R116-03-02 失败安全] realities 读取失败时按「已在永恒层」处理，
        // 否则会退回 pre-infinity / pre-break-ip 的每帧放行分支（R116-02 已观测到该路径清空 maxAM）。
        val realitiesCmp = GameApi.compareToDouble(GameApi.realitiesValue(), 0.0)
        val inEternityLayer = !OrekiStageAuto.eternitiesZero() ||
            realitiesCmp == null || realitiesCmp > 0
        if (!inEternityLayer && !GameApi.hasInfinity()) {
            return Decision(true, "pre-infinity")
        }
        if (!inEternityLayer && !GameApi.isBroken()) {
            // [R130 P0 真新档实测修复] 原为无条件放行（pre-break-ip）。
            // 14:33 新档实测：坍缩每约 30 秒触发一次，反物质峰值只长到 e183，
            // 单次 gainedInfinityPoints 投影 ≈ 1（IP 停在 1.0e0，infinities 1→4），
            // 而 Break 需要 32767 IP（BREAK_RECOVERY_IP_LOG10=6.0 对应门槛）。
            // 坍缩按「攒 IP 的唯一入口」放行 ⇒ 每次都在峰值远未长起来时清空维度，
            // maxAM 永远停在同一量级 ⇒ IP 不可能涨到 Break 门槛，形成 pre-break 死锁。
            // 改为与后续分支一致的收益驱动：一次坍缩至少让 IP 涨一个数量级才放行；
            // 否则按住让反物质成长，并保留 60 秒上限，保证任意窗口内至少一次真实结算。
            // [R130 P0 二修] IP 为 0 时 `log10(IP)=-inf` 会让 gainVersusIp() 恒为 +inf，
            // 实测 15:00:14 仍放行一次却在 15:01 保持 ip=0.0e0（投影高估、真实收益 0）。
            // 因此 pre-break 用绝对下限：投影必须 ≥10 IP（gainLog≥1.0），
            // 且已有 IP 时仍要求相对涨一个数量级，避免回到“每拍清空”的老路径。
            val gainLog = GameApi.log10BigDouble(GameApi.gainedInfinityPoints())
            val ipNow = GameApi.currencyValue(GameApi.ipCurrency())
            val ipLog = if (ipNow == null) null else GameApi.log10BigDouble(ipNow)
            // [R130 P0 三修] 投影仍可能高估：15:19:49 放行 `pre-break-ip-jump` 后，
            // 15:20:55 EDP_FRAME 仍 `inf=1.0e0 ip=0.0e0`（实际收益 0）。
            // 因此加入「实测零收益自适应窗口」：每次放行记录当时的 IP 量级，
            // 若窗口结束后 IP 没有增加，就把窗口翻倍（60s → 120s → … → 900s），
            // 直到反物质真正长到能产出 IP 的量级；一旦观察到 IP 增长即回到 60s。
            // 判据本身仍为纯函数，可在单测中固定。
            val nowNs = System.nanoTime()
            // [R130 P0 四修] 放行保持：同一帧/相邻 tick 的重复评估不得把刚给出的放行改判等待，
            // 否则 OrekiStageAuto 立刻重新暂停 autobuyer，放行永远换不来真实结算。
            // 实测 15:57:11 allow=true 后 30ms 内 allow=false，IP 仍为 0.0e0。
            if (preBreakHoldActive(preBreakHoldUntilNs, nowNs)) {
                return Decision(true, "pre-break-hold")
            }
            if (preBreakLastIpLog != null && ipLog != null &&
                ipLog > preBreakLastIpLog!!
            ) {
                // 上一轮放行确实带来了 IP 增长 → 回到起始窗口
                preBreakWindowNs = PRE_BREAK_WAIT_START_NS
            }
            preBreakLastIpLog = ipLog
            // [R130 P0 七修] 反物质到顶即放行：上限 1.8e308 之后收益已经最大，
            // 再等下去既不会更长、也会让原版在 `amAtCap && break=false` 时隐藏正文。
            // 六修真机（17:15:06）就出现过 maxAMlog≈268 仍 deny、只能靠兜底结算的形态。
            val maxAMLog = GameApi.log10BigDouble(GameApi.thisInfinityMaxAM())
            if (maxAMLog != null && maxAMLog >= AM_CAP_LOG10) {
                preBreakLastAllowAt = nowNs
                preBreakHoldUntilNs = nowNs + PRE_BREAK_ALLOW_HOLD_NS
                return Decision(true, "pre-break-am-cap")
            }
            val riseReason = preBreakRiseReason(gainLog, preBreakBestGainLog)
            val elapsed = if (preBreakLastAllowAt == 0L) Long.MAX_VALUE else nowNs - preBreakLastAllowAt
            if (elapsed >= preBreakWindowNs) {
                if (riseReason != null) {
                    preBreakBestGainLog = gainLog!!
                    preBreakLastAllowAt = nowNs
                    preBreakHoldUntilNs = nowNs + PRE_BREAK_ALLOW_HOLD_NS
                    return Decision(true, riseReason)
                }
                // [R130 P0 六修 / Kody·medium] 硬超时：投影读不到（gainLog==null）时收益判据恒为
                // null，而相对判据在 IP 量级接近上限后永不满足 ⇒ 会永久 deny、再无真实坍缩。
                // 窗口到期且确实读不到收益时先放行一次真实结算，并把窗口回到起点，避免无限放大。
                if (preBreakTimeoutAllow(gainLog, elapsed, preBreakWindowNs)) {
                    preBreakLastAllowAt = nowNs
                    preBreakHoldUntilNs = nowNs + PRE_BREAK_ALLOW_HOLD_NS
                    preBreakWindowNs = PRE_BREAK_WAIT_START_NS
                    return Decision(true, "pre-break-grow-timeout")
                }
                // 窗口到期且收益确有提升（>2 倍）时接受一次，避免长期零结算；
                // 完全没有提升则延长窗口，让反物质继续长。
                if (preBreakLastAllowAt != 0L && gainLog != null &&
                    gainLog > preBreakBestGainLog + 0.3
                ) {
                    preBreakBestGainLog = gainLog
                    preBreakLastAllowAt = nowNs
                    preBreakHoldUntilNs = nowNs + PRE_BREAK_ALLOW_HOLD_NS
                    return Decision(true, "pre-break-window-rise")
                }
                if (preBreakLastAllowAt != 0L) {
                    preBreakWindowNs = kotlin.math.min(
                        preBreakWindowNs * 2L,
                        PRE_BREAK_WAIT_MAX_NS
                    )
                    preBreakLastAllowAt = nowNs
                }
            }
            return Decision(false, "pre-break-grow")
        }
        // [R96 第四轮] 永恒层（首次永恒后、膨胀前）**不再无条件放行**。
        //
        // 实测缺陷（bigE=3、EP=2.16）：无条件 allow ⇒ 坍缩按 TIME/5s 节奏持续重置维度，
        // 高倍速下几乎每帧一次（实测 `infinities` 达 1e7.85）⇒ 第八维度的「数量」永远
        // 长不起来 ⇒ 星系/维度提升这些「按维度数量递增」的门槛永远达不到 ⇒ 生产乘数停滞：
        // maxIP 平台 1e593（10× ET 门槛要 1e804）、星系 111 与维度提升 1253 十分钟零增长、
        // maxAM 平台 1e124044、首个永恒升级（5 EP）永远买不起。
        // 现在与首次永恒前共用同一套收益驱动：只有「一次坍缩至少让 IP 涨 10 倍」才结算，
        // 否则按住让维度/星系长起来；永恒门槛达标时也放行一次，保证 EP 循环不断。
        // [R116-01 P0] 现实重置会把 EP / 永恒升级 / bigEternities 真实清零，但存档已经
        // 进入过现实循环，并不是「真新档首次永恒之前」。旧实现只用 eternitiesZero()
        // 判定，现实后的存档因此被误判成新档爬坡，落入下面的首次永恒目标驱动分支：
        // 高频坍缩让 thisInfinity.maxAM 来不及成长，单次 gainedInfinityPoints 极小，
        // IP 冻结在 1e112 量级、canEternity 永不成立 ⇒ 永恒链永久停摆。
        // 真机证据：R115-01 的 180 分钟真新档长跑中，realities 在首次现实后长时间不再增长，
        // 终态 eternities=0 / EP=0 / IP 停在 1e112 量级；而同期同基线、在重置前已积累
        // 大量本现实永恒的 R114-01 跑次可以通关。完整时间线与 APK 身份见 PR 描述与
        // reports/R115-01/（源码注释不固化一次性证据）。
        // 因此：只要 realities > 0，就按永恒层收益驱动（等待 maxAM 成长 / 一次坍缩值得才放行）。
        if (!OrekiStageAuto.eternitiesZero() || hasReality()) {
            // [R101 P0] 用户原档：autoBig TIME=60×10000 时旧 ip-jump 每 5 秒放行，
            // 反复重置 IP/maxIP。未达到 canEternity 时，只有原版投影
            // gainedInfinityPoints() 达到 1.797e308 才放行；否则等待 maxAM 成长。
            // [R116-02-01] hold 只在「当前 IP 已到 1.8e308」时生效：canEternity 读的是
            // maxIP 记录（跨 eternity），reality 后 IP 重置为 0 时它仍可能为真，若此时 hold
            // 会与 eternity-ip-ready 每 300ms 交替（实测 interval 在 5/3600 间抖动、
            // autobuyer 每秒约 1.3 次坍缩、maxAM 无法成长），IP 增速反而被压制。
            if (GameApi.canEternity() && (GameApi.log10BigDouble(GameApi.infinityPoints()) ?: 0.0) >= ETERNITY_IP_LOG10) {
                // [R116-01 P0] canEternity 为真且 IP 已达标时**不得放行坍缩**：一次坍缩会立刻
                // 把 IP 重置，门禁在下一帧就看不到资格。hold 有 180s 上限（Codex P1），
                // 避免自动永恒被关闭或 EP 门槛拒绝时无限停滞。
                val holdNow = android.os.SystemClock.elapsedRealtime()
                if (eternityHoldStartedAt == 0L) eternityHoldStartedAt = holdNow
                if (holdNow - eternityHoldStartedAt < ETERNITY_HOLD_MAX_MS) {
                    return Decision(false, "eternity-hold")
                }
                eternityHoldStartedAt = 0L
                return Decision(true, "eternity-hold-timeout")
            }
            eternityHoldStartedAt = 0L
            // [R116-02-01 简化] autobuyer 保持 active，由 TIME interval 决定结算节奏。
            // [待 3.21 核对] 「pause 期间 autobuyer 不计时」「TIME interval 以真实秒计」目前是
            // 推断 + 旧包实测混合结论；尚未在官方 3.21 包上逐字段核对 auto.bigCrunch 的
            // mode/time/interval 语义。若基线语义不同，本策略仍需再次调整，见 Issue #163。
            return Decision(true, "eternity-window")
            // [R116-02-01 修复] 投影与 gainVersusIp() 都基于 gainedInfinityPoints() 的投影值，
            // 而该投影在高频坍缩下可达 e1.2e6、实际单次结算只涨几十个数量级（实测）。
            // 只要投影 ≥ 门槛就会每帧放行，等于让 autobuyer 永久高频运行、600 秒窗口失效
            // （实测 infinities 每秒 +100 万、IP 只涨 0.3 数量级/秒）。
            // 因此永恒层不再用任何投影值放行，统一由下面的「自适应成长窗口」控制：
            // 窗口内一律等待，到期才放行一帧让 autobuyer 真正结算一次。
            // [R99] 自适应成长窗口（替代固定 30 秒周期）。
            //
            // 固定 30 秒时反物质每次只长到 e24321 就被清空 ⇒ 单次坍缩收益恒定
            // （实测 ~1.5e154 IP，相对余额 2.3e-4 倍）⇒ maxIP 永久停在 6.46e157，
            // 而第 2 次永恒需要 1.797e308。窗口必须随「没长起来」而扩张：
            //   60s → 120s → 240s → 480s → 960s → 1800s（上限）
            // 每次窗口结算时比较 IP 量级，翻倍以上就回到 60s。
            val nowNs = System.nanoTime()
            if (lastEternityCycleAt == 0L) {
                lastEternityCycleAt = nowNs
            }
            val windowNs = (eternityGrowSeconds * 1_000_000_000.0).toLong()
            if (nowNs - lastEternityCycleAt >= windowNs) {
                val ipNow = GameApi.currencyValue(GameApi.ipCurrency())
                val ipLog = if (ipNow == null) null else GameApi.log10BigDouble(ipNow)
                val previous = lastCycleIpLog10
                lastCycleIpLog10 = ipLog
                lastEternityCycleAt = nowNs
                waitStartedAt = 0L
                val doubled = previous != null && ipLog != null && (ipLog - previous) >= IP_DOUBLE_LOG10
                if (doubled) {
                    if (eternityGrowSeconds > ETERNITY_GROW_START_SECONDS) {
                        eternityGrowSeconds = ETERNITY_GROW_START_SECONDS
                    }
                } else if (eternityGrowSeconds < ETERNITY_GROW_MAX_SECONDS) {
                    eternityGrowSeconds = kotlin.math.min(
                        eternityGrowSeconds * 2.0,
                        ETERNITY_GROW_MAX_SECONDS
                    )
                }
                Log.i(
                    TAG,
                    "eternity window settle ipLog=" + ipLog + " prev=" + previous +
                        " doubled=" + doubled + " next=" + eternityGrowSeconds + "s"
                )
                return Decision(true, "eternity-cycle")
            }
            return waitWithin("eternity-grow", ETERNITY_GROW_WAIT_LIMIT_NS)
        }

        // ---------------------------------------------------- [R96] 首次永恒目标驱动
        //
        // 此前策略在「下一个未解锁维度」阶段**一律等待峰值**，实测（IP 1e145 冻结 46 分钟）
        // 会在反物质成长变慢时把 IP 增长完全停住 —— 而首次永恒要求的是
        // `thisEternity.maxIP ≥ eternityGoal(1.797e308)`，只等峰值永远到不了。
        // 现在按「这一拍坍缩值不值得」排序，全部读原版真实状态。

        // 1) 已经够永恒：暂停坍缩，让原版 canEternity + 自动永恒在下一帧完成结算。
        //    放行坍缩会把 IP 立刻重置，门禁与 180s 驻留都会错过资格（R116-01 实测）。
        if (GameApi.canEternity()) {
            // 首永恒前同样 hold，但保留 180s 上限，避免门禁不结算时永久停滞（Codex P1）。
            val holdNow = android.os.SystemClock.elapsedRealtime()
            if (eternityHoldStartedAt == 0L) eternityHoldStartedAt = holdNow
            if (holdNow - eternityHoldStartedAt < ETERNITY_HOLD_MAX_MS) {
                return Decision(false, "eternity-hold")
            }
            eternityHoldStartedAt = 0L
            return Decision(true, "eternity-hold-timeout")
        }
        eternityHoldStartedAt = 0L

        // 2) 下一次坍缩至少让 IP 涨一个数量级 → 立刻结算，保持 IP 增长循环。
        //    这一条必须排在「等 ID 峰值」之前：实测 ID6→ID7 的峰值要 +8141 指数
        //    （当前 AM 增长速度 ~1.3 指数/秒 ⇒ 1.7 小时），等峰值等于放弃 IP 增长；
        //    而「收益 ≥ 10 倍 IP」的循环每约 4~10 分钟就能让 IP 涨一个量级。
        val leap = gainVersusIp()
        if (leap != null && leap >= 1.0) {
            waitStartedAt = 0L
            return Decision(true, "ip-jump")
        }

        // 3) 有未解锁维度时，为它的反物质峰值保护窗口（带 15 分钟上限防死锁）。
        val pending = nextLockedDimension()
        if (pending != null) {
            val id = pending.tier
            val peakRequirement = pending.peakRequirement
            val ipRequirement = pending.ipRequirement
            val ipReady = compareVersus(id, ipRequirement)
            val peakReady = compareVersus(id, peakRequirement)
            if (peakReady != null && peakReady >= 0) {
                // 峰值已达标，随时可解锁；继续坍缩没有坏处
                waitStartedAt = 0L
                return Decision(true, "id-peak-reached")
            }
            if (ipReady != null && ipReady >= 0) {
                // IP 够了，只差反物质峰值 → 此刻坍缩就是破坏窗口（带 15 分钟上限防死锁）
                return waitWithin("id-peak-wait", PEAK_WAIT_LIMIT_NS)
            }
            waitStartedAt = 0L
            return Decision(true, "id-ip-farm")
        }

        // 4) 全部维度已解锁/已购买、收益还不够：让反物质继续成长（带 3 分钟上限防死锁）。
        return waitWithin("gain-wait", GAIN_WAIT_LIMIT_NS)
    }

    /**
     * 等待窗口：允许暂停、但超过 [limitNs] 必须放行一次，避免判据误判导致永久停摆。
     * 返回 Decision(false, reason) 或 Decision(true, "stall-<reason>")。
     */
    private fun waitWithin(reason: String, limitNs: Long): Decision {
        val now = System.nanoTime()
        if (waitStartedAt == 0L) {
            waitStartedAt = now
        } else if (now - waitStartedAt >= limitNs) {
            waitStartedAt = 0L
            return Decision(true, "stall-" + reason)
        }
        return Decision(false, reason)
    }

    /**
     * `log10(gainedInfinityPoints / IP)`：一次坍缩相对当前 IP 余额的数量级。
     * 返回 null 表示读不到（调用方按「不够」处理，等上限兜底）。
     */
    private fun gainVersusIp(): Double? {
        val gainLog = GameApi.log10BigDouble(GameApi.gainedInfinityPoints()) ?: return null
        val ip = GameApi.currencyValue(GameApi.ipCurrency()) ?: return null
        val ipLog = GameApi.log10BigDouble(ip) ?: return null
        return gainLog - ipLog
    }

    /**
     * 目标维度门槛载体。不要用 kotlin.Triple：3.21 的 APK 被 R8 裁剪过 stdlib，
     * 运行时 kotlin/Triple.<init>(Object,Object,Object) 不存在 -> NoSuchMethodError，
     * 决策 fail-closed 会把坍缩永久暂停（实测 IP 冻在 1e145、永恒不可达）。
     */
    private class LockedDimension(val tier: Int, val peakRequirement: Any, val ipRequirement: Any?)

    /**
     * 找出「下一个未解锁的无限维度」及其反物质门槛。
     * 返回 (tier, peakRequirement, ipRequirement)，任一读取失败返回 null。
     */
    private fun nextLockedDimension(): LockedDimension? {
        for (tier in 1..8) {
            val id = GameApi.infinityDimension(tier) ?: return null
            if (GameApi.idUnlocked(id)) continue
            val peak = GameApi.idRequirement(id) ?: return null
            return LockedDimension(tier, peak, GameApi.idIpRequirement(id))
        }
        return null
    }

    /** 比较 id 的反物质峰值与门槛，返回 -1 / 0 / 1；读不到返回 null。 */
    private fun compareVersus(id: Any, requirement: Any?): Int? {
        if (requirement == null) return 1
        val maxAM = GameApi.thisEternityMaxAM() ?: return null
        return GameApi.compareBigDoubles(maxAM, requirement)
    }

    private fun logOnChange(decision: Decision) {
        if (decision.allow == lastAllowed && decision.reason == lastReason) return
        lastAllowed = decision.allow
        lastReason = decision.reason
        Log.i(TAG, "allow=" + decision.allow + " reason=" + decision.reason)
    }
}
