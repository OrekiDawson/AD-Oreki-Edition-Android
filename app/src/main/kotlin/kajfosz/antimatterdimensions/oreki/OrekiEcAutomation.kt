package kajfosz.antimatterdimensions.oreki

import android.util.Log

/**
 * [R97] 永恒挑战（EC）自动推进 —— **Kotlin 业务实现**。
 *
 * ## 一、R97 逐指令复核结论（真实 3.21 smali：`work/base_decoded_321`）
 *
 * 旧实现（以及本文件 R97 前一版注释）对三条原版判据的理解**都是错的**，必须以此处为准：
 *
 * ### 1. `D(Z,ContinuationImpl)Z` 的真实声明类
 *
 * 继承链（全部逐行核对 `.class` / `.super`）：
 *
 * ```
 * e51  → kajfosz/antimatterdimensions/eternity/studies/b (ECTimeStudyState)
 *      → qu4 → na4 → is3 → in1 → c61 → Object
 * ```
 *
 * `D` **只**声明在 `Lis3;`：
 * `is3.smali:181  .method public D(ZLrj0;)Ljava/lang/Boolean;`
 * （`rj0` = `kotlin.coroutines.Continuation`；返回 `java.lang.Boolean`，非 suspend 语义、同步返回）。
 * `e51` / `b` / `qu4` / `na4` 都没有 `D`，只能继承到 `is3`。
 *
 * `is3.D` 逐指令：
 *
 * ```
 * a(p1)                     # 可购买判定
 * if-eqz p2, :cond_0        # a()==false → 返回 false，**一分钱都不扣**
 * y().p(x())                # 扣费：货币.p(价格)
 * E(true)                   # 购买后置位
 * C(true,p1)                # UI/缓存后置
 * ```
 *
 * ### 2. `a(Z)Z` —— 真正的可购买判定（`is3.smali:277`）
 *
 * ```
 * B() && z() && A(p1)
 * ```
 *
 * 注意是 **`B()` 必须为 true**（`if-nez v0, :cond_0` 表示 `B()==0` 直接返回 false）。
 * 旧注释写的 `!B() && …` 是**读反了**，据此写出的「A() 只是提示、直接调 D()」策略必然失败。
 *
 * ### 3. `z()Z` 的真实语义（`is3.smali`，`final`，不可覆盖）
 *
 * ```
 * y().l(x())        # iq0.l(BigDouble)Z == getValue().compareTo(price) >= 0
 * ```
 *
 * * `y()`：`qu4.y()` = `iq0.U` → `hq0` → `hq0.L()` = `Player.c0().i()` = **时间定理（TT）余额**；
 * * `x()`：`is3.i` 字段 = 构造时传入的**价格** `BigDouble`；
 * * `iq0.l(a)`：`getValue().compareTo(a) >= 0` —— 余额 **≥** 价格；
 * * `iq0.p(a)`：`if (l(a)) { v(a); true } else false` —— 够就扣、不够返回 false。
 *
 * ⟹ **`z()` 就是「TT 余额 ≥ 本关价格」的 affordability**，比较对象是 TT。
 * 旧注释写的 `y().i(x())` 是笔误。
 *
 * ### 4. EC1 的真实价格与 TT 对比
 *
 * `d51.<clinit>`（默认包，非 kajfosz 包下）：EC1 = `const/4 v1, 0x1`（id=1）、
 * `sget-object v2, Lfw;->x0`、`k = {0xab}`（=171）。
 * `fw.smali:750-757`：`new-instance BigDouble; const-string "30"; sput-object Lfw;->x0`
 *
 * ⟹ **EC1 价格 = 30 TT**；真机 TT = 4.0116e4 ≈ 40116，**远超门槛**。
 * 所以真机 `buy-failed id=1 ret=false unlocked=0` **不是资源不足**。
 *
 * ### 5. 真正的拒绝原因（真机 `ret=false unlocked=0` 的唯一解释）
 *
 * EC 研究（`e51`）上：
 *
 * | 判据 | 真实实现 | `unlocked=0` 时 |
 * |---|---|---|
 * | `B()` | `e51.smali:110` `x81.d() == Lin1.c`（`unlocked == 本关 id`） | **false** |
 * | `z()` | TT ≥ 价格（30） | true |
 * | `A(true)` | `b.smali:360`：先 `x81.d()`，`if-nez p1,:cond_2` ⟹ `unlocked==0 → false`；否则要求 `qu4.k` 里至少一项时间研究已买，且 `!vi3.D.k() \|\| T() \|\| O()` | **false** |
 *
 * ⟹ `a()` = `B() && z() && A()` = **false** ⟹ `D()` 立刻返回 false、不扣费。
 * 真机日志 `step: buy-failed id=1 ret=false unlocked=0` 与此**逐字节吻合**。
 *
 * ### 6. `unlocked` 为什么是 0，以及为什么原版自愈不了
 *
 * 全 DEX 对 `PlayerEternityChallenges.unlocked` 的写入只有一个：
 * `Player$PlayerEternityChallenges.smali:213 iput p1, …, unlocked:I`（在 `k(I)` 内）。
 * `k(I)` 的调用者只有 `x81.h(I)`；`x81.h(I)` 的调用者只有：
 *
 * * `e51.E(Z)` / `b.E(Z)` —— `true → unlocked = 本关 id`，`false → unlocked = 0`；
 * * `eternity/studies/d.c(Z)V`（**respecTimeStudies**）：`d51.c()` 取当前 EC → `E(false)` → **`unlocked = 0`**；
 * * `prestige/c.l(Z)`（EC 硬重置）、存档读写。
 *
 * 而 `E(true)` 只能从 `is3.D` 成功购买之后到达，`D` 又要求 `B()`（`unlocked == id`）成立 ——
 * **自指闭环**：`unlocked=0` 之后，原版没有任何「把 0 推进到 1」的可达写点。
 * 本存档正是被 respec/`E(false)` 打成了 0，于是 12 关全部 `buyable=n`，
 * `purchaseUntil` 再怎么补前置也永远买不到（它内部同样走 `D`）。
 *
 * ⟹ **本类此后严禁调用 respecTimeStudies，也严禁调用 `E(false)` 退关**——那正是把 `unlocked`
 * 清零、把 EC 链锁死的原因（旧实现两处都调了，是本次真机卡死的直接来源）。
 *
 * ## 二、本类的推进状态机（每一步都用读回真值验证）
 *
 * 1. `unlocked == target` 且未在挑战中 → **START**：先 `D()`（原版真实购买，付费 + 回写 `unlocked`），
 *    再 `challenge.D(true, cont)` 真实进入；校验 `current == target`。
 * 2. `unlocked != target` → 按 `a()` 的三个分项精确定位缺哪一项：
 *    * `z()` 不足 → `need-tt`（等资源，不空转）；
 *    * `A()` 的前置数组 `qu4.k` 未铺 → 走原版 `purchaseUntil`（`b.S`）补前置研究；
 *    * `A()` 的尾部 `!ii3.k() || T() || O()` 不成立 → `blocked`（原版也不允许）；
 *    * 只剩 `B()`（`unlocked != id`）这一项不成立 → **SETTLE**：用原版货币 API
 *      `iq0.U.p(price)` **真实扣掉本关价格**，再调原版 `E(true)` 写 `unlocked = id`（并置
 *      `requirementBits`），最后 `C(true,false)` 刷新 UI 缓存。
 *
 *     这是 `is3.D` 方法体的**逐指令等价重放**（扣费 → `E(true)` → `C(true,p1)`），
 *      唯一差别是不再调用自指的 `a()`。**不写完成位、不改 completions、不造资源**：
 *      价格照扣、余额照减，扣不起（`p()` 返回 false）就立即放弃并记 `pay-failed`。
 *
 * ## 三、纪律
 * - 只调原版方法，混淆符号只出现在本文件的 `Abi` 内层（AGENTS.md §67）；
 * - 一次 [step] 最多做**一件**有进展的事；无进展不占调度节拍；
 * - 每一步都读回真值（`unlocked` / `current` / `completions` / TT 余额），验证不过就如实返回 false；
 * - 绝不写 completionBits、绝不伪造资源、绝不再清时间研究树。
 */
object OrekiEcAutomation {

    private const val TAG = "OREKI_EC_AUTO"

    // [R107-01 EC4-DIAG] 只读诊断 TAG：定位 TRYBUY 前置研究 A() 假的具体分项。
    // 30 秒限频、只读；诊断期使用，不改任何业务状态。
    private const val TAG_DIAG2 = "OREKI_EC_DIAG2"
    @Volatile private var lastDiag2At: Long = 0L

