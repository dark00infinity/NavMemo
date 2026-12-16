package com.memoryvault.app.feature_viewer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.WorkManager
import com.memoryvault.app.core.common.date.DateResolver
import com.memoryvault.app.core.data.repository.OcrBoxStore
import com.memoryvault.app.core.data.room.FactDao
import com.memoryvault.app.core.data.room.FactEntity
import com.memoryvault.app.core.domain.model.MemoryItem
import com.memoryvault.app.core.domain.model.MemoryStatus
import com.memoryvault.app.core.domain.model.MemoryType
import com.memoryvault.app.core.domain.repository.FileStorageRepository
import com.memoryvault.app.core.domain.repository.MemoryRepository
import com.memoryvault.app.feature_home.AnswerAction
import com.memoryvault.app.feature_home.AnswerActions
import com.memoryvault.app.ml.ocr.ImageOrientation
import com.memoryvault.app.ml.ocr.OcrLayoutResult
import com.memoryvault.app.ml.ocr.OcrLine
import com.memoryvault.app.ml.ocr.OcrService
import com.memoryvault.app.ml.rag.LlmService
import com.memoryvault.app.ml.storage.FileProcessingWorker
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import javax.inject.Inject

data class ViewerUiState(
    val memory: MemoryItem? = null,
    val isLoading: Boolean = true,
    val imageBytes: ByteArray? = null,
    val ocrLayout: OcrLayoutResult? = null,
    val facts: List<FactEntity> = emptyList(),
    val actions: List<AnswerAction> = emptyList(),
    val sensitiveLines: List<OcrLine> = emptyList(),
    val canAskPhoto: Boolean = false,
    val isAskingPhoto: Boolean = false,
    val photoQuestion: String = "",
    val photoAnswer: String? = null,
    val photoAnswerNotFound: Boolean = false,
)

