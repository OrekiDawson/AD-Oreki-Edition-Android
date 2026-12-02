package kajfosz.antimatterdimensions.oreki

import android.app.Activity
import android.app.Dialog
import android.os.Handler
import android.util.Log
import android.widget.Button
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 游戏内部类型的**缓存式反射访问层**。
 *
 * ## 为什么需要它（以及为什么这不是"偷懒"）
 *
 * `kotlinc -classpath` **不接受 dex 输入**（R77 实测：`error: source entry is not a Kotlin file`）。
 * 游戏类只存在于 APK 的 dex 里，Kotlin 源码因此无法在编译期直接引用
 * `Player` / `BigDouble` / `CrunchAutobuyerState` 等类型。
 *
 * 有三条路：
 *  1. 生成同名同包的编译期"类型桩"（`scripts/gen_kotlin_stubs.py` 尝试过）。
 *     实测在复杂类型上不可行：泛型擦除（`java.util.List` 无类型参数会导致
 *     `one type argument expected`）、`hashCode/toString` 与 `Any` 冲突、
 *     内部类 `$` 名映射、以及桩之间互相引用要递归到 6600+ 个类。
 *     桩本身会成为第二个需要长期维护的"伪源码"，比反射更难维护。
 *  2. 把游戏类逐个反编译成 Java 源码再编译 —— 等于重写整个游戏，不可行。
 *  3. **缓存式反射**：启动时解析一次 Method/Field 句柄，之后每帧只做 `invoke`。
 *
 * 选 3。它不是"大量逐次反射调用"：**没有任何一次购买/每帧路径会做名称查找**，
 * 全部走缓存的 [Method] 对象。JIT 之后 `Method.invoke` 与直接调用同数量级，
 * 对每秒最多 1 次购买动作（用户设置的 1~60 秒间隔）而言开销完全不可测。
 *
 * ## 设计要点
 *
 * - 所有句柄在**首次使用时解析并缓存**（`by lazy`），解析失败只发生一次。
 * - 每个句柄都带**名称与签名注释**，便于游戏版本升级时按 `docs/FACTS.md` 的
 *   混淆映射表快速定位替换点。
 * - 解析失败**不抛异常到主循环**：返回 null 由调用方按"条件不满足"处理，
 *   并在 logcat 打一行 `OREKI_API_MISS` —— 这样版本升级导致的失效是可见的，
 *   而不是静默卡住。
 * - 类名/方法名与 `build_mod.py` 的 `obfuscation_aliases` 表同源；
 *   3.20 迁移时需要一起更新（见 FACTS C.124）。
 */
internal object GameApi {

    // ==================================================================================
    // 【基线感知】混淆类名表
    // ==================================================================================
    //
    // 为什么需要这张表：R78 之前 GameApi 里直接写死了 `cls("az1")` / `cls("ln0")` 这类
    // 混淆短名。R8 会**回收复用**短名 —— 3.20 里 `az1` 确实还存在，但它已经变成
    // 一个只有 <init>/equals/hashCode 的无关类（结构 Jaccard = 0.00）。
    // 后果不是"找不到类然后降级"，而是**静默指向错误类**，比崩溃更难查。
    //
    // 3.19 与 3.20 的实测映射依据（全部用「方法签名集合 + 字段数 + 继承链」指纹确认）：
    //
    //   3.19 名 | 3.20 名 | 指纹依据
    //   --------|---------|------------------------------------------------------------
    //   az1     | b22     | 4 方法（<clinit>/a()BigDouble/b()BigDouble/c()V）+ 20 字段
    //           |         | + `public static final s:Ljava/util/List;` 唯一命中
    //   bn0     | rp0     | 3.19 是 Currency 实现（super=ju），3.20 对应 rp0
    //   fp3     | qr3     | 19 方法 2 字段，A(Z)Z/B()Z/C(ZZ)V/D(Z,x)Boolean/E(Z)V 全中
    //   ln0     | bq0     | 25 个 public static final 字段，顺序逐一对齐
    //   uu1     | px1     | 15 方法 6 字段，super 就是 qr3，x()/y()/I()/J(J) 全中
    //
    // 这些名字**必须**与 build_mod.py 的 OBFUSCATION_ALIASES_320 保持一致 ——
    // 那边负责重写 Smali 描述符，这边负责运行时反射查找，两边错一个就会
    // 出现「Smali 补丁打到对类上、Kotlin 却反射到错类」的诡异故障。
    // 构建期由 verify_kotlin_gameapi_aliases() 断言两边同步。

    /** 3.20 基线专用：3.19 混淆名 → 3.20 混淆名。 */
    // 原版 Pair 已被 R8 精简，不能用 mapOf/to 触发 component1 等缺失 ABI。
    // 使用 Java HashMap 直接填充，映射语义不变，也不依赖另一套 Kotlin Pair。
    private val ALIAS_320: Map<String, String> = java.util.HashMap<String, String>().apply {
        put("az1", "b22")
        put("bn0", "rp0")
        put("fp3", "qr3")
        put("ln0", "bq0")
        put("uu1", "px1")
    }

    /**
     * 当前是否为 3.20 基线。
     *
     * 判别探针用 `bq0`：它在 3.19 里不存在，在 3.20 里是货币容器基类（25 个
     * public static final 字段）。任何一个版本都只会命中一边，不存在两版都真/都假。
     *
     * **不用 `by lazy`**：R78 实测 D8 8.2.2 无法完整 desugar stdlib 2.4.21 的
     * `SynchronizedLazyImpl`（装机即 `NoSuchMethodError <init>(Function0,Object,int,
     * DefaultConstructorMarker)`）。本文件所有惰性求值一律手写 ready 布尔位。
     */
    private var isBaseline320: Boolean = false
    private var isBaseline320Resolved: Boolean = false
    private fun isBaseline320(): Boolean {
        if (!isBaseline320Resolved) {
            isBaseline320Resolved = true
            isBaseline320 = try {
                Class.forName("bq0", false, GameApi::class.java.classLoader) != null
            } catch (_: Throwable) {
                false
            }
        }
        return isBaseline320
    }

    /**
     * 3.19 混淆名 → 当前基线真实类名。
     *
     * R87：3.21 的后续版本只剩「3.20 名称 → 3.21 名称」的 bindings；Kotlin
     * 源码里仍保留 3.19 的可读名称（如 `ln0`）。因此 3.21 下也必须先做
     * 3.19→3.20 名称级联，再交给 `cls()` 的 bindings 映射；3.19 基线没有
     * bindings 时保持原名，避免把旧版本来不存在的 3.20 名称塞进去。
     */
    private fun obf(name: String): String {
        val modern = ALIAS_320[name] ?: name
        return if (isBaselineModern() || OrekiBaselineBindings.isBound(modern)) modern else name
    }

    /** 3.20 及之后共享 3.20 方法名的基线；3.19 仍保留旧名。 */
    private fun isBaselineModern(): Boolean =
        isBaseline320() || OrekiBaselineBindings.isBound("bq0")

    private const val TAG = "OREKI_API_MISS"

    // ---------------------------------------------------------------- 类解析

    /** `kajfosz.antimatterdimensions.player.Player` —— 单例，静态字段 `a`。 */
    private var playerClassCache: Class<*>? = null
    private var playerClsResolved: Boolean = false
    private fun playerCls(): Class<*>? {
        if (!playerClsResolved) {
            playerClsResolved = true
            playerClassCache = cls("kajfosz.antimatterdimensions.player.Player")
        }
        return playerClassCache
    }

    /** `Player$Auto` —— `player().auto`，通过 `Player.c()` 取。 */
    private var playerAutoClassCache: Class<*>? = null
    private var playerAutoClsResolved: Boolean = false
    private fun playerAutoCls(): Class<*>? {
        if (!playerAutoClsResolved) {
            playerAutoClsResolved = true
            playerAutoClassCache = cls("kajfosz.antimatterdimensions.player.Player\$Auto")
        }
        return playerAutoClassCache
    }

    /** `Player$Options` —— `player().options`，通过 `Player.K()` 取。 */
    private var playerOptionsClassCache: Class<*>? = null
    private var playerOptionsClsResolved: Boolean = false
    private fun playerOptionsCls(): Class<*>? {
        if (!playerOptionsClsResolved) {
            playerOptionsClsResolved = true
            playerOptionsClassCache = cls("kajfosz.antimatterdimensions.player.Player\$Options")
        }
        return playerOptionsClassCache
    }

    /** `Player$Records` / `Player$ThisEternity` —— `records.thisEternity.maxAM`。 */
    private var playerRecordsClassCache: Class<*>? = null
    private var playerRecordsClsResolved: Boolean = false
    private fun playerRecordsCls(): Class<*>? {
        if (!playerRecordsClsResolved) {
            playerRecordsClsResolved = true
            playerRecordsClassCache = cls("kajfosz.antimatterdimensions.player.Player\$Records")
        }
        return playerRecordsClassCache
    }
    private var thisEternityClassCache: Class<*>? = null
    private var thisEternityClsResolved: Boolean = false
    private fun thisEternityCls(): Class<*>? {
        if (!thisEternityClsResolved) {
            thisEternityClsResolved = true
            thisEternityClassCache = cls("kajfosz.antimatterdimensions.player.Player\$ThisEternity")
        }
        return thisEternityClassCache
    }

    /** `BigDouble` 与它的伴生对象（用于 `BigDouble.of(double)`）。 */
    private var bigDoubleClassCache: Class<*>? = null
    private var bigDoubleClsResolved: Boolean = false
    private fun bigDoubleCls(): Class<*>? {
        if (!bigDoubleClsResolved) {
            bigDoubleClsResolved = true
            bigDoubleClassCache = cls("kajfosz.antimatterdimensions.BigDouble")
        }
        return bigDoubleClassCache
    }

    /** `CrunchAutobuyerState` —— 大坍缩自动器。 */
    private var crunchClassCache: Class<*>? = null
    private var crunchClsResolved: Boolean = false
    private fun crunchCls(): Class<*>? {
        if (!crunchClsResolved) {
            crunchClsResolved = true
            crunchClassCache = cls("kajfosz.antimatterdimensions.autobuyer.CrunchAutobuyerState")
        }
        return crunchClassCache
    }

    /** `UpgradeableAutobuyerState` —— interval 升级的基类。 */
    private var upgradeableClassCache: Class<*>? = null
    private var upgradeableClsResolved: Boolean = false
    private fun upgradeableCls(): Class<*>? {
        if (!upgradeableClsResolved) {
            upgradeableClsResolved = true
            upgradeableClassCache = cls("kajfosz.antimatterdimensions.autobuyer.UpgradeableAutobuyerState")
        }
        return upgradeableClassCache
    }

    /** `AntimatterDimensionAutobuyerState` —— 8 个维度自动器。 */
    private var dimAutobuyerClassCache: Class<*>? = null
    private var dimAutobuyerClsResolved: Boolean = false
    private fun dimAutobuyerCls(): Class<*>? {
        if (!dimAutobuyerClsResolved) {
            dimAutobuyerClsResolved = true
            dimAutobuyerClassCache = cls("kajfosz.antimatterdimensions.autobuyer.AntimatterDimensionAutobuyerState")
        }
        return dimAutobuyerClassCache
    }

    /** `AutobuyerState` —— 所有自动器的基类，`i(Z)` 是 isActive 写入器。 */
    private var autobuyerBaseClassCache: Class<*>? = null
    private var autobuyerBaseClsResolved: Boolean = false
    private fun autobuyerBaseCls(): Class<*>? {
        if (!autobuyerBaseClsResolved) {
            autobuyerBaseClsResolved = true
            autobuyerBaseClassCache = cls("kajfosz.antimatterdimensions.autobuyer.AutobuyerState")
        }
        return autobuyerBaseClassCache
    }

    /** `InfinityDimensionState` —— 无限维度（ID1~ID8）。 */
    private var idStateClassCache: Class<*>? = null
    private var idStateClsResolved: Boolean = false
    private fun idStateCls(): Class<*>? {
        if (!idStateClsResolved) {
            idStateClsResolved = true
            idStateClassCache = cls("kajfosz.antimatterdimensions.dimension.infinity.InfinityDimensionState")
        }
        return idStateClassCache
    }

    /** `InfinityDimensions`（混淆名 `a`）—— 静态 `a(I)` 取单个维度。 */
    private var idHolderClassCache: Class<*>? = null
    private var idHolderClsResolved: Boolean = false
    private fun idHolderCls(): Class<*>? {
        if (!idHolderClsResolved) {
            idHolderClsResolved = true
            idHolderClassCache = cls("kajfosz.antimatterdimensions.dimension.infinity.a")
        }
        return idHolderClassCache
    }

    /** 货币容器 `ln0`（IP）与其实现 `bn0`。 */
    private var currencyHolderClassCache: Class<*>? = null
    private var currencyHolderClsResolved: Boolean = false
    private fun currencyHolderCls(): Class<*>? {
        if (!currencyHolderClsResolved) {
            currencyHolderClsResolved = true
            currencyHolderClassCache = cls(obf("ln0"))
        }
        return currencyHolderClassCache
    }
    private var currencyImplClassCache: Class<*>? = null
    private var currencyImplClsResolved: Boolean = false
    private fun currencyImplCls(): Class<*>? {
        if (!currencyImplClsResolved) {
            currencyImplClsResolved = true
            currencyImplClassCache = cls(obf("bn0"))
        }
        return currencyImplClassCache
    }

    /** `prestige/g` —— 献祭（canSacrifice / nextBoost / sacrificeReset）。 */
    private var sacrificeClassCache: Class<*>? = null
    private var sacrificeClsResolved: Boolean = false
    private fun sacrificeCls(): Class<*>? {
        if (!sacrificeClsResolved) {
            sacrificeClsResolved = true
            sacrificeClassCache = cls("kajfosz.antimatterdimensions.prestige.g")
        }
        return sacrificeClassCache
    }

    /**
     * `SacrificeAutobuyerState` —— 献祭自动器的 `k()` 返回玩家阈值（默认 2.0）。
     *
     * 注意：`k()` 在**这个类**上，不在 `prestige/g` 上。
     * R78 首版误把 owner 写成 prestige/g，运行期 logcat 打
     * `OREKI_API_MISS: missing method SacrificeAutobuyer.k()=multiplier on g`。
     * 修正依据：`autobuyer/SacrificeAutobuyerState.smali:115` 确有
     * `.method public final k()Lkajfosz/antimatterdimensions/BigDouble;`。
     */
    private var sacrificeAutobuyerClassCache: Class<*>? = null
    private var sacrificeAutobuyerClsResolved: Boolean = false
    private fun sacrificeAutobuyerCls(): Class<*>? {
        if (!sacrificeAutobuyerClsResolved) {
            sacrificeAutobuyerClsResolved = true
            sacrificeAutobuyerClassCache = cls("kajfosz.antimatterdimensions.autobuyer.SacrificeAutobuyerState")
        }
        return sacrificeAutobuyerClassCache
    }

    /** `autobuyer/a` —— Break 后所有 interval 免费拉满。 */
    private var autobuyerUtilClassCache: Class<*>? = null
    private var autobuyerUtilClsResolved: Boolean = false
    private fun autobuyerUtilCls(): Class<*>? {
        if (!autobuyerUtilClsResolved) {
            autobuyerUtilClsResolved = true
            autobuyerUtilClassCache = cls("kajfosz.antimatterdimensions.autobuyer.a")
        }
        return autobuyerUtilClassCache
    }

    /** `az1` —— 无限升级注册表（`s` = 全列表，`a` = ipMult）。 */
    private var infUpgradesClassCache: Class<*>? = null
    private var infUpgradesClsResolved: Boolean = false
    private fun infUpgradesCls(): Class<*>? {
        if (!infUpgradesClsResolved) {
            infUpgradesClsResolved = true
            infUpgradesClassCache = cls(obf("az1"))
        }
        return infUpgradesClassCache
    }

    /** `uu1` —— ipMult 升级实现（`x()` 成本、`y()` 货币、`I()` 等级、`J(J)` 写等级）。 */
    private var ipMultClassCache: Class<*>? = null
    private var ipMultClsResolved: Boolean = false
    private fun ipMultCls(): Class<*>? {
        if (!ipMultClsResolved) {
            ipMultClsResolved = true
            ipMultClassCache = cls(obf("uu1"))
        }
        return ipMultClassCache
    }

    /** `fp3` —— 无限升级基类（`B()` 已买、`z()` 买得起、`D(Z,Continuation)` 购买）。 */
    private var upgradeBaseClassCache: Class<*>? = null
    private var upgradeBaseClsResolved: Boolean = false
    private fun upgradeBaseCls(): Class<*>? {
        if (!upgradeBaseClsResolved) {
            upgradeBaseClsResolved = true
            upgradeBaseClassCache = cls(obf("fp3"))
        }
        return upgradeBaseClassCache
    }

    /** `BitSet` —— `Player.o()` 返回的 Break 升级位图。 */
    private var bitSetClassCache: Class<*>? = null
    private var bitSetClsResolved: Boolean = false
    private fun bitSetCls(): Class<*>? {
        if (!bitSetClsResolved) {
            bitSetClsResolved = true
            bitSetClassCache = cls("kajfosz.antimatterdimensions.BitSet")
        }
        return bitSetClassCache
    }

    /** `pelle/c` —— `Pelle.isDoomed`（佩勒毁灭态）。 */
    private var pelleClassCache: Class<*>? = null
    private var pelleClsResolved: Boolean = false
    private fun pelleCls(): Class<*>? {
        if (!pelleClsResolved) {
            pelleClsResolved = true
            pelleClassCache = cls("kajfosz.antimatterdimensions.celestials.pelle.c")
        }
        return pelleClassCache
    }

    /** `OrekiAuto` —— hasInfinity。 */
    private var orekiAutoClassCache: Class<*>? = null
    private var orekiAutoClsResolved: Boolean = false
    private fun orekiAutoCls(): Class<*>? {
        if (!orekiAutoClsResolved) {
            orekiAutoClsResolved = true
            orekiAutoClassCache = cls("kajfosz.antimatterdimensions.OrekiAuto")
        }
        return orekiAutoClassCache
    }

    /**
     * 原版 GUI/计算缓存：`kajfosz.antimatterdimensions.cache.a.a()`。
     *
     * 3.21 基线中该静态方法会失效原版缓存 `x`/`y`；它是游戏自身主循环也会调用的
     * 正式入口，不是通过字段名猜测实现。MOD 在自动购买、重置或策略动作后也必须
     * 走同一入口，否则状态已经改变而界面仍可能显示上一帧缓存。
     */
    private var originalCacheClassCache: Class<*>? = null
    private var originalCacheClsResolved: Boolean = false
    private fun originalCacheCls(): Class<*>? {
        if (!originalCacheClsResolved) {
            originalCacheClsResolved = true
            originalCacheClassCache = cls("kajfosz.antimatterdimensions.cache.a")
        }
        return originalCacheClassCache
    }

    private var originalCacheInvalidateMethod: Method? = null
    private var originalCacheInvalidateResolved: Boolean = false
    private fun originalCacheInvalidate(): Method? {
        if (!originalCacheInvalidateResolved) {
            originalCacheInvalidateResolved = true
            originalCacheInvalidateMethod = method(
                originalCacheCls(),
                "a",
                0,
                "cache.a()"
            )
        }
        return originalCacheInvalidateMethod
    }

    /** 供 UI 帧泵使用：当前前台 Activity（尚未就绪时返回 null）。只读，不改任何游戏状态。 */
    @JvmStatic
    fun currentActivityForUiPump(): Any? = mainActivityRef()

    /**
     * C11 原版物质湮灭提示只提供“确定”和“放弃挑战”两个选择。
     * 自动推进必须选择正向确认，绝不能替玩家退出挑战。
     *
     * 通过原版公开资源 ID `exitChallengeButton=0x7f0a05d3` 识别该专用布局，
     * 再点击 Dialog 的标准 positive button。整个操作只投递到 UI 线程。
     */
    private val matterAnnihilationDialogPostPending = AtomicBoolean(false)

    @JvmStatic
    fun dismissMatterAnnihilationDialogIfPresent() {
        val activity = currentActivityForUiPump() as? Activity ?: return
        if (!matterAnnihilationDialogPostPending.compareAndSet(false, true)) return
        activity.runOnUiThread {
            try {
                val delegate = activity.javaClass.getField("c0").get(activity)
                val host = delegate.javaClass.getField("b").get(delegate)
                val manager = host.javaClass.getField("r0").get(host)
                val store = manager.javaClass.getField("c").get(manager)
                val fragments = store.javaClass.getMethod("z").invoke(store)
                    as? Iterable<*> ?: return@runOnUiThread
                for (fragment in fragments) {
                    val dialog = try {
                        fragment?.javaClass?.getField("O0")?.get(fragment) as? Dialog
                    } catch (_: Throwable) {
                        null
                    } ?: continue
                    if (dialog.findViewById<android.view.View>(0x7f0a05d3) == null) continue
                    val positive = dialog.findViewById<Button>(android.R.id.button1) ?: continue
                    if (positive.isEnabled) positive.performClick()
                }
            } catch (_: Throwable) {
                // 原版 UI 读取失败时保持游戏运行；下一调度 tick 再重试。
            } finally {
                matterAnnihilationDialogPostPending.set(false)
            }
        }
    }

    // 3.21 MainActivity 保存的当前 Activity 弱引用；由 MainActivity 自身在 onCreate 时写入。
    // 这是已核对的原版字段，不通过遍历 View 或猜测当前窗口，避免后台 tick 直接碰 UI。
    private var mainActivityRefField: Field? = null
    private var mainActivityRefResolved: Boolean = false
    private fun mainActivityRef(): Any? {
        if (!mainActivityRefResolved) {
            mainActivityRefResolved = true
            mainActivityRefField = staticField(
                cls("kajfosz.antimatterdimensions.MainActivity"),
                "wp",
            )
        }
        return try {
            val weak = mainActivityRefField?.get(null) ?: return null
            weak.javaClass.getMethod("get").invoke(weak)
        } catch (e: Throwable) {
            miss("MainActivity.wp.get()", e)
            null
        }
    }

    private var autobuyerUiRefreshMethod: Method? = null
    private var autobuyerUiRefreshResolved: Boolean = false
    private fun autobuyerUiRefreshMethod(): Method? {
        if (!autobuyerUiRefreshResolved) {
            autobuyerUiRefreshResolved = true
            // xi2.a(MainActivity) 是原版自动购买器总览刷新入口；其实现会先重建
            // 原版 autobuyer 快照，再调用 AutobuyerGroupBoxView.a(...) 更新复选框。
            autobuyerUiRefreshMethod = method(
                cls("xi2"),
                "a",
                1,
                "xi2.a(MainActivity)=refreshAutobuyers",
                paramTypeNames = listOf("kajfosz.antimatterdimensions.MainActivity"),
            )
        }
        return autobuyerUiRefreshMethod
    }

    private var statisticsUiRefreshMethod: Method? = null
    private var statisticsUiRefreshResolved: Boolean = false
    private fun statisticsUiRefreshMethod(): Method? {
        if (!statisticsUiRefreshResolved) {
            statisticsUiRefreshResolved = true
            statisticsUiRefreshMethod = method(
                cls("jl2"),
                "b",
                1,
                "jl2.b(MainActivity)=refreshStatistics",
                paramTypeNames = listOf("kajfosz.antimatterdimensions.MainActivity"),
            )
        }
        return statisticsUiRefreshMethod
    }


    // [R100b 性能修复] 这里原有 originalEternityUnlocked() / originalRealityUnlocked()，
    // 通过反射调用 `f82.j()` / `f82.p()` 当作"原版独立判据"。但构建期已把这两个方法
    // 替换为转发到 OrekiStageAuto 的 trampoline，调用它们等于重入 MOD 自身，
    // 并与 OrekiGuiStage.compute() 构成无限递归（实测单轮 106 578 条 StackOverflowError）。
    // 它们只服务于已经被删除的诊断日志，故一并移除，避免再次被误用。

    private var autobuyerUiRefreshPosted: Boolean = false

    /** 只有真实写入过自动购买器配置时才置位，避免每帧重绘设置页。 */
    @Volatile
    private var autobuyerUiDirty: Boolean = false

    /**
     * [R99 §12] Activity 不可用时登记的「待同步」标记。
     *
     * 调度器 tick 产生的强制同步请求**不得静默丢失**：Activity 不在前台时只登记，
     * 恢复前台后由 [retryPendingGuiSync] 补一次完整同步并清除。
     */
    @Volatile
    private var guiSyncPending: Boolean = false

    /** [R99 §12] 主线程 Handler 单例；禁止每次刷新都新建 Handler。 */
    private var mainHandler: android.os.Handler? = null

    private fun uiHandler(): android.os.Handler {
        val existing = mainHandler
        if (existing != null) return existing
        val created = android.os.Handler(android.os.Looper.getMainLooper())
        mainHandler = created
        return created
    }

    @JvmStatic
    fun markAutobuyerUiDirty() {
        autobuyerUiDirty = true
    }

    /** 阶段门控与刷新链路专用日志标签；与 ABI 缺失日志 `TAG` 分开，便于现场快速过滤。 */
    private const val TAG_GUI = "OREKI_GUI"

    /** 上一次已应用到界面的阶段；只有变化才值得写日志与做重刷新。 */
    private var lastAppliedPhase: Int? = null


