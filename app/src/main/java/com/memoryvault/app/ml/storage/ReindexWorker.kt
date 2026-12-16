package com.memoryvault.app.ml.storage

import kotlinx.coroutines.CancellationException
import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.memoryvault.app.ml.model.EmbeddingModelManager
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject

/** Silently rebuilds any missing embeddings (e.g. after the embedding model changed). */
@HiltWorker
class ReindexWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted workerParams: WorkerParameters,
    private val fileProcessingService: FileProcessingService,
    private val embeddingModel: EmbeddingModelManager,
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        return try {
            fileProcessingService.reindexIfNeeded()
            // Every chunk has a vector from the current model now (or none could be made): the old model file may go.
            embeddingModel.finishMigration()
            fileProcessingService.captionUncaptionedImages()
            fileProcessingService.backfillFacts()
            fileProcessingService.rereadImagesWithoutRows()
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (runAttemptCount < 3) Result.retry() else Result.failure()
        }
    }

    companion object {
        fun enqueue(workManager: WorkManager, replace: Boolean = false) {
            workManager.enqueueUniqueWork(
                "reindex_if_needed",
                if (replace) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP,
                OneTimeWorkRequestBuilder<ReindexWorker>().build(),
            )
        }
    }
}