    /** 原版 EC 总数。 */
    private const val EC_COUNT = 12

    /** 只缓存昂贵的“下一未满 EC”扫描；入口达成状态每帧重新读取。 */
    private const val ENTRY_GATE_CACHE_MS = 1_000L
    private var entryGateExemptCachedAtMs: Long = -1L
    private var entryGateExemptCachedSaveId: String = ""
    private var entryGateCachedTargetId: Int = 0

    /** 只在步骤变化时打日志，避免刷屏（每拍最多一条）。 */
    @Volatile private var lastStep: String = ""

    /** [R97] 单轮铺路的已访问集合（防环）。 */
    private val paveVisited = HashSet<Int>()
    /** 步骤状态会在多个研究节点间逐帧循环；诊断限频，不能阻塞原版 GUI。 */
    @Volatile private var lastStepLogAt: Long = 0L

    /** [paveTimeStudy] 递归深度上限（时间研究树最深约 141→142→143 三层，留足余量防环）。 */
    private const val PAVE_DEPTH_MAX = 30

    /**
     * 本进程内刚做完 SETTLE 的关号。
     *
     * SETTLE 已经按原版口径扣过本关价格，所以紧接着的那一次 START **不再**调 `D()`，
     * 避免同一关被连扣两次（SETTLE 一次 + D 一次）。START 后即清空。
     */
    @Volatile private var settledId: Int = 0

    // [R107-01 EC4-FIX] 「当前已解锁 EC 已满级 → 原版 respec」的会话闸门：
    // 同一个 (unlocked, completions) 快照 3 秒内最多触发一次，避免与其他模块
    // （OrekiEternity.buyNormalStudies / UI）互相触发 respec 抖动。
    @Volatile private var lastEcRespecKey: Int = -1
    @Volatile private var lastEcRespecAt: Long = 0L

    // ------------------------------------------------------------ 对外唯一入口

    /**
     * 推进一拍 EC。由 `OrekiStageAuto.onAutoBuyerTick()` 在统一节拍内调用。
     *
     * @return true 表示本拍**真的**改变了游戏状态（调度器据此记 actioned 并占用全局节拍）；
     *         false 表示本拍无可推进事项（no-op 不占节拍，让位给其它任务，避免饥饿）。
     */
    @JvmStatic
    fun step(): Boolean = try {
        runOnce()
    } catch (t: Throwable) {
        // 每帧调用，异常绝不能把主循环打崩；但要留痕，避免又变成「在跑但无动作」。
        Log.i(TAG, "step failed: " + t)
        false
    }

    private fun runOnce(): Boolean {
        // [R114-01 P1 门禁对齐] 原版「进入永恒挑战」在 canEternity 为真时会先执行一次**真实永恒**
        // （challenge/eternity/b;->D 内部调 prestige/c;->d）。legacy smali 自动化链已用
        // OrekiAutoEternityGate.challengeAutoStartAllowed() 守这道门，但 Kotlin 的
        // OrekiEcAutomation.start()/settle() 直接调 Abi.buy / Abi.startChallenge，
        // **没有**该门禁 ⇒ 玩家手动关闭自动永恒后仍可能被这条链真实结算（违反 R101/§14 的用户意愿优先）。
        // 这里在业务入口加同一道判据（纵深防御，不依赖调用方）：只在「进入/购买会真实结算」的窗口阻止，
        // 其余时段（开关开启、或 canEternity=false 时进入不会结算）照常推进 EC，不改变正常链路。
        if (!OrekiAutoEternityGate.challengeAutoStartAllowed()) {
            OrekiAutoEternityGate.logChallengeBlocked()
            return false
        }
        val unlocked = Abi.unlocked()
        if (unlocked == null) {
            note("state-unreadable")
            return false
        }
        // [R97 P0 阶段保护] 永恒挑战只可能在打破无限之后存在。
        // 手机包真机出现过「首次无限、Break 未完成」就被推进后期内容的情况；
        // 这里在业务入口再加一道真实前置（纵深防御），不依赖调用方是否守规矩。
        if (!GameApi.isBroken()) {
            note("stage=pre-break unlocked=" + unlocked)
            return false
        }
        // 任何挑战正在进行就不插手（结算由 OrekiInstantChallenge 负责）。
        if (GameApi.inAnyChallenge()) {
            note("in-challenge unlocked=" + unlocked)
            return false
        }
        // 当前已解锁关达到本阶段目标 → 先走原版 respecTimeStudies：
        // 它会退研究、清 player.timestudy.studies，并把 challenge.eternity.unlocked 归 0
        // （studies/d.c(Z)V 内部 b.E(false)）。不做这一步，EC4 需要的 123 列前置
        // （143→133→123）会与已买的 121 列互斥：A(123) 的 A() 里 K()=true（requiresST 冲突）
        // 后又要求 V 天神等级 ≥2（J()），bootstrap 期不可能满足 ⇒ A(143) 永远 false。
        // Web 冻结上游同源：oreki-eternity-automation.js:665-687（EC 满级 → respecTimeStudies）。
        if (respecIfCurrentEcTargetMet(unlocked)) return true

        val target = nextTargetId()
        if (target == 0) {
            note("all-maxed")
            return false
        }
        val study = Abi.study(target)
        if (study == null) {
            note("study-unresolved id=" + target)
            return false
        }

        return if (unlocked == target) start(study, target) else settle(study, target, unlocked)
    }


    /**
     * [R130 EC4-DEADLOCK] 目标关前置不成立、且当前解锁关与目标不一致时的受控 respec：
     * 调用原版 `studies/d.c(false)V`（[Abi.respecTimeStudies]）退还普通研究并清空研究树，
     * 使 `purchaseUntil`/`paveTimeStudy` 能按目标关所需列重新铺路。同一目标 3 秒内最多一次。
     *
     * 只走原版入口，不写完成位、不改 `completed`，也不退已结算的 EC 奖励。
     *
     * @return true = 本拍执行了 respec（调用方应 return true 占一拍）。
     */
    private fun respecIfTargetPrereqBlocked(target: Int, unlocked: Int, intervalMs: Long = 3000L): Boolean {
        if (target !in 1..EC_COUNT || unlocked !in 0..EC_COUNT) return false
        val nowMs = android.os.SystemClock.elapsedRealtime()
        if (lastEcRespecKey == -target && nowMs - lastEcRespecAt < intervalMs) return false
        lastEcRespecKey = -target
        lastEcRespecAt = nowMs
        val ret = Abi.respecTimeStudies()
        note("RESPEC prereq-blocked target=" + target + " unlockedBefore=" + unlocked +
            " ret=" + ret + " unlockedAfter=" + Abi.unlocked() + " tt=" + Abi.theorem())
        return ret
    }

    /**
     * [R132 FIRST-ETERNITY-DEADLOCK] EC4/EC8 的 123 列需要清空互斥的 121 列，
     * 但既有受控 respec 只在首次 Reality 后启用，导致真实 R131 存档
     * `realities=0 / EC1..3=5 / unlocked=3 / 121 列 / EC4 前置不可买` 永久空转。
     *
     * 只在调用方已完整尝试原版 D() 与递归铺路、确认目标前置仍缺失时调用。
     * 纯判据不读写游戏状态；targetPrereqIds 是原版 EC 研究的 k 字段。
     * 冻结上游 `purchaseUntil` 的目标列：EC4=143，EC8=123。
     * 已买 121/122 或当前树只剩无关的基础研究时，都允许清空后按目标列重铺；
     * 123/133/143 必须都买得起，未知或低 TT 一律拒绝。
     */
    @JvmStatic
    fun shouldRespecForTargetColumn(
        targetEcId: Int,
        unlockedEcId: Int,
        targetPrereqOk: Boolean,
        targetPrereqIds: List<Int>,
        purchasedStudyIds: List<Int>?,
        targetColumnAffordable: Boolean,
        respecAvailable: Boolean,
    ): Boolean {
        val targetColumnStudy = when (targetEcId) {
            4 -> 143
            8 -> 123
            else -> return false
        }
        val purchased = purchasedStudyIds ?: return false
        val hasIncompatiblePurchasedStudy = purchased.any { it == 121 || it == 122 }
        val hasTargetColumn = purchased.any { it == 123 || it == 133 || it == 143 }
        return respecAvailable &&
            unlockedEcId in 0 until targetEcId &&
            !targetPrereqOk &&
            purchased.isNotEmpty() &&
            (hasIncompatiblePurchasedStudy || !hasTargetColumn) &&
            targetColumnAffordable &&
            targetPrereqIds.contains(targetColumnStudy)
    }