@HiltViewModel
class ViewerViewModel @Inject constructor(
    private val memoryRepository: MemoryRepository,
    private val fileStorageRepository: FileStorageRepository,
    private val workManager: WorkManager,
    private val thumbnails: com.memoryvault.app.core.data.repository.ThumbnailStore,
    savedStateHandle: SavedStateHandle,
    @ApplicationContext private val context: Context? = null,
    private val ocrBoxStore: OcrBoxStore? = null,
    private val ocrService: OcrService? = null,
    private val factDao: FactDao? = null,
    private val llmService: LlmService? = null,
    private val dateResolver: DateResolver? = null,
) : ViewModel() {

    private val memoryId: String = savedStateHandle["memoryId"] ?: ""

    private val _uiState = MutableStateFlow(ViewerUiState())
    val uiState: StateFlow<ViewerUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            val factsFlow = factDao?.observeForMemory(memoryId) ?: flowOf(emptyList())
            val visionReady = llmService?.let { runCatching { it.isAvailable() }.getOrDefault(false) } == true
            combine(memoryRepository.observeMemoryById(memoryId), factsFlow) { memory, facts ->
                memory to facts
            }.collectLatest { (memory, facts) ->
                var imageBytes = _uiState.value.imageBytes
                var ocrLayout = _uiState.value.ocrLayout
                if (memory != null && memory.type == MemoryType.IMAGE && memory.localPath.isNotEmpty()) {
                    if (imageBytes == null) {
                        imageBytes = withContext(Dispatchers.IO) {
                            runCatching { fileStorageRepository.readFile(memory.localPath) }.getOrNull()
                        }
                    }
                    if (ocrLayout == null && ocrBoxStore != null) {
                        ocrLayout = ocrBoxStore.get(memory.id)
                        if (ocrLayout == null && imageBytes != null && imageBytes.isNotEmpty() && ocrService != null) {
                            ocrLayout = runCatching { ocrService.recognizeWithLayout(imageBytes) }.getOrNull()
                            ocrLayout?.let { ocrBoxStore.save(memory.id, it) }
                        }
                    }
                }
                val title = memory?.title?.ifBlank { memory.filename }.orEmpty()
                val sensitive = ShareRedactor.sensitiveLines(ocrLayout, facts, dateResolver)
                val actions = AnswerActions.fromFactsOnly(facts, title)
                _uiState.value = _uiState.value.copy(
                    memory = memory,
                    isLoading = false,
                    imageBytes = imageBytes,
                    ocrLayout = ocrLayout,
                    facts = facts,
                    actions = actions,
                    sensitiveLines = sensitive,
                    canAskPhoto = visionReady && memory?.type == MemoryType.IMAGE && imageBytes != null,
                )
            }
        }
    }

    /** Asks a direct visual question on the currently displayed photo via Gemma 4 vision. */
    fun askPhoto(question: String) {
        val clean = question.trim()
        val bytes = _uiState.value.imageBytes ?: return
        val llm = llmService ?: return
        if (clean.isEmpty() || _uiState.value.isAskingPhoto) return
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(
                isAskingPhoto = true,
                photoQuestion = clean,
                photoAnswer = null,
                photoAnswerNotFound = false,
            )
            val answer = llm.answerImage(bytes, clean)
            _uiState.value = _uiState.value.copy(
                isAskingPhoto = false,
                photoAnswer = answer,
                photoAnswerNotFound = answer == null,
            )
        }
    }

    /** Renders an in-memory redacted preview bitmap so the user can verify sensitive black-out bars before sharing. */
    suspend fun buildRedactedPreview(maxSize: Int = 1280): Bitmap? = withContext(Dispatchers.IO) {
        val state = _uiState.value
        val bytes = state.imageBytes ?: return@withContext null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sampleSize = 1
        while (bounds.outWidth / (sampleSize * 2) >= maxSize || bounds.outHeight / (sampleSize * 2) >= maxSize) {
            sampleSize *= 2
        }
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sampleSize })
            ?.let(ImageOrientation.of(bytes)::apply)
            ?: return@withContext null
        val ocr = state.ocrLayout
        if (ocr == null || state.sensitiveLines.isEmpty()) return@withContext decoded
        val redacted = ShareRedactor.redactBitmap(decoded, state.sensitiveLines, ocr.width, ocr.height)
        if (redacted !== decoded) decoded.recycle()
        redacted
    }

    /** Builds a temporary redacted JPEG copy in `cacheDir/shared` and returns its FileProvider URI. */
    suspend fun createShareImageUri(redactSensitive: Boolean): Uri? = withContext(Dispatchers.IO) {
        val appContext = context ?: return@withContext null
        val state = _uiState.value
        val bytes = state.imageBytes ?: return@withContext null
        val sharedDir = File(appContext.cacheDir, "shared").apply { mkdirs() }
        // Clean previous temporary shares before creating a new one.
        sharedDir.listFiles()?.forEach { it.delete() }
        val outFile = File(sharedDir, "share_${System.currentTimeMillis()}.jpg")

        val written = if (redactSensitive && state.ocrLayout != null && state.sensitiveLines.isNotEmpty()) {
            val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.let(ImageOrientation.of(bytes)::apply)
                ?: return@withContext null
            val redacted = ShareRedactor.redactBitmap(
                decoded,
                state.sensitiveLines,
                state.ocrLayout.width,
                state.ocrLayout.height,
            )
            try {
                FileOutputStream(outFile).use { out ->
                    redacted.compress(Bitmap.CompressFormat.JPEG, 92, out)
                }
            } finally {
                if (redacted !== decoded) redacted.recycle()
                decoded.recycle()
            }
            true
        } else {
            outFile.writeBytes(bytes)
            true
        }
        if (!written) return@withContext null
        runCatching {
            FileProvider.getUriForFile(appContext, "${appContext.packageName}.fileprovider", outFile)
        }.getOrNull()
    }

    /** Reads the file again and rebuilds its search index, for example after an error. */
    fun reindex() {
        viewModelScope.launch {
            val memory = _uiState.value.memory ?: return@launch
            ocrBoxStore?.delete(memory.id)
            memoryRepository.updateMemory(memory.copy(status = MemoryStatus.PROCESSING, errorMessage = ""))
            FileProcessingWorker.enqueue(workManager, memory.id)
        }
    }

    fun deleteMemory(onDeleted: () -> Unit) {
        viewModelScope.launch {
            val memory = _uiState.value.memory ?: return@launch
            FileProcessingWorker.cancel(workManager, memory.id)
            memoryRepository.deleteMemory(memory.id)
            thumbnails.delete(memory.id)
            ocrBoxStore?.delete(memory.id)
            onDeleted()
        }
    }
}
