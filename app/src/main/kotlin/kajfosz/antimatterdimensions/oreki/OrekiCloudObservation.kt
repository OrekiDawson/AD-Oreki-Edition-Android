package kajfosz.antimatterdimensions.oreki

import android.content.pm.ApplicationInfo
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject

/** Explicitly enabled debug-only, read-only observations from the game tick. */
internal object OrekiCloudObservation {
    private var lastMs = 0L
    private var nextCheckMs = 0L

    fun tick() {
        try {
            val context = OrekiAutomationScheduler.contextOrNull() ?: return
            if (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE == 0) return
            val now = SystemClock.elapsedRealtime()
            if (now < nextCheckMs) return
            nextCheckMs = now + 1_000L
            if (!context.getFileStreamPath("cloud-observation-enabled").isFile) return
            if (lastMs != 0L && now - lastMs < 10_000L) return
            lastMs = now
            val sample = JSONObject()
            sample.put("device_ms", now)
            sample.put("am_log10", finite(GameApi.log10BigDouble(GameApi.antimatterValue())))
            sample.put("ip_log10", finite(GameApi.log10BigDouble(GameApi.infinityPoints())))
            sample.put("ep_log10", finite(GameApi.log10BigDouble(GameApi.eternityPointsValue())))
            sample.put("infinities_log10", finite(GameApi.log10BigDouble(GameApi.infinities())))
            sample.put("realities_log10", finite(GameApi.log10BigDouble(GameApi.realitiesValue())))
            sample.put("big_eternities", finite((GameApi.bigEternitiesValue() as? Number)?.toDouble()))
            sample.put("scheduler_enabled", OrekiAutomationScheduler.isEnabled())
            sample.put("scheduler_interval_seconds", OrekiAutomationScheduler.getIntervalSec())
            Log.i("OREKI_CLOUD_SAMPLE", sample.toString())
        } catch (_: Throwable) {
            // Observation must not interrupt the game tick; missing samples fail the runner.
        }
    }

    private fun finite(value: Double?): Any =
        if (value != null && value.isFinite()) value else JSONObject.NULL
}