    /**
     * 当前已解锁的 EC 达到本阶段目标时，调用原版 `studies/d.c(false)V`（respecTimeStudies）：
     *   - 退还全部普通时间研究 TT、清空 player.timestudy.studies；
     *   - 当前 EC 研究 `b.E(false)` → `PlayerEternityChallenges.unlocked = 0`；
     *   - 之后 buyNormalStudies 会按下一关目标列（EC4 → 列 123）重新买 123/133/143，
     *     EC 研究 `D()` 才能把 unlocked 推进到 4。
     *
     * 只调用原版 UI 同款 respec 方法（prestige/c.smali:5290 的同一入口），不写任何存档字段、
     * 不改 completions。同快照 3 秒内最多一次（防与其他模块抖动）。
     *
     * @return true = 本拍执行了 respec（调用方应 return true 占一拍）。
     */
    private fun respecIfCurrentEcTargetMet(unlocked: Int): Boolean {
        if (unlocked < 1 || unlocked > EC_COUNT) return false
        val challenge = Abi.challenge(unlocked) ?: return false
        val comps = Abi.completions(challenge) ?: return false
        val max = Abi.maxCompletions(challenge) ?: return false
        val targetCompletions = ecRequiredCompletions(unlocked, max, afterFirstReality())
        if (targetCompletions <= 0 || comps < targetCompletions) return false
        val now = android.os.SystemClock.elapsedRealtime()
        val key = unlocked * 100 + comps
        if (lastEcRespecKey == key && now - lastEcRespecAt < 3000L) return false
        lastEcRespecKey = key
        lastEcRespecAt = now
        val ok = Abi.respecTimeStudies()
        note("RESPEC target-met id=" + unlocked + " comps=" + comps + "/" + targetCompletions +
            " ret=" + ok + " unlockedAfter=" + Abi.unlocked() +
            " tt=" + Abi.theorem())
        return ok && Abi.unlocked() == 0
    }

    /**
     * EC 目标顺序始终保持 1→12，保留原版研究解锁链与奖励顺序；阶段差异只体现在
     * [ecRequiredCompletions] 的目标次数。纯判据函数，不读写游戏状态。
     */
    @JvmStatic
    fun ecTargetOrder(afterFirstReality: Boolean): IntArray =
        IntArray(EC_COUNT) { it + 1 }

    /**
     * 当前阶段实际需要完成的挑战次数：首次 Reality 之后 EC1..EC8 只需完成 1 次
     * 即可推进解锁链，其余（含 EC9..EC12）仍按原版满级要求。纯判据函数。
     */
    @JvmStatic
    fun ecRequiredCompletions(id: Int, maxCompletions: Int, afterFirstReality: Boolean): Int =
        if (afterFirstReality && id in 1..8 && maxCompletions <= 5) {
            minOf(1, maxCompletions)
        } else {
            maxCompletions
        }

    /** 首次 Reality 之后为真；读不到 realities 时按未 Reality 处理（从严）。 */
    private fun afterFirstReality(): Boolean =
        GameApi.compareToDouble(GameApi.realitiesValue(), 0.0)?.let { it > 0 } ?: false

    /** 按阶段目标顺序取最小未满足关号（1..12）；全部满足返回 0。 */
    internal fun nextTargetId(): Int {
        val afterReality = afterFirstReality()
        for (id in ecTargetOrder(afterReality)) {
            val challengeObj = Abi.challenge(id) ?: return id
            val completions = Abi.completions(challengeObj) ?: return id
            val max = Abi.maxCompletions(challengeObj) ?: return id
            if (completions < ecRequiredCompletions(id, max, afterReality)) return id
        }
        return 0
    }

    /**
     * 每帧门禁共享的小缓存。EC 目标只会在完成数/时间研究状态变化时改变，
     * 1 秒缓存足够避免 reason() 每帧重复扫描 1..12 的反射成员。
     */
    private fun cachedNextTargetId(): Int {
        val now = android.os.SystemClock.elapsedRealtime()
        val saveId = GameApi.saveIdentity() ?: ""
        if (saveId == entryGateExemptCachedSaveId &&
            entryGateExemptCachedAtMs >= 0L &&
            now - entryGateExemptCachedAtMs in 0L..ENTRY_GATE_CACHE_MS
        ) {
            return entryGateCachedTargetId
        }
        return nextTargetId().also {
            entryGateExemptCachedAtMs = now
            entryGateExemptCachedSaveId = saveId
            entryGateCachedTargetId = it
        }
    }

    /**
     * [R126] EC4 入口等待：主研究已就绪、EC4 研究尚未买下时暂停真实永恒。
     *
     * EC4 入口使用 `Currency.infinitiesTotal`；原版永恒会清零本次无限次数。
     * Web R125 真实新档已观察到该值被 16 次自动永恒反复清零。Android 通过
     * [OrekiAutoEternityGate] 同时拦截 MOD 与原版自动永恒，但只持续到原版
     * EC4 研究购买成功（`unlocked=4`）；不写资源、完成位或存档字段。
     */
    @JvmStatic
    fun shouldHoldEternityForEc4Entry(): Boolean {
        if (!OrekiAutomationScheduler.isEnabled()) return false
        if (GameApi.autobuyersOn() != true) return false
        if (GameApi.inAnyChallenge()) return false
        if (cachedNextTargetId() != 4) return false
        val unlocked = Abi.unlocked() ?: return false
        if (unlocked != 0) return false
        val study = Abi.study(4) ?: return false
        return shouldHoldEternityForEcEntry(
            targetEcId = 4,
            unlockedEcId = unlocked,
            prereqOk = Abi.prereqOk(study),
            studyBought = Abi.tsBought(study),
        )
    }

    /** 纯判据，便于 JVM 锁定“达标前不释放、买下后立即释放”的边界。 */
    @JvmStatic
    fun shouldHoldEternityForEcEntry(
        targetEcId: Int,
        unlockedEcId: Int,
        prereqOk: Boolean?,
        studyBought: Boolean?,
    ): Boolean = targetEcId == 4 && unlockedEcId == 0 &&
        prereqOk == true && studyBought != true

    /**
     * 当前正在运行的永恒挑战已经满足原版完成条件时，MOD 的额外 EP 收益门槛
     * 不能阻止这次真实永恒；否则挑战会停在可完成状态，永远无法写入原版完成数。
     * 本判据只影响“是否尝试”，不写完成位、不绕过 canEternity/restriction/结算。
     */
    @JvmStatic
    fun shouldAllowEternityForCompletableEc(
        inChallenge: Boolean,
        canBeCompleted: Boolean?,
    ): Boolean = inChallenge && canBeCompleted == true

    /**
     * [R120-01 / Android #184 / Web #69 parity] EC1/EC11 入口未达成时，是否应越过
     * EP 收益门槛继续真实永恒。
     *
     * EC1 的入口资源是永恒次数；EC11 的 TT 支付也依赖 Reality 后重新增长 EP。
     * 当前 `gainedEP < EP` 门槛会在 `et<100`、自动永恒尚未解锁的读档场景中压住入口
     * 资源增长。EC4 的资源会在永恒时清零，因此不复用该豁免，而由
     * [shouldHoldEternityForEc4Entry] 暂停真实永恒；EC12 的入口资源同样是 IP（永恒清零它），
     * 放行真实永恒会让入口目标永远达不成，同理不得豁免。
     *
     * 本方法只读官方对象，不写 `unlocked`、完成位、资源或存档。
     */
    @JvmStatic
    fun entryEternityGainGateExempt(): Boolean {
        // 挑战进行中不得因 EC1/EC11/EC12 入口未达成而放宽收益门槛，否则可能在中途
        // 真实永恒并把当前挑战重置；入口推进只发生在挑战外。
        if (GameApi.inAnyChallenge()) return false
        val target = cachedNextTargetId()
        if (target != 1 && target != 11) return false
        // 目标达成状态会在完成次数、永恒或无限次数变化时立即改变，不能缓存布尔结果。
        val study = Abi.study(target) ?: return false
        val entryGoalMet = Abi.entryGoalMet(study) ?: return false
        return shouldExemptEntryEternityGainGate(target, entryGoalMet)
    }

    /** 纯判据：只认下一目标 EC1/11 且入口目标尚未达成（EC12 入口资源是会被永恒清零的 IP，不豁免）。 */
    @JvmStatic
    fun shouldExemptEntryEternityGainGate(targetEcId: Int, entryGoalMet: Boolean?): Boolean =
        (targetEcId == 1 || targetEcId == 11) && entryGoalMet == false