    // 阶段 UI 不再通过 View 隐藏或视图树遍历收敛；原版 UI 直接消费 f82.j()/f82.p()。

    /**
     * 请求一次"真实状态已变化"的 GUI 刷新。
     *
     * 触发条件（§4.2 只有真实变化才刷新）：
     *   · [autobuyerUiDirty]：MOD 真实写入过原版自动购买器配置；
     *   · [phaseChanged]：统一阶段判定发生跳变；
     *   · [force]：调度器 tick 强制同步（[R99 §12]），即使无变化也要完成一致性检查。
     *
     * 三者都不成立时立即返回，不做任何 View 操作。
     * 同一时刻最多只有一个刷新在队列里，高频写入合并成一次执行。
     * Activity 不可用时登记待同步并记录，不持有其引用。
     */
    private fun requestAutobuyerUiRefresh(
        stage: OrekiGuiStage.Snapshot,
        phaseChanged: Boolean,
        force: Boolean = false,
    ) {
        val dirty = autobuyerUiDirty
        if (!force && !dirty && !phaseChanged) return
        if (autobuyerUiRefreshPosted) {
            // 已在队列中：本帧请求由队列里的那一次覆盖，但不能丢掉「强制」语义。
            if (force) guiSyncPending = true
            return
        }
        autobuyerUiRefreshPosted = true
        Log.i(
            TAG_GUI,
            "GUI_REFRESH_POSTED target=autobuyers+statistics phase=" + stage.phaseLabel +
                " phaseChanged=" + phaseChanged + " dirty=" + dirty + " force=" + force,
        )
        try {
            uiHandler().post {
                try {
                    val activity = mainActivityRef()
                    if (activity == null) {
                        // [R99 §12] 不得静默丢失：登记待同步，恢复前台后补一次。
                        guiSyncPending = true
                        Log.w(TAG_GUI, "GUI_REFRESH_DEFERRED reason=activity-unavailable force=" + force)
                    } else {
                        // 先让原版按自己的规则重算（自动购买器总览 + 统计页），
                        // 再由阶段门控收紧不该出现的层级区块。
                        call(autobuyerUiRefreshMethod(), null, activity)
                        call(statisticsUiRefreshMethod(), null, activity)
                        guiSyncPending = false
                        Log.i(TAG_GUI, "GUI_REFRESH_APPLIED target=autobuyers+statistics force=" + force)
                    }
                } catch (e: Throwable) {
                    Log.w(TAG_GUI, "GUI_REFRESH_FAILED reason=" + e.javaClass.simpleName)
                } finally {
                    autobuyerUiDirty = false
                    autobuyerUiRefreshPosted = false
                }
            }
        } catch (e: Throwable) {
            autobuyerUiRefreshPosted = false
            guiSyncPending = true
            Log.w(TAG_GUI, "GUI_REFRESH_FAILED reason=post-" + e.javaClass.simpleName)
        }
    }

    /**
     * [R99 §12] 调度器 tick 强制 GUI 状态同步。
     *
     * 与「有变化才重绘」的区别：本入口**无条件**完成一次状态一致性检查
     * （原版缓存处理 → 统一阶段判定 → 阶段门控 → 原版自动购买器/统计重绘），
     * 因此无动作 tick 也不会跳过刷新路径。绘制仍按帧合并（[autobuyerUiRefreshPosted]），
     * 不会因为 tick 而额外触发购买、升级、挑战或结算。
     *
     * 只在主线程做 View 操作；调用方可在游戏线程调用。
     */
    @JvmStatic
    fun forceGuiTickSync(reason: String) {
        try {
            // 强制同步是缓存失效的固定低频入口；不要把同一反射调用放进每帧 finally。
            call(originalCacheInvalidate(), null)
            val stage = OrekiGuiStage.refresh()
            val phaseChanged = stage.phase != lastAppliedPhase
            if (phaseChanged) {
                lastAppliedPhase = stage.phase
                Log.i(TAG_GUI, "STATE_CHANGED source=tick-sync:" + reason + " phase=" + stage.phaseLabel)
            }
            requestAutobuyerUiRefresh(stage, phaseChanged, force = true)
        } catch (e: Throwable) {
            guiSyncPending = true
            Log.w(TAG_GUI, "GUI_TICK_SYNC_FAILED reason=" + reason + " err=" + e.javaClass.simpleName)
        }
    }

    /**
     * [R99 §12] 前台恢复后的补同步；无待同步时立即返回（每帧调用成本可忽略）。
     */
    @JvmStatic
    fun retryPendingGuiSync() {
        if (!guiSyncPending || autobuyerUiRefreshPosted) return
        if (mainActivityRef() == null) return
        Log.i(TAG_GUI, "GUI_PENDING_SYNC_RETRY")
        forceGuiTickSync("pending-retry")
    }

    /** [R99 §12] 诊断：是否有尚未落地的同步请求。 */
    @JvmStatic
    fun isGuiSyncPending(): Boolean = guiSyncPending

    private fun cls(name: String): Class<*>? = try {
        // R85：构建时从同一份版本兼容配置生成，禁止运行时凭短名存在猜版本。
        Class.forName(OrekiBaselineBindings.className(name), false, GameApi::class.java.classLoader)
    } catch (e: Throwable) {
        miss("class $name", e)
        null
    }

    private fun miss(what: String, e: Throwable?) {
        try {
            android.util.Log.w(TAG, "missing $what: ${e?.javaClass?.simpleName ?: "?"}")
        } catch (_: Throwable) {
        }
    }

