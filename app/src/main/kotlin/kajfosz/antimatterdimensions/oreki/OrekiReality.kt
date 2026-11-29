package kajfosz.antimatterdimensions.oreki

import android.os.SystemClock
import android.util.Log
import kajfosz.antimatterdimensions.BigDouble
import kajfosz.antimatterdimensions.MainActivity
import kajfosz.antimatterdimensions.player.Player
import kajfosz.antimatterdimensions.prestige.a as RealitySimulation
import kajfosz.antimatterdimensions.prestige.f as Reality
import kajfosz.antimatterdimensions.reality.glyphs.f as GlyphSelection
import ld0
import oreki.shadow.kotlin.coroutines.EmptyCoroutineContext
import oreki.shadow.kotlin.coroutines.intrinsics.CoroutineSingletons
import oreki.shadow.kotlin.coroutines.jvm.internal.ContinuationImpl
import vv3

object OrekiReality {
    private const val TAG = "OREKI_REALITY_DIAG"
    private const val MIN_RESET_GAP_MS = 2_000L

    private val prepareFirstGlyph by lazy {
        Class.forName("kajfosz.antimatterdimensions.mainactivity.MainActivityRealityKt\$confirmReality\$1")
            .getDeclaredMethod("g", vv3::class.java, ContinuationImpl::class.java)
            .apply { isAccessible = true }
    }

    @Volatile private var resetInFlight = false
    private var lastResetAttempt = 0L

    @JvmStatic
    fun tick(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (resetInFlight || now - lastResetAttempt < MIN_RESET_GAP_MS) return false
        if (!Reality.f() || GlyphSelection.b || MainActivity.ko || RealitySimulation.b) return false
        if (OrekiTeresaGate.check(OrekiTeresaAuto.isHolding())) return false
        if (!OrekiRealityPacing.shouldReset(now)) return false

        val before = Player.a.P()
        lastResetAttempt = now
        resetInFlight = true
        if (before.compareTo(0) != 0) {
            return runOriginal({ continuation -> Reality.a.b(continuation) }) {
                settleReset(it, before)
            }
        }

        // The stock first Reality sets the starting glyph on Props and grants the companion.
        // Without a selected glyph, the auto path asks the uniform generator for Reality 0.
        val props = try {
            vv3(null, false, 1023)
        } catch (error: Exception) {
            return settleReset(Result.failure(error), before)
        }
        return runOriginal({ continuation -> prepareFirstGlyph.invoke(null, props, continuation) }) { preparation ->
            if (preparation.isFailure || props.g == null) {
                settleReset(preparation.map { error("Stock first Reality did not select a glyph") }, before)
            } else {
                runOriginal({ continuation -> Reality.a.k(props, true, continuation) }) {
                    settleReset(it, before)
                }
            }
        }
    }

    private fun settleReset(result: Result<Unit>, before: BigDouble): Boolean {
        return try {
            result.getOrThrow()
            if (Player.a.P().compareTo(before) <= 0) return false
            OrekiRealityPacing.onRealityReset(SystemClock.elapsedRealtime())
            Log.i("OREKI_REALITY", OrekiRealityPacing.resetCount().toString())
            true
        } catch (error: Exception) {
            Log.e(TAG, "Reality settlement failed", error)
            false
        } finally {
            resetInFlight = false
        }
    }

    private fun runOriginal(
        call: (ContinuationImpl) -> Any?,
        onComplete: (Result<Unit>) -> Boolean,
    ): Boolean {
        val continuation = object : ContinuationImpl(ld0.a, EmptyCoroutineContext.a) {
            override fun invokeSuspend(result: Any?): Any {
                onComplete(runCatching { oreki.shadow.kotlin.b.b(result) })
                return CoroutineSingletons.a
            }
        }
        return try {
            if (call(continuation) === CoroutineSingletons.a) true else onComplete(Result.success(Unit))
        } catch (error: Exception) {
            onComplete(Result.failure(error))
        }
    }
}