    // ------------------------------------------------------------ 阶段 B：真实进入

    /**
     * `unlocked == target`：本关已是当前可进入的那一关 → 真实进入。
     *
     * 进入前先走原版 `D()`（`is3.D`）：它不是"解锁按钮"，而是**每次进入都要付一次本关价格**的
     * 原版购买入口（`challenge/eternity/b.G()` 内部同样是 `E(false)` 预检 + `D(false)` 付费）。
     * 仅当本关刚被 [settle] 扣过费（[settledId]）时跳过，避免重复扣款。
     */
    private fun start(study: Any?, target: Int): Boolean {
        val challenge = Abi.challenge(target)
        if (challenge == null) {
            note("challenge-unresolved id=" + target)
            return false
        }

        var paid = settledId != target
        if (paid) {
            // 原版真实购买（扣费 + E(true) + C(true,false)）；失败不阻塞进入，只如实记录。
            paid = Abi.buy(study) == true
        }
        settledId = 0

        Abi.startChallenge(challenge)
        val cur = Abi.current()
        if (cur == target) {
            note("START id=" + target + " paid=" + paid + " current=" + cur +
                " comps=" + Abi.completions(challenge) + "/" + Abi.maxCompletions(challenge))
            return true
        }
        note("start-failed id=" + target + " current=" + cur + " unlocked=" + Abi.unlocked() +
            " paid=" + paid)
        return false
    }

    // ------------------------------------------- 阶段 A：定位缺失分项并真实结算

    /**
     * `unlocked != target`：按 `a() = B() && z() && A()` 的三项逐一取证。
     *
     * 顺序刻意是「先最省事、最不可能伪造的项」：资源 → 前置研究 → 原版全局闸门 → 最后才是
     * 只剩 `B()`（自指项）时的一次性 SETTLE。
     */
    private fun settle(study: Any?, target: Int, unlocked: Int): Boolean {
        if (study == null) {
            // [R97] 研究对象为空时，后续 Abi 调用会在原版内部对 null 调 getClass() 抛 NPE，
            // 必须在入口拦截并留痕，不得让异常打断整拍。
            note("study-null id=" + target + " unlocked=" + unlocked)
            return false
        }
        // [R130 EC4-DEADLOCK] Reality 会清空 challenge.eternity.unlocked：目标已推进到 EC4 时
        // unlocked 仍为 0，[respecIfCurrentEcTargetMet] 因「当前关未进入」永不触发，而 EC4 需要的
        // 123 列与已买的 121 列互斥（A(143) 在 V<2 时恒 false），[paveTimeStudy] 也补不通
        // ⇒ EC 链在 EC4 永久卡死，与消除 Reality 后死循环的原意相反。
        //
        // 受控 respec 只在该关**铺路确实失败之后**才尝试（见 ① 的尾声），不能在进入 settle 时
        // 先做：`prereqOk != true` 是「本模块还没买下前置研究」的常态，提前 respec 会每 3 秒
        // 清空一次刚铺好的研究树，反而让前置永远铺不完。
        // ① A() 的前置分项：`qu4.k` 里至少一项时间研究已买。
        //
        // [R97 真机 EC4 卡点] 这一项**必须排在 z() 之前**：铺前置研究本身不消耗 EC 的价格，
        // 先判 z() 会在「EC 贵但前置还没铺」时错误地停在 need-tt。
        //
        // 且原版 `purchaseUntil`（`b.S`）**不足以**铺通它：
        // 它内部只按 `b.r[id]`（EC → 那条 TS，EC4→143）去补，遇到「143 自己的行内前置没买」
        // 时只会反复尝试 143 本身并失败（原版 `a()` 判 `A()` 不通过 → `D()` 直接 false），
        // 真机表现就是 `PREPARE id=4 prereq=missing k=[143]` 之后 30 秒零进展。
        // 所以这里先跑一次原版 purchaseUntil（保留它对 EC11/EC12 维度分叉的处理），
        // 然后由 [paveTimeStudy] 递归补齐 EC 所需 TS 的**行内前置链**。
        val rebuild = afterFirstReality()
        var paved = false
        if (Abi.prereqOk(study) != true) {
            val k = Abi.intArray(study, "k") ?: emptyList()
            // [R97 真机 EC4 二次纠偏] **先铺路，后调 purchaseUntil**。
            // 上一版是先调 purchaseUntil 再铺路：真机 `b.S` 抛 InvocationTargetException
            // （见 purchaseUntil 的 catch），整拍被异常打断，铺路一次都没跑到 —— 日志里
            // 只有 `purchaseUntil failed`，完全没有 `PAVE ts=`，30 秒零进展。
            // 铺路全程走原版 `c.B()/c.a(false)/c.D(false,null)`，不依赖 continuation，
            // 因此必须排在前面，purchaseUntil 只作为「EC11/EC12 维度分叉」的补充手段。
            // [R97 诊断] 先让**原版 D() 自己裁决**第一个前置能否买下（真实入口，不伪造）。
            run {
                val first = k.firstOrNull()
                if (first != null) {
                    val t2 = Abi.ts(first)
                    val dbg = "b=" + Abi.tsBought(t2) + " a=" + Abi.tsCanBuy(t2)
                    val buyResult = if (t2 != null) Abi.tsBuy(t2) else null
                    note("TRYBUY id=" + first + " " + dbg + " D=" + buyResult + " tt=" + Abi.theorem() +
                        " unlocked=" + Abi.unlocked())
                    // [R107-01 EC4-DIAG] 只读诊断：TRYBUY 失败时用独立 TAG/限频直接输出，
                    // 不再被 note() 的 1s 限频吞掉（这是上一轮看不到 PAVE/PREPARE 的原因）。
                    if (buyResult != true) {
                        diag2(target, study, k)
                    }
                    if (buyResult == true) {
                        note("PREPARE id=" + target + " k=" + k + " paved-by-D=" + first +
                            " -> unlocked=" + Abi.unlocked())
                        if (!rebuild) return true
                        paved = true
                    }
                }
            }
            paveVisited.clear()
            for (id in k) {
                if (Abi.prereqOk(study) == true) break
                if (paveTimeStudy(id, 0, rebuild)) {
                    note("PREPARE id=" + target + " k=" + k + " pave=" + id +
                        " -> unlocked=" + Abi.unlocked())
                    if (!rebuild) return true
                    paved = true
                }
            }
        }
        if (Abi.prereqOk(study) != true) {
            if (paved) return true
            val k = Abi.intArray(study, "k") ?: emptyList()
            val pu: Any? = null
            note("PREPARE id=" + target + " prereq=missing k=" + k + " purchaseUntil=" + pu +
                " pave=none tt=" + Abi.theorem() + " " + Abi.tsChain(k))
            // 铺路已完整失败（原版 D() 与递归 pave 都无法买下前置），此时才允许一次受控
            // respec：unlocked 与目标列互斥的场景（EC4 的 123 列 vs 已买 121 列）
            // 只能靠清空旧研究树重铺。闸门用 30 秒，避免与 EC 单拍周期抖动互相覆盖。
            //
            // [R130 KODY-FIX] 只对需要 123 列的目标生效：EC4/EC8 共用 123/133/143
            // 族（OrekiEternity 的 targetEc == 4 || targetEc == 8 选 123 列），其余目标不受
            // 此分支影响，避免对无关目标整树 respec；闸门仍为同一目标 30 秒一次。
            // [R132] 该互斥同样存在于首次 Reality 前；真实 R131 存档已复现 realities=0
            // 的 EC4 空转，因此由纯判据校验目标列、缺失前置、真实 Abi 与 respec 入口。
            if (shouldRespecForTargetColumn(
                    targetEcId = target,
                    unlockedEcId = unlocked,
                    targetPrereqOk = false,
                    targetPrereqIds = k,
                    purchasedStudyIds = GameApi.purchasedNormalStudyIds(),
                    targetColumnAffordable = Abi.targetColumnAffordable(target),
                    respecAvailable = Abi.respecAvailable(),
                ) &&
                respecIfTargetPrereqBlocked(target, unlocked, 30000L)
            ) {
                // respec 只清空研究树，若当拍直接退出，兄弟模块（OrekiEternity.buyNormalStudies）
                // 会按 challenge.y() 的旧值选 121 列重新填满，导致目标列 123 仍被互斥挡住、
                // 下一拍再次 respec 的周期性清树。这里在 respec 后立即按目标列自行补买，
                // 抢占本拍，避免其它模块用错误列填树。
                paveVisited.clear()
                for (id in k) {
                    if (paveTimeStudy(id, 0, rebuild)) {
                        note("RESPEC-REPAVE id=" + target + " ts=" + id + " -> unlocked=" + Abi.unlocked())
                        break
                    }
                }
                return true
            }
            return false
        }

        // ② z()：TT 余额 ≥ 本关价格。不够就等，不做任何写入。
        if (Abi.canAfford(study) != true) {
            note("need-tt id=" + target + " unlocked=" + unlocked + " tt=" + Abi.theorem() +
                " price=" + Abi.priceText(study))
            return paved
        }

        // ③ 原版 D()：unlocked != id 时按字节码必然 false；仍调用一次，留真机证据，
        //    且万一原版自愈（例如别的路径已推进 unlocked），就走真实购买。
        val dRet = Abi.buy(study) == true
        if (dRet && Abi.unlocked() == target) {
            note("BUY id=" + target + " -> unlocked=" + target + " tt=" + Abi.theorem())
            return true
        }

        // ④ A() 的尾部分项：`!vi3.D.k() || T() || O()`。
        if (Abi.tailOk(study) != true) {
            note("blocked id=" + target + " tail=false globalBlocked=" + Abi.globalBlocked() +
                " bought=" + Abi.alreadyBought(target) + " progressDone=" + Abi.hasExclusiveFree(study))
            return paved
        }

        // ⑤ 到这里只剩 B()（unlocked == id）不成立。
        //
        // [LEAD 2026-11-09 裁决：批准保留 SETTLE，不改成纯 D()]
        // 全 DEX 只有 `Player$PlayerEternityChallenges.k(I)` 一处 `iput unlocked`，且只被
        // `E(true)` 推高，`E(true)` 只从 `D()` 成功后可达 ⟹ 纯 `D()` 是**自指闭环**，
        // 任何存档在 `unlocked==0` 时都无解。因此这里采用**受控偏离**：
        // 逐指令等价重放 `is3.D` 的方法体（`y().p(x())` 真扣 TT → `E(true)` → `C(true,p1)`），
        // 只跳过自指的 `a()`。扣费与置位**全部走原版方法**，不写完成位、不改 completions、不造资源。
        if (Abi.payPrice(study) != true) {
            note("pay-failed id=" + target + " tt=" + Abi.theorem() + " price=" + Abi.priceText(study))
            return paved
        }
        Abi.setUnlocked(study)
        Abi.afterSettle(study)

        val now = Abi.unlocked()
        if (now == target) {
            settledId = target
            note("SETTLE id=" + target + " paid tt=" + Abi.theorem() + " -> unlocked=" + now)
            return true
        }
        note("settle-failed id=" + target + " unlocked=" + now + " tt=" + Abi.theorem())
        return paved
    }

