package com.memoryvault.app.ml.storage

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject

/**
 * Reads photos saved by an older version again, a bounded number per run (see [FileProcessingService.rereadImagesWithoutRows]),
 * and queues itself for the rest. Text recognition and embedding of a large library takes longer than one worker may run, and
 * waits while the battery is low.
 */
@HiltWorker
class RereadWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted workerParams: WorkerParameters,
    private val fileProcessingService: FileProcessingService,
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        // A failure of one photo is dealt with inside; what still throws here is tried again at the next start of the app.
        if (fileProcessingService.rereadImagesWithoutRows()) enqueue(applicationContext, ExistingWorkPolicy.APPEND_OR_REPLACE)
        return Result.success()
    }

    companion object {
        private const val WORK_NAME = "reread_photos"

        fun enqueue(context: Context, policy: ExistingWorkPolicy = ExistingWorkPolicy.KEEP) {
            WorkManager.getInstance(context).enqueueUniqueWork(
                WORK_NAME,
                policy,
                OneTimeWorkRequestBuilder<RereadWorker>()
                    .setConstraints(Constraints.Builder().setRequiresBatteryNotLow(true).build())
                    .build(),
            )
        }
    }
}
