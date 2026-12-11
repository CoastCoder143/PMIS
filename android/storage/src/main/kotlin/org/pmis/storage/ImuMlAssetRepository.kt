package org.pmis.storage

import android.content.Context
import org.pmis.modules.mrt.ImuStopMlModel

/**
 * Loads the trained offline GBDT IMU stop/dwell classifier JSON bundled in assets.
 */
object ImuMlAssetRepository {
    fun loadModel(
        context: Context,
        assetName: String = "imu_stop_gbdt_v1.json"
    ): ImuStopMlModel? {
        return try {
            val json = context.assets.open(assetName).bufferedReader(Charsets.UTF_8).use { it.readText() }
            ImuStopMlModel.fromJson(json)
        } catch (_: Exception) {
            null
        }
    }
}