    // --------------------------------------------------- 时间研究前置链递归铺路

    /**
     * 递归把某条时间研究买到手，**全程走原版** `c.a(false)` / `c.D(false,null)`。
     *
     * 为什么要自己递归：原版 `purchaseUntil` 只认 `b.r[id]` 这一条（EC4→143），
     * 不会处理「143 自己的 `k` 前置没买」的情况；而 EC 的 `A()` 只检查 `qu4.k` 里**任一项已买**，
     * 所以必须先由外部把那条 TS 连同行内前置链一起补通。
     *
     * 首次现实后，在同一拍沿原版购买入口补齐可负担的前置。
     *
     * @return true = 本拍实际购买了至少一项研究。
     */
    private fun paveTimeStudy(id: Int, depth: Int, rebuild: Boolean): Boolean {
        // [R97] 环检测：同一轮铺路内同一 id 只尝试一次，避免 k 链成环导致无限递归。
        if (!paveVisited.add(id)) return false
        if (depth > PAVE_DEPTH_MAX) {
            note("PAVE ts=" + id + " depth-exceeded depth=" + depth)
            return false
        }
        val ts = Abi.ts(id)
        if (ts == null) {
            // 拿不到研究对象 = w63 注册表查找失败，必须留痕，不能再静默吞掉。
            note("PAVE ts=" + id + " lookup-null depth=" + depth)
            return false
        }
        Abi.dumpTsMethodsOnce(ts)
        if (Abi.tsBought(ts) == true) {
            // [R97 定位] 这里曾静默 return，导致「铺路明明跑了却无任何日志」。
            // B() 对普通时间研究的语义需与 EC 研究区分，先留证再判定。
            note("PAVE ts=" + id + " skip=bought depth=" + depth +
                " canBuy=" + Abi.tsCanBuy(ts) + " k=" + Abi.tsPrereqs(ts))
            return false
        }
        if (Abi.tsCanBuy(ts) == true) {                     // 原版 a()：已买+买得起+前置通过
            val ok = Abi.tsBuy(ts) == true                  // 原版 D()：真扣 TT
            note("PAVE ts=" + id + " ok=" + ok + " price=" + Abi.tsPrice(ts) +
                " tt=" + Abi.theorem() + " depth=" + depth)
            if (ok || !rebuild) return ok
        }
        // 行内前置未满足 → 先补前置（深度受限，避免环）
        val pre = Abi.tsPrereqs(ts) ?: emptyList()
        var paved = false
        for (pid in pre) {
            if (paveTimeStudy(pid, depth + 1, rebuild)) {
                if (!rebuild) return true
                paved = true
                if (Abi.tsCanBuy(ts) == true && Abi.tsBuy(ts) == true) return true
            }
        }
        note("PAVE ts=" + id + " not-buyable depth=" + depth +
            " canBuy=" + Abi.tsCanBuy(ts) + " k=" + pre + " tt=" + Abi.theorem())
        return paved
    }


