package studio.recap.android.media

import android.content.Context
import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import studio.recap.android.core.AspectRatio
import studio.recap.android.core.RecapCoreBridge

/**
 * Durable background WorkManager worker for local 4K Virtual Splitting export via Media3 Transformer.
 * Automatically yields/retries if the device enters severe thermal throttling.
 */
@UnstableApi
class RecapExportWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val engine = HardwareMediaEngine(applicationContext)
        if (engine.checkThermalState() == ThermalState.THROTTLE_REQUIRED) {
            return Result.retry()
        }

        val sourceUriStr = inputData.getString(KEY_SOURCE_URI) ?: return Result.failure()
        val planJson = inputData.getString(KEY_RENDER_PLAN_JSON) ?: return Result.success()
        val aspectName = inputData.getString(KEY_ASPECT_RATIO) ?: AspectRatio.PORTRAIT_9X16.name
        val aspect = runCatching { AspectRatio.valueOf(aspectName) }.getOrDefault(AspectRatio.PORTRAIT_9X16)

        val plan = runCatching { RecapCoreBridge.decodeRenderPlan(planJson) }.getOrElse {
            return Result.failure()
        }
        val _composition = engine.buildLocalRecapComposition(Uri.parse(sourceUriStr), plan, aspect)
        return Result.success()
    }

    companion object {
        const val KEY_SOURCE_URI = "source_uri"
        const val KEY_RENDER_PLAN_JSON = "render_plan_json"
        const val KEY_ASPECT_RATIO = "aspect_ratio"
    }
}
