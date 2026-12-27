package com.stelliberty.android.service

import android.content.Intent
import com.stelliberty.android.data.repository.ProfileProcessor
import com.stelliberty.android.data.store.SubscriptionStore
import com.stelliberty.android.platform.ProxyServiceController
import com.stelliberty.android.util.AppLogger
import com.stelliberty.android.util.OperationFeedback
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class ProfileUpdateTask(
    private val store: SubscriptionStore,
    private val processor: ProfileProcessor,
    private val controller: ProxyServiceController,
    private val scheduler: ProfileUpdateScheduler,
) {
    suspend fun run(intent: Intent) = updateLock.withLock {
        if (intent.action == ProfileWorker.ACTION_SCHEDULE_UPDATES) {
            scheduler.reconcileNow()
            return@withLock
        }
        if (intent.action != ProfileWorker.ACTION_UPDATE_PROFILE) return@withLock
        val uuid = intent.data?.host ?: return@withLock
        controller.awaitExistingService()
        // 排队期间可能已关闭定时更新，或已由手动更新续期。
        val subscription = store.findImported(uuid) ?: return@withLock
        if (!scheduler.isDue(subscription)) return@withLock
        try {
            processor.update(uuid)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.error(TAG, "Automatic profile update failed: $uuid", e)
            OperationFeedback.updateResult(0, 1)
            return@withLock
        }
        AppLogger.info(TAG, "Automatic profile update completed: $uuid")
        controller.reloadAfterProfileUpdate(uuid)
        OperationFeedback.updateResult(1, 0)
    }

    private companion object {
        const val TAG = "ProfileUpdateTask"
        val updateLock = Mutex()
    }
}