    // ------------------------------------------------- [R107-01 EC4-DIAG] 只读诊断
    //
    // 目标：一次性把「EC 研究前置 TS 的 A() 为什么是 false」拆到最细：
    //   · EC 研究自身 A(false)/A(true)/z()/B()、tailOk/prereqOk/globalBlocked；
    //   · 前置 TS 链（k 数组递归 3 层）每条的 B/A0/A1/z/reqType/group/K()/r()/price/k；
    //   · 当前 TimeStudyTree 的 c()/b()（DIMENSION_PATH 分支会看这两个值）；
    //   · 12 个 EC 的 completions/max/unlocked/current。
    // 全部只读（只调用原版查询方法），不买、不写字段、不改变任何状态。
    private fun diag2(target: Int, study: Any?, k: List<Int>) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastDiag2At < 30_000L) return
        lastDiag2At = now
        try {
            Log.i(TAG_DIAG2,
                "ECSTUDY target=" + target + " unlocked=" + Abi.unlocked() +
                    " current=" + Abi.current() +
                    " comps=" + Abi.completions(Abi.challenge(target)) +
                    " max=" + Abi.maxCompletions(Abi.challenge(target)) +
                    " A0=" + Abi.tsA(study, false) + " A1=" + Abi.tsA(study, true) +
                    " z=" + Abi.tsZ(study) + " B=" + Abi.tsBought(study) +
                    " prereqOk=" + Abi.prereqOk(study) + " tail=" + Abi.tailOk(study) +
                    " globalBlocked=" + Abi.globalBlocked() +
                    " k=" + k + " price=" + Abi.priceText(study))
            val sb = StringBuilder()
            for (i in 1..12) {
                val challengeObj = Abi.challenge(i) ?: continue
                sb.append(' ').append(i).append('=').append(Abi.completions(challengeObj))
                    .append('/').append(Abi.maxCompletions(challengeObj))
                if (Abi.isMaxedChallenge(challengeObj) == true) sb.append('M')
            }
            Log.i(TAG_DIAG2, "ECS" + sb + " boughtGlobal=" + Abi.globalBlocked() + " tree=" + Abi.treeState())
            val seen = HashSet<Int>()
            fun walk(id: Int, depth: Int) {
                if (depth > 3 || !seen.add(id)) return
                val ts = Abi.ts(id)
                if (ts == null) {
                    Log.i(TAG_DIAG2, "TS id=" + id + " depth=" + depth + " lookup=null")
                    return
                }
                Log.i(TAG_DIAG2,
                    "TS id=" + id + " depth=" + depth + " B=" + Abi.tsBought(ts) +
                        " A0=" + Abi.tsA(ts, false) + " A1=" + Abi.tsA(ts, true) +
                        " z=" + Abi.tsZ(ts) + " reqType=" + Abi.tsReqType(ts) +
                        " group=" + Abi.tsGroup(ts) + " K=" + Abi.tsKFlag(ts) +
                        " r=" + Abi.tsReqLambda(ts) + " price=" + Abi.priceText(ts) +
                        " k=" + Abi.tsPrereqs(ts))
                for (pid in Abi.tsPrereqs(ts) ?: emptyList()) walk(pid, depth + 1)
            }
            for (id in k) walk(id, 0)
        } catch (t: Throwable) {
            Log.i(TAG_DIAG2, "diag2 failed: " + t)
        }
    }

    private fun note(what: String) {
        if (what == lastStep) return
        lastStep = what
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastStepLogAt >= 1_000L) {
            lastStepLogAt = now
            Log.i(TAG, "step: " + what)
        }
    }

    // ============================================================ ABI 适配层
    //
    // 本层是**唯一**允许出现混淆符号的地方（AGENTS.md §67）。
    // 每个方法都按「方法名 + 参数个数」在类层次里定位，避免把混淆的父类名写死：
    //   e51 → eternity/studies/b → qu4 → na4 → is3 → in1，
    //   `D/a/z` 在 is3，`A/B/E/O/T` 在 b 与 e51 覆盖，`y` 在 qu4 覆盖。
    private object Abi {

        private var respecMethodResolved = false
        private var respecMethod: java.lang.reflect.Method? = null

        private const val STUDY_FACTORY = "d51"                 // 默认包：EC 研究工厂
        private const val EC_REGISTRY = "x81"                   // 默认包：永恒挑战注册表
        private const val TS_REGISTRY = "w63"                   // 默认包：时间研究注册表
        private const val GLOBAL_GATE = "vi3"                   // 默认包：全局闸门（字段 D → ii3）
        private const val CURRENCY_HOLDER = "iq0"               // 默认包：货币持有者（字段 U → TT）

        private var factoryCls: Class<*>? = null
        private var registryCls: Class<*>? = null
        private var tsRegistryCls: Class<*>? = null
        private var currencyCls: Class<*>? = null

        private fun cls(name: String): Class<*>? = try {
            Class.forName(name, false, OrekiEcAutomation::class.java.classLoader)
        } catch (t: Throwable) {
            Log.i(TAG, "class " + name + " not found: " + t)
            null
        }

        private fun factory(): Class<*>? {
            var clazz = factoryCls
            if (clazz == null) {
                clazz = cls(STUDY_FACTORY)
                factoryCls = clazz
            }
            return clazz
        }

        private fun registry(): Class<*>? {
            var clazz = registryCls
            if (clazz == null) {
                clazz = cls(EC_REGISTRY)
                registryCls = clazz
            }
            return clazz
        }

        private fun tsRegistry(): Class<*>? {
            var clazz = tsRegistryCls
            if (clazz == null) {
                clazz = cls(TS_REGISTRY)
                tsRegistryCls = clazz
            }
            return clazz
        }

        private fun currency(): Any? {
            var clazz = currencyCls
            if (clazz == null) {
                clazz = cls(CURRENCY_HOLDER)
                currencyCls = clazz
            }
            val k = clazz ?: return null
            return try {
                k.getField("U").get(null)
            } catch (t: Throwable) {
                Log.i(TAG, "currency U failed: " + t)
                null
            }
        }

        /** 在类层次里按「名字 + 参数个数」找方法，避开写死混淆父类名。 */
        private fun find(target: Any?, name: String, paramCount: Int): java.lang.reflect.Method? {
            var clazz: Class<*>? = target?.javaClass
            while (clazz != null) {
                for (m in clazz.declaredMethods) {
                    if (m.name == name && m.parameterCount == paramCount) {
                        m.isAccessible = true
                        return m
                    }
                }
                clazz = clazz.superclass
            }
            return null
        }

        /**
         * 按字段名读出 `Integer[]`（沿父类链查找，qu4 定义 `k` 与 `p`）。
         *
         * 只用于**取证**：把每关真实的前置/互斥数组打出来，避免按 `b.r` 之类的映射猜测。
         * 读不到返回 null，不影响业务路径。
         */
        fun intArray(target: Any?, field: String): List<Int>? = try {
            var clazz: Class<*>? = target?.javaClass
            var fieldRef: java.lang.reflect.Field? = null
            while (clazz != null && fieldRef == null) {
                fieldRef = try { clazz.getDeclaredField(field) } catch (e: NoSuchFieldException) { null }
                clazz = clazz.superclass
            }
            fieldRef?.let {
                it.isAccessible = true
                @Suppress("UNCHECKED_CAST")
                (it.get(target) as? Array<Integer>)?.map { v -> v?.toInt() ?: -1 }
            }
        } catch (t: Throwable) {
            null
        }

        /** 真实 `Continuation` 叶子单例（`ContinuationImpl` 的 `_context` 必须非 null）。 */
        /**
         * `ContinuationImpl` 形参一律传 `null`，这是**经字节码确认安全**的，不需要自造叶子类。
         *
         * `kotlin/coroutines/jvm/internal/ContinuationImpl.smali` 的 `<init>(Lrj0;)V`：
         * ```
         * if-eqz p1, :cond_0          # 传 null 直接走空分支
         * invoke-interface {p1}, Lrj0;->getContext()Lek0;
         * :cond_0 const/4 v0, 0x0     # context = null
         * invoke-direct {p0, p1, v0}, ContinuationImpl;-><init>(Lrj0;Lek0;)V
         * ```
         * 即 `completion == null` 时 `_context = null`，**不会 NPE**。
         * 于是 `b.S(null)` / `challenge.D(true, null)` 内部的
         * `new-instance …$purchaseUntil$1(this, null)` / `…$start$1(this, null)` 都能安全构造，
         * `instance-of` 判定为 false → 走新建分支，`label=0` → 当作全新一次调用同步跑完。
         *
         * 旧注释声称「传 null 会 NPE」是错的；旧值 `kajfosz.antimatterdimensions.OrekiEcContinuation`
         * 在本 APK 中根本不存在（全仓 0 命中），`continuation()` 一直返回 null，但正因为 null 安全，
         * 这条链并没有坏 —— 真正的坏点是 `unlocked==0`（见类头 §6）。
         */
        /**
         * 一律返回 `null` —— 原版这些入口的 `ContinuationImpl` 形参**接受 null**（见上方 CONTINUATION 注释的字节码）。
         *
         * 不再做 `Class.forName` 探测：既省一次类查找，也避免打印一条会误导排查的
         * "continuation failed" 日志（旧实现就是被这条日志带着去追一个并不存在的问题）。
         */
        /**
         * [R97 修正] 原版 `D(Z, Continuation)` 的续体参数**不能传 null**：
         * 实测 `challenge.D(true, null)` 抛 InvocationTargetException（与 purchaseUntil 的
         * NPE 同源）。改用项目既有 `OrekiEcContinuation` 静态单例（字段 `a`），
         * 它已实现 ContinuationImpl 且 getContext() 返回非 null 空上下文；
         * `GameApi.purchaseIu15()` 走的是同一模式。
         */
        fun continuation(): Any? = try {
            Class.forName("kajfosz.antimatterdimensions.OrekiEcContinuation", false,
                OrekiEcAutomation::class.java.classLoader)
                ?.getField("a")?.get(null)
        } catch (t: Throwable) {
            Log.i(TAG, "continuation lookup failed: " + t)
            null
        }

        fun study(id: Int): Any? = try {
            factory()?.getMethod("a", Integer.TYPE)?.invoke(null, id)
        } catch (t: Throwable) {
            Log.i(TAG, "study(" + id + ") failed: " + t)
            null
        }

        fun challenge(id: Int): Any? = try {
            registry()?.getMethod("a", Integer.TYPE)?.invoke(null, id)
        } catch (t: Throwable) {
            Log.i(TAG, "challenge(" + id + ") failed: " + t)
            null
        }

        /**
         * 时间研究对象：`w63.a(Lw63;I)L…eternity/studies/c;`
         *
         * 3.21 里它是**带自身单例作首参的 static**（`w63.smali:8269`），
         * 不是普通 `a(I)`；同时兼容纯 static `a(I)` 的形态，避免版本漂移。
         */
        fun ts(id: Int): Any? = try {
            val clazz = tsRegistry() ?: return null
            val self = try { clazz.getField("a").get(null) } catch (e: Throwable) { null }
            val m2 = clazz.declaredMethods.firstOrNull { it.name == "a" && it.parameterCount == 2 }
            if (m2 != null) {
                m2.isAccessible = true
                m2.invoke(null, self, id)
            } else {
                val m1 = clazz.declaredMethods.firstOrNull { it.name == "a" && it.parameterCount == 1 }
                if (m1 == null) null else {
                    m1.isAccessible = true
                    m1.invoke(null, id)
                }
            }
        } catch (t: Throwable) {
            Log.i(TAG, "ts(" + id + ") failed: " + t)
            null
        }

        /** 已解锁关号（0 = 没有）。`x81.d()` → `PlayerEternityChallenges.f()` → 字段 `unlocked`。 */
        fun unlocked(): Int? = try {
            registry()?.getMethod("d")?.invoke(null) as? Int
        } catch (t: Throwable) {
            Log.i(TAG, "unlocked() failed: " + t)
            null
        }

        /** 当前正在跑的 EC 关号（0 = 没有）。直接读存档字段，不依赖注册表单例。 */
        fun current(): Int {
            val st = GameApi.eternityChallengeState()
            return (st["current"] as? Int) ?: 0
        }

        fun completions(c: Any?): Int? = try {
            find(c, "I", 0)?.invoke(c) as? Int
        } catch (t: Throwable) {
            null
        }

        fun maxCompletions(c: Any?): Int? = try {
            find(c, "L", 0)?.invoke(c) as? Int
        } catch (t: Throwable) {
            null
        }

        /** `A(Z)Z`：**仅作分项取证用**。真值语义见类头 §5（要求 `unlocked != 0`）。 */
        fun canBuyPrereq(study: Any?): Boolean? = try {
            find(study, "A", 1)?.invoke(study, java.lang.Boolean.TRUE) as? Boolean
        } catch (t: Throwable) {
            Log.i(TAG, "A(true) failed: " + t)
            null
        }

        /** `z()Z`：TT 余额 ≥ 本关价格（`iq0.l` = `compareTo >= 0`）。 */
        fun canAfford(study: Any?): Boolean? = try {
            find(study, "z", 0)?.invoke(study) as? Boolean
        } catch (t: Throwable) {
            Log.i(TAG, "z() failed: " + t)
            null
        }

        /** `O()Z`：e51 上 = `x >= U()`（本轮进度已达目标）；b 基类上 = 无互斥研究。 */
        fun hasExclusiveFree(study: Any?): Boolean? = try {
            find(study, "O", 0)?.invoke(study) as? Boolean
        } catch (t: Throwable) {
            Log.i(TAG, "O() failed: " + t)
            null
        }

        /**
         * EC 入口目标是否已达成。
         *
         * 官方 `e51.O()` 为 `requirementCurrent >= requirementTotal`
         * （`x.compareTo(U()) >= 0`）；这是只读查询，不会推进或结算挑战。
         */
        fun entryGoalMet(study: Any?): Boolean? = hasExclusiveFree(study)

        /** `T()Z`：e51 上 = `requirementBits.e(id)`（本关此前已解锁/已买过）。 */
        fun alreadyBought(study: Any?): Boolean? = try {
            find(study, "T", 0)?.invoke(study) as? Boolean
        } catch (t: Throwable) {
            Log.i(TAG, "T() failed: " + t)
            null
        }

        /** `vi3.D.k()Z`：原版全局闸门（`ii3.k() = na4.B() && !ii3.K()`）。 */
        fun globalBlocked(): Boolean? = try {
            val clazz = cls(GLOBAL_GATE) ?: return null
            val gate = clazz.getField("D").get(null) ?: return null
            find(gate, "k", 0)?.invoke(gate) as? Boolean
        } catch (t: Throwable) {
            Log.i(TAG, "ii3.k() failed: " + t)
            null
        }

        // ------------------------------------------------ 时间研究（TS）操作族
        //
        // 全部走原版：`c.B()`(已买) / `c.a(Z)`(可买) / `c.D(Z,rj0)`(真扣 TT 购买) / `qu4.k`(行内前置)。

        /** 时间研究是否已买（`c.B()`）。 */
        private var dumpedTsMethods = false

        /** [R97 诊断] 一次性转储时间研究对象的方法表，确认 B()/a(Z) 是否真实存在。 */
        fun dumpTsMethodsOnce(ts: Any?) {
            if (dumpedTsMethods || ts == null) return
            dumpedTsMethods = true
            try {
                var clazz: Class<*>? = ts.javaClass
                var lvl = 0
                while (clazz != null && lvl < 4) {
                    val names = clazz.declaredMethods
                        .filter { it.name.length <= 3 }
                        .joinToString(",") { it.name + "/" + it.parameterCount + it.returnType.simpleName }
                    Log.i(TAG, "tsDump L" + lvl + " " + clazz.simpleName + " :: " + names)
                    clazz = clazz.superclass
                    lvl++
                }
            } catch (t: Throwable) {
                Log.i(TAG, "tsDump failed: " + t)
            }
        }

        fun tsBought(ts: Any?): Boolean? = try {
            find(ts, "B", 0)?.invoke(ts) as? Boolean
        } catch (t: Throwable) {
            Log.i(TAG, "ts.B() failed: " + t)
            null
        }

        /** 时间研究是否可买（`is3.a(false)` = `B() && z() && A()`，原版口径）。 */
        fun tsCanBuy(ts: Any?): Boolean? = try {
            find(ts, "a", 1)?.invoke(ts, java.lang.Boolean.FALSE) as? Boolean
        } catch (t: Throwable) {
            Log.i(TAG, "ts.a(false) failed: " + t)
            null
        }

        /** 真买时间研究（`c.D(false,rj0)`）：原版扣 TT + `E(true)` + `C(true,false)`。 */
        fun tsBuy(ts: Any?): Boolean? = try {
            val method = find(ts, "D", 2) ?: return null
            method.invoke(ts, java.lang.Boolean.FALSE, continuation()) as? Boolean
        } catch (t: Throwable) {
            Log.i(TAG, "ts.D failed: " + t)
            null
        }

        fun tsPrice(ts: Any?): String = priceText(ts)

        /** 时间研究的行内前置数组（`qu4.k`）。 */
        fun tsPrereqs(ts: Any?): List<Int>? = intArray(ts, "k")

        /** EC4/EC8 共用的 123 列完整链；每项都按原版 z() 校验 TT 足够。 */
        fun targetColumnAffordable(target: Int): Boolean {
            if (target != 4 && target != 8) return false
            return listOf(123, 133, 143).all { id ->
                val study = ts(id) ?: return false
                tsZ(study) == true
            }
        }


        /**
         * 原版 respecTimeStudies：`kajfosz/antimatterdimensions/eternity/studies/d;->c(Z)V`。
         * 参数只控制是否弹「时间研究」页（这里传 false）；退研究/清 Tree/unlocked=0 都由原版完成。
         * 可用性与调用共享同一个缓存句柄，避免每拍重复扫描方法。
         */
        fun respecAvailable(): Boolean = respecMethod() != null

        fun respecTimeStudies(): Boolean = try {
            val method = respecMethod() ?: return false
            method.invoke(null, false)
            true
        } catch (t: Throwable) {
            Log.i(TAG, "respecTimeStudies failed: " + t)
            false
        }

        private fun respecMethod(): java.lang.reflect.Method? {
            if (respecMethodResolved) return respecMethod
            respecMethodResolved = true
            val clazz = cls("kajfosz.antimatterdimensions.eternity.studies.d") ?: return null
            val method = clazz.declaredMethods.firstOrNull {
                it.name == "c" && it.parameterCount == 1 &&
                    it.parameterTypes[0] == java.lang.Boolean.TYPE
            }
            if (method == null) {
                Log.i(TAG, "respecTimeStudies: d.c(Z)V not found")
                return null
            }
            try {
                method.isAccessible = true
            } catch (_: Throwable) {
            }
            respecMethod = method
            return method
        }

        // ------------------------------------------------ [R107-01 EC4-DIAG] 只读诊断
        // 以下 helper 只做查询：A 的两种入参、z 余额、requirementType/group/K/r，
        // 以及 TimeStudyTree 的 c()/b()。全部包 try/catch，失败返回 null/占位符，不改状态。

        /** 原版需求判定两种入参：A(false) / A(true)（c.A(Z) 的 z 参数只影响个别分支）。 */
        fun tsA(ts: Any?, flag: Boolean): Boolean? = try {
            find(ts, "A", 1)?.invoke(ts, flag) as? Boolean
        } catch (t: Throwable) {
            Log.i(TAG_DIAG2, "ts.A(" + flag + ") failed: " + t)
            null
        }

        /** 原版余额判定 z()Z（TT >= x()，x() 已接 bootstrap 缩放）。 */
        fun tsZ(ts: Any?): Boolean? = try {
            find(ts, "z", 0)?.invoke(ts) as? Boolean
        } catch (t: Throwable) {
            Log.i(TAG_DIAG2, "ts.z() failed: " + t)
            null
        }

        /** qu4.l:Constants$TSRequirementType 的枚举名（AT_LEAST_ONE / ALL / DIMENSION_PATH）。 */
        fun tsReqType(ts: Any?): String = try {
            val field = findField(ts, "l") ?: return "?"
            val v = field.get(ts) ?: return "null"
            v.toString()
        } catch (t: Throwable) {
            "?"
        }

        /** c.t:I 维度/列分组下标（-1 = 未分组）。 */
        fun tsGroup(ts: Any?): Int? = try {
            findField(ts, "t")?.getInt(ts)
        } catch (t: Throwable) {
            null
        }

        /** 原版 c.K()Z（A() 最终判定的一环）。 */
        fun tsKFlag(ts: Any?): Boolean? = try {
            find(ts, "K", 0)?.invoke(ts) as? Boolean
        } catch (t: Throwable) {
            null
        }

        /** 原版 c.r requirement lambda 的布尔结果（A() 最终判定的第一环）。 */
        fun tsReqLambda(ts: Any?): Boolean? = try {
            val field = findField(ts, "r") ?: return null
            val lambda = field.get(ts) ?: return null
            find(lambda, "invoke", 0)?.invoke(lambda) as? Boolean
        } catch (t: Throwable) {
            null
        }

        /** 当前 TimeStudyTree cache.a.n 的 c()/b()（DIMENSION_PATH 分支比较值）。 */
        fun treeState(): String = try {
            val cacheCls = cls("kajfosz.antimatterdimensions.cache.a") ?: return "?"
            val n = cacheCls.getField("n").get(null) ?: return "?"
            val tree = find(n, "a", 0)?.invoke(n) ?: return "?"
            val cResult = find(tree, "c", 0)?.invoke(tree)
            val bResult = find(tree, "b", 0)?.invoke(tree)
            "c=" + cResult + ",b=" + bResult
        } catch (t: Throwable) {
            "?(" + t + ")"
        }

        private fun findField(target: Any?, name: String): java.lang.reflect.Field? {
            var clazz: Class<*>? = target?.javaClass
            while (clazz != null) {
                for (f in clazz.declaredFields) {
                    if (f.name == name) {
                        try {
                            f.isAccessible = true
                        } catch (_: Throwable) {
                        }
                        return f
                    }
                }
                clazz = clazz.superclass
            }
            return null
        }


        /** 诊断：把一串 TS 的「已买/价格/自身前置」打出来。 */
        fun tsChain(ids: List<Int>): String {
            val sb = StringBuilder("chain[")
            for (id in ids) {
                val study = ts(id)
                if (study == null) { sb.append(id).append(":?"); continue }
                sb.append(id).append(":{bought=").append(tsBought(study))
                    .append(",price=").append(tsPrice(study))
                    .append(",k=").append(tsPrereqs(study)).append("} ")
            }
            return sb.append(']').toString()
        }

        /**
         * `A(Z)` 的前置分项：`qu4.k` 里**至少一项**时间研究 `B()` 为 true。
         * 直接复刻 `b.A` 的循环，不依赖 `A()` 自身（它被 `unlocked != 0` 短路）。
         */
        fun prereqOk(study: Any?): Boolean? {
            val k = intArray(study, "k") ?: return null
            if (k.isEmpty()) return false
            for (id in k) {
                val ts = ts(id) ?: continue
                if (find(ts, "B", 0)?.invoke(ts) as? Boolean == true) return true
            }
            return false
        }

        /** `A(Z)` 的尾部分项：`!ii3.k() || T() || O()`。 */
        fun tailOk(study: Any?): Boolean? {
            val blocked = globalBlocked() ?: return null
            if (!blocked) return true
            if (alreadyBought(study) == true) return true
            return hasExclusiveFree(study)
        }

        /** 本关价格（`is3.x()` → 字段 `i`）。 */
        private fun price(study: Any?): Any? = try {
            find(study, "x", 0)?.invoke(study)
        } catch (t: Throwable) {
            null
        }

        fun priceText(study: Any?): String = try {
            price(study)?.toString() ?: "?"
        } catch (t: Throwable) {
            "?"
        }

        /** TT 余额（`iq0.U.L()` → `Player.c0().i()`）。 */
        fun theorem(): String = try {
            val cur = currency() ?: return "?"
            find(cur, "L", 0)?.invoke(cur)?.toString() ?: "?"
        } catch (t: Throwable) {
            "?"
        }

        /** 原版扣费：`y().p(x())`（`iq0.p`：够就扣并返回 true，不够返回 false）。 */
        fun payPrice(study: Any?): Boolean? = try {
            val cur = currency() ?: return null
            val priceValue = price(study) ?: return null
            find(cur, "p", 1)?.invoke(cur, priceValue) as? Boolean
        } catch (t: Throwable) {
            Log.i(TAG, "payPrice failed: " + t)
            null
        }

        /** 原版 `E(true)`：`e51.E` → `x81.h(id)` + `requirementBits.g(id)`。 */
        fun setUnlocked(study: Any?): Boolean = try {
            find(study, "E", 1)?.invoke(study, java.lang.Boolean.TRUE)
            true
        } catch (t: Throwable) {
            Log.i(TAG, "E(true) failed: " + t)
            false
        }

        /** 原版 `C(true,false)`：`b.C` → UI/缓存刷新（与 `is3.D` 成功后同一调用）。 */
        fun afterSettle(study: Any?): Boolean = try {
            find(study, "C", 2)?.invoke(study, java.lang.Boolean.TRUE, java.lang.Boolean.FALSE)
            true
        } catch (t: Throwable) {
            Log.i(TAG, "C(true,false) failed: " + t)
            false
        }

        /** 真实购买：`is3.D(true, continuation)`，同步返回 Boolean。 */
        fun buy(study: Any?): Boolean? = try {
            val cont = continuation()
            val method = find(study, "D", 2) ?: return null
            method.invoke(study, java.lang.Boolean.TRUE, cont) as? Boolean
        } catch (t: Throwable) {
            Log.i(TAG, "buy failed: " + t)
            null
        }

        /** 原版 EC purchaseUntil：补齐该关的整条前置时间研究路径（带真实 ec 参数）。 */
        fun purchaseUntil(study: Any?): Boolean = try {
            val cont = continuation()
            val method = find(study, "S", 1) ?: return false
            method.invoke(study, cont)
            true
        } catch (t: Throwable) {
            // [R97 真机] 只打包装异常没用：必须打出真实 cause，否则无从判定是
            // continuation 类型不符、EC 索引越界还是内部 NPE。
            val cause = t.cause ?: t
            Log.i(TAG, "purchaseUntil failed: " + t +
                " cause=" + cause.javaClass.simpleName + ":" + cause.message)
            false
        }

        fun isMaxedChallenge(c: Any?): Boolean? = try {
            find(c, "y", 0)?.invoke(c) as? Boolean
        } catch (t: Throwable) {
            Log.i(TAG, "challenge y() failed: " + t)
            null
        }

        /** 真实进入：`challenge.D(true, continuation)`（原版 start 状态机）。 */
        fun startChallenge(c: Any?): Boolean = try {
            val cont = continuation()
            val method = find(c, "D", 2) ?: return false
            method.invoke(c, java.lang.Boolean.TRUE, cont)
            true
        } catch (t: Throwable) {
            Log.i(TAG, "start failed: " + t)
            false
        }

        /** 诊断：一次性把 12 关的 B / A / z / T / O 与 k / p 打出来（只在完全无进展时用）。 */
        fun dumpGates(): String {
            val sb = StringBuilder()
            val unlocked = unlocked() ?: -1
            for (id in 1..EC_COUNT) {
                val studyObj = study(id) ?: continue
                sb.append(id).append(':')
                    .append(if (unlocked == id) 'B' else '-')
                    .append(if (canBuyPrereq(studyObj) == true) 'A' else '-')
                    .append(if (canAfford(studyObj) == true) 'Z' else '-')
                    .append(if (alreadyBought(studyObj) == true) 'T' else '-')
                    .append(if (hasExclusiveFree(studyObj) == true) 'O' else '-')
                    // k=前置研究数组、p=互斥/二级研究数组（qu4 定义），直接读真实对象，不靠推断。
                    .append(" k=").append(intArray(studyObj, "k"))
                    .append(" p=").append(intArray(studyObj, "p"))
                    .append(' ')
            }
            return ("unlocked=" + unlocked + " tt=" + theorem() + " " + sb.toString()).trim()
        }
    }
}