    /**
     * 取方法句柄。
     *
     * 默认仍按「名称 + 参数个数」匹配，兼容大量只有唯一重载的既有调用点；
     * 但当同一类存在同名同参数的多个重载时（如 `BigDouble.compareTo` 同时有
     * `(D)`、`(I)`、`(J)`、`(Object)`、`(BigDouble)` 五份），按个数取第一个会
     * 静默命中错误方法并抛出 IllegalArgumentException，R81 运行日志中的
     * `missing BigDouble.compareTo: NullPointerException` 即此路径暴露。
     * 需要精确语义的调用点必须显式传 [paramTypeNames]。
     */
    /**
     * [R96] 不发 miss 日志的探测式方法解析。
     *
     * 版本绑定必须按「方法真的存在」来选（同一个混淆名在不同基线里可能指向**无关类**：
     * 3.21 的 `ix4` 就不是时间定理入口）。用 [method] 探错会刷 `OREKI_API_MISS`，
     * 这里只在最终全部失败时记一次。
     */
    private fun methodOrNull(
        owner: Class<*>?,
        name: String,
        paramCount: Int,
        paramTypeNames: List<String>? = null,
    ): Method? {
        if (owner == null) return null
        return try {
            owner.methods.firstOrNull { candidate ->
                candidate.name == name && candidate.parameterCount == paramCount &&
                    (paramTypeNames == null || candidate.parameterTypes.map { it.name } == paramTypeNames)
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun method(
        owner: Class<*>?,
        name: String,
        paramCount: Int,
        what: String = "$name/$paramCount",
        paramTypeNames: List<String>? = null,
    ): Method? {
        if (owner == null) return null
        return try {
            owner.methods.firstOrNull { candidate ->
                candidate.name == name && candidate.parameterCount == paramCount &&
                    (paramTypeNames == null || candidate.parameterTypes.map { it.name } == paramTypeNames)
            } ?: run { miss("method $what on ${owner.simpleName}", null); null }
        } catch (e: Throwable) {
            miss("method $what", e)
            null
        }
    }

    /** 取静态字段。 */
    private fun staticField(owner: Class<*>?, name: String): Field? {
        if (owner == null) return null
        return try {
            owner.getField(name)
        } catch (e: Throwable) {
            miss("field $name on ${owner.simpleName}", e)
            null
        }
    }

    // ---------------------------------------------------------------- Player

    /** `Player.a` 静态字段（只缓存 Field，不缓存实例）。 */
    private var mPlayerA: java.lang.reflect.Field? = null
    private var mPlayerAResolved: Boolean = false

    /**
     * 读取当前 `Player.a` 单例实例。
     *
     * [R94 关键修复] **绝不缓存实例本身**：实测（23:42 Break 生效、23:46 存档 maxAM 4.62e317、
     * 00:22 反物质又被压回 1.797e308 且 `OREKI_HOLD` 在 35 ms 内 1→0）表明游戏会在运行中
     * 替换 `Player.a`（读档 / 离线模拟都会换新实例）。旧实现把首次读到的实例永久缓存后：
     *   · 我们对旧实例 `x0(true)` 的写入对真正的游戏状态无效；
     *   · `isBroken()` 从旧实例读到 true，于是「Break 自愈」永不触发（早退）；
     *   · 而真实实例的 `brake` 仍是 false ⇒ 反物质被 `Number.MAX_VALUE` 截断。
     * 因此这里每个调用都重新读静态字段，只缓存反射 Field 句柄。
     */
    private fun player(): Any? = try {
        val cached = mPlayerA
        val field = if (cached != null) {
            cached
        } else {
            staticField(playerCls(), "a")?.also {
                mPlayerA = it
                mPlayerAResolved = true
            }
        }
        field?.get(null)
    } catch (e: Throwable) {
        miss("Player.a", e); null
    }
    private var mPlayerC: Method? = null
    private var mPlayerCResolved: Boolean = false
    private fun mPlayerC(): Method? {
        if (!mPlayerCResolved) {
            mPlayerCResolved = true
            mPlayerC = method(playerCls(), "c", 0, "Player.c()")
        }
        return mPlayerC
    }
    private var mPlayerM: Method? = null
    private var mPlayerMResolved: Boolean = false
    private fun mPlayerM(): Method? {
        if (!mPlayerMResolved) {
            mPlayerMResolved = true
            mPlayerM = method(playerCls(), "m", 0, "Player.m()")
        }
        return mPlayerM
    }
    private var mPlayerK: Method? = null
    private var mPlayerKResolved: Boolean = false
    private fun mPlayerK(): Method? {
        if (!mPlayerKResolved) {
            mPlayerKResolved = true
            mPlayerK = method(playerCls(), "K", 0, "Player.K()")
        }
        return mPlayerK
    }
    private var mPlayerR: Method? = null
    private var mPlayerRResolved: Boolean = false
    private fun mPlayerR(): Method? {
        if (!mPlayerRResolved) {
            mPlayerRResolved = true
            mPlayerR = method(playerCls(), "R", 0, "Player.R()")
        }
        return mPlayerR
    }
    private var mPlayerO: Method? = null
    private var mPlayerOResolved: Boolean = false
    private fun mPlayerO(): Method? {
        if (!mPlayerOResolved) {
            mPlayerOResolved = true
            mPlayerO = method(playerCls(), "o", 0, "Player.o()")
        }
        return mPlayerO
    }
    private var mPlayerX: Method? = null
    private var mPlayerXResolved: Boolean = false
    private fun mPlayerX(): Method? {
        if (!mPlayerXResolved) {
            mPlayerXResolved = true
            mPlayerX = method(playerCls(), "x", 0, "Player.x()")
        }
        return mPlayerX
    }
    private var mPlayerX0: Method? = null
    private var mPlayerX0Resolved: Boolean = false
    private fun mPlayerX0(): Method? {
        if (!mPlayerX0Resolved) {
            mPlayerX0Resolved = true
            mPlayerX0 = method(playerCls(), "x0", 1, "Player.x0(Z)")
        }
        return mPlayerX0
    }
    private var mPlayerD: Method? = null
    private var mPlayerDResolved: Boolean = false
    private fun mPlayerD(): Method? {
        if (!mPlayerDResolved) {
            mPlayerDResolved = true
            mPlayerD = method(playerCls(), "D", 0, "Player.D()")
        }
        return mPlayerD
    }

    /** `Player.auto`（Player$Auto 实例）。 */
    fun auto(): Any? = call(mPlayerC(), player())

    /** `player().infinities`（BigDouble，`Player.C()`；与 eternities 的 `x()` 不同）。 */
    fun infinities(): Any? = call(mPlayerBigC(), player())

    private var mPlayerBigC: Method? = null
    private var mPlayerBigCResolved: Boolean = false
    private fun mPlayerBigC(): Method? {
        if (!mPlayerBigCResolved) {
            mPlayerBigCResolved = true
            mPlayerBigC = method(playerCls(), "C", 0, "Player.C()=infinities")
        }
        return mPlayerBigC
    }

    /**
     * 是否已 Break（**`Player.brake` 字段；原版把 break 拼成 brake**）。
     *
     * 证据等级：
     * - [读码·官方 3.21 smali 实证] `work/base_decoded_321/smali_classes2/
     *   kajfosz/antimatterdimensions/player/Player.smali:127` = `.field private brake:Z`，
     *   即字段名、类型（Z=boolean）在冻结基线中确认存在。
     * - [读码] 旧实现绑定 `Player.m()`；该方法返回 `imaginaryMachines`（Reality 前置布尔），
     *   语义上不是 Break 状态。
     * - [观察] 真新档存档中 `brake=true`，而旧判据给出 false。
     *
     * 失败语义：fail-closed —— 字段读取失败时返回 false（按「未 Break」处理），
     * 且首次失败会 dump 一次 Player 字段名到 logcat 便于定位，不静默吞掉。
     */
    fun isBroken(): Boolean = isBrokenOrNull(player()) ?: false

    internal fun isBrokenOrNull(currentPlayer: Any?): Boolean? {
        val direct = readGameField(currentPlayer, "brake") as? Boolean
        if (direct == null) {
            // [R116-02-01 诊断] 字段名反射失败时 dump 一次 Player 的字段名，确认真实 DEX 名。
            if (!isBrokenDiagnosed) {
                isBrokenDiagnosed = true
                try {
                    val names = currentPlayer?.javaClass?.declaredFields?.joinToString(",") { it.name }
                    android.util.Log.i("OREKI_BROKEN", "dump brake missing; fields=" + names)
                } catch (e: Throwable) {
                    android.util.Log.i("OREKI_BROKEN", "dump failed: " + e)
                }
            }
            return null
        }
        return direct
    }

    private var isBrokenDiagnosed = false

    /** `player().options`。 */
    fun options(): Any? = call(mPlayerK(), player())

    /** `player().records`。 */
    fun records(): Any? = call(mPlayerR(), player())

    /**
     * [R114-01] 存档身份：`Player.records.gameCreatedTime`（存档创建毫秒时间戳）。
     *
     * 用途：把 MOD 的「原版开关托管」状态绑定到**具体存档**。玩家导入或切换到另一个存档时，
     * 上一个存档的 adopted / userClosed / enabledRealities 必须失效，否则会把新存档里
     * 玩家明确关闭的开关误判成「Reality 复位」并强行重开（Codex P1，PR #92）。
     *
     * 只读，不写任何字段；读不到返回 null（调用方按「身份未知」fail-closed，不改状态）。
     */
    @JvmStatic
    fun saveIdentity(): String? {
        return try {
            val rec = records() ?: return null
            val value = readGameField(rec, "gameCreatedTime") ?: return null
            value.toString()
        } catch (e: Throwable) {
            miss("saveIdentity", e)
            null
        }
    }

    /** `player().breakInfinityUpgradeBits`（BitSet）。 */
    fun breakUpgradeBits(): Any? = call(mPlayerO(), player())

    /** `player().eternities`（BigDouble）。 */
    fun eternities(): Any? = call(mPlayerX(), player())

    /**
     * [R94] 永恒点数（BigDouble 引用，字段 `eternityPoints`）。
     *
     * 为什么不直接用 `eternities` 字段判断「首次永恒之前」：全新存档实测该字段读作
     * `1.1e1`（11），而 UI 永恒点数为 0、`thisEternity` 跨全程、`bigEternities=0`
     * ⇒ 该字段在本版本不能当作「是否已永恒」的判据（多次运行一致复现）。
     * 永恒点数是可靠零点：真实永恒必然产出大量 EP（1e9 量级）。
     */
    fun eternityPointsValue(): Any? = readGameField(player(), "eternityPoints")

    /**
     * [R98] 已完成的永恒次数（`Player.eternities`，3.21 为 `BigDouble`）。
     *
     * **仅作诊断字段**：R94 设备实测全新存档该字段可读到 `1.1e1`（11），
     * 而同一时刻 `eternityPoints`、`bigEternities`、`eternityUpgradeBits`
     * 全部为零。因此它**不得单独作为阶段判据**（R98 §3.2），
     * 只能与真实结算产物交叉核对，见 [OrekiGuiStage]。
     */
    /**
     * `Player.eternities`（BigDouble）。
     *
     * 证据等级：[读码·官方 3.21 smali 实证]
     * `work/base_decoded_321/smali_classes2/kajfosz/antimatterdimensions/player/Player.smali:149`
     * = `.field private eternities:Lkajfosz/antimatterdimensions/BigDouble;`。
     * 注意：[观察] 全新存档该字段可能读作 11（并非 0），所以「是否已永恒」不能用它单判，
     * 见 OrekiStageAuto.eternitiesZero() 的判据。
     */
    fun eternitiesValue(): Any? = readGameField(player(), "eternities")

    /** [R94] `bigEternities`（可能为 Number，读不到返回 null）。 */
    fun bigEternitiesValue(): Any? = readGameField(player(), "bigEternities")

    /**
     * [R98] 已完成的现实次数（`Player.realities`，3.21 为 `BigDouble`）。
     *
     * 这是原版 `f82.p()` 的判据（`realities > 0`），也是现实层级的真实结算产物；
     * 现实重置会把 `eternities` 清零，所以永恒阶段判定必须把本字段计入。
     */
    /**
     * `Player.realities`（BigDouble）。
     *
     * 证据等级：[读码·官方 3.21 smali 实证]
     * `work/base_decoded_321/smali_classes2/kajfosz/antimatterdimensions/player/Player.smali:185`
     * = `.field private realities:Lkajfosz/antimatterdimensions/BigDouble;`。
     * 读不到返回 null（调用方必须自行决定 fail-open / fail-safe，不得静默当作 0）。
     */
    fun realitiesValue(): Any? = readGameField(player(), "realities")

    // ------------------------------------------- [R107-01 A2] Web isOrekiBootstrapRun 的 Android 等价
    //
    // Web 基线（src/core/oreki-bootstrap.js）：
    //   bootstrap = !PlayerProgress.realityUnlocked() || !TimeStudy.reality.isBought
    // 其中 TimeStudy.reality = DilationTimeStudyState.studies[6]（膨胀研究 id 6，即解锁现实的
    // 那一个）；每次现实重置都会清空 player.dilation.studies，所以该窗口在**每个现实循环**
    // 内重新打开。EP 兑换除数 30 与膨胀研究 TT 成本 /1000 都以这个判据为准。
    //
    // Android 原实现只用 realities==0（OrekiEpGainScale），首次现实后立即回到 308，
    // 导致 EP 收益骤降、现实链推进变慢。这里补上「当前现实是否已购买膨胀研究 6」判据，
    // 全异常 fail-closed 返回 true（宁可给缩放，也不回到原版 308 尺度）。
    private var mDilationGetter: java.lang.reflect.Method? = null
    private var mDilationStudiesGetter: java.lang.reflect.Method? = null
    private var mDilationResolved = false

    fun isOrekiBootstrapRun(): Boolean {
        val realities = realitiesValue() ?: return true
        val cmpZero = compareToDouble(realities, 0.0) ?: return true
        if (cmpZero <= 0) return true
        return try {
            val playerObj = player() ?: return true
            if (!mDilationResolved) {
                mDilationResolved = true
                mDilationGetter = try {
                    playerObj.javaClass.getMethod("t")
                } catch (_: Throwable) {
                    null
                }
                val dilation = mDilationGetter?.invoke(playerObj)
                mDilationStudiesGetter = dilation?.let {
                    try {
                        it.javaClass.getMethod("h")
                    } catch (_: Throwable) {
                        null
                    }
                }
            }
            val dilation = mDilationGetter?.invoke(playerObj) ?: return true
            @Suppress("UNCHECKED_CAST")
            val studies = mDilationStudiesGetter?.invoke(dilation) as? List<*> ?: return true
            studies.none { (it as? Number)?.toInt() == 6 }
        } catch (_: Throwable) {
            true
        }
    }

    /** [R98] `bigRealities`（可能为 Number，读不到返回 null）。 */
    fun bigRealitiesValue(): Any? = readGameField(player(), "bigRealities")

    /**
     * [R94] 已购买的永恒升级位图（`Player.eternityUpgradeBits`，BitSet）。
     *
     * 不能用 `eternityUpgrades()` 判「是否买过永恒升级」：那是**静态注册表**
     * （3.20 `x81.i` / 3.21 `x81.a`），任何阶段都非空；真正记录购买状态的是位图。
     */
    fun eternityUpgradeBitsValue(): Any? = readGameField(player(), "eternityUpgradeBits")

    /** 写 `player().brake`（唯一的 Break 写入器）。 */
    fun setBrake(value: Boolean) {
        call(mPlayerX0(), player(), value)
    }

    /** `Player.D()` = IP 货币容器（ln0 实例）。 */
    fun infinityPoints(): Any? = call(mPlayerD(), player())

    // ---------------------------------------------------------------- 打破无限升级
    //
    // R87：OrekiBreakShop 从 Smali 迁入 Kotlin 后，不再直接写 `Lh00;->m` /
    // `Lqr3;->D` 这类短名。这里统一通过 GameApi 的基线绑定解析：
    //   · `h00` 是 3.20 的真实登记表类名，3.21 由 OrekiBaselineBindings 映射；
    //   · 升级实例的公共方法由原版基类继承，反射时直接查实例的 public methods；
    //   · 购买入口仍是原版 `D(Z,Continuation)Z`，不写位图、不扣费、不伪造奖励。
    private var breakRegistryClassCache: Class<*>? = null
    private var breakRegistryClsResolved: Boolean = false
    private fun breakRegistryCls(): Class<*>? {
        if (!breakRegistryClsResolved) {
            breakRegistryClsResolved = true
            breakRegistryClassCache = cls("h00")
        }
        return breakRegistryClassCache
    }

    private var mBreakUpgradesList: Field? = null
    private var mBreakUpgradesListResolved: Boolean = false
    private fun mBreakUpgradesList(): Field? {
        if (!mBreakUpgradesListResolved) {
            mBreakUpgradesListResolved = true
            mBreakUpgradesList = staticField(breakRegistryCls(), "m")
        }
        return mBreakUpgradesList
    }

    /** 原版 12 条打破无限升级列表；读不到时返回空列表。 */
    fun breakUpgrades(): List<Any?> {
        return try {
            @Suppress("UNCHECKED_CAST")
            (mBreakUpgradesList()?.get(null) as? List<Any?>) ?: emptyList()
        } catch (e: Throwable) {
            miss("BreakUpgradeRegistry.m", e)
            emptyList()
        }
    }

    private var mBigDoubleMultiplyInt: Method? = null
    private var mBigDoubleMultiplyIntResolved: Boolean = false
    private fun mBigDoubleMultiplyInt(): Method? {
        if (!mBigDoubleMultiplyIntResolved) {
            mBigDoubleMultiplyIntResolved = true
            mBigDoubleMultiplyInt = method(
                bigDoubleCls(), "multiply", 1, "BigDouble.multiply(I)",
                paramTypeNames = listOf("int"),
            )
        }
        return mBigDoubleMultiplyInt
    }

    /** BigDouble × int，返回新对象；不修改原对象。 */
    fun multiplyBigDoubleByInt(value: Any?, multiplier: Int): Any? {
        if (value == null) return null
        return call(mBigDoubleMultiplyInt(), value, multiplier)
    }

    private var mBigDoubleSubtract: Method? = null
    private var mBigDoubleSubtractResolved: Boolean = false
    private fun mBigDoubleSubtract(): Method? {
        if (!mBigDoubleSubtractResolved) {
            mBigDoubleSubtractResolved = true
            mBigDoubleSubtract = method(
                bigDoubleCls(), "subtract", 1, "BigDouble.subtract(BigDouble)",
                paramTypeNames = listOf("kajfosz.antimatterdimensions.BigDouble"),
            )
        }
        return mBigDoubleSubtract
    }

    /** BigDouble 减法，返回新对象；不修改原对象。 */
    fun subtractBigDouble(value: Any?, other: Any?): Any? {
        if (value == null || other == null) return null
        return call(mBigDoubleSubtract(), value, other)
    }

    /** Break 升级实例的原版可购买判定 `a(false)`。 */
    fun breakUpgradeCanBuy(upgrade: Any?): Boolean {
        if (upgrade == null) return false
        val canBuy = method(
            upgrade.javaClass, "a", 1, "BreakUpgrade.a(Z)",
            paramTypeNames = listOf("boolean"),
        )
        return (call(canBuy, upgrade, false) as? Boolean) ?: false
    }

    /** 永恒升级当前价格（原版 `x()`，返回 BigDouble）。 */
    fun eternityUpgradeCost(upgrade: Any?): Any? {
        if (upgrade == null) return null
        val cost = method(upgrade.javaClass, "x", 0, "EternityUpgrade.x()=cost")
        return call(cost, upgrade)
    }

    /** Break 升级当前价格（原版 `x()`，返回 BigDouble）。 */
    fun breakUpgradeCost(upgrade: Any?): Any? {
        if (upgrade == null) return null
        val cost = method(upgrade.javaClass, "x", 0, "BreakUpgrade.x()")
        return call(cost, upgrade)
    }

    /** Break 升级原版购买入口 `D(false, null)`；与 UI 点击同一条路径。 */
    fun breakUpgradePurchase(upgrade: Any?): Boolean {
        if (upgrade == null) return false
        val purchase = method(upgrade.javaClass, "D", 2, "BreakUpgrade.D(Z,Continuation)")
        val result = call(purchase, upgrade, false, null)
        return (result as? Boolean) ?: false
    }

    // ---------------------------------------------------------------- Player$Auto

    private var mAutoE: Method? = null
    private var mAutoEResolved: Boolean = false
    private fun mAutoE(): Method? {
        if (!mAutoEResolved) {
            mAutoEResolved = true
            mAutoE = method(playerAutoCls(), "e", 0, "Auto.e()=bigCrunch")
        }
        return mAutoE
    }
    private var mAutoJ: Method? = null
    private var mAutoJResolved: Boolean = false
    private fun mAutoJ(): Method? {
        if (!mAutoJResolved) {
            mAutoJResolved = true
            mAutoJ = method(playerAutoCls(), "j", 0, "Auto.j()=dims[]")
        }
        return mAutoJ
    }
    private var mAutoB: Method? = null
    private var mAutoBResolved: Boolean = false
    private fun mAutoB(): Method? {
        if (!mAutoBResolved) {
            mAutoBResolved = true
            mAutoB = method(playerAutoCls(), "B", 0, "Auto.B()=tickspeed")
        }
        return mAutoB
    }
    private var mAutoI: Method? = null
    private var mAutoIResolved: Boolean = false
    private fun mAutoI(): Method? {
        if (!mAutoIResolved) {
            mAutoIResolved = true
            mAutoI = method(playerAutoCls(), "i", 0, "Auto.i()=dimBoost")
        }
        return mAutoI
    }
    private var mAutoP: Method? = null
    private var mAutoPResolved: Boolean = false
    private fun mAutoP(): Method? {
        if (!mAutoPResolved) {
            mAutoPResolved = true
            mAutoP = method(playerAutoCls(), "p", 0, "Auto.p()=galaxy")
        }
        return mAutoP
    }
    private var mAutoZ: Method? = null
    private var mAutoZResolved: Boolean = false
    private fun mAutoZ(): Method? {
        if (!mAutoZResolved) {
            mAutoZResolved = true
            mAutoZ = method(playerAutoCls(), "z", 0, "Auto.z()=sacrifice")
        }
        return mAutoZ
    }
    private var mAutoV: Method? = null
    private var mAutoVResolved: Boolean = false
    private fun mAutoV(): Method? {
        if (!mAutoVResolved) {
            mAutoVResolved = true
            mAutoV = method(playerAutoCls(), "v", 0, "Auto.v()=ipMult")
        }
        return mAutoV
    }
    private var mAutoO: Method? = null
    private var mAutoOResolved: Boolean = false
    private fun mAutoO(): Method? {
        if (!mAutoOResolved) {
            mAutoOResolved = true
            mAutoO = method(playerAutoCls(), "O", 1, "Auto.O(Z)=setIpMult")
        }
        return mAutoO
    }

    /** 大坍缩自动器实例。 */
    fun crunchState(): Any? = call(mAutoE(), auto())

    // [R101 P0] 原版 Auto.eternity 的“可自动运行”判据（active && canEternity）。
    private var mAutoEternityState: Method? = null
    private var mAutoEternityStateResolved: Boolean = false
    private fun mAutoEternityState(): Method? {
        if (!mAutoEternityStateResolved) {
            mAutoEternityStateResolved = true
            mAutoEternityState = method(playerAutoCls(), "o", 0, "Auto.o()=eternity")
        }
        return mAutoEternityState
    }
    private var mEternityAutobuyerCls: Class<*>? = null
    private var mEternityAutobuyerClsResolved: Boolean = false
    private fun eternityAutobuyerCls(): Class<*>? {
        if (!mEternityAutobuyerClsResolved) {
            mEternityAutobuyerClsResolved = true
            mEternityAutobuyerCls = cls("kajfosz.antimatterdimensions.autobuyer.EternityAutobuyerState")
        }
        return mEternityAutobuyerCls
    }
    fun autoEternityCanRun(): Boolean = try {
        val state = call(mAutoEternityState(), auto()) ?: return false
        val methodRef = method(eternityAutobuyerCls(), "c", 0, "EternityAutobuyerState.c()=canRun") ?: return false
        (call(methodRef, state) as? Boolean) ?: false
    } catch (e: Throwable) { miss("autoEternityCanRun", e); false }

    /**
     * [R101 P0] 原版永恒自动器**实例**（Player$Auto.o()）。
     *
     * ABI 取证（work/base_decoded_321/.../player/Player$Auto.smali）：
     * public final o()Lkajfosz/antimatterdimensions/autobuyer/EternityAutobuyerState;
     * 方法体只有一条 iget-object ...->eternity:EternityAutobuyerState;。
     * 即 Auto.o() 返回的**就是**存档里 auto.eternity 那个对象，不是别的自动器。
     */
    fun autoEternityState(): Any? = call(mAutoEternityState(), auto())

    /**
     * [R101 P0] 原版「自动永恒」单项开关 isActive。
     *
     * 取证：AutobuyerState.b()Z 方法体只有 iget-boolean ...->isActive:Z；
     * EternityAutobuyerState 未覆写 b()，故这里读到的就是界面开关本身。
     * 读不到返回 null（fail-closed：调用方按「关闭」处理）。
     */
    fun autoEternityIsActive(): Boolean? = isAutobuyerActive(autoEternityState())

    /**
     * [R104 P0] 原版永恒自动器是否**已解锁**（`EternityAutobuyerState.g()Z`）。
     *
     * 取证（`work/base_decoded_321/smali_classes2/kajfosz/antimatterdimensions/autobuyer/EternityAutobuyerState.smali`）：
     * 135: `.method public final g()Z` → `sget-object p0, Lf91;->r:Ld91;` + `Ly81;->w()Z`
     * （原版里程碑达成判定）。未解锁时界面里**不存在**可切换的「自动永恒」开关，
     * 所以「未解锁 + isActive=false」不是玩家主动关闭，不能按 R101 的关闭口径处理。
     */
    private var mEternityAutobuyerUnlocked: Method? = null
    private var mEternityAutobuyerUnlockedResolved: Boolean = false
    private fun mEternityAutobuyerUnlocked(): Method? {
        if (!mEternityAutobuyerUnlockedResolved) {
            mEternityAutobuyerUnlockedResolved = true
            mEternityAutobuyerUnlocked =
                method(eternityAutobuyerCls(), "g", 0, "EternityAutobuyerState.g()=unlocked")
        }
        return mEternityAutobuyerUnlocked
    }

    /** 原版永恒自动器解锁态；读不到返回 false（fail-closed：不据此放宽门禁）。 */
    fun autoEternityUnlocked(): Boolean = try {
        val state = autoEternityState() ?: return false
        (call(mEternityAutobuyerUnlocked(), state) as? Boolean) ?: false
    } catch (e: Throwable) {
        miss("autoEternityUnlocked", e)
        false
    }

    /** [R104 P0] 一次性启用原版「自动永恒」开关（仅在全新档引导期、解锁后调用）。 */
    fun setAutoEternityActive(active: Boolean) {
        setAutobuyerActive(autoEternityState(), active)
    }

    private var mPrestigeEternityLatchField: Field? = null

    /**
     * [R101 P0] 原版 Game.autoBuyerTick 里「直接永恒」分支的静态闩锁
     * （prestige/c.b:Z）。只读诊断用：true 表示原版侧存在一条绕过 autoEternity 的
     * 结算入口（a.smali 中该字段为真且 MainActivity.mo 为假时，不经任何自动器判据
     * 直接调 prestige/c.d(...)）。
     */
    fun prestigeEternityLatch(): Boolean? = try {
        val handle = if (mPrestigeEternityLatchField != null) {
            mPrestigeEternityLatchField
        } else {
            staticField(prestigeCCls(), "b")?.also { mPrestigeEternityLatchField = it }
        }
        handle?.get(null) as? Boolean
    } catch (e: Throwable) {
        miss("prestige.c.b", e); null
    }

    private var mMainActivityCls: Class<*>? = null
    private var mMainActivityClsResolved = false
    private fun mainActivityCls(): Class<*>? {
        if (!mMainActivityClsResolved) {
            mMainActivityClsResolved = true
            mMainActivityCls = cls("kajfosz.antimatterdimensions.MainActivity")
        }
        return mMainActivityCls
    }

    private var mMainActivityHaltField: Field? = null

    /** [R101 P0] 原版 MainActivity.mo（Game.autoBuyerTick 直接永恒分支的第二个条件）。只读诊断。 */
    fun mainActivityHaltFlag(): Boolean? = try {
        val handle = if (mMainActivityHaltField != null) {
            mMainActivityHaltField
        } else {
            staticField(mainActivityCls(), "mo")?.also { mMainActivityHaltField = it }
        }
        handle?.get(null) as? Boolean
    } catch (e: Throwable) {
        miss("MainActivity.mo", e); null
    }

    private var mOrekiEternityPendingField: Field? = null

    /**
     * [R101 P0] MOD 自己的在途永恒闩锁 OrekiEternity.sEtPending（public static int）。
     *
     * 只读诊断：非 0 说明 OrekiEternity.tryEternity() 已经发起过一次原版永恒，
     * 用于把「结算来自 MOD 永恒层」与「结算来自原版/挑战路径」区分开。
     */
    fun orekiEternityPending(): Int? = try {
        val handle = if (mOrekiEternityPendingField != null) {
            mOrekiEternityPendingField
        } else {
            staticField(eternityCls(), "sEtPending")?.also { mOrekiEternityPendingField = it }
        }
        handle?.get(null) as? Int
    } catch (e: Throwable) {
        miss("OrekiEternity.sEtPending", e); null
    }

    /** 8 个反物质维度自动器（数组）。 */
    fun dimensionAutobuyers(): Array<Any>? {
        val autobuyerArray = call(mAutoJ(), auto()) ?: return null
        return autobuyerArray as? Array<Any>
    }

    fun tickspeedAutobuyer(): Any? = call(mAutoB(), auto())
    fun dimBoostAutobuyer(): Any? = call(mAutoI(), auto())
    fun galaxyAutobuyer(): Any? = call(mAutoP(), auto())
    fun sacrificeAutobuyer(): Any? = call(mAutoZ(), auto())

    /** `player().auto.ipMult` 是否已开。 */
    fun isIpMultEnabled(): Boolean = (call(mAutoV(), auto()) as? Boolean) ?: false

    /** 打开 `player().auto.ipMult`。 */
    fun setIpMultEnabled(value: Boolean) {
        call(mAutoO(), auto(), value)
        markAutobuyerUiDirty()
    }

    // ---------------------------------------------------------------- Player$Options / Records

    private var mOptionsG0: Method? = null
    private var mOptionsG0Resolved: Boolean = false
    private fun mOptionsG0(): Method? {
        if (!mOptionsG0Resolved) {
            mOptionsG0Resolved = true
            mOptionsG0 = method(playerOptionsCls(), "e0", 1, "Options.e0(Z)=autobuyersOn setter", paramTypeNames = listOf("boolean"))
        }
        return mOptionsG0
    }

    /** 写「自动购买器」总开关。 */
    fun setAutobuyersOn(value: Boolean) {
        call(mOptionsG0(), options(), value)
        markAutobuyerUiDirty()
    }

    private var mRecordsJ: Method? = null
    private var mRecordsJResolved: Boolean = false
    private fun mRecordsJ(): Method? {
        if (!mRecordsJResolved) {
            mRecordsJResolved = true
            mRecordsJ = method(playerRecordsCls(), "j", 0, "Records.j()=thisEternity")
        }
        return mRecordsJ
    }
    private var mThisEternityH: Method? = null
    private var mThisEternityHResolved: Boolean = false
    private fun mThisEternityH(): Method? {
        if (!mThisEternityHResolved) {
            mThisEternityHResolved = true
            mThisEternityH = method(thisEternityCls(), "h", 0, "ThisEternity.h()=maxAM")
        }
        return mThisEternityH
    }

    /** `thisEternity.maxAM`（BigDouble）。 */
    fun thisEternityMaxAM(): Any? = call(mThisEternityH(), call(mRecordsJ(), records()))

    // ---------------------------------------------------------------- [R117-01-02c] thisInfinity 只读探针
    //
    // 受管坍缩「是否真的按 maxAM 结算」需要同时读 thisInfinity.maxAM / realTime / time。
    // 绑定证据（冻结 3.21 基线，[读码·smali 实证]）：
    //   · Player$Records.k() = thisInfinity（Player$Records.smali:502-511）；
    //   · Player$ThisInfinity.d() = maxAM / e() = realTime / f() = time
    //     （Player$ThisInfinity.smali:169-215）；
    //   · ku4.g() = a/60000 分钟（ku4.smali:1472-1491），这里 ×60 换回秒。
    // 全部只读，不写任何存档字段。
    private var thisInfinityClassCache: Class<*>? = null
    private var thisInfinityClsResolved: Boolean = false
    private fun thisInfinityCls(): Class<*>? {
        if (!thisInfinityClsResolved) {
            thisInfinityClsResolved = true
            thisInfinityClassCache = cls("kajfosz.antimatterdimensions.player.Player\$ThisInfinity")
        }
        return thisInfinityClassCache
    }

    private var mRecordsK: Method? = null
    private var mRecordsKResolved: Boolean = false
    private fun mRecordsK(): Method? {
        if (!mRecordsKResolved) {
            mRecordsKResolved = true
            mRecordsK = method(playerRecordsCls(), "k", 0, "Records.k()=thisInfinity")
        }
        return mRecordsK
    }

    private var mThisInfinityD: Method? = null
    private var mThisInfinityDResolved: Boolean = false
    private fun mThisInfinityD(): Method? {
        if (!mThisInfinityDResolved) {
            mThisInfinityDResolved = true
            mThisInfinityD = method(thisInfinityCls(), "d", 0, "ThisInfinity.d()=maxAM")
        }
        return mThisInfinityD
    }

    private var mThisInfinityE: Method? = null
    private var mThisInfinityEResolved: Boolean = false
    private fun mThisInfinityE(): Method? {
        if (!mThisInfinityEResolved) {
            mThisInfinityEResolved = true
            mThisInfinityE = method(thisInfinityCls(), "e", 0, "ThisInfinity.e()=realTime")
        }
        return mThisInfinityE
    }

    private var mThisInfinityF: Method? = null
    private var mThisInfinityFResolved: Boolean = false
    private fun mThisInfinityF(): Method? {
        if (!mThisInfinityFResolved) {
            mThisInfinityFResolved = true
            mThisInfinityF = method(thisInfinityCls(), "f", 0, "ThisInfinity.f()=time")
        }
        return mThisInfinityF
    }

    /** `records.thisInfinity`（只读探针用）。 */
    fun thisInfinity(): Any? = call(mRecordsK(), records())

    /** `records.thisInfinity.maxAM`（BigDouble，只读探针用）。 */
    fun thisInfinityMaxAM(): Any? = call(mThisInfinityD(), thisInfinity())

    /** `records.thisInfinity.realTime`（秒；内部按 ku4.g() 分钟 ×60）。 */
    fun thisInfinityRealTimeSeconds(): Double? =
        ku4Minutes(call(mThisInfinityE(), thisInfinity()))?.times(60.0)

    /** `records.thisInfinity.time`（秒；内部按 ku4.g() 分钟 ×60）。 */
    fun thisInfinityTimeSeconds(): Double? =
        ku4Minutes(call(mThisInfinityF(), thisInfinity()))?.times(60.0)

    /** ku4（时间对象）→ 分钟：`ku4.g()` 返回 `a/60000`（ku4.smali:1472-1491 实读）。 */
    private fun ku4Minutes(value: Any?): Double? {
        if (value == null) return null
        val getter = try {
            value.javaClass.methods.firstOrNull {
                it.name == "g" && it.parameterCount == 0 && it.returnType == java.lang.Double.TYPE
            }
        } catch (_: Throwable) {
            null
        }
        return (call(getter, value) as? Number)?.toDouble()
    }

    // ---------------------------------------------------------------- BigDouble

    private var mBigDoubleInit: Method? = null
    private var mBigDoubleInitResolved: Boolean = false
    private fun mBigDoubleInit(): Method? {
        if (!mBigDoubleInitResolved) {
            mBigDoubleInitResolved = true
            mBigDoubleInit = method(bigDoubleCls(), "<init>", 1, "BigDouble(double)")
        }
        return mBigDoubleInit
    }
    private var mBigDoubleCompareDouble: Method? = null
    private var mBigDoubleCompareDoubleResolved: Boolean = false
    private var compareDoubleRetryAtMs: Long = 0L
    private var compareDoubleMissLogged: Boolean = false
    private fun mBigDoubleCompareDouble(): Method? {
        // [R117-01 Kody·medium] 只在**解析成功**时置 resolved；失败按 60s 退避重试。
        // 旧实现在查找前就置 resolved=true，首次瞬时失败会把 `compareTo(D)` 永久锁存为 null，
        // 于是 compareToDouble() 整局返回 null、依赖它的永恒层判据静默退化（读取失败被当成错误阶段）。
        if (mBigDoubleCompareDoubleResolved) return mBigDoubleCompareDouble
        val now = System.currentTimeMillis()
        if (now < compareDoubleRetryAtMs) return null
        // 必须锁定 `(D)I`：同类还有 (I)/(J)/(Object)/(BigDouble) 四份同参数个数重载。
        val parsed = method(
            bigDoubleCls(), "compareTo", 1, "BigDouble.compareTo(D)",
            paramTypeNames = listOf("double"),
        )
        if (parsed == null) {
            compareDoubleRetryAtMs = now + 60_000L
            if (!compareDoubleMissLogged) {
                compareDoubleMissLogged = true
                miss(
                    "BigDouble.compareTo(D)",
                    IllegalStateException("compareTo(D) not found; retry in 60s"),
                )
            }
            return null
        }
        mBigDoubleCompareDouble = parsed
        mBigDoubleCompareDoubleResolved = true
        return parsed
    }

    /** 构造 `BigDouble(double)`。 */
    fun bigDouble(value: Double): Any? {
        val bigDoubleClass = bigDoubleCls() ?: return null
        return try {
            // 构造器不在 methods 里（methods 只含 public 成员方法，构造器要用 constructors）
            val ctor = bigDoubleClass.constructors.firstOrNull { it.parameterCount == 1 }
            ctor?.newInstance(value)
        } catch (e: Throwable) {
            miss("BigDouble(double) ctor", e); null
        }
    }

    /**
     * `BigDouble.compareTo(Double)` → -1/0/1。
     *
     * 接收者为空时必须直接返回 null：旧实现在 null 上 `Method.invoke` 会抛
     * NullPointerException 并被 `miss()` 打成「缺少 compareTo」，把上游的
     * 「读不到对象」误报成「方法不存在」，掩盖了真正原因。
     */
    /**
     * `BigDouble.compareTo(D)I` 的包装；返回负数/0/正数，读不到返回 null。
     *
     * 证据等级：[读码·官方 3.21 smali 实证]
     * `work/base_decoded_321/smali_classes2/kajfosz/antimatterdimensions/BigDouble.smali:3801`
     * = `.method public final compareTo(D)I`。同类还有 (I)/(J)/(Object)/(BigDouble) 四份重载，
     * 因此绑定必须用 `paramTypeNames = listOf("double")` 锁定 (D) 这一份。
     * 调用方必须处理 null（fail-closed 或 fail-safe 由调用方决定）。
     */
    fun compareToDouble(a: Any?, b: Double): Int? {
        if (a == null) return null
        val compareMethod = mBigDoubleCompareDouble() ?: return null
        return try {
            compareMethod.invoke(a, b) as? Int
        } catch (e: Throwable) {
            miss("BigDouble.compareTo", e); null
        }
    }

    // ---------------------------------------------------------------- CrunchAutobuyerState

    private var mCrunchI: Method? = null
    private var mCrunchIResolved: Boolean = false
    private fun mCrunchI(): Method? {
        if (!mCrunchIResolved) {
            mCrunchIResolved = true
            mCrunchI = method(crunchCls(), "I", 0, "Crunch.I()=mode")
        }
        return mCrunchI
    }
    private var mCrunchA: Method? = null
    private var mCrunchAResolved: Boolean = false
    private fun mCrunchA(): Method? {
        if (!mCrunchAResolved) {
            mCrunchAResolved = true
            mCrunchA = method(crunchCls(), "a", 1, "Crunch.a(I)=setMode")
        }
        return mCrunchA
    }
    private var mCrunchL: Method? = null
    private var mCrunchLResolved: Boolean = false
    private fun mCrunchL(): Method? {
        if (!mCrunchLResolved) {
            mCrunchLResolved = true
            mCrunchL = method(crunchCls(), "L", 0, "Crunch.L()=xHighest")
        }
        return mCrunchL
    }
    private var mCrunchP: Method? = null
    private var mCrunchPResolved: Boolean = false
    private fun mCrunchP(): Method? {
        if (!mCrunchPResolved) {
            mCrunchPResolved = true
            mCrunchP = method(crunchCls(), "P", 1, "Crunch.P(BigDouble)=setXHighest")
        }
        return mCrunchP
    }
    private var mCrunchO: Method? = null
    private var mCrunchOResolved: Boolean = false
    private var mCrunchJ: Method? = null
    private var mCrunchJResolved: Boolean = false
    /** `Crunch.J()D` = 玩家配置的原始坍缩间隔（秒）。 */
    private fun mCrunchJ(): Method? {
        if (!mCrunchJResolved) {
            mCrunchJResolved = true
            mCrunchJ = method(crunchCls(), "J", 0, "Crunch.J()=intervalRaw")
        }
        return mCrunchJ
    }
    private fun mCrunchO(): Method? {
        if (!mCrunchOResolved) {
            mCrunchOResolved = true
            mCrunchO = method(crunchCls(), "O", 1, "Crunch.O(D)=setInterval")
        }
        return mCrunchO
    }
    private var mCrunchC: Method? = null
    private var mCrunchCResolved: Boolean = false
    private fun mCrunchC(): Method? {
        if (!mCrunchCResolved) {
            mCrunchCResolved = true
            mCrunchC = method(crunchCls(), "c", 0, "Crunch.c()=canTick")
        }
        return mCrunchC
    }
    private var mCrunchG: Method? = null
    private var mCrunchGResolved: Boolean = false
    private fun mCrunchG(): Method? {
        if (!mCrunchGResolved) {
            mCrunchGResolved = true
            mCrunchG = method(crunchCls(), "g", 0, "Crunch.g()=isUnlocked")
        }
        return mCrunchG
    }
    private var mCrunchV: Method? = null
    private var mCrunchVResolved: Boolean = false
    private fun mCrunchV(): Method? {
        if (!mCrunchVResolved) {
            mCrunchVResolved = true
            mCrunchV = method(crunchCls(), "v", 0, "Crunch.v()=hasMaxedInterval")
        }
        return mCrunchV
    }
    private var mCrunchT: Method? = null
    private var mCrunchTResolved: Boolean = false
    private fun mCrunchT(): Method? {
        if (!mCrunchTResolved) {
            mCrunchTResolved = true
            mCrunchT = method(upgradeableCls(), "t", 0, "Upgradeable.t()=cost")
        }
        return mCrunchT
    }
    private var mCrunchUpA: Method? = null
    private var mCrunchUpAResolved: Boolean = false
    private fun mCrunchUpA(): Method? {
        if (!mCrunchUpAResolved) {
            mCrunchUpAResolved = true
            mCrunchUpA = method(upgradeableCls(), "A", 1, "Upgradeable.A(Z)=buy")
        }
        return mCrunchUpA
    }

    fun crunchMode(s: Any?): Int = (call(mCrunchI(), s) as? Int) ?: -1

    /**
     * `auto.bigCrunch.amount`（AMOUNT 模式阈值，BigDouble）。只读探针用。
     *
     * 字段名来自 Gson 序列化契约（存档 JSON 的 `auto.bigCrunch.amount`），
     * 与 mode/interval 同属自动器配置字段，不是玩家进度。
     */
    fun crunchAmount(s: Any?): Any? = readGameField(s, "amount")

    /** 写入 AMOUNT 阈值（自动化配置；失败返回 false，不伪造成功）。 */
    fun setCrunchAmount(s: Any?, v: Any?): Boolean = writeGameField(s, "amount", v)
    private var mCrunchH: Method? = null
    private var mCrunchHResolved: Boolean = false
    private fun mCrunchH(): Method? {
        if (!mCrunchHResolved) {
            mCrunchHResolved = true
            mCrunchH = method(crunchCls(), "H", 0, "Crunch.H()=increaseWithMult")
        }
        return mCrunchH
    }
    private var mCrunchN: Method? = null
    private var mCrunchNResolved: Boolean = false
    private fun mCrunchN(): Method? {
        if (!mCrunchNResolved) {
            mCrunchNResolved = true
            mCrunchN = method(crunchCls(), "N", 1, "Crunch.N(Z)=setIncreaseWithMult")
        }
        return mCrunchN
    }
    fun crunchIncreaseWithMult(s: Any?): Boolean? = call(mCrunchH(), s) as? Boolean
    fun setCrunchIncreaseWithMult(s: Any?, value: Boolean) {
        call(mCrunchN(), s, value)
        markAutobuyerUiDirty()
    }
    fun setCrunchMode(s: Any?, mode: Int) {
        call(mCrunchA(), s, mode)
        markAutobuyerUiDirty()
    }
    fun crunchXHighest(s: Any?): Any? = call(mCrunchL(), s)
    fun setCrunchXHighest(s: Any?, v: Any?) = call(mCrunchP(), s, v)
    /**
     * 读取玩家配置的原始坍缩间隔（秒）。读不到返回 null（fail-closed，不猜）。
     *
     * [R96] 托管判据需要「实际值」，因此必须能读；`setCrunchInterval` 只能写。
     * 取证：`CrunchAutobuyerState.J()D` 直接 `iget-wide time:D` 返回该字段。
     */
    fun crunchInterval(s: Any?): Double? = call(mCrunchJ(), s) as? Double

    fun setCrunchInterval(s: Any?, v: Double) {
        call(mCrunchO(), s, v)
        markAutobuyerUiDirty()
    }
    fun crunchCanTick(s: Any?): Boolean = (call(mCrunchC(), s) as? Boolean) ?: false
    fun crunchUnlocked(s: Any?): Boolean = (call(mCrunchG(), s) as? Boolean) ?: false
    fun crunchMaxedInterval(s: Any?): Boolean = (call(mCrunchV(), s) as? Boolean) ?: false
    fun crunchCost(s: Any?): Double = (call(mCrunchT(), s) as? Double) ?: Double.MAX_VALUE
    fun crunchBuy(s: Any?) = call(mCrunchUpA(), s, false)

    // ---------------------------------------------------------------- 自动购买器基类

    private var mDimAutobuyerMode: Method? = null
    private var mDimAutobuyerModeResolved: Boolean = false
    private fun mDimAutobuyerMode(): Method? {
        if (!mDimAutobuyerModeResolved) {
            mDimAutobuyerModeResolved = true
            mDimAutobuyerMode = method(
                cls("kajfosz.antimatterdimensions.autobuyer.AntimatterDimensionAutobuyerState"),
                "E", 0, "AntimatterDimensionAutobuyerState.E()=mode",
            )
        }
        return mDimAutobuyerMode
    }
    private var mDimAutobuyerSetMode: Method? = null
    private var mDimAutobuyerSetModeResolved: Boolean = false
    private fun mDimAutobuyerSetMode(): Method? {
        if (!mDimAutobuyerSetModeResolved) {
            mDimAutobuyerSetModeResolved = true
            mDimAutobuyerSetMode = method(
                cls("kajfosz.antimatterdimensions.autobuyer.AntimatterDimensionAutobuyerState"),
                "a", 1, "AntimatterDimensionAutobuyerState.a(I)=setMode",
                paramTypeNames = listOf("int"),
            )
        }
        return mDimAutobuyerSetMode
    }
    fun dimensionAutobuyerMode(a: Any?): Int? = call(mDimAutobuyerMode(), a) as? Int
    fun setDimensionAutobuyerMode(a: Any?, mode: Int) {
        call(mDimAutobuyerSetMode(), a, mode)
        markAutobuyerUiDirty()
    }

    private var mTickspeedAutobuyerMode: Method? = null
    private var mTickspeedAutobuyerModeResolved: Boolean = false
    private fun mTickspeedAutobuyerMode(): Method? {
        if (!mTickspeedAutobuyerModeResolved) {
            mTickspeedAutobuyerModeResolved = true
            mTickspeedAutobuyerMode = method(
                cls("kajfosz.antimatterdimensions.autobuyer.TickspeedAutobuyerState"),
                "D", 0, "TickspeedAutobuyerState.D()=mode",
            )
        }
        return mTickspeedAutobuyerMode
    }
    private var mTickspeedAutobuyerSetMode: Method? = null
    private var mTickspeedAutobuyerSetModeResolved: Boolean = false
    private fun mTickspeedAutobuyerSetMode(): Method? {
        if (!mTickspeedAutobuyerSetModeResolved) {
            mTickspeedAutobuyerSetModeResolved = true
            mTickspeedAutobuyerSetMode = method(
                cls("kajfosz.antimatterdimensions.autobuyer.TickspeedAutobuyerState"),
                "a", 1, "TickspeedAutobuyerState.a(I)=setMode",
                paramTypeNames = listOf("int"),
            )
        }
        return mTickspeedAutobuyerSetMode
    }
    fun tickspeedAutobuyerMode(a: Any?): Int? =
        call(mTickspeedAutobuyerMode(), a) as? Int
    fun setTickspeedAutobuyerMode(a: Any?, mode: Int) {
        call(mTickspeedAutobuyerSetMode(), a, mode)
        markAutobuyerUiDirty()
    }

    private var mDimBoostLimit: Method? = null
    private var mDimBoostLimitResolved: Boolean = false
    private fun mDimBoostLimit(): Method? {
        if (!mDimBoostLimitResolved) {
            mDimBoostLimitResolved = true
            mDimBoostLimit = method(
                cls("kajfosz.antimatterdimensions.autobuyer.DimBoostAutobuyerState"),
                "E", 0, "DimBoostAutobuyerState.E()=limitDimBoosts",
            )
        }
        return mDimBoostLimit
    }
    private var mDimBoostSetLimit: Method? = null
    private var mDimBoostSetLimitResolved: Boolean = false
    private fun mDimBoostSetLimit(): Method? {
        if (!mDimBoostSetLimitResolved) {
            mDimBoostSetLimitResolved = true
            mDimBoostSetLimit = method(
                cls("kajfosz.antimatterdimensions.autobuyer.DimBoostAutobuyerState"),
                "K", 1, "DimBoostAutobuyerState.K(Z)=setLimitDimBoosts",
                paramTypeNames = listOf("boolean"),
            )
        }
        return mDimBoostSetLimit
    }
    private var mDimBoostLimitGalaxies: Method? = null
    private var mDimBoostLimitGalaxiesResolved: Boolean = false
    private fun mDimBoostLimitGalaxies(): Method? {
        if (!mDimBoostLimitGalaxiesResolved) {
            mDimBoostLimitGalaxiesResolved = true
            mDimBoostLimitGalaxies = method(
                cls("kajfosz.antimatterdimensions.autobuyer.DimBoostAutobuyerState"),
                "F", 0, "DimBoostAutobuyerState.F()=limitUntilGalaxies",
            )
        }
        return mDimBoostLimitGalaxies
    }
    private var mDimBoostSetLimitGalaxies: Method? = null
    private var mDimBoostSetLimitGalaxiesResolved: Boolean = false
    private fun mDimBoostSetLimitGalaxies(): Method? {
        if (!mDimBoostSetLimitGalaxiesResolved) {
            mDimBoostSetLimitGalaxiesResolved = true
            mDimBoostSetLimitGalaxies = method(
                cls("kajfosz.antimatterdimensions.autobuyer.DimBoostAutobuyerState"),
                "L", 1, "DimBoostAutobuyerState.L(Z)=setLimitUntilGalaxies",
                paramTypeNames = listOf("boolean"),
            )
        }
        return mDimBoostSetLimitGalaxies
    }
    fun dimBoostLimitDimBoosts(a: Any?): Boolean? =
        call(mDimBoostLimit(), a) as? Boolean
    fun setDimBoostLimitDimBoosts(a: Any?, value: Boolean) {
        call(mDimBoostSetLimit(), a, value)
        markAutobuyerUiDirty()
    }
    fun dimBoostLimitUntilGalaxies(a: Any?): Boolean? =
        call(mDimBoostLimitGalaxies(), a) as? Boolean
    fun setDimBoostLimitUntilGalaxies(a: Any?, value: Boolean) {
        call(mDimBoostSetLimitGalaxies(), a, value)
        markAutobuyerUiDirty()
    }

    private var mGalaxyLimit: Method? = null
    private var mGalaxyLimitResolved: Boolean = false
    private fun mGalaxyLimit(): Method? {
        if (!mGalaxyLimitResolved) {
            mGalaxyLimitResolved = true
            mGalaxyLimit = method(
                cls("kajfosz.antimatterdimensions.autobuyer.GalaxyAutobuyerState"),
                "D", 0, "GalaxyAutobuyerState.D()=limitGalaxies",
            )
        }
        return mGalaxyLimit
    }
    private var mGalaxySetLimit: Method? = null
    private var mGalaxySetLimitResolved: Boolean = false
    private fun mGalaxySetLimit(): Method? {
        if (!mGalaxySetLimitResolved) {
            mGalaxySetLimitResolved = true
            mGalaxySetLimit = method(
                cls("kajfosz.antimatterdimensions.autobuyer.GalaxyAutobuyerState"),
                "H", 1, "GalaxyAutobuyerState.H(Z)=setLimitGalaxies",
                paramTypeNames = listOf("boolean"),
            )
        }
        return mGalaxySetLimit
    }
    fun galaxyLimitGalaxies(a: Any?): Boolean? = call(mGalaxyLimit(), a) as? Boolean
    fun setGalaxyLimitGalaxies(a: Any?, value: Boolean) {
        call(mGalaxySetLimit(), a, value)
        markAutobuyerUiDirty()
    }

    private var mSacrificeAutobuyerSetMultiplier: Method? = null
    private var mSacrificeAutobuyerSetMultiplierResolved: Boolean = false
    private fun mSacrificeAutobuyerSetMultiplier(): Method? {
        if (!mSacrificeAutobuyerSetMultiplierResolved) {
            mSacrificeAutobuyerSetMultiplierResolved = true
            mSacrificeAutobuyerSetMultiplier = method(
                sacrificeAutobuyerCls(),
                "l", 1, "SacrificeAutobuyerState.l(BigDouble)=setMultiplier",
                paramTypeNames = listOf("kajfosz.antimatterdimensions.BigDouble"),
            )
        }
        return mSacrificeAutobuyerSetMultiplier
    }
    fun setSacrificeMultiplier(value: Any?) {
        call(mSacrificeAutobuyerSetMultiplier(), sacrificeAutobuyer(), value)
        markAutobuyerUiDirty()
    }

    private var mBaseI: Method? = null
    private var mBaseIResolved: Boolean = false
    private fun mBaseI(): Method? {
        if (!mBaseIResolved) {
            mBaseIResolved = true
            mBaseI = method(autobuyerBaseCls(), "i", 1, "AutobuyerState.i(Z)=setActive")
        }
        return mBaseI
    }

    /** 打开/关闭某个自动器的 isActive。 */
    fun setAutobuyerActive(a: Any?, active: Boolean) {
        call(mBaseI(), a, active)
        markAutobuyerUiDirty()
    }

    private var mBaseB: Method? = null
    private var mBaseBResolved: Boolean = false
    private fun mBaseB(): Method? {
        if (!mBaseBResolved) {
            mBaseBResolved = true
            // 取证：AutobuyerState.b()Z 直接 iget-boolean ->isActive:Z 并返回（真实字节码，非推断）。
            mBaseB = method(autobuyerBaseCls(), "b", 0, "AutobuyerState.b()=isActive")
        }
        return mBaseB
    }

    /**
     * 读取某个原版自动器**单项**的启用状态 `isActive`。
     *
     * 语义边界（务必与另两个开关区分）：
     *   · 本方法 = 单项开关（`AutobuyerState.isActive`）；
     *   · 原版自动购买器总开关 = `autobuyersOn()`；
     *   · MOD 自动化总开关 = `OrekiAutomationScheduler.isEnabled()`。
     * 三者互不等价，任何一处关闭都不等于另外两处关闭。
     *
     * 读不到返回 null（fail-closed：调用方不得据此写值）。
     */
    fun isAutobuyerActive(a: Any?): Boolean? = call(mBaseB(), a) as? Boolean

    // ---------------------------------------------------------------- [R100 P1] 自动器解锁态

    private val autobuyerUnlockFieldCache = HashMap<Class<*>, Field?>()

    /**
     * [R100 P1] 读取某个自动器的**持久化解锁字段** `isUnlocked`。
     *
     * 取证：`work/base_decoded_321/.../autobuyer/AntimatterDimensionAutobuyerState.smali:18`
     * 声明 `.field private isUnlocked:Z`，`g()` 第 1 条指令即 `iget-boolean ...->isUnlocked:Z`；
     * `TickspeedAutobuyerState.g()` 同形。该字段属于原版存档结构（Serializable），
     * 写它 = 走原版自己的解锁开关，**不是**伪造购买记录（`isBought` 在 Android 端根本不存在）。
     *
     * 维度提升 / 星系 / 大坍缩的 `g()` **没有**该字段（纯挑战完成位），读不到返回 null。
     */
    fun isAutobuyerUnlockedFlag(a: Any?): Boolean? {
        val unlockField = autobuyerUnlockField(a) ?: return null
        return try {
            unlockField.getBoolean(a)
        } catch (error: Throwable) {
            miss("read isUnlocked", error)
            null
        }
    }

    private val autobuyerUnlockMethodCache = HashMap<Class<*>, Method?>()

    /**
     * 读取自动器的原版 `g()Z` 解锁判定。
     *
     * 有持久化 `isUnlocked` 字段的维度/计数频率仍以该字段为准；其余自动器调用
     * 实例真实 `g()`，保留挑战、永恒里程碑与佩勒禁用门禁。读不到返回 null，
     * 调用方必须 fail-closed，不能据此提前启用或显示受管配置。
     */
    fun isAutobuyerActuallyUnlocked(a: Any?): Boolean? {
        if (a == null) return null
        isAutobuyerUnlockedFlag(a)?.let { return it }
        val unlockMethod = try {
            autobuyerUnlockMethodCache.getOrPut(a.javaClass) {
                a.javaClass.methods.firstOrNull {
                    it.name == "g" && it.parameterCount == 0 &&
                        it.returnType == java.lang.Boolean.TYPE
                }
            }
        } catch (error: Throwable) {
            miss("resolve autobuyer g()", error)
            null
        } ?: return null
        return try {
            unlockMethod.invoke(a) as? Boolean
        } catch (error: Throwable) {
            miss("invoke autobuyer g()", error)
            null
        }
    }

    /**
     * [R100 P1] 写原版 `isUnlocked` 字段，返回**写回读校验**后的真实值。
     * 字段不存在（维度提升/星系/大坍缩）返回 null，调用方必须自行区分「不支持」与「写失败」。
     */
    fun setAutobuyerUnlockedFlag(a: Any?, value: Boolean): Boolean? {
        val unlockField = autobuyerUnlockField(a) ?: return null
        return try {
            unlockField.setBoolean(a, value)
            markAutobuyerUiDirty()
            unlockField.getBoolean(a)
        } catch (error: Throwable) {
            miss("write isUnlocked", error)
            null
        }
    }

    private fun autobuyerUnlockField(a: Any?): Field? {
        if (a == null) return null
        val clazz = a.javaClass
        return autobuyerUnlockFieldCache.getOrPut(clazz) {
            try {
                clazz.getDeclaredField("isUnlocked").apply { isAccessible = true }
            } catch (_: NoSuchFieldException) {
                null
            } catch (error: Throwable) {
                miss("resolve isUnlocked", error)
                null
            }
        }
    }

    // ---------------------------------------------------------------- 维度自动器 bulk

    private var mDimD: Method? = null
    private var mDimDResolved: Boolean = false
    private fun mDimD(): Method? {
        if (!mDimDResolved) {
            mDimDResolved = true
            mDimD = method(dimAutobuyerCls(), "D", 0, "DimAutobuyer.D()=bulk")
        }
        return mDimD
    }
    private var mDimN: Method? = null
    private var mDimNResolved: Boolean = false
    private fun mDimN(): Method? {
        if (!mDimNResolved) {
            mDimNResolved = true
            mDimN = method(dimAutobuyerCls(), "N", 1, "DimAutobuyer.N(Z)=upgradeBulk")
        }
        return mDimN
    }

    /** 当前 bulk 值（double）。 */
    fun bulkOf(dim: Any?): Double = (call(mDimD(), dim) as? Double) ?: -1.0

    /** 尝试升一级 bulk（照价扣反物质）。 */
    fun upgradeBulk(dim: Any?) {
        call(mDimN(), dim, true)
    }

    private var mDimensionAmountY: Method? = null
    private var mDimensionAmountYResolved: Boolean = false
    private fun mDimensionAmountY(): Method? {
        if (!mDimensionAmountYResolved) {
            mDimensionAmountYResolved = true
            mDimensionAmountY = method(
                cls("kajfosz.antimatterdimensions.dimension.antimatter.AntimatterDimensionState"),
                "y", 0, "AntimatterDimensionState.y()=amount",
            )
        }
        return mDimensionAmountY
    }

    /** 原版维度当前数量 `AntimatterDimensionState.y()`；读不到返回 null。 */
    fun dimensionAmount(state: Any?): Any? = call(mDimensionAmountY(), state)

    /**
     * 原版维度真实购买次数（存档字段 `bought`）。
     *
     * C9 维度重置后不能使用 `BigDouble(0).compareTo(0.0)` 判断基础链：
     * Android 原版零值在该比较中可能返回正数，导致全部维度买次数仍为 0 时
     * 被误判为已恢复。购买次数是直接的长期计数，读不到返回 null。
     */
    fun dimensionBoughtCount(state: Any?): Long? =
        (readGameField(state, "bought") as? Number)?.toLong()

    // ---------------------------------------------------------------- 无限维度

    private var mIdHolderA: Method? = null
    private var mIdHolderAResolved: Boolean = false
    private fun mIdHolderA(): Method? {
        if (!mIdHolderAResolved) {
            mIdHolderAResolved = true
            mIdHolderA = method(idHolderCls(), "a", 1, "InfinityDimensions.a(I)")
        }
        return mIdHolderA
    }
    private var mIdK: Method? = null
    private var mIdKResolved: Boolean = false
    private fun mIdK(): Method? {
        if (!mIdKResolved) {
            mIdKResolved = true
            mIdK = method(idStateCls(), "k", 0, "ID.k()=requirement")
        }
        return mIdK
    }
    private var mIdG: Method? = null
    private var mIdGResolved: Boolean = false
    private fun mIdG(): Method? {
        if (!mIdGResolved) {
            mIdGResolved = true
            mIdG = method(idStateCls(), "G", 0, "ID.G()=isUnlocked")
        }
        return mIdG
    }
    private var mIdM: Method? = null
    private var mIdMResolved: Boolean = false
    private fun mIdM(): Method? {
        if (!mIdMResolved) {
            mIdMResolved = true
            mIdM = method(idStateCls(), "M", 0, "ID.M()=unlock")
        }
        return mIdM
    }
    private var mIdD: Method? = null
    private var mIdDResolved: Boolean = false
    private fun mIdD(): Method? {
        if (!mIdDResolved) {
            mIdDResolved = true
            mIdD = method(idStateCls(), "D", 0, "ID.D()=isAvailableForPurchase")
        }
        return mIdD
    }
    private var mIdH: Method? = null
    private var mIdHResolved: Boolean = false
    private fun mIdH(): Method? {
        if (!mIdHResolved) {
            mIdHResolved = true
            mIdH = method(idStateCls(), "h", 1, "ID.h(Z)=buyMax")
        }
        return mIdH
    }
    private var mIdI: Method? = null
    private var mIdIResolved: Boolean = false
    private fun mIdI(): Method? {
        if (!mIdIResolved) {
            mIdIResolved = true
            mIdI = method(idStateCls(), "i", 0, "ID.i()=buySingle")
        }
        return mIdI
    }
    private var mIdY: Method? = null
    private var mIdYResolved: Boolean = false
    private fun mIdY(): Method? {
        if (!mIdYResolved) {
            mIdYResolved = true
            mIdY = method(idStateCls(), "y", 0, "ID.y()=purchases")
        }
        return mIdY
    }

    /** 取第 tier 层（1..8）；越界或失败返回 null。 */
    fun infinityDimension(tier: Int): Any? = call(mIdHolderA(), null, tier)

    fun idRequirement(id: Any?): Any? = call(mIdK(), id)
    fun idUnlocked(id: Any?): Boolean = (call(mIdG(), id) as? Boolean) ?: false
    fun idUnlock(id: Any?): Boolean = (call(mIdM(), id) as? Boolean) ?: false
    /** 原版 `D()`：当前是否允许实际购买（EC8 下含剩余额度）。 */
    fun idAvailableForPurchase(id: Any?): Boolean = (call(mIdD(), id) as? Boolean) ?: false
    fun idBuyMax(id: Any?) = call(mIdH(), id, true)
    fun idBuySingle(id: Any?) = call(mIdI(), id)
    fun idPurchases(id: Any?): Long = (call(mIdY(), id) as? Long) ?: 0L

    /** EC8 剩余的无限维度购买额度（存档字段 `ec8InfinityDimensionPurchasesLeft`）。 */
    fun ec8InfinityDimensionPurchasesLeft(): Long? {
        val challenges = readGameField(player() ?: return null, "challenge") ?: return null
        val eternity = readGameField(challenges, "eternity") ?: return null
        return (readGameField(eternity, "ec8InfinityDimensionPurchasesLeft") as? Number)?.toLong()
    }

    /** EC8 剩余的复制器升级购买额度（存档字段 `ec8ReplicantiPurchasesLeft`）。 */
    fun ec8ReplicantiPurchasesLeft(): Long? {
        val challenges = readGameField(player() ?: return null, "challenge") ?: return null
        val eternity = readGameField(challenges, "eternity") ?: return null
        return (readGameField(eternity, "ec8ReplicantiPurchasesLeft") as? Number)?.toLong()
    }

    /**
     * 原版 EC8 的三个复制器升级对象，顺序为概率、间隔、最大复制器星系。
     *
     * 3.21 的 `ReplicantiUpgrades` 外层类名为保留的 `c`，三个静态字段分别是
     * `b/c/d`。本方法只取对象，不读取或写入其资源字段。
     */
    fun ec8ReplicantiUpgrades(): List<Any>? {
        return try {
            val owner = cls("kajfosz.antimatterdimensions.infinity.replicanti.c") ?: return null
            val upgrades = ArrayList<Any>(3)
            for (fieldName in listOf("b", "c", "d")) {
                upgrades.add(staticField(owner, fieldName)?.get(null) ?: return null)
            }
            upgrades
        } catch (e: Throwable) {
            miss("EC8 replicanti upgrades", e)
            null
        }
    }

    /** 原版复制器升级 `l()`：当前是否仍可购买（余额、上限与 EC8 额度均已校验）。 */
    fun replicantiUpgradeCanBuy(upgrade: Any?): Boolean {
        if (upgrade == null) return false
        val canBuy = method(upgrade.javaClass, "l", 0, "ReplicantiUpgrade.l()=canBuy")
        return (call(canBuy, upgrade) as? Boolean) ?: false
    }

    /** 原版复制器升级等级 `h()`，用于验证购买确实改变了状态。 */
    fun replicantiUpgradeLevel(upgrade: Any?): Long? {
        if (upgrade == null) return null
        val level = method(upgrade.javaClass, "h", 0, "ReplicantiUpgrade.h()=level")
        return (call(level, upgrade) as? Number)?.toLong()
    }

    /** 原版复制器升级真实购买入口 `b()`；扣 IP、更新升级并递减 EC8 额度。 */
    fun replicantiUpgradePurchase(upgrade: Any?) {
        if (upgrade == null) return
        val purchase = method(upgrade.javaClass, "b", 0, "ReplicantiUpgrade.b()=purchase")
        call(purchase, upgrade)
    }

    /**
     * ID1 的「永恒未解锁」IP 门槛（原版 `InfinityDimensionState.f`，3.20 实测 1e8）。
     *
     * 为什么读静态字段而不是写 1e8：`hasIPUnlock` 只对 ID1 且 `!PlayerProgress.eternityUnlocked()`
     * 生效，门槛值本身由原版 `BASE_COSTS[1]` 推出。写死数字会在版本调价时静默错判，
     * 因此这里取的原版对象就是 `v()` 里参与比较的那个 `f`。
     */
    fun idIpRequirement(id: Any?): Any? = try {
        val fieldOwner = id?.javaClass ?: idStateCls() ?: return null
        fieldOwner.getField("f").get(null)
    } catch (e: Throwable) {
        miss("ID.f=ipRequirement", e); null
    }

    /**
     * 当前是否处于任一挑战中（普通 / 无限 / 永恒）。
     *
     * 直接读 `player.challenge.<type>.current != 0`，与 Web 端
     * `NormalChallenge.isRunning || InfinityChallenge.isRunning || EternityChallenge.isRunning`
     * 同义；不依赖挑战类单例是否存在，避免老版本或挑战未解锁时反射失败。
     *
     * 读不到状态时返回 **true**（fail-closed）：调用方都用它决定「要不要花资源」，
     * 把「不知道」当成「不在挑战」会在挑战里误买，代价不可逆；
     * 当成「在挑战」最多是暂停一拍自动购买，下一拍会自愈。
     */
    // ---------------------------------------------------------------- 诊断：永恒挑战（EC）状态
    /**
     * [R96] 只读诊断：把 `player.challenge.eternity` 的真实状态打出来。
     *
     * 存在理由：`OrekiChallengeAuto` 是静默实现（无任何日志），实测 `unlocked=0`、
     * `completions` 全 0 时无法从日志判断它停在哪一步。本方法只读，不写任何字段，
     * 不改变任何行为，仅供定位使用。
     *
     * 读不到的项一律返回 null（fail-closed：宁可少报，不猜值）。
     */
    // ---------------------------------------------------------------- 诊断：EC 研究可购买性
    /**
     * [R96] 只读诊断：对第 [ecId] 关的 EC 研究调用原版可购买判据 `A(Z)Z`。
     *
     * 存在理由：真机实测 EC 恒为 unlocked=0 / current=0 / 完成数 0，而
     * `OrekiChallengeAuto` 是静默实现，无法判断是「必需普通研究一个都没买」还是
     * 「命中了但附加标记为假」。本方法只读，不写任何字段。
     *
     * 返回 null 表示反射失败（fail-closed：不猜）。
     */
    fun ecStudyPurchasable(ecId: Int): Boolean? = try {
        // [R96] `d51` 在**默认包**（smali_classes2/d51.smali 无 package 声明），
        // 真机实测 ClassNotFoundException: kajfosz.antimatterdimensions.d51，故用裸名。
        val factory = Class.forName("d51")
        val aI = factory.getMethod("a", Integer.TYPE)
        val study = aI.invoke(null, ecId)
        if (study == null) null else {
            val aZ = study.javaClass.getMethod("A", java.lang.Boolean.TYPE)
            aZ.invoke(study, java.lang.Boolean.TRUE) as? Boolean
        }
    } catch (t: Throwable) {
        Log.i("OREKI_EC_DIAG", "ecStudyPurchasable(" + ecId + ") failed: " + t)
        null
    }

    fun eternityChallengeState(): Map<String, Any?> {
        val out = LinkedHashMap<String, Any?>()
        val currentPlayer = player() ?: return out + ("error" to "player=null")
        val challenges = readGameField(currentPlayer, "challenge") ?: return out + ("error" to "challenge=null")
        val ec = readGameField(challenges, "eternity") ?: return out + ("error" to "eternity=null")
        out["unlocked"] = readGameField(ec, "unlocked") as? Int
        out["current"] = readGameField(ec, "current") as? Int
        val comps = readGameField(ec, "completions") as? IntArray
        out["completions"] = comps?.joinToString(",")
        out["maxedCount"] = comps?.count { it >= 5 }
        out["totalCompletions"] = comps?.sum()
        return out
    }

    /** EC4 第五次要求零次无限。读不到关号或次数时交给一般挑战策略处理。 */
    fun ec4RequiresZeroInfinities(): Boolean {
        val challenges = readGameField(player() ?: return false, "challenge") ?: return false
        val ec = readGameField(challenges, "eternity") ?: return false
        if (readGameField(ec, "current") != 4) return false
        val completions = readGameField(ec, "completions") as? IntArray ?: return false
        return completions.getOrNull(3) == 4
    }

    fun inAnyChallenge(): Boolean {
        val currentPlayer = player() ?: return true
        val challenges = readGameField(currentPlayer, "challenge") ?: return true
        for (challengeType in arrayOf("normal", "infinity", "eternity")) {
            val state = readGameField(challenges, challengeType) ?: return true
            val current = readGameField(state, "current") as? Int ?: return true
            if (current != 0) return true
        }
        return false
    }

    /**
     * [R126] 当前永恒挑战是否已经满足原版完成条件。
     *
     * 仅调用官方挑战对象的 `z()`（goalReached）和 `O(completions)`（restrictionOk）；
     * 不读取或写入完成位，也不代替 `prestige.c` 的真实永恒/挑战结算。
     * EC4/EC12 的 restriction 由同一官方方法判定，不能用固定次数猜测。
     */
    fun currentEternityChallengeCanBeCompleted(): Boolean? = try {
        val registry = Class.forName("x81")
        val challenge = registry.getMethod("c").invoke(null) ?: return false
        val completions = challenge.javaClass
            .getMethod("I")
            .invoke(challenge) as? Int ?: return null
        val goalReached = challenge.javaClass
            .getMethod("z")
            .invoke(challenge) as? Boolean ?: return null
        val restrictionOk = challenge.javaClass
            .getMethod("O", Integer.TYPE)
            .invoke(challenge, completions) as? Boolean ?: return null
        goalReached && restrictionOk
    } catch (t: Throwable) {
        miss("currentEternityChallengeCanBeCompleted", t)
        null
    }

    /**
     * 当前普通挑战 ID。`null` 表示读取失败，调用方必须 fail-closed。
     *
     * 该读取只用于高成本自动化让路判定，不修改挑战状态，也不替代原版结算。
     */
    fun normalChallengeCurrent(): Int? {
        val currentPlayer = player() ?: return null
        val challenges = readGameField(currentPlayer, "challenge") ?: return null
        val normal = readGameField(challenges, "normal") ?: return null
        return readGameField(normal, "current") as? Int
    }

    /** 当前无限挑战 ID。`null` 表示读取失败，调用方必须 fail-closed。 */
    fun infinityChallengeCurrent(): Int? {
        val currentPlayer = player() ?: return null
        val challenges = readGameField(currentPlayer, "challenge") ?: return null
        val infinity = readGameField(challenges, "infinity") ?: return null
        return readGameField(infinity, "current") as? Int
    }

    /** 普通挑战指定关卡是否已完成。读取失败返回 null。 */
    fun normalChallengeCompleted(id: Int): Boolean? {
        val currentPlayer = player() ?: return null
        val challenges = readGameField(currentPlayer, "challenge") ?: return null
        val normal = readGameField(challenges, "normal") ?: return null
        val bits = readGameField(normal, "completedBits") ?: return null
        return bitSetHas(bits, id)
    }

    private var normalChallengeRegistryClassCache: Class<*>? = null
    private var normalChallengeRegistryClsResolved: Boolean = false
    private fun normalChallengeRegistryCls(): Class<*>? {
        if (!normalChallengeRegistryClsResolved) {
            normalChallengeRegistryClsResolved = true
            normalChallengeRegistryClassCache = cls(obf("n63"))
        }
        return normalChallengeRegistryClassCache
    }

    private var normalChallengeGetMethod: Method? = null
    private var normalChallengeGetResolved: Boolean = false
    private fun normalChallengeGet(): Method? {
        if (!normalChallengeGetResolved) {
            normalChallengeGetResolved = true
            normalChallengeGetMethod = method(
                normalChallengeRegistryCls(),
                "a",
                1,
                "n63.a(I)=normalChallenge",
            )
        }
        return normalChallengeGetMethod
    }

    private var normalChallengeGoalReachedMethod: Method? = null
    private var normalChallengeGoalReachedResolved: Boolean = false
    private fun normalChallengeGoalReached(): Method? {
        if (!normalChallengeGoalReachedResolved) {
            val challenge = call(normalChallengeGet(), null, 1) ?: return null
            normalChallengeGoalReachedResolved = true
            normalChallengeGoalReachedMethod = method(
                challenge.javaClass,
                "v",
                0,
                "NormalChallengeState.v()=goalReached",
            )
        }
        return normalChallengeGoalReachedMethod
    }

    /**
     * 当前普通挑战是否已满足原版目标。
     *
     * `v()` 是原版挑战实例自己的完成判据；`canBigCrunch()` 只表示可以执行结算，
     * 两者必须同时成立才允许 MOD 主动请求原版大坍缩。读取失败返回 null。
     */
    fun normalChallengeGoalReached(id: Int): Boolean? {
        if (id !in 1..12) return null
        val challenge = call(normalChallengeGet(), null, id) ?: return null
        return call(normalChallengeGoalReached(), challenge) as? Boolean
    }

    // ---------------------------------------------------------------- 货币（ln0 / bn0）

    private var mHolderW: Field? = null
    private var mHolderWResolved: Boolean = false
    private fun mHolderW(): Field? {
        if (!mHolderWResolved) {
            mHolderWResolved = true
            mHolderW = staticField(currencyHolderCls(), "w")
        }
        return mHolderW
    }
    private var mImplW: Method? = null
    private var mImplWResolved: Boolean = false
    private fun mImplW(): Method? {
        if (!mImplWResolved) {
            mImplWResolved = true
            // 3.20 rp0.K 为玩家现值，G 为佩勒分支；必须保留原版玩家口径。
            // 3.20 与 3.21 的货币实现都保留 K()（玩家现值）/G()（佩勒分支）；
            // 只有 3.19 使用 w()。不能因为 3.21 没有 bq0 类就退回旧名。
            mImplW = method(currencyImplCls(), if (isBaselineModern()) "K" else "w", 0, "Infinity points current value")
        }
        return mImplW
    }
    private var mImplI: Method? = null
    private var mImplIResolved: Boolean = false
    // [R96] 3.21 把「判够 + 扣减」从 `o(BigDouble)Z` 改名为 `p(BigDouble)Z`
    // （`l` = 判够、`v` = 扣减，`p` = 两者组合，逐指令核对）。
    // 旧绑定在 3.21 每次都 IllegalArgument/NoSuchMethod ⇒ 真扣费路径全程失效。
    /**
     * 真扣减：`Currency.o(BigDouble)Z` —— 原版「判够 + 扣减」一步到位。
     *
     * R82 根因修复（两次踩坑后的最终结论，附字节码证据）：
     *   · `bq0.i(BigDouble)Z` 只是**余额是否足够**的比较（compareTo + if-ltz），
     *     **不扣钱**。R81 把它当购买入口，于是「判够 → 涨级」却不扣费，属于伪造进度。
     *   · `bq0.u(BigDouble)Lbq0;` 才是真扣（`subtract` + `m()` 写回），但无余额校验，
     *     负余额也会照扣。
     *   · `bq0.o(BigDouble)Z` 是原版组合：`if (i(cost)) { u(cost); return true; }`，
     *     即 Web 端 `Currency.purchase(cost)` 的等价物。
     * 因此这里锁定 `o`：一次调用同时完成「判够」与「真扣」，返回值即是否成交。
     */
    private fun mImplI(): Method? {
        if (!mImplIResolved) {
            mImplIResolved = true
            val bigDoubleType = listOf("kajfosz.antimatterdimensions.BigDouble")
            mImplI = methodOrNull(currencyHolderCls(), "p", 1, bigDoubleType)
                ?: methodOrNull(currencyHolderCls(), "o", 1, bigDoubleType)
            if (mImplI == null) miss("Currency.purchase(BigDouble)", null)
        }
        return mImplI
    }

    /** IP 货币容器。 */
    fun ipCurrency(): Any? = try {
        mHolderW()?.get(null)
    } catch (e: Throwable) {
        miss("ln0.w", e); null
    }

    /** 货币现值（BigDouble）。 */
    fun currencyValue(c: Any?): Any? = call(mImplW(), c)

    /**
     * 真扣费：调原版 `Currency.o(BigDouble)Z`，返回是否真的成交。
     *
     * `o()` 内部先 `i(cost)` 比余额、再 `u(cost)` 做 `subtract + m()` 写回，
     * 与 Web `Currency.infinityPoints.purchase(cost)` 完全同义，因此这里**不再**
     * 自己判一次余额（重复判定会让两端口径分叉）；`false` 即「余额不足，未扣」。
     * 不直接写 player 字段，全程走原版入口。
     */
    fun currencyBuy(c: Any?, cost: Any?): Boolean {
        if (c == null || cost == null) return false
        return (call(mImplI(), c, cost) as? Boolean) ?: false
    }

    /** BigDouble 之间比较：<0 / 0 / >0，失败返回 null（精确锁定 `(BigDouble)I`）。 */
    // [R116-03-01 Kody] 缓存 compareTo(BigDouble) 句柄：旧实现每次 `a.javaClass.methods` 返回新数组
    // 再做 firstOrNull 线性扫描，而该函数在 onAutoBuyerTick 内每 tick 调用一次，属新增每帧反射分配。
    // 证据：[读码·官方 3.21 smali 实证] `BigDouble.smali:4087` = `.method public compareTo(BigDouble)I`；
    // 同类另有 (D)/(I)/(J)/(Object) 重载，因此必须用 paramTypeNames 锁定 BigDouble 这一份。
    private var mBigDoubleCompareBigDouble: java.lang.reflect.Method? = null
    private var mBigDoubleCompareBigDoubleResolved: Boolean = false
    private var compareBigDoubleRetryAtMs: Long = 0L
    private var compareBigDoubleMissLogged: Boolean = false
    private fun mBigDoubleCompareBigDouble(): java.lang.reflect.Method? {
        // [R116-03-01 Kody·critical] 只在**解析成功**时置 resolved；失败按 60s 退避重试，
        // 避免首次瞬时失败把句柄永久固化为 null，使 compareBigDoubles 恒返回 null、
        // realities 变化判据静默走失败分支。
        if (mBigDoubleCompareBigDoubleResolved) return mBigDoubleCompareBigDouble
        val now = System.currentTimeMillis()
        if (now < compareBigDoubleRetryAtMs) return null
        val parsed = method(
            bigDoubleCls(), "compareTo", 1, "BigDouble.compareTo(BigDouble)",
            paramTypeNames = listOf("kajfosz.antimatterdimensions.BigDouble"),
        )
        if (parsed == null) {
            compareBigDoubleRetryAtMs = now + 60_000L
            if (!compareBigDoubleMissLogged) {
                compareBigDoubleMissLogged = true
                miss("BigDouble.compareTo(BigDouble)",
                    IllegalStateException("compareTo(BigDouble) not found; retry in 60s"))
            }
            return null
        }
        mBigDoubleCompareBigDouble = parsed
        mBigDoubleCompareBigDoubleResolved = true
        return parsed
    }

    fun compareBigDoubles(a: Any?, b: Any?): Int? {
        if (a == null || b == null) return null
        val compareMethod = mBigDoubleCompareBigDouble() ?: return null
        return try {
            compareMethod.invoke(a, b) as? Int
        } catch (e: Throwable) {
            miss("BigDouble.compareTo(BigDouble)", e); null
        }
    }

    // ---------------------------------------------------------------- ipMult 升级

    private var mAz1A: Field? = null
    private var mAz1AResolved: Boolean = false
    private fun mAz1A(): Field? {
        if (!mAz1AResolved) {
            mAz1AResolved = true
            mAz1A = staticField(infUpgradesCls(), "a")
        }
        return mAz1A
    }
    private var mAz1S: Field? = null
    private var mAz1SResolved: Boolean = false
    private fun mAz1S(): Field? {
        if (!mAz1SResolved) {
            mAz1SResolved = true
            mAz1S = staticField(infUpgradesCls(), "s")
        }
        return mAz1S
    }
    private var mIpMultX: Method? = null
    private var mIpMultXResolved: Boolean = false
    private fun mIpMultX(): Method? {
        if (!mIpMultXResolved) {
            mIpMultXResolved = true
            mIpMultX = method(ipMultCls(), "x", 0, "ipMult.x()=cost")
        }
        return mIpMultX
    }
    private var mIpMultY: Method? = null
    private var mIpMultYResolved: Boolean = false
    private fun mIpMultY(): Method? {
        if (!mIpMultYResolved) {
            mIpMultYResolved = true
            mIpMultY = method(ipMultCls(), "y", 0, "ipMult.y()=currency")
        }
        return mIpMultY
    }
    private var mIpMultI: Method? = null
    private var mIpMultIResolved: Boolean = false
    private fun mIpMultI(): Method? {
        if (!mIpMultIResolved) {
            mIpMultIResolved = true
            mIpMultI = method(ipMultCls(), "I", 0, "ipMult.I()=level")
        }
        return mIpMultI
    }
    private var mIpMultJ: Method? = null
    private var mIpMultJResolved: Boolean = false
    private fun mIpMultJ(): Method? {
        if (!mIpMultJResolved) {
            mIpMultJResolved = true
            mIpMultJ = method(ipMultCls(), "J", 1, "ipMult.J(J)=setLevel")
        }
        return mIpMultJ
    }

    /** ipMult 升级实例。 */
    fun ipMultUpgrade(): Any? = try {
        mAz1A()?.get(null)
    } catch (e: Throwable) {
        miss("az1.a", e); null
    }

    /** 全部无限升级列表（17 项一次性 + ipMult）。 */
    @Suppress("UNCHECKED_CAST")
    fun infinityUpgrades(): List<Any>? = try {
        (mAz1S()?.get(null) as? List<Any>)
    } catch (e: Throwable) {
        miss("az1.s", e); null
    }

    /** 原版 passiveGen 升级，3.21 注册为 m22.m。 */
    private val passiveIpUpgradeField by lazy { staticField(infUpgradesCls(), "m") }

    fun passiveIpUpgrade(): Any? = passiveIpUpgradeField?.get(null)

    fun ipMultCost(u: Any?): Any? = call(mIpMultX(), u)
    fun ipMultCurrency(u: Any?): Any? = call(mIpMultY(), u)
    fun ipMultLevel(u: Any?): Long = (call(mIpMultI(), u) as? Long) ?: 0L
    fun setIpMultLevel(u: Any?, level: Long) = call(mIpMultJ(), u, level)

    // ---------------------------------------------------------------- fp3（无限升级基类）

    private var mUpB: Method? = null
    private var mUpBResolved: Boolean = false
    private fun mUpB(): Method? {
        if (!mUpBResolved) {
            mUpBResolved = true
            mUpB = method(upgradeBaseCls(), "B", 0, "Upgrade.B()=isBought")
        }
        return mUpB
    }
    private val ipMultPurchaseGate by lazy {
        method(ipMultCls(), "a", 1, "Upgrade.a(Z)=canPurchase",
            paramTypeNames = listOf("boolean"))
    }

    fun canBuyIpMult(upgrade: Any?): Boolean = call(ipMultPurchaseGate, upgrade, false) == true

    private var mUpD: Method? = null
    private var mUpDResolved: Boolean = false
    private fun mUpD(): Method? {
        if (!mUpDResolved) {
            mUpDResolved = true
            mUpD = method(upgradeBaseCls(), "D", 2, "Upgrade.D(Z,Continuation)=buy")
        }
        return mUpD
    }

    fun upgradeBought(u: Any?): Boolean = (call(mUpB(), u) as? Boolean) ?: false

    /** 尝试购买一项一次性升级；返回是否真的买到。 */
    fun upgradeBuy(u: Any?): Boolean {
        if (!upgradeBought(u)) {
            val purchaseResult = call(mUpD(), u, false, null) as? Boolean
            return purchaseResult ?: false
        }
        return false
    }

    // ---------------------------------------------------------------- R81 永恒商店兼容入口

    /** 只读取原版字段；名称来自序列化契约，禁止以此入口直接修改玩家存档。 */
    // [R116-03-01 Kody] 缓存 Field 句柄：旧实现每帧 `getDeclaredField` + `setAccessible`，
    // 而 realities/eternities 等字段在 onAutoBuyerTick 内被反复读取，属每帧反射分配。
    // 按「类名 + 字段名」缓存；解析失败不缓存，保留可重试。
    private val gameFieldCache = java.util.concurrent.ConcurrentHashMap<String, java.lang.reflect.Field>()
    private fun gameField(owner: Any, fieldName: String): java.lang.reflect.Field? {
        val key = owner.javaClass.name + "#" + fieldName
        gameFieldCache[key]?.let { return it }
        return try {
            owner.javaClass.getDeclaredField(fieldName).apply { isAccessible = true }
                .also { gameFieldCache[key] = it }
        } catch (error: Throwable) {
            // [R117-01 Kody·medium] 查找失败只在唯一一次查找处记录原因；
            // 调用方不再重复查找（见 readGameField）。
            miss("field $fieldName on ${owner.javaClass.simpleName}", error)
            null
        }
    }

    private fun readGameField(owner: Any?, fieldName: String): Any? {
        if (owner == null) return null
        // [R117-01 Kody·medium] gameField() 返回 null 说明同一次 getDeclaredField/setAccessible
        // 刚刚抛过异常（gameField 已记录 miss）。旧实现在这里原样再查找一次，必然再次失败，
        // 使每帧每次读取失败付出两次反射查找 + 两次异常，正好放大本方法想消除的每帧开销。
        // 失败不缓存、下一次读取仍会重试，保持「可重试」语义。
        val cached = gameField(owner, fieldName) ?: return null
        return try {
            cached.get(owner)
        } catch (error: Throwable) {
            miss("read $fieldName", error)
            null
        }
    }

    /** 只写原版自动购买器配置字段（非玩家进度字段）：用于把接管后的默认「每帧永恒」改成 X_HIGHEST×10。 */
    private fun writeGameField(owner: Any?, fieldName: String, value: Any?): Boolean {
        if (owner == null) return false
        return try {
            owner.javaClass.getDeclaredField(fieldName).apply { isAccessible = true }.set(owner, value)
            true
        } catch (error: Throwable) {
            miss("write $fieldName", error)
            false
        }
    }

    // ------------------------------------------------ [R107-01 P0] 接管自动永恒时纠正结算模式
    //
    // 缺陷（与 Web 同一根因，web report reports/R107-01/ep-wall-fix/ 逐帧实证）：
    // R104 首次永恒后接管原版「自动永恒」开关，但原版默认配置是 MODE=AMOUNT、amount=1
    // ⇒ Player.canEternity 为真的每一帧立即永恒；永恒里程碑的被动 IP 又让 canEternity 很快恢复
    // ⇒ 「每帧永恒重置」循环：thisEternity.maxIP 永远停在起始值、gainedEP 恒 ~1e5、EP 冻结、
    // realities 卡住、isRealityAvailable 永假。
    // 处理：仅在「新档首次接管 + 原版配置仍为默认值」时改为 MODE=X_HIGHEST、xHighest=10
    // （等价 R50 的「收益 ≥ 10× 当前 EP」门槛），不覆盖玩家自定义配置。
    private var eternityAutobuyerModeFixed = false

    fun configureEternityAutobuyerXHighest(multiplier: Double): Boolean {
        if (eternityAutobuyerModeFixed) return true
        val state = autoEternityState() ?: return false
        return try {
            val mode = (readGameField(state, "mode") as? Int) ?: return false
            val xHighest = readGameField(state, "xHighest")
            val amount = readGameField(state, "amount")
            val amountIsDefault = compareToDouble(amount, 1.0)?.let { it == 0 } ?: false
            val xHighestIsDefault = compareToDouble(xHighest, 1.0)?.let { it == 0 } ?: false
            if (mode != 0 || !amountIsDefault || !xHighestIsDefault) {
                // 玩家已自定义：不改，直接标记完成。
                eternityAutobuyerModeFixed = true
                return true
            }
            val okMode = writeGameField(state, "mode", 2)
            val okX = writeGameField(state, "xHighest", bigDouble(multiplier))
            val verified = okMode && okX &&
                (readGameField(state, "mode") as? Int) == 2 &&
                compareToDouble(readGameField(state, "xHighest"), multiplier)?.let { it == 0 } == true
            if (verified) {
                eternityAutobuyerModeFixed = true
                Log.i("OREKI_ET_GATE", "bootstrap: eternity autobuyer mode=X_HIGHEST xHighest=" + multiplier)
            }
            verified
        } catch (error: Throwable) {
            miss("eternity autobuyer mode", error)
            false
        }
    }

    /** 三类挑战均退出、且已播种首个时间维度时，才允许商店自动购买。 */
    fun canAutomateEternityUpgrades(): Boolean {
        // 挑战判定复用 inAnyChallenge()，避免两套遍历在后续版本改字段时漂移。
        if (inAnyChallenge()) return false
        return try {
            val dimensionFactory = cls("kajfosz.antimatterdimensions.dimension.time.a") ?: return false
            val firstDimension = dimensionFactory.getMethod("a", Int::class.javaPrimitiveType).invoke(null, 1)
            (readGameField(firstDimension, "bought") as? Long ?: 0L) > 0L
        } catch (error: Throwable) {
            // 升级版本若改变工厂签名，保守停止本动作，不抢占时间维度启动资金。
            miss("first time dimension", error)
            false
        }
    }

    /** 3.20 x81.i 仅含六项一次性永恒升级；h 另含可重复项，不能误用。 */
    /** [R94] 该注册表在 3.21 已改名/不存在：只告警一次，避免每帧刷屏（实测每秒数十条）。 */
    private var eternityUpgradesMissing: Boolean = false

    fun eternityUpgrades(): List<Any> {
        if (!isBaselineModern()) return emptyList()
        if (eternityUpgradesMissing) return emptyList()
        // [R96] 3.21 的永恒升级注册表是 `h91`（a=epMult、b..g=6 项一次性、i=6 项列表、
        // h=含 epMult 的 7 项列表），元素是 `g91 extends tw extends is3`，B()/D() 可用。
        // 旧绑定读 `x81`：3.21 的 `x81` 已变成**永恒挑战**注册表（a=挑战列表），
        // 元素不是升级基类 ⇒ 每次 upgradeBought/upgradeBuy 抛 IllegalArgumentException，
        // 实测每 5.5 分钟 2268 条 OREKI_API_MISS，永恒升级永远买不到。
        // 顺序：h91.i → h91.h → x81.i → x81.a（3.20 兼容）。
        for (holderName in arrayOf("h91", "x81")) {
            val holder = cls(holderName) ?: continue
            for (fieldName in arrayOf("i", "h", "a")) {
                try {
                    @Suppress("UNCHECKED_CAST")
                    val list = holder.getField(fieldName).get(null) as? List<Any>
                    if (list != null && list.isNotEmpty()) return list
                } catch (_: Throwable) {
                    // 继续尝试下一个字段名
                }
            }
        }
        eternityUpgradesMissing = true
        miss("eternity upgrade registry", NoSuchFieldException("h91.i / x81.i / x81.a"))
        return emptyList()
    }

    // ---------------------------------------------------------------- IU15（R83）

    // IU15「理想之构」的原版对象是 `reality.imaginary_upgrades.b.k`（3.20 实测：
    // b 的 15 条实例成本序列 5e7,5e7,5e7,3.5e8,1e9,… 与 Web IU11..IU25 逐位一致，
    // 本地 id = WebId - 11 ⇒ Web 的 IU15 = 本地的 b.k）。
    //
    // 购买入口必须走父类 `qr3.D(Z, Continuation)Boolean`，它在内部依次做
    //   `a(Z)` 判可买 → `y().o(cost)` **真实扣虚幻机器** → `E(true)` 置已买位
    //   → `C(ZZ)` 触发解锁通知；
    // 不能自己置位：`qw.E(Z)` 只是 BitSet 写位，绕过扣费就是伪造进度。
    private fun iu15Obj(): Any? = try {
        val holder = cls("kajfosz.antimatterdimensions.reality.imaginary_upgrades.b") ?: return null
        staticField(holder, "k")?.get(null)
    } catch (error: Throwable) {
        miss("IU15 object", error)
        null
    }

    /** IU15 是否已真实购买（原版 `qw.B()Z` 读同一位）。 */
    fun iu15Bought(): Boolean {
        val upgrade = iu15Obj() ?: return false
        return (call(mQrB(), upgrade) as? Boolean) ?: false
    }

    private var mQrB: Method? = null
    private var mQrBResolved: Boolean = false
    private fun mQrB(): Method? {
        if (!mQrBResolved) {
            mQrBResolved = true
            mQrB = method(qr3Cls(), "B", 0, "IU.B()=isBought")
        }
        return mQrB
    }

    /**
     * [R108-01] 对指定 Imaginary Upgrade 调原版「解锁复检」`R()V`。
     *
     * 一次性虚幻升级的「可购买」判据 `a(Z)Z` 里的 `A(Z)Z` 读的是
     * `Player$Reality.imaginaryRequirementBits`（由 `R()` 在原版事件里刷新）。
     * 无人值守路径不会触发原版事件 ⇒ 位图长期为 0 ⇒ `canBeBought` 恒 false，
     * 表现为「amE/IM 都够但永远买不到」（R108-01 AVD 实测：amE=1.6e9、IM=4.5e10、iMCap=4.5e10、
     * clean reality、iuBits=0，sprint 卡在 RUNNING 且封锁 ID 购买）。
     *
     * @param fieldName 注册表 `reality/imaginary_upgrades/b` 的静态字段名（IU15="k"、IU25="s"）
     * @return true = 调用成功（不代表位图一定置位，位图仍由原版判定）
     */
    private var iuUnlockMethodResolved = false
    private var iuUnlockMethod: Method? = null

    fun imaginaryTryUnlock(fieldName: String): Boolean = try {
        if (!iuUnlockMethodResolved) {
            iuUnlockMethodResolved = true
            // 一次性 Imaginary Upgrade 的 tryUnlock 在 3.21 是 `a.R()V` 吗？实测 class a 上不存在
            // （AVD 日志 OREKI_API_MISS 86 次）。这里只解析一次：缺失即视为「原版用实时条件判定」，
            // 返回 true 表示无需刷新，避免每拍刷日志。
            iuUnlockMethod = try {
                qr3Cls()?.getMethod("R")
            } catch (_: Throwable) {
                null
            }
            if (iuUnlockMethod == null) Log.i("OREKI_IU_BUY", "IU.R() 不存在：改用原版实时条件判定")
        }
        val method = iuUnlockMethod ?: return true
        val holder = cls("kajfosz.antimatterdimensions.reality.imaginary_upgrades.b") ?: return false
        val upgrade = staticField(holder, fieldName)?.get(null) ?: return false
        method.invoke(upgrade)
        true
    } catch (error: Throwable) {
        false
    }

    /**
     * [R108-01] 原版 `prestige/f.f()Z` = canReality（= DS6 已买 && 本现实 maxEP ≥ 1e4000）。
     * [R117-01-02c P1-1] 旧注释误写 maxRM；prestige/f.smali:1245-1327 实读 thisReality.maxEP。
     *
     * 用途：莱特拉 tier8 阶段判断「现实研究 6 是否已在本现实买上」，据此决定是否
     * 立刻进 run 买 IU25（IU25 的 checkRequirement 要 isRunning + maxAllowed==0 + DS6 + 符文≤1）。
     * 只读原版判定，不写任何状态。
     */
    fun canReality(): Boolean = try {
        val clazz = cls("kajfosz.antimatterdimensions.prestige.f") ?: return false
        val methodRef = method(clazz, "f", 0, "prestige/f.f()=canReality") ?: return false
        (methodRef.invoke(null) as? Boolean) ?: false
    } catch (error: Throwable) {
        miss("canReality", error)
        false
    }

    /** IU15 是否满足需求且未购买（原版 `qr3.a(Z)Z`）。 */
    fun iu15CanBeBought(): Boolean {
        val upgrade = iu15Obj() ?: return false
        return (call(mQrA(), upgrade, true) as? Boolean) ?: false
    }

    private var mQrA: Method? = null
    private var mQrAResolved: Boolean = false
    private fun mQrA(): Method? {
        if (!mQrAResolved) {
            mQrAResolved = true
            mQrA = method(qr3Cls(), "a", 1, "IU.a(Z)=canBuy", paramTypeNames = listOf("boolean"))
        }
        return mQrA
    }

    /**
     * 走原版购买入口真实买入 IU15。
     *
     * `D(Z, Continuation)` 的第二个参数是 Kotlin 协程续体；本类无挂起需求，
     * 传现有 `OrekiEcContinuation` 静态单例（它已实现 ContinuationImpl，
     * 且 getContext() 返回非 null 空上下文，原版其余无人值守调用点同样传真实实例）。
     */
    fun purchaseIu15(): Boolean {
        val upgrade = iu15Obj() ?: return false
        return try {
            val continuation = cls("kajfosz.antimatterdimensions.OrekiEcContinuation")
                ?.let { staticField(it, "a")?.get(null) }
            var result = call(mQrD(), upgrade, true, continuation)
            if (result == null) {
                // 兜底：D 体内不使用 continuation，null 亦安全（与 OrekiRealityUpgrades 的 RU 购买同款）
                result = call(mQrD(), upgrade, true, null)
            }
            Log.i("OREKI_IU_BUY", "IU15 purchase result=" + result + " bought=" + iu15Bought())
            // 原版返回 Boolean（或挂起时的 CoroutineSingletons），统一以 isBought 为准。
            result != null
        } catch (error: Throwable) {
            miss("IU.purchase", error)
            false
        }
    }

    private var mQrD: Method? = null
    private var mQrDResolved: Boolean = false
    private fun mQrD(): Method? {
        if (!mQrDResolved) {
            mQrDResolved = true
            // [R108-01 修复] 不能按 paramTypeNames 精确匹配：D 的第二个形参在 3.21 R8 后是
            // 混淆类型 `Lrj0;`（不是字面 kotlin.coroutines.Continuation），精确匹配会解析失败
            // ⇒ purchase 静默 null ⇒ AVD 实测「canBuy=true 却买不到」（OREKI_API_MISS 已证）。
            // 只按名字+参数个数解析，实参仍传真实 continuation（null 也安全：D 体内不使用）。
            mQrD = method(qr3Cls(), "D", 2, "IU.D(Z,Continuation)=purchase")
        }
        return mQrD
    }

    private fun qr3Cls(): Class<*>? = cls("kajfosz.antimatterdimensions.reality.imaginary_upgrades.a")

    /**
     * 自动购买器总开关（玩家可见的那个开关）。
     *
     * 3.20 实测：字段在 `Player$Options.autobuyersOn:Z`（`Player$Options.smali:25`），
     * **不在** `Player$Auto` —— 后者只有各自动器实例与零散 boolean。
     * 走 `player.options` 读，避免猜错归属导致静默恒 false。
     */
    fun autobuyersOn(): Boolean = try {
        (readGameField(options(), "autobuyersOn") as? Boolean) ?: false
    } catch (error: Throwable) {
        miss("autobuyersOn", error)
        false
    }

    /**
     * IM 是否已解锁。
     *
     * 与 Web `MachineHandler.isIMUnlocked` 等价：`imaginaryMachines > 0`。
     * 这是新档保护的**关键闸**：没有它，IU15 守卫会在开局就锁死 ID1，
     * 导致 maxID1 恒 0、现实推不动、需求位永不点亮 —— 闭环软锁。
     */
    fun imUnlocked(): Boolean = try {
        val reality = call(mPlayerQ(), player())
        (readGameField(reality, "imaginaryMachines") as? Double ?: 0.0) > 0.0
    } catch (error: Throwable) {
        miss("imUnlocked", error)
        false
    }

    private var mPlayerQ: Method? = null
    private var mPlayerQResolved: Boolean = false
    private fun mPlayerQ(): Method? {
        if (!mPlayerQResolved) {
            mPlayerQResolved = true
            mPlayerQ = method(playerCls(), "Q", 0, "Player.Q()=reality")
        }
        return mPlayerQ
    }

    /** IM 上限是否已覆盖 IU15 成本（买得起才值得开始冲刺）。 */
    fun iu15AffordableByCap(): Boolean = try {
        val upgrade = iu15Obj() ?: return false
        val cost = call(mQrX(), upgrade) ?: return false
        // IM 上限是 `Player$Reality.iMCap:D`（私有字段，3.20 实测 787 行读取）。
        // 直接读字段而不是调 `MachineHandler.currentIMCap`：后者还要乘 IU13 的
        // effectOrDefault，属游戏内派生值；冲刺判据要的是「硬上限能不能覆盖成本」，
        // 用原始 iMCap 更保守，也不会因 IU13 未买而低估。
        val reality = call(mPlayerQ(), player())
        val capRaw = readGameField(reality, "iMCap") as? Double ?: return false
        val costValue = readBigDoubleExponentValue(cost) ?: return false
        capRaw >= costValue
    } catch (error: Throwable) {
        miss("iu15AffordableByCap", error)
        false
    }

    /**
     * 把 BigDouble 取成 double 近似值，仅用于「上限 vs 成本」这种量级比较。
     *
     * BigDouble 用 `mantissa + exponent` 表示；直接转 double 会溢出，
     * 这里按 `mantissa * 10^exponent` 计算，超出 double 范围时返回
     * `Double.MAX_VALUE`（对「上限是否够」这一判断是安全的保守值）。
     */
    private fun readBigDoubleExponentValue(value: Any?): Double? = try {
        if (value == null) {
            null
        } else {
            val mantissa = readGameField(value, "mantissa") as? Double
            val exponent = readGameField(value, "exponent") as? Double
            when {
                mantissa == null || exponent == null -> null
                exponent > 300.0 -> Double.MAX_VALUE
                else -> mantissa * Math.pow(10.0, exponent)
            }
        }
    } catch (_: Throwable) {
        null
    }

    private var mQrX: Method? = null
    private var mQrXResolved: Boolean = false
    private fun mQrX(): Method? {
        if (!mQrXResolved) {
            mQrXResolved = true
            mQrX = method(qr3Cls(), "x", 0, "IU.x()=cost")
        }
        return mQrX
    }

    /** 当前反物质指数（`player.antimatter.exponent`）。 */
    fun antimatterExponent(): Double = try {
        val am = call(mPlayerB(), player())
        (readGameField(am, "exponent") as? Double) ?: 0.0
    } catch (error: Throwable) {
        miss("antimatterExponent", error)
        0.0
    }

    private var mPlayerB: Method? = null
    private var mPlayerBResolved: Boolean = false
    private fun mPlayerB(): Method? {
        if (!mPlayerBResolved) {
            mPlayerBResolved = true
            mPlayerB = method(playerCls(), "b", 0, "Player.b()=antimatter")
        }
        return mPlayerB
    }

    /** 本现实的 `maxID1 == 0`（IU15 的真实前置）。 */
    fun maxId1IsZero(): Boolean = try {
        val checks = call(mPlayerT(), player())
        val realityChecks = readGameField(checks, "reality")
        val maxId1 = call(mRealityChecksB(), realityChecks) ?: return false
        val compared = compareToDouble(maxId1, 0.0)
        compared != null && compared == 0
    } catch (error: Throwable) {
        miss("maxId1IsZero", error)
        false
    }

    private var mPlayerT: Method? = null
    private var mPlayerTResolved: Boolean = false
    private fun mPlayerT(): Method? {
        if (!mPlayerTResolved) {
            mPlayerTResolved = true
            mPlayerT = method(playerCls(), "T", 0, "Player.T()=requirementChecks")
        }
        return mPlayerT
    }

    private var mRealityChecksB: Method? = null
    private var mRealityChecksBResolved: Boolean = false
    private fun mRealityChecksB(): Method? {
        if (!mRealityChecksBResolved) {
            mRealityChecksBResolved = true
            mRealityChecksB = method(
                cls("kajfosz.antimatterdimensions.player.Player\$RealityChecks"),
                "b", 0, "RealityChecks.b()=maxID1",
            )
        }
        return mRealityChecksB
    }

    // ---------------------------------------------------------------- 献祭

    private var mSacB: Method? = null
    private var mSacBResolved: Boolean = false
    private fun mSacB(): Method? {
        if (!mSacBResolved) {
            mSacBResolved = true
            mSacB = method(sacrificeCls(), "b", 0, "Sacrifice.b()=canSacrifice")
        }
        return mSacB
    }
    private var mSacD: Method? = null
    private var mSacDResolved: Boolean = false
    private fun mSacD(): Method? {
        if (!mSacDResolved) {
            mSacDResolved = true
            mSacD = method(sacrificeCls(), "d", 0, "Sacrifice.d()=nextBoost")
        }
        return mSacD
    }
    private var mSacI: Method? = null
    private var mSacIResolved: Boolean = false
    private fun mSacI(): Method? {
        if (!mSacIResolved) {
            mSacIResolved = true
            mSacI = method(sacrificeCls(), "i", 0, "Sacrifice.i()=reset")
        }
        return mSacI
    }
    private var mSacK: Method? = null
    private var mSacKResolved: Boolean = false
    private fun mSacK(): Method? {
        if (!mSacKResolved) {
            mSacKResolved = true
            mSacK = method(sacrificeAutobuyerCls(), "k", 0, "SacrificeAutobuyerState.k()=multiplier")
        }
        return mSacK
    }

    fun canSacrifice(): Boolean = (call(mSacB(), null) as? Boolean) ?: false
    fun nextBoost(): Any? = call(mSacD(), null)
    fun doSacrifice() = call(mSacI(), null)
    fun sacrificeMultiplier(): Any? = call(mSacK(), sacrificeAutobuyer())

    // ------------------------------------------------------------ [R93] 首次无限前的原版重置入口

    /**
     * `m01`（3.21 的 DimensionBoost 辅助类）—— 原版「维度提升 / 反物质星系」入口。
     *
     * 依据（`work/base_decoded_321/smali_classes2/m01.smali` 逐行核对）：
     *   · 游戏四个重置按钮委托 `i22/j22/k22/l22.C(ZZ)V` 都调用 `Lm01;->n(Z)V`；
     *   · `n(false)` = 维度提升：守卫普通挑战 `n63.f()`、无限挑战 `c22.d()` →
     *     `fl0.r(cw, Player.u())` 取当前提升数 → `m57.u(...)` 换算并重置 →
     *     `Player.C0(...)` 写回新的提升数；
     *   · `h()` = 维度提升需求（BigDouble）；`i()` = floor(Player.u()) 整数提升数。
     */
    private var prestigeHelperClassCache: Class<*>? = null
    private var prestigeHelperClsResolved: Boolean = false
    private fun prestigeHelperCls(): Class<*>? {
        if (!prestigeHelperClsResolved) {
            prestigeHelperClsResolved = true
            prestigeHelperClassCache = cls("m01")
        }
        return prestigeHelperClassCache
    }

    private fun m01Static(name: String, what: String): Method? = method(prestigeHelperCls(), name, 0, what)

    /** `Player.u()D` —— 维度提升计数。 */
    fun dimensionBoosts(): Double? = try {
        (method(playerCls(), "u", 0, "Player.u()=dimensionBoosts")?.let { boostGetter -> call(boostGetter, player()) } as? Number)?.toDouble()
    } catch (e: Throwable) { miss("Player.u()", e); null }

    /** `Player.A()J` —— 反物质星系计数。 */
    fun galaxies(): Long? = try {
        (method(playerCls(), "A", 0, "Player.A()=galaxies")?.let { m -> call(m, player()) } as? Number)?.toLong()
    } catch (e: Throwable) { miss("Player.A()", e); null }

    /** `m01.h()` —— 当前维度提升需求（BigDouble）。 */
    fun dimensionBoostRequirement(): Any? = call(m01Static("h", "m01.h()=dimBoostRequirement"), null)

    /** `m01.n(Z)V` —— Z=false 维度提升，Z=true 反物质星系（原版请求入口）。 */
    fun requestPrestigeReset(isGalaxy: Boolean) {
        try {
            val methodRef = method(prestigeHelperCls(), "n", 1, "m01.n(Z)=prestige reset")
            call(methodRef, null, isGalaxy)
        } catch (e: Throwable) { miss("m01.n(Z)", e) }
    }

    /** 反物质货币（3.21：`iq0.d`，类型 `op0`）。 */
    fun antimatterCurrency(): Any? = try {
        staticField(currencyHolderCls(), "d")?.get(null)
    } catch (e: Throwable) { miss("iq0.d", e); null }

    /** 反物质当前值（`op0.K()` 的 BigDouble）。 */
    /**
     * 反物质当前值（BigDouble）。
     *
     * [R93] 实测：直接按 `op0.K()` 反射在本包内返回 null（`pb ... am=null`），
     * 于是首次无限前维度提升的需求比较永远失败、任务恒 noop。
     * 这里改为「先试直接取值，失败则退回已验证可用的 currencyValue()」，
     * 两次都失败才返回 null（调用方按不可读处理，不会误动作）。
     */
    fun antimatterValue(): Any? {
        val currency = antimatterCurrency() ?: return null
        try {
            val method = currency.javaClass.methods.firstOrNull { it.name == "K" && it.parameterCount == 0 }
            if (method != null) {
                val direct = method.invoke(currency)
                if (direct != null) return direct
            }
        } catch (e: Throwable) {
            miss("op0.K()", e)
        }
        return currencyValue(currency)
    }
    /** 给反物质加回一个增量（`op0.C(BigDouble)` 的原版 add 语义，会同步 records）。 */
    fun addAntimatter(delta: Any?) {
        if (delta == null) return
        val currency = antimatterCurrency() ?: return
        val method = currency.javaClass.methods.firstOrNull {
            it.name == "C" && it.parameterCount == 1 &&
                it.parameterTypes[0].name == "kajfosz.antimatterdimensions.BigDouble"
        } ?: run { miss("op0.C(BigDouble)", null); return }
        try { method.invoke(currency, delta) } catch (e: Throwable) { miss("op0.C(BigDouble)", e) }
    }
    // ---------------------------------------------------------------- BitSet / 其它

    private var mBitSetA: Method? = null
    private var mBitSetAResolved: Boolean = false
    private fun mBitSetA(): Method? {
        if (!mBitSetAResolved) {
            mBitSetAResolved = true
            mBitSetA = method(bitSetCls(), "a", 0, "BitSet.a()=cardinality")
        }
        return mBitSetA
    }

    /** Break 升级位图基数（0 = 还没买过任何 Break 升级）。 */
    fun bitSetCardinality(bits: Any?): Int = bitSetCardinalityOrNull(bits) ?: 0

    /** 阶段判断需要区分空位图与无法读取。 */
    fun bitSetCardinalityOrNull(bits: Any?): Int? = call(mBitSetA(), bits) as? Int

    private var mBitSetE: Method? = null
    private var mBitSetEResolved: Boolean = false
    private fun mBitSetE(): Method? {
        if (!mBitSetEResolved) {
            mBitSetEResolved = true
            mBitSetE = method(
                bitSetCls(),
                "e",
                1,
                "BitSet.e(I)=has",
                paramTypeNames = listOf("int"),
            )
        }
        return mBitSetE
    }

    fun bitSetHas(bits: Any?, id: Int): Boolean? =
        call(mBitSetE(), bits, id) as? Boolean

    private var mPelleQ: Method? = null
    private var mPelleQResolved: Boolean = false
    private fun mPelleQ(): Method? {
        if (!mPelleQResolved) {
            mPelleQResolved = true
            mPelleQ = method(pelleCls(), "q", 0, "pelle.c.q()=isDoomed")
        }
        return mPelleQ
    }
    fun isDoomed(): Boolean = (call(mPelleQ(), null) as? Boolean) ?: false

    private var mOrekiAutoHasInfinity: Method? = null
    private var mOrekiAutoHasInfinityResolved: Boolean = false
    private fun mOrekiAutoHasInfinity(): Method? {
        if (!mOrekiAutoHasInfinityResolved) {
            mOrekiAutoHasInfinityResolved = true
            // [R93] 必须选**静态桥**：Kotlin object + @JvmStatic 会同时生成
            // `public final boolean hasInfinity()`（实例方法）与静态桥；
            // 旧实现按名字取第一个，可能拿到实例方法，再用 null 接收者调用 ⇒ NPE 被吞成 false。
            mOrekiAutoHasInfinity = try {
                orekiAutoCls()?.methods?.firstOrNull {
                    it.name == "hasInfinity" && it.parameterCount == 0 &&
                        java.lang.reflect.Modifier.isStatic(it.modifiers)
                }
            } catch (e: Throwable) { miss("OrekiAuto.hasInfinity", e); null }
        }
        return mOrekiAutoHasInfinity
    }
    fun hasInfinity(): Boolean = (call(mOrekiAutoHasInfinity(), null) as? Boolean) ?: false

    private var mBreakUtilC: Method? = null
    private var mBreakUtilCResolved: Boolean = false
    private fun mBreakUtilC(): Method? {
        if (!mBreakUtilCResolved) {
            mBreakUtilCResolved = true
            mBreakUtilC = method(autobuyerUtilCls(), "c", 0, "autobuyer.a.c()=maxAllIntervals")
        }
        return mBreakUtilC
    }
    fun maxAllIntervalsForFree() = call(mBreakUtilC(), null)

    // [R94] 原版「打破无限」按钮在 x0(true) 之后会广播 BREAK_INFINITY 事件
    // （MainActivityBreakInfinityKt$loadViewsBreakInfinity$1$1.smali:420-433：
    //  `Player.x0(true)` → `m91.a("BREAK_INFINITY")` → `autobuyer.a.c()`）。
    // MOD 走同一条真实入口，因此补上这一步，保证成就与界面事件与原版一致。
    private var mBreakEventDispatch: Method? = null
    private var mBreakEventDispatchResolved: Boolean = false
    private fun mBreakEventDispatch(): Method? {
        if (!mBreakEventDispatchResolved) {
            mBreakEventDispatchResolved = true
            mBreakEventDispatch = method(
                // [R114-01 ABI-FIX] 必须走短名 + 绑定表：3.21 里该 EventHub 是**默认包**类
                // Lm91;（bindings.json classes.c91→Lm91;），带点全名 cls("...c91") 会直通
                // Class.forName 绕过绑定表 ⇒ ClassNotFoundException（R113 180min logcat:21164
                // OREKI_API_MISS missing class ...c91）。短名 cls("c91") 才会经映射解析到 m91。
                cls("c91"),
                "a",
                1,
                "EventHub(a)(String)=BREAK_INFINITY",
                paramTypeNames = listOf("java.lang.String"),
            )
        }
        return mBreakEventDispatch
    }

    /** 原版 Break 按钮的第三步：广播 `BREAK_INFINITY` 事件（只读语义，不改状态）。 */
    fun notifyBreakInfinity() {
        call(mBreakEventDispatch(), null, "BREAK_INFINITY")
    }

    /**
     * 让原版 GUI/计算层重新读取 MOD 刚刚改变的状态。
     *
     * ## 链路（R98 §4.1）
     *
     * 状态实际变化
     *   → 失效原版缓存 `cache.a.a()`（原版主循环同款入口）
     *   → [OrekiGuiStage.refresh] 统一阶段判定
     *   → 原版自身按 `f82.j()/f82.p()` 重算可见性
     *   → [requestAutobuyerUiRefresh] 仅在真实变化时做一次原版重绘
     *
     * 本方法只读状态、只做可见性收敛，不写存档、不伪造进度。
     */
    fun refreshOriginalCaches() {
        val stage = OrekiGuiStage.refresh()
        val phaseChanged = stage.phase != lastAppliedPhase
        if (phaseChanged) {
            lastAppliedPhase = stage.phase
            Log.i(TAG_GUI, "STATE_CHANGED source=refreshOriginalCaches phase=" + stage.phaseLabel)
        }
        // autoBuyerTick 每帧都会到达这里。只有 MOD 确认写过自动购买器配置，或阶段真的变化时，
        // 才需要额外失效一次原版缓存；无变化帧由原版主循环自身维护缓存。
        if (autobuyerUiDirty || phaseChanged) {
            call(originalCacheInvalidate(), null)
        }
        requestAutobuyerUiRefresh(stage, phaseChanged)
    }

    // ---------------------------------------------------------------- 尚未迁移的 Oreki 模块
    //
    // 这三个类仍是 Smali（本轮未纳入转译范围，原因见 FACTS C.125）：
    //   · OrekiBreakGate   —— [R94] 该类在 3.21 上 VerifyError（旧 Smali 引用 3.20 类型 rp0，
    //                          3.21 为 yp0），无法加载；其 break 商店购买职责已由 Kotlin
    //                          OrekiBreakShop 承担，故整类删除，不再反射调用。
    //   · OrekiBreakShop   —— Break 升级购买，本轮只调用它的 tick()I
    //   · OrekiSmartStrategy —— 只读策略解释器，本轮只调用 drives()/tick()
    //
    // 它们**不产生绕过全局节拍的动作**（前两者已在 onAutoBuyerTick 里被 allow() 包住），
    // 所以本轮不需要改它们的方法体，也就不触发 §64「修改即须转译」的约束。
    // 通过反射调用是为了让 Kotlin 侧不必为它们生成类型桩。

    private var breakShopClassCache: Class<*>? = null
    private var breakShopClsResolved: Boolean = false
    private fun breakShopCls(): Class<*>? {
        if (!breakShopClsResolved) {
            breakShopClsResolved = true
            breakShopClassCache = cls("kajfosz.antimatterdimensions.oreki.OrekiBreakShop")
        }
        return breakShopClassCache
    }
    private var smartStrategyClassCache: Class<*>? = null
    private var smartStrategyClsResolved: Boolean = false
    private fun smartStrategyCls(): Class<*>? {
        if (!smartStrategyClsResolved) {
            smartStrategyClsResolved = true
            smartStrategyClassCache = cls("kajfosz.antimatterdimensions.oreki.OrekiSmartStrategy")
        }
        return smartStrategyClassCache
    }
    private var pelleRecordClassCache: Class<*>? = null
    private var pelleRecordClsResolved: Boolean = false
    private fun pelleRecordCls(): Class<*>? {
        if (!pelleRecordClsResolved) {
            pelleRecordClsResolved = true
            pelleRecordClassCache = cls("kajfosz.antimatterdimensions.oreki.OrekiPelleRecord")
        }
        return pelleRecordClassCache
    }
    private var eternityClassCache: Class<*>? = null
    private var eternityClsResolved: Boolean = false
    private fun eternityCls(): Class<*>? {
        if (!eternityClsResolved) {
            eternityClsResolved = true
            eternityClassCache = cls("kajfosz.antimatterdimensions.oreki.OrekiEternity")
        }
        return eternityClassCache
    }
    private var realityClassCache: Class<*>? = null
    private var realityClsResolved: Boolean = false
    private fun realityCls(): Class<*>? {
        if (!realityClsResolved) {
            realityClsResolved = true
            realityClassCache = cls("kajfosz.antimatterdimensions.oreki.OrekiReality")
        }
        return realityClassCache
    }
    private var glyphAutoClassCache: Class<*>? = null
    private var glyphAutoClsResolved: Boolean = false
    private fun glyphAutoCls(): Class<*>? {
        if (!glyphAutoClsResolved) {
            glyphAutoClsResolved = true
            glyphAutoClassCache = cls("kajfosz.antimatterdimensions.oreki.OrekiGlyphAuto")
        }
        return glyphAutoClassCache
    }
    private var teresaAutoClassCache: Class<*>? = null
    private var teresaAutoClsResolved: Boolean = false
    private fun teresaAutoCls(): Class<*>? {
        if (!teresaAutoClsResolved) {
            teresaAutoClsResolved = true
            teresaAutoClassCache = cls("kajfosz.antimatterdimensions.oreki.OrekiTeresaAuto")
        }
        return teresaAutoClassCache
    }

    private var mBreakShopTick: Method? = null
    private var mBreakShopTickResolved: Boolean = false
    private fun mBreakShopTick(): Method? {
        if (!mBreakShopTickResolved) {
            mBreakShopTickResolved = true
            mBreakShopTick = method(breakShopCls(), "tick", 0, "BreakShop.tick()I")
        }
        return mBreakShopTick
    }
    private var mStrategyDrives: Method? = null
    private var mStrategyDrivesResolved: Boolean = false
    private fun mStrategyDrives(): Method? {
        if (!mStrategyDrivesResolved) {
            mStrategyDrivesResolved = true
            mStrategyDrives = method(smartStrategyCls(), "drives", 1, "Strategy.drives(String)")
        }
        return mStrategyDrives
    }
    private var mStrategyTick: Method? = null
    private var mStrategyTickResolved: Boolean = false
    private fun mStrategyTick(): Method? {
        if (!mStrategyTickResolved) {
            mStrategyTickResolved = true
            mStrategyTick = method(smartStrategyCls(), "tick", 0, "Strategy.tick()")
        }
        return mStrategyTick
    }
    private var mPelleRecordTick: Method? = null
    private var mPelleRecordTickResolved: Boolean = false
    private fun mPelleRecordTick(): Method? {
        if (!mPelleRecordTickResolved) {
            mPelleRecordTickResolved = true
            mPelleRecordTick = method(pelleRecordCls(), "tick", 0, "PelleRecord.tick()")
        }
        return mPelleRecordTick
    }
    private var mEternityTick: Method? = null
    private var mEternityTickResolved: Boolean = false
    private fun mEternityTick(): Method? {
        if (!mEternityTickResolved) {
            mEternityTickResolved = true
            mEternityTick = method(eternityCls(), "tick", 0, "Eternity.tick()")
        }
        return mEternityTick
    }
    private var mRealityTick: Method? = null
    private var mRealityTickResolved: Boolean = false
    private fun mRealityTick(): Method? {
        if (!mRealityTickResolved) {
            mRealityTickResolved = true
            mRealityTick = method(realityCls(), "tick", 0, "Reality.tick()Z")
        }
        return mRealityTick
    }
    private var mGlyphTick: Method? = null
    private var mGlyphTickResolved: Boolean = false
    private fun mGlyphTick(): Method? {
        if (!mGlyphTickResolved) {
            mGlyphTickResolved = true
            mGlyphTick = method(glyphAutoCls(), "tick", 0, "GlyphAuto.tick()Z")
        }
        return mGlyphTick
    }
    private var mTeresaTick: Method? = null
    private var mTeresaTickResolved: Boolean = false
    private fun mTeresaTick(): Method? {
        if (!mTeresaTickResolved) {
            mTeresaTickResolved = true
            mTeresaTick = method(teresaAutoCls(), "tick", 0, "TeresaAuto.tick()Z")
        }
        return mTeresaTick
    }

    fun breakShopTick(): Int = (call(mBreakShopTick(), null) as? Int) ?: 0
    fun strategyDrives(id: String): Boolean = (call(mStrategyDrives(), null, id) as? Boolean) ?: true
    fun strategyTick() = call(mStrategyTick(), null)
    fun pelleRecordTick() = call(mPelleRecordTick(), null)
    /**
     * [R101 P0] MOD 主动永恒的**唯一入口**（single choke point）。
     *
     * 历史缺陷：OrekiEternity.tick() 是 Smali 业务实现，内部 tryEternity() **不读**
     * autoEternity 开关；门禁只写在 OrekiStageAuto.tickEternityGated()。一旦有别的
     * 调用链进入本方法（或策略层判据退化），autoEternity=false 仍会结算。
     *
     * 现在把门禁前移到本方法：任何调用方都必须先过 OrekiAutoEternityGate，
     * 开关关闭 / MOD 总开关关闭 / 未 Break / 未达真实资格时**不进入** OrekiEternity.tick()。
     * 手动永恒走原版 UI 入口，不经过本方法，因此不受影响。
     *
     * @return true = 已把控制权交给原版永恒层；false = 被门禁拒绝，未做任何动作。
     */
    fun eternityTick(): Boolean {
        val reason = OrekiAutoEternityGate.reason()
        if (reason != OrekiAutoEternityGate.REASON_ALLOW) {
            OrekiAutoEternityGate.logBlocked(reason)
            return false
        }
        val activeBefore = autoEternityIsActive()
        call(mEternityTick(), null)
        OrekiAutoEternityAdoption.noteModEternityCallOutcome(
            activeBefore,
            autoEternityIsActive(),
        )
        return true
    }
    // ------------------------------------------------- [R107-01] 永恒层经济动作独立入口
    //
    // 缺陷（gate-gui 2026-11-14 AVD 实测）：`eternityTick()` 在门禁非 allow 时直接 return，
    // 而 `OrekiEternity.tick()` 内部同时承载 TT/时间维度/时间研究/尝试永恒四件事 ⇒
    // canEternity=false 的时段（例如刚完成一次永恒、maxIP 尚不足下一档）整段永恒层经济停摆：
    // TT 恒 0、时间研究 0、时间维度不买、maxIP 增速被压低，EP 只能靠下一次永恒飞跃。
    // Web 侧同样把「按永恒」与「买 TT/TD/TS」分开（src/core/oreki-eternity-automation.js
    // tickEternity() 与 buyTimeTheorems/buyTimeDimensions/buyTimeStudies 各自独立）。
    //
    // 这里通过反射调用 OrekiEternity 的三个私有静态经济动作，**不修改既有 Smali 业务实现**；
    // 是否「主动按永恒」仍只由 OrekiAutoEternityGate 决定（门禁语义不变）。
    private var mEternityEconomy: Array<Method>? = null
    private var mEternityEconomyResolved: Boolean = false
    private fun eternityEconomyMethods(): Array<Method>? {
        if (!mEternityEconomyResolved) {
            mEternityEconomyResolved = true
            mEternityEconomy = try {
                val clazz = eternityCls() ?: return null
                arrayOf("buyTimeTheorems", "buyTimeDimensions", "buyNormalStudies").map { name ->
                    clazz.getDeclaredMethod(name).apply { isAccessible = true }
                }.toTypedArray()
            } catch (_: Throwable) {
                null
            }
        }
        return mEternityEconomy
    }

    /** 只执行永恒层经济动作（TT/TD/TS），绝不发起永恒结算；返回是否解析并调用成功。 */
    fun eternityEconomyTick(): Boolean {
        val methods = eternityEconomyMethods() ?: return false
        var invoked = false
        for (m in methods) {
            try {
                m.invoke(null)
                invoked = true
            } catch (_: Throwable) {
            }
        }
        return invoked
    }

    fun realityTick(): Boolean = (call(mRealityTick(), null) as? Boolean) ?: false
    fun glyphTick(): Boolean = (call(mGlyphTick(), null) as? Boolean) ?: false
    fun teresaTick(): Boolean = (call(mTeresaTick(), null) as? Boolean) ?: false

    // ---------------------------------------------------------------- [R96] 时间定理（TT）
    //
    // 原版唯一真实购买入口 `TimeTheorems.buyMax(auto)`：
    //   · 3.21 = `zu4.a(Z)J`（内部对 AM/IP/EP 三种 purchaseType 各走一次 `e(ZZ)J`，
    //     真实扣费、真实加 TT；逐指令核对 work/base_decoded_321/smali_classes2/zu4.smali）；
    //   · 3.20 = `ix4.a(Z)J`。
    // **不能按类名硬编码**：3.21 里 `ix4` 仍存在，但已是无关的抽象类（只有 a(Lsz2;)Ltr;、
    // k(Lps0;Z)V 两个抽象方法），旧绑定调 `ix4.a(Z)J` 会 NoSuchMethodError 被吞掉，
    // 表现就是「TT 恒 0 → 买不到时间研究 → 膨胀/现实链全断」（实测 01:34 之后）。
    // 这里按「方法真的存在」挑：zu4 → ix4，两个都没有才记一次 miss。

    private var mTtBuyMax: Method? = null
    private var mTtBuyMaxResolved: Boolean = false
    private fun mTtBuyMax(): Method? {
        if (!mTtBuyMaxResolved) {
            mTtBuyMaxResolved = true
            val boolType = listOf("boolean")
            mTtBuyMax = methodOrNull(cls("zu4"), "a", 1, boolType)
                ?: methodOrNull(cls("ix4"), "a", 1, boolType)
            if (mTtBuyMax == null) miss("TimeTheorems.buyMax(Z)J", null)
        }
        return mTtBuyMax
    }

    // ------------------------------------------------------------ TT 购买收益恢复原版 ×1
    //
    // 撤销旧 MOD 的 ×500 增强：AM / IP / EP 三源每次**真实** TT 购买
    // 只获得原版 1 TT，保留原版成本曲线、购买资格、资源扣费与真实购买结算。
    //
    // 实现要点（全部在 Kotlin，Smali 一行未改）：
    //   · 只包住原版唯一入口 `TimeTheorems.buyMax(auto)`；它内部已按原版公式向三源扣费，
    //     并把真实购买次数作为返回值 ⇒ 用「本次实际买到的个数」作为发奖依据，天然不可重复发放。
    //   · 补发 499×n 走原版货币 API `Currency.add(BigDouble)` = `Ldw;->C(LBigDouble;)Liq0;`
    //     （`vu4` 的购买路径用的就是它），因此余额与 `Currency.timeTheorems.max`
    //     （3.21 里 `hq0.L()` 直接返回 `Player$Timestudy.theorem`，与 value 同源）同步增长，
    //     膨胀门槛 12900 随之推进。
    //   · 不写存档字段、不伪造购买次数（`amBought/ipBought/epBought` 仍由原版自增）。
    private const val TAG_TT_REWARD = "OREKI_TT_REWARD"

    private var mTimeTheoremsCurrency: Any? = null
    private var mTimeTheoremsCurrencyResolved: Boolean = false

    /** `Currency.timeTheorems`（3.21 混淆名 `Liq0;->U:Lhq0;`）。 */
    private fun timeTheoremsCurrency(): Any? {
        if (!mTimeTheoremsCurrencyResolved) {
            mTimeTheoremsCurrencyResolved = true
            mTimeTheoremsCurrency = try {
                val holder = cls("iq0") ?: return null
                holder.getField("U").get(null)
            } catch (error: Throwable) {
                miss("Currency.timeTheorems (iq0.U)", error)
                null
            }
        }
        return mTimeTheoremsCurrency
    }

    /** 原版货币加值 `Currency.add(BigDouble)`（3.21 混淆名 `dw.C(LBigDouble;)`）。 */
    private fun currencyAddMethod(currency: Any?): Method? {
        if (currency == null) return null
        return method(
            currency.javaClass, "C", 1, "Currency.C(BigDouble)=add",
            paramTypeNames = listOf("kajfosz.antimatterdimensions.BigDouble"),
        )
    }

    /**
     * 通过原版货币 API 追加 TT（不是凭空发奖：调用方必须已完成一次真实购买）。
     * 返回是否真的加进去了。
     */
    private fun grantExtraTimeTheorems(extra: Long): Boolean {
        if (extra <= 0L) return false
        val currency = timeTheoremsCurrency() ?: return false
        val add = currencyAddMethod(currency) ?: return false
        val amount = bigDouble(extra.toDouble()) ?: return false
        val result = call(add, currency, amount)
        return result != null
    }

    /**
     * 原版 `TimeTheorems.buyMax(auto)`，按原版 ×1 收益返回真实购买数量。
     *
     * 返回本次获得的 TT 总量（= 原版真实购买次数）；没有买到时返回 0，
     * 因此「余额不足 / 恰好不足一次」等边界都不会发奖。
     */
    @JvmStatic
    fun timeTheoremBuyMax(auto: Boolean): Long {
        val bought = (call(mTtBuyMax(), null, auto) as? Long) ?: 0L
        if (bought <= 0L) return 0L
        return OrekiTimeTheoremRewardPolicy.rewardForPurchasedTheorems(bought)
    }

    /** 上一次对账时看到的「三源购买次数之和」；-1 表示尚未初始化。 */
    private var timeTheoremPurchasesSettled: Long = -1L

    // [R96 第十四轮·性能] 对账每帧执行，反射 Method **必须缓存**：
    // 实测未缓存版本（每帧 4 次 Class.getMethod 查找）把主循环拖慢 ⇒ maxAM 增速从
    // ~770 指数/分钟掉到 ~1 指数/分钟、首次永恒迟迟不到。缓存后恢复。
    private var mPlayerTimestudy: Method? = null
    private var mTimestudyStudiesGetter: Method? = null
    private var mTimestudyStudiesGetterResolved: Boolean = false
    private var mTimestudyCounts: Array<Method>? = null
    private var mTimestudyCountsResolved: Boolean = false

    private fun playerTimestudyMethod(): Method? {
        if (mPlayerTimestudy == null) {
            mPlayerTimestudy = try {
                playerCls()?.getMethod("c0")
            } catch (error: Throwable) {
                miss("Player.c0()=Timestudy", error); null
            }
        }
        return mPlayerTimestudy
    }

    /**
     * 读取原版维度路径偏好（`Player.c0().e().a()`，`List<Integer>`）。
     * 读不到返回 null；空列表是有效的“尚未选择路径”状态。
     */
    private var mTimestudyPreferredPathsGetter: Method? = null
    private var mTimestudyPreferredPathsGetterResolved: Boolean = false
    private var mPreferredPathsDimensionGetter: Method? = null
    private var mPreferredPathsDimensionGetterResolved: Boolean = false
    @JvmStatic
    fun preferredDimensionPaths(): List<Int>? = try {
        val player = player() ?: return null
        val timestudy = playerTimestudyMethod()?.invoke(player) ?: return null
        if (!mTimestudyPreferredPathsGetterResolved) {
            mTimestudyPreferredPathsGetterResolved = true
            mTimestudyPreferredPathsGetter = timestudy.javaClass.getMethod("e")
        }
        val paths = mTimestudyPreferredPathsGetter?.invoke(timestudy) ?: return null
        if (!mPreferredPathsDimensionGetterResolved) {
            mPreferredPathsDimensionGetterResolved = true
            mPreferredPathsDimensionGetter = paths.javaClass.getMethod("a")
        }
        val dimensions = mPreferredPathsDimensionGetter?.invoke(paths) as? List<*> ?: return null
        dimensions.mapNotNull { (it as? Number)?.toInt() }
    } catch (error: Throwable) {
        miss("Player.c0().e().a()=preferred dimension paths", error)
        null
    }

    /**
     * 通过原版 `PreferredPaths.c(ArrayList)` 设置维度路径偏好。
     * 调用方须先确认当前研究树尚未购买维度分叉。
     */
    private var mPreferredPathsDimensionSetter: Method? = null
    private var mPreferredPathsDimensionSetterResolved: Boolean = false
    @JvmStatic
    fun setPreferredDimensionPaths(paths: List<Int>): Boolean {
        return try {
            val player = player() ?: return false
            val timestudy = playerTimestudyMethod()?.invoke(player) ?: return false
            if (!mTimestudyPreferredPathsGetterResolved) {
                mTimestudyPreferredPathsGetterResolved = true
                mTimestudyPreferredPathsGetter = timestudy.javaClass.getMethod("e")
            }
            val preferred = mTimestudyPreferredPathsGetter?.invoke(timestudy) ?: return false
            if (!mPreferredPathsDimensionSetterResolved) {
                mPreferredPathsDimensionSetterResolved = true
                mPreferredPathsDimensionSetter = preferred.javaClass.methods.firstOrNull {
                    it.name == "c" && it.parameterCount == 1 &&
                        it.parameterTypes[0] == ArrayList::class.java
                }
            }
            val setter = mPreferredPathsDimensionSetter ?: return false
            setter.invoke(preferred, ArrayList(paths))
            preferredDimensionPaths() == paths
        } catch (error: Throwable) {
            miss("PreferredPaths.c(ArrayList)=set dimension paths", error)
            false
        }
    }

    /**
     * 当前已购买的普通时间研究 ID（原版 `Player.c0().h()`，返回 `List<Integer>`）。
     *
     * 复用已有的 `Player.c0()` 句柄，只新增 `h()` getter 的一次性缓存。
     * 读取失败返回 null，调用方必须 fail-closed，不能把未知状态当成空研究树。
     */
    @JvmStatic
    fun purchasedNormalStudyIds(): List<Int>? = try {
        val player = player() ?: return null
        val timestudy = playerTimestudyMethod()?.invoke(player) ?: return null
        if (!mTimestudyStudiesGetterResolved) {
            mTimestudyStudiesGetterResolved = true
            mTimestudyStudiesGetter = timestudy.javaClass.getMethod("h")
        }
        val studies = mTimestudyStudiesGetter?.invoke(timestudy) as? List<*> ?: return null
        val result = ArrayList<Int>(studies.size)
        for (study in studies) {
            val id = (study as? Number)?.toInt() ?: return null
            result.add(id)
        }
        result
    } catch (error: Throwable) {
        miss("Player.c0().h()=normal studies", error)
        null
    }

    /** `[b()=amBought, c()=epBought, d()=ipBought]`（3.21 逐指令核对），只解析一次。 */
    private fun timestudyCountMethods(sample: Any): Array<Method>? {
        if (!mTimestudyCountsResolved) {
            mTimestudyCountsResolved = true
            mTimestudyCounts = try {
                val cls = sample.javaClass
                arrayOf(cls.getMethod("b"), cls.getMethod("c"), cls.getMethod("d"))
            } catch (error: Throwable) {
                miss("Timestudy.b()/c()/d()", error); null
            }
        }
        return mTimestudyCounts
    }

    /** 三源已购买次数之和（原版 `amBought + epBought + ipBought`，只读）。 */
    private fun timeTheoremPurchaseCount(): Long {
        val player = player() ?: return -1L
        val getTimestudy = playerTimestudyMethod() ?: return -1L
        val timestudy = try {
            getTimestudy.invoke(player)
        } catch (error: Throwable) {
            miss("Player.c0() invoke", error); return -1L
        } ?: return -1L
        val methods = timestudyCountMethods(timestudy) ?: return -1L
        return try {
            var sum = 0L
            for (m in methods) {
                sum += (m.invoke(timestudy) as? Long) ?: return -1L
            }
            sum
        } catch (error: Throwable) {
            miss("Timestudy count invoke", error); -1L
        }
    }

    /**
     * 旧 TT 额外补发对账入口。恢复 ×1 后，本函数只维护基线，不补发资源。
     *
     * 为什么用「对账」而不是只包 `buyMax`：
     *   · 手动点击 TT 按钮走的是 `TimeTheoremPurchaseType.purchase()`，**不经过** `buyMax`；
     *   · 原版自动购买、MOD 自动购买、单次/批量购买入口也各不相同。
     *   只包 `buyMax` 会漏掉手动购买 ⇒ 旧补发逻辑无法覆盖全部真实购买路径。
     *   这里改为读原版真实的「三源购买次数之和」增量：**任何路径**每成功买一次都会让它 +1，
     *   于是手动/自动/单次/批量天然全覆盖，且因为每次对账后立刻把基线推进到当前值，
     *   同一笔购买不可能被发两次。
     *
     * 边界：
     *   · 首次调用只建立基线（`-1`），不为历史购买补发；
     *   · 增量为 0（余额不足/购买失败/恰好不够）→ 不发奖；
     *   · 增量为负（读档回退/重置）→ 只重置基线，不发奖；
     *   · 补发失败（货币对象或方法缺失）→ 基线照样推进，避免下一帧重复尝试造成反复失败，
     *     同时 `granted=false` 会打印告警日志，不会被静默吞掉。
     */
    @JvmStatic
    fun settleTimeTheoremReward() {
        val total = timeTheoremPurchaseCount()
        if (total < 0L) return
        val last = timeTheoremPurchasesSettled
        if (last < 0L) {
            timeTheoremPurchasesSettled = total
            return
        }
        if (OrekiTimeTheoremRewardPolicy.MULTIPLIER <= 1L) {
            timeTheoremPurchasesSettled = total
            return
        }
        if (total < last) {
            timeTheoremPurchasesSettled = total
            Log.w(TAG_TT_REWARD, "tt-reward reset last=" + last + " now=" + total)
            return
        }
        val delta = total - last
        if (delta == 0L) return

        // [R96 第十六轮·审查整改] 切档保护：
        // 基线是进程内全局量。若玩家在本进程内切换到「购买计数更高」的存档
        // （读档、导入存档、speedrun 备份），`total` 会突然远大于 `last`，
        // 直接把别人/历史购买当成本帧新购发奖就是凭空发资源。
        // 单帧正常最多买几十次，超过 [MAX_REASONABLE_DELTA] 一律判定为切档：
        // 只重设基线、不发奖、留告警。
        if (delta > MAX_REASONABLE_DELTA) {
            timeTheoremPurchasesSettled = total
            Log.w(
                TAG_TT_REWARD,
                "tt-reward SWITCH-GUARD delta=" + delta + " 超过单帧上限 " + MAX_REASONABLE_DELTA +
                    "，按切档处理：只重设基线，不发奖 cumulative=" + total,
            )
            return
        }

        val extra = OrekiTimeTheoremRewardPolicy.extraRewardForPurchasedTheorems(delta)
        val granted = grantExtraTimeTheorems(extra)
        if (!granted) {
            // [审查整改] 补发失败**不推进基线**：下一帧重试，避免这笔奖励被永久吞掉。
            // 只累计失败次数，避免日志刷屏（每 30 次打印一次）。
            timeTheoremGrantFailures++
            if (timeTheoremGrantFailures <= 3 || timeTheoremGrantFailures % 30 == 0) {
                Log.w(
                    TAG_TT_REWARD,
                    "tt-reward GRANT-FAILED extra=" + extra + " retry=" + timeTheoremGrantFailures +
                        "（基线保持 " + last + "，下一帧重试）",
                )
            }
            return
        }
        timeTheoremGrantFailures = 0
        timeTheoremPurchasesSettled = total
        timeTheoremRewardCount++
        // [R114-01 PERF] 成功补发日志节流。
        //
        // 缺陷（R114-01 AVD 实测）：永恒层经济恢复后本方法每帧都会真实买到 TT
        // （实测 delta=2/次、约 38 次/秒），原实现**每次**打一行 Log.i ⇒ 2 分钟刷出
        // 56,526 行、logcat 7.7 MB，主线程 I/O 被拖死（同帧 UI_FRAME_PUMP fps 掉到 54、
        // uiautomator dump 超时、调度 gpTick 间隔被拉长）。日志用于取证，不用于驱动逻辑，
        // 因此改为「前 10 次全打，之后最长每 30 秒一行」，汇总值不丢。
        val nowMs = android.os.SystemClock.elapsedRealtime()
        if (timeTheoremRewardCount <= 10 || nowMs - timeTheoremRewardLastLogAt >= 30_000L) {
            timeTheoremRewardLastLogAt = nowMs
            Log.i(
                TAG_TT_REWARD,
                "tt-reward delta=" + delta + " extra=" + extra + " granted=" + granted +
                    " total=" + OrekiTimeTheoremRewardPolicy.rewardForPurchasedTheorems(delta) +
                    " multiplier=" + OrekiTimeTheoremRewardPolicy.MULTIPLIER + " cumulative=" + total +
                    " count=" + timeTheoremRewardCount,
            )
        }
    }

    /** [R114-01 PERF] 成功补发次数与日志节流时间戳（仅用于诊断日志，不参与任何游戏判据）。 */
    private var timeTheoremRewardCount: Long = 0L
    private var timeTheoremRewardLastLogAt: Long = 0L

    /** 单帧购买次数合理上限；超过即判定为切换存档（见 settleTimeTheoremReward 注释）。 */
    private const val MAX_REASONABLE_DELTA: Long = 50L

    /** 连续补发失败计数（仅用于日志节流）。 */
    private var timeTheoremGrantFailures: Int = 0

    // ---------------------------------------------------------------- [R96] 首次永恒前收益判据
    //
    // 目标驱动坍缩策略只用**原版真实函数**，不重算公式、不写存档字段：
    //   · `prestige/e;->d()` = `gainedInfinityPoints()`（3.21 三档除数 285.0/307.8/308.0
    //     + `records.thisInfinity.maxAM.log10()`；`work/base_decoded_321` 逐指令核对，
    //     与 `build_mod.py:5071` 的绑定表一致）；
    //   · `prestige/c;->f()` = `Player.canEternity`（`records.thisEternity.maxIP ≥ Player.eternityGoal`，
    //     首次永恒时 `eternityGoal = requiredIPForEP(1)` 被 `clampMin(Number.MAX_VALUE)`）。
    // 两者都是静态方法，接收者为 null。

    private var prestigeEClassCache: Class<*>? = null
    private var prestigeEClsResolved: Boolean = false
    private fun prestigeECls(): Class<*>? {
        if (!prestigeEClsResolved) {
            prestigeEClsResolved = true
            prestigeEClassCache = cls("kajfosz.antimatterdimensions.prestige.e")
        }
        return prestigeEClassCache
    }

    private var prestigeCClassCache: Class<*>? = null
    private var prestigeCClsResolved: Boolean = false
    private fun prestigeCCls(): Class<*>? {
        if (!prestigeCClsResolved) {
            prestigeCClsResolved = true
            prestigeCClassCache = cls("kajfosz.antimatterdimensions.prestige.c")
        }
        return prestigeCClassCache
    }

    private var mGainedInfinityPoints: Method? = null
    private var mGainedInfinityPointsResolved: Boolean = false
    private fun mGainedInfinityPoints(): Method? {
        if (!mGainedInfinityPointsResolved) {
            mGainedInfinityPointsResolved = true
            mGainedInfinityPoints = method(
                prestigeECls(), "d", 0, "prestige.e.d()=gainedInfinityPoints",
            )
        }
        return mGainedInfinityPoints
    }

    /** 本次大坍缩可获得的无限点数（原版 `gainedInfinityPoints()`，BigDouble）。 */
    fun gainedInfinityPoints(): Any? = call(mGainedInfinityPoints(), null)

    private var mCanEternity: Method? = null
    private var mCanEternityResolved: Boolean = false
    private fun mCanEternity(): Method? {
        if (!mCanEternityResolved) {
            mCanEternityResolved = true
            mCanEternity = method(prestigeCCls(), "f", 0, "prestige.c.f()=canEternity")
        }
        return mCanEternity
    }

    /** 原版 `Player.canEternity`：本永恒 `maxIP` 已达到永恒门槛。 */
    fun canEternity(): Boolean = (call(mCanEternity(), null) as? Boolean) ?: false

    private val eternityGoalMethod by lazy {
        method(prestigeCCls(), "h", 0, "prestige.c.h()=eternityGoal")
    }

    fun eternityGoal(): Any? = call(eternityGoalMethod, null)

    private var mGainedEternityPoints: Method? = null
    private var mGainedEternityPointsResolved: Boolean = false
    private fun mGainedEternityPoints(): Method? {
        if (!mGainedEternityPointsResolved) {
            mGainedEternityPointsResolved = true
            mGainedEternityPoints = method(prestigeCCls(), "g", 0, "prestige.c.g()=gainedEternityPoints")
        }
        return mGainedEternityPoints
    }

    /** [R97] 原版 `gainedEternityPoints()`：本次永恒可获得 EP（只读，不结算）。 */
    fun gainedEternityPointsValue(): Any? = call(mGainedEternityPoints(), null)

    private var mBigDoubleLog10: Method? = null
    private var mBigDoubleLog10Resolved: Boolean = false
    private fun mBigDoubleLog10(): Method? {
        if (!mBigDoubleLog10Resolved) {
            mBigDoubleLog10Resolved = true
            // 必须锁 `()D`：BigDouble 还有 (BigDouble)/(I)/(J) 等同名重载。
            mBigDoubleLog10 = method(
                bigDoubleCls(), "log10", 0, "BigDouble.log10()",
            )
        }
        return mBigDoubleLog10
    }

    /** `BigDouble.log10()` → Double；读不到返回 null（不参与任何数值决策）。 */
    fun log10BigDouble(value: Any?): Double? {
        if (value == null) return null
        val logMethod = mBigDoubleLog10() ?: return null
        return try {
            logMethod.invoke(value) as? Double
        } catch (e: Throwable) {
            miss("BigDouble.log10", e); null
        }
    }

    // ==================================================================
    // [R109-01] 终局链（Pelle 末日阶段）与 DS6 的原版入口桥
    //
    // 原则：自动化只负责「在正确判据下按同一个原版按钮」，不写任何存档字段、不发货币。
    // 证据（work/base_decoded_321，3.21 官方解码树）：
    //
    //  · 全部最大维度：Lkajfosz/antimatterdimensions/a;->l()V（Game.maxAll 方法体，
    //    a.smali:4973-5120）：遍历 Player.v().a() 的 8 个 AntimatterDimensionState，
    //    逐个 i(s(), 2.147483647E9)（= AntimatterDimensionState.i(LBigDouble;D)V 批量购买），
    //    末尾 zt4.a()V（攻速「全部最大」）。唯一 UI 调用点 MainActivity$loadViewsMain$32$1:107。
    //    该方法体首句 if (prestige/e.f()) return 是 UI 前置门（f()=canBigCrunch && !broken），
    //    末日阶段需要早于 canBigCrunch 也推进，所以这里复刻**方法体**、不复刻 UI 门。
    //  · 维度提升：Lm01;->n(Z)V（m01.smali:2092）。方法体首条 if (z || 挑战) return
    //    ⇒ 只接受 z=false；需求 BigDouble 由 m01.h() 提供。
    //  · 反物质星系：Lkajfosz/antimatterdimensions/prestige/d;->b(Lkotlin/coroutines/...;)Ljava/lang/Object;
    //    （Galaxy.galaxyReset，d.java:67）；可买复判 d.a(Lwm1;)Z（d.java:35），
    //    入参 wm1 由 new xm1() + xm1.a(J)（需求）+ xm1.i（维度层）构造，与 UI 按钮
    //    ti2.java:870 的 d.a(new wm1(xm1Var3.a(Player.a.A()), xm1Var3.i)) 同式。
    //  · 大坍缩：Lkajfosz/antimatterdimensions/prestige/e;->i(Lkotlin/coroutines/...;)Ljava/lang/Object;
    //    （= Infinity.bigCrunchReset，e.java:166）。UI 大坍缩按钮唯一调用：
    //    MainActivityBigCrunchKt$bigCrunchResetRequest$1:144；内部自带 e.b()（canBigCrunch）复判。
    //  · DS6（膨胀研究 6 = Web TimeStudy.reality）：c01.a[5].B()Z；
    //    与 Lprestige/f;->f()Z 首句同源（f.smali:1245-1270 的 sget-object c01;->a + index 5）。
    //    注意 f() 的另一半是 Player.R().l().j() = ThisReality.maxEP >= fw.K3(1e4000)，
    //    不是 maxRM（ThisReality.j() 方法体直接 iget-object maxEP）。
    // ==================================================================

    /** 原版 Game.maxAll 里传给 AntimatterDimensionState.i(cost,count) 的「无限」购买数。 */
    private const val MAX_BUY_COUNT = 2147483647.0

    private fun orekiContinuation(): Any? = try {
        cls("kajfosz.antimatterdimensions.OrekiEcContinuation")
            ?.let { staticField(it, "a")?.get(null) }
    } catch (_: Throwable) {
        null
    }

    private var mPlayerV: Method? = null
    private var mPlayerVResolved = false
    private fun mPlayerV(): Method? {
        if (!mPlayerVResolved) {
            mPlayerVResolved = true
            mPlayerV = method(playerCls(), "v", 0, "Player.v()=dimensions")
        }
        return mPlayerV
    }

    private var mDimsA: Method? = null
    private var mDimsAResolved = false
    private fun mDimsA(): Method? {
        if (!mDimsAResolved) {
            mDimsAResolved = true
            mDimsA = method(
                cls("kajfosz.antimatterdimensions.player.Player\$Dimensions"), "a", 0,
                "Player.Dimensions.a()=dimensions",
            )
        }
        return mDimsA
    }

    private var mDimCostS: Method? = null
    private var mDimCostSResolved = false
    private fun mDimCostS(): Method? {
        if (!mDimCostSResolved) {
            mDimCostSResolved = true
            mDimCostS = method(
                cls("kajfosz.antimatterdimensions.dimension.antimatter.AntimatterDimensionState"),
                "s", 0, "AntimatterDimensionState.s()=cost",
            )
        }
        return mDimCostS
    }

    private var mDimBuyMany: Method? = null
    private var mDimBuyManyResolved = false
    private fun mDimBuyMany(): Method? {
        if (!mDimBuyManyResolved) {
            mDimBuyManyResolved = true
            mDimBuyMany = method(
                cls("kajfosz.antimatterdimensions.dimension.antimatter.AntimatterDimensionState"),
                "i", 2, "AntimatterDimensionState.i(cost,count)=buyMany",
                paramTypeNames = listOf("kajfosz.antimatterdimensions.BigDouble", "double"),
            )
        }
        return mDimBuyMany
    }

    private var mTickspeedMax: Method? = null
    private var mTickspeedMaxResolved = false
    private fun mTickspeedMax(): Method? {
        if (!mTickspeedMaxResolved) {
            mTickspeedMaxResolved = true
            mTickspeedMax = method(cls("zt4"), "a", 0, "zt4.a()=tickspeedBuyMax")
        }
        return mTickspeedMax
    }

    /** `Player.v().a()` 的 8 个反物质维度状态（只读）。 */
    fun antimatterDimensionStates(): Array<*>? = try {
        val container = call(mPlayerV(), player()) ?: return null
        val arr = call(mDimsA(), container)
        arr as? Array<*>
    } catch (e: Throwable) {
        miss("antimatterDimensionStates", e)
        null
    }

    /**
     * 原版「全部最大」的核心动作（Game.l()V 方法体，去掉它的 UI 前置门）。
     *
     * 对 8 个反物质维度各调用一次原版批量购买 `i(当前成本, MAX_BUY_COUNT)`，再调用原版
     * 攻速「全部最大」`zt4.a()V`。购买本身仍由原版 `D(cost)`（canBuy + BigDouble 扣款）把关，
     * 买不起就是 no-op —— 不创建任何货币，也不写字段。
     *
     * @return 实际驱动到的维度层数（0 = 读不到状态，未动作）
     */
    fun maxAllDimensions(): Int = try {
        val dims = antimatterDimensionStates() ?: return 0
        val costMethod = mDimCostS() ?: return 0
        val buyMethod = mDimBuyMany() ?: return 0
        var acted = 0
        var i = 0
        while (i < dims.size) {
            val state = dims[i]
            if (state != null) {
                val cost = costMethod.invoke(state)
                if (cost != null) {
                    buyMethod.invoke(state, cost, MAX_BUY_COUNT)
                    acted++
                }
            }
            i++
        }
        if (acted > 0) call(mTickspeedMax(), null)
        acted
    } catch (e: Throwable) {
        miss("maxAllDimensions", e)
        0
    }

    // [R117-01 Kody·medium] `compareBigDouble` 与 `compareBigDoubles` 解析的是同一个
    // `compareTo(BigDouble)I`（BigDouble 有 (D)/(I)/(J)/(Object)/(BigDouble) 五份重载，必须精确锁这一份）。
    // 旧实现为它单独保留了一个「查找前先置 resolved」的闩锁，首次失败同样会永久锁存为 null；
    // 现直接复用已带「失败 60s 退避重试、成功才固化」语义的 mBigDoubleCompareBigDouble()，
    // 避免同一重载存在两份互不一致的句柄状态。
    private fun mBigDoubleCompareBd(): Method? = mBigDoubleCompareBigDouble()

    /** `BigDouble.compareTo(BigDouble)` → -1/0/1；任一侧不可读返回 null。 */
    fun compareBigDouble(a: Any?, b: Any?): Int? {
        if (a == null || b == null) return null
        val m = mBigDoubleCompareBd() ?: return null
        return try {
            m.invoke(a, b) as? Int
        } catch (e: Throwable) {
            miss("BigDouble.compareTo(BigDouble)", e)
            null
        }
    }

    /**
     * 原版「维度提升」请求入口：`m01.n(false)V`。
     *
     * 证据：`m01.smali:2092` 方法体首条 `if-nez p0` 后紧跟挑战守卫，`z=true` 直接 return
     * ⇒ 只有 `false` 会真正执行维度提升；需求 BigDouble = `m01.h()`。
     * 这里先用原版需求复判（本 MOD 不写任何提升计数），再调用同一入口。
     */
    fun requestDimensionBoost(): Boolean {
        return try {
            val requirement = dimensionBoostRequirement() ?: return false
            val antimatter = antimatterValue() ?: return false
            val cmp = compareBigDouble(antimatter, requirement) ?: return false
            if (cmp < 0) return false
            val m = method(
                prestigeHelperCls(), "n", 1, "m01.n(Z)=dimensionBoostRequest",
                paramTypeNames = listOf("boolean"),
            ) ?: return false
            m.invoke(null, false)
            true
        } catch (e: Throwable) {
            miss("requestDimensionBoost", e)
            false
        }
    }


    /**
     * 原版「反物质星系」请求入口：`prestige/d.b(Continuation)`（Galaxy.galaxyReset）。
     *
     * 必须先按原版 `d.a(wm1)` 复判可买（该方法里还包含挑战/毁灭等前置），否则会凭需求未达
     * 也执行一次 galaxyReset（那会凭空 +1 星系）。`wm1` 的构造与 UI 按钮 ti2.java:870 完全一致：
     * `new xm1()` → `xm1.a(Player.A())` 取需求、`xm1.i` 取维度层 → `new wm1(requirement, tier)`。
     */
    fun requestGalaxy(): Boolean {
        return try {
            val galaxyCls = cls("kajfosz.antimatterdimensions.prestige.d") ?: return false
            val xm1Cls = cls("xm1") ?: return false
            val wm1Cls = cls("wm1") ?: return false
            val galaxies = galaxies() ?: return false
            val bdCls = bigDoubleCls() ?: return false
            val xm = xm1Cls.getDeclaredConstructor().newInstance()
            val reqMethod = method(
                xm1Cls, "a", 1, "xm1.a(J)=galaxyRequirement",
                paramTypeNames = listOf("long"),
            ) ?: return false
            val requirement = reqMethod.invoke(xm, galaxies) ?: return false
            val tier = xm1Cls.getField("i").getInt(xm)
            val wm = wm1Cls.getDeclaredConstructor(bdCls, java.lang.Integer.TYPE)
                .newInstance(requirement, java.lang.Integer.valueOf(tier))
            val canMethod = method(
                galaxyCls, "a", 1, "Galaxy.a(wm1)=canBeBought",
                paramTypeNames = listOf("wm1"),
            ) ?: return false
            if (canMethod.invoke(null, wm) != true) return false
            val galaxy = staticField(galaxyCls, "a")?.get(null) ?: return false
            val resetMethod = method(galaxyCls, "b", 1, "Galaxy.b(Cont)=galaxyReset") ?: return false
            resetMethod.invoke(galaxy, orekiContinuation())
            true
        } catch (e: Throwable) {
            miss("requestGalaxy", e)
            false
        }
    }


    /**
     * 原版「大坍缩」按钮同路径：`prestige/e.i(Continuation)`（Infinity.bigCrunchReset）。
     *
     * 方法内部自带 `e.b()`（canBigCrunch）复判，未达门槛时返回且不做任何重置 —— 与玩家点
     * 大坍缩按钮完全一致。用于佩勒末日阶段「拉满大坍缩间隔所需的真实 IP」那一步
     * （Web _pulseDoomedCrunch 的 bigCrunchResetRequest(true)）。
     */
    /**
     * 原版 `Infinity.j()`（证据分级，勿当作已验证语义）：
     * - [读码·官方 3.21 smali **签名形状**对照] `prestige/e.smali:1335`
     *   = `.method public static j()Z`，即「静态、0 参、返回 Z」与这里缓存校验的三项一致；
     * - [读码·反编译] 方法体为 `!Player.a.m() || n63.f() || c22.d()`，其中 `Player.a.m()`
     *   返回 `imaginaryMachines`；**方法体语义仍属待核对**，未在官方包上逐指令比对；
     * - [观察] 真新档跑次中 `imaginaryMachines` 缺失（false）时 infinities 908 秒涨到约 1.5 亿、
     *   maxAM 停在 e67 量级、IP 锁死；logcat 出现
     *   `stage-policy -> autoBig paused (auto-crunch-shortcut)` 共 3 次，说明该 helper 运行期返回 true。
     *
     * 因此本函数只声明「签名形状与解码树一致 + 运行期确实返回 true」，不宣称方法体语义已证实。
     */
    // [R116-03-01 Kody] 缓存式解析：只在**三项校验全部通过**时缓存并置 resolved。
    // [R116-03-01 Kody·critical] 解析失败不永久缓存：区分「类未找到 / 方法未找到 / 签名不符」三类，
    // 各自打一次日志并进入退避（类/方法缺失 60s、签名不符 600s），避免每帧 cls()+method() 反射。
    private var mInfinityShortcut: java.lang.reflect.Method? = null
    private var mInfinityShortcutResolved: Boolean = false
    private var infinityShortcutRetryAtMs: Long = 0L
    private var infinityShortcutMissLogged: Boolean = false
    private var infinityShortcutMismatchLogged: Boolean = false
    private fun mInfinityShortcut(): java.lang.reflect.Method? {
        if (mInfinityShortcutResolved) return mInfinityShortcut
        val now = System.currentTimeMillis()
        if (now < infinityShortcutRetryAtMs) return null
        val clsRef = cls("kajfosz.antimatterdimensions.prestige.e")
        if (clsRef == null) {
            infinityShortcutRetryAtMs = now + 60_000L
            if (!infinityShortcutMissLogged) {
                infinityShortcutMissLogged = true
                miss("mInfinityShortcut", IllegalStateException("class prestige.e not found"))
            }
            return null
        }
        val candidate = method(clsRef, "j", 0, "Infinity.j()")
        if (candidate == null) {
            infinityShortcutRetryAtMs = now + 60_000L
            if (!infinityShortcutMissLogged) {
                infinityShortcutMissLogged = true
                miss("mInfinityShortcut", IllegalStateException("method j() not found"))
            }
            return null
        }
        val shapeOk = java.lang.reflect.Modifier.isStatic(candidate.modifiers) &&
            candidate.parameterCount == 0 &&
            (candidate.returnType == java.lang.Boolean.TYPE)
        if (!shapeOk) {
            infinityShortcutRetryAtMs = now + 600_000L
            if (!infinityShortcutMismatchLogged) {
                infinityShortcutMismatchLogged = true
                miss("mInfinityShortcut", IllegalStateException(
                    "signature mismatch (expect static ()Z): " + candidate))
            }
            return null
        }
        mInfinityShortcut = candidate
        mInfinityShortcutResolved = true
        return candidate
    }

    fun infinityAutoCrunchShortcut(): Boolean {
        val shortcutMethod = mInfinityShortcut()
        if (shortcutMethod == null) {
            if (!infinityShortcutMissLogged) {
                infinityShortcutMissLogged = true
                miss("infinityAutoCrunchShortcut", IllegalStateException("prestige.e.j() unresolved"))
            }
            return false
        }
        return try {
            (shortcutMethod.invoke(null) as? Boolean) ?: false
        } catch (e: Throwable) {
            if (!infinityShortcutMissLogged) {
                infinityShortcutMissLogged = true
                miss("infinityAutoCrunchShortcut", e)
            }
            false
        }
    }

    fun bigCrunchReset(): Boolean = try {
        val infinityCls = cls("kajfosz.antimatterdimensions.prestige.e") ?: return false
        val resetMethod = method(infinityCls, "i", 1, "Infinity.i(Cont)=bigCrunchReset") ?: return false
        resetMethod.invoke(null, orekiContinuation())
        true
    } catch (e: Throwable) {
        miss("bigCrunchReset", e)
        false
    }

    /** 原版 `prestige/e.b()Z` = canBigCrunch（本无限 maxAM 已达无限门槛）。 */
    fun canBigCrunch(): Boolean = try {
        val infinityCls = cls("kajfosz.antimatterdimensions.prestige.e") ?: return false
        (method(infinityCls, "b", 0, "Infinity.b()=canBigCrunch")?.invoke(null) as? Boolean)
            ?: false
    } catch (e: Throwable) {
        miss("canBigCrunch", e)
        false
    }

    /**
     * DS6（膨胀研究 6 / Web `TimeStudy.reality`）是否已在本现实买上。
     *
     * 证据：`prestige/f.f()Z`（f.smali:1245-1270，JADX f.java:187-189）=
     *   `c01.a[5].B()` && `Player.records.thisReality.maxEP >= fw.K3`（fw.K3 = 1e4000）；
     * 其中 ThisReality.j() 方法体是 `iget-object maxEP`（不是 maxRM）。
     * 这里只取前半（DS6 本身），因为 IU25 的 checkRequirement 只要求 DS6，不要求 maxEP。
     */
    fun ds6Bought(): Boolean = try {
        // [R109-01 P0] 真机根因（OREKI_API_MISS: missing ds6Bought: NullPointerException）：
        // GameApi.cls() 会走 OrekiBaselineBindings 的 3.19→3.2x 改名表，"c01" 被改写成 "l01"；
        // l01 是另一个真实类，其 a(I) 是实例方法 ⇒ invoke(null, 9) 抛 NPE ⇒ ds6 恒 false。
        // 膨胀研究注册表在本基线里就是默认包 c01（prestige/f.f() 直接引用 Lc01;），
        // 因此这里必须绕过改名表用原始类名加载。
        // 判定链与 OrekiRealityPacing.dilationStudy1Bought 同源：c01.a(I)（I = 数组下标 + 4）
        // 取对象，再 na4.B()（isBought）。c01.a(4)=DS1 已在生产跑次验证，故 DS6 = c01.a(9)。
        val c01 = rawCls("c01") ?: return false
        val factory = method(c01, "a", 1, "c01.a(I)=dilationStudy") ?: return false
        val study = factory.invoke(null, 9) ?: return false
        val m = method(rawCls("na4"), "B", 0, "DilationStudy.B()=isBought") ?: return false
        (m.invoke(study) as? Boolean) ?: false
    } catch (e: Throwable) {
        miss("ds6Bought", e)
        false
    }

    /** 绕过 OrekiBaselineBindings 改名表的原始类加载（仅用于已逐指令确认、且在本基线未被改名的类）。 */
    private fun rawCls(name: String): Class<*>? = try {
        Class.forName(name, false, GameApi::class.java.classLoader)
    } catch (e: Throwable) {
        miss("rawClass $name", e)
        null
    }

    // ---------------------------------------------------------------- 调用工具

    /**
     * 统一 invoke 包装。任何异常都吞掉并记一行 miss —— 主循环里不能有异常逃逸。
     * 静态方法（`receiver == null`）与实例方法共用。
     */
    private fun call(m: Method?, receiver: Any?, vararg args: Any?): Any? {
        if (m == null) return null
        return try {
            m.invoke(receiver, *args)
        } catch (e: Throwable) {
            miss("invoke ${m.name}", e)
            null
        }
    }
}
