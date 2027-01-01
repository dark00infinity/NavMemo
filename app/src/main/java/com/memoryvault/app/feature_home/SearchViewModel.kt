package com.memoryvault.app.feature_home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.memoryvault.app.core.common.date.DateResolver
import com.memoryvault.app.core.common.error.UserMessage
import com.memoryvault.app.core.data.room.FactDao
import com.memoryvault.app.core.data.room.FactEntity
import com.memoryvault.app.core.domain.model.MemoryType
import com.memoryvault.app.core.domain.model.Source
import com.memoryvault.app.core.domain.model.SearchResult
import com.memoryvault.app.core.domain.repository.FileStorageRepository
import com.memoryvault.app.core.domain.repository.MemoryRepository
import com.memoryvault.app.core.domain.usecase.SearchMemoriesUseCase
import com.memoryvault.app.feature_viewer.ShareRedactor
import com.memoryvault.app.ml.facts.FactQueryEngine
import com.memoryvault.app.ml.ocr.OcrTiling
import com.memoryvault.app.ml.rag.AnswerLevel
import com.memoryvault.app.ml.rag.AnswerRequest
import com.memoryvault.app.ml.rag.LlmService
import com.memoryvault.app.ml.rag.RetrievalPipeline
import com.memoryvault.app.ml.rag.SlotCheck
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

data class SearchUiState(
    val query: String = "",
    val results: List<SearchResult> = emptyList(),
    val isSearching: Boolean = false,
    val searchFailed: Boolean = false,
    val isAnswering: Boolean = false,
    val isRetrievingAnswer: Boolean = false,
    val isInspectingPhoto: Boolean = false,
    val inspectedPhotoDirectly: Boolean = false,
    val quickAnswer: String = "",
    /** The model wrote [quickAnswer]; false for answers read from the saved text or the facts ledger. */
    val answerWrittenByModel: Boolean = false,
    val answerSources: List<Source> = emptyList(),
    val highlightWords: List<String> = emptyList(),
    val proofQuery: String = "",
    val answerActions: List<AnswerAction> = emptyList(),
    val answerError: UserMessage? = null,
    /** How far the app stands behind the answer; null unless the levels are switched on. */
    val answerLevel: com.memoryvault.app.ml.rag.AnswerLevel? = null,
)

@HiltViewModel
class SearchViewModel @Inject constructor(
    private val searchMemoriesUseCase: SearchMemoriesUseCase,
    private val retrievalPipeline: RetrievalPipeline,
    private val llmService: LlmService,
    private val answerReports: com.memoryvault.app.core.data.AnswerReports,
    private val factDao: FactDao? = null,
    private val memoryRepository: MemoryRepository? = null,
    private val fileStorageRepository: FileStorageRepository? = null,
    private val dateResolver: DateResolver? = null,
    private val factQueryEngine: FactQueryEngine? = null,
) : ViewModel() {

    /** Keeps the question, the answer shown and which items stood behind it, so the person can report it. */
    fun reportAnswer(reason: com.memoryvault.app.core.data.ReportReason, note: String) {
        val state = _uiState.value
        if (state.quickAnswer.isBlank()) return
        viewModelScope.launch {
            answerReports.save(state.query, state.quickAnswer, state.answerSources.map { it.fileId }, reason, note)
        }
    }

    private val _uiState = MutableStateFlow(SearchUiState())
    val uiState: StateFlow<SearchUiState> = _uiState.asStateFlow()
    private var searchJob: Job? = null
    private var answerJob: Job? = null
    private var warmedUp = false
    private var resultsQuery: String = ""
    internal var ioDispatcher: CoroutineDispatcher = Dispatchers.IO

    /**
     * How long typing must pause before a search runs. Each search embeds the text, about a second
     * of CPU on a phone, so searching on every keystroke would queue up work that is thrown away.
     */
    internal var searchDelayMs = SEARCH_PAUSE_MS

    fun onQueryChange(query: String) {
        answerJob?.cancel()
        _uiState.value = _uiState.value.copy(
            query = query,
            isAnswering = false,
            isRetrievingAnswer = false,
            isInspectingPhoto = false,
            inspectedPhotoDirectly = false,
            quickAnswer = "",
            answerWrittenByModel = false,
            answerSources = emptyList(),
            proofQuery = "",
            answerActions = emptyList(),
            answerError = null,
            searchFailed = false,
        )
        if (query.length >= 2) {
            // Start loading the language model while the user is still typing, so the
            // first answer does not also pay the model load time.
            if (!warmedUp && llmService.keepsModelWarm()) {
                warmedUp = true
                viewModelScope.launch { llmService.ensureModelLoaded() }
            }
            search(query)
        } else {
            searchJob?.cancel()
            resultsQuery = ""
            _uiState.value = _uiState.value.copy(results = emptyList(), isSearching = false)
        }
    }

    fun search(query: String) {
        searchJob?.cancel()
        searchJob = viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isSearching = true, searchFailed = false)
            if (searchDelayMs > 0) delay(searchDelayMs)
            try {
                val results = searchMemoriesUseCase(query)
                resultsQuery = query
                _uiState.value = _uiState.value.copy(results = results, isSearching = false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                resultsQuery = ""
                _uiState.value = _uiState.value.copy(results = emptyList(), isSearching = false, searchFailed = true)
            }
        }
    }

    fun askQuestion(question: String) {
        onQueryChange(question)
        askCurrentQuestion()
    }

    fun askCurrentQuestion() {
        val question = _uiState.value.query.trim()
        if (question.isBlank() || _uiState.value.isAnswering) return
        answerJob?.cancel()
        answerJob = viewModelScope.launch {
            _uiState.value = _uiState.value.copy(
                isAnswering = true,
                isRetrievingAnswer = true,
                isInspectingPhoto = false,
                inspectedPhotoDirectly = false,
                quickAnswer = "",
                answerWrittenByModel = false,
                answerSources = emptyList(),
                proofQuery = "",
                answerActions = emptyList(),
                answerError = null,
                answerLevel = null,
            )
            try {
                // Fast deterministic path for multi-document sums, comparisons, and ledger counts.
                val ledgerAnswer = if (factQueryEngine == null) null else {
                    withContext(ioDispatcher) { runCatching { factQueryEngine.answer(question) }.getOrNull() }
                }
                if (ledgerAnswer != null) {
                    val facts = if (factDao == null) emptyList() else {
                        withContext(ioDispatcher) {
                            ledgerAnswer.sources.take(2).flatMap { s -> runCatching { factDao.forMemory(s.fileId) }.getOrDefault(emptyList()) }
                        }
                    }
                    val actions = AnswerActions.fromAnswerAndFacts(
                        ledgerAnswer.text,
                        facts,
                        dateResolver,
                        ledgerAnswer.sources.firstOrNull()?.filename.orEmpty(),
                    )
                    _uiState.value = _uiState.value.copy(
                        isAnswering = false,
                        isRetrievingAnswer = false,
                        isInspectingPhoto = false,
                        inspectedPhotoDirectly = false,
                        quickAnswer = ledgerAnswer.text,
                        answerSources = ledgerAnswer.sources,
                        highlightWords = ledgerAnswer.highlightWords,
                        proofQuery = ledgerAnswer.proofQuery,
                        answerActions = actions,
                        answerLevel = AnswerLevel.FOUND,
                    )
                    return@launch
                }

                llmService.ensureModelLoaded()
                val retrievalResult = retrievalPipeline.retrieve(question)
                val prompt = retrievalResult.augmentedPrompt.ifBlank {
                    retrievalPipeline.buildPrompt(question, emptyList(), emptyList())
                }
                _uiState.value = _uiState.value.copy(
                    isRetrievingAnswer = false,
                    answerSources = retrievalResult.sources,
                    highlightWords = retrievalResult.highlightWords,
                )
                llmService.generateStream(AnswerRequest(prompt, question, retrievalResult.chunks, retrievalResult.listing, retrievalResult.several, retrievalResult.itemNames, retrievalResult.datesChecked, retrievalResult.highlightWords, retrievalResult.evidence)).collect { token ->
                    _uiState.value = _uiState.value.copy(
                        quickAnswer = _uiState.value.quickAnswer + token,
                    )
                }
                // Two-pass lazy visual re-inspection: if text/caption RAG returned "not found"
                // and a top candidate is a photo, inspect its pixels directly with Gemma 4 vision.
                var finalAnswer = _uiState.value.quickAnswer
                var finalSources = retrievalResult.sources
                var notFound = finalAnswer == llmService.notFoundMessage
                var inspectedPhoto = false
                if (notFound && memoryRepository != null && fileStorageRepository != null && llmService.isAvailable()) {
                    val matchingSearchIds = if (resultsQuery.trim() == question) {
                        _uiState.value.results.asSequence().filter { it.score > 0f }.map { it.memoryItem.id }.toList()
                    } else {
                        emptyList()
                    }
                    val photoCandidate = findVisualFallbackCandidate(
                        retrievalResult.sources.map { it.fileId } + matchingSearchIds,
                    )
                    if (photoCandidate != null) {
                        _uiState.value = _uiState.value.copy(isInspectingPhoto = true)
                        val bytes = withContext(ioDispatcher) {
                            runCatching { fileStorageRepository.readFile(photoCandidate.localPath) }.getOrNull()
                        }
                        val visualAnswer = if (bytes != null && bytes.isNotEmpty()) {
                            llmService.answerImage(bytes, question)
                        } else {
                            null
                        }
                        if (!visualAnswer.isNullOrBlank()) {
                            finalAnswer = visualAnswer
                            finalSources = listOf(
                                Source(
                                    fileId = photoCandidate.id,
                                    filename = photoCandidate.filename,
                                    snippet = visualAnswer,
                                    mimeType = photoCandidate.mimeType,
                                    origin = photoCandidate.origin,
                                ),
                            )
                            notFound = false
                            inspectedPhoto = true
                        }
                    }
                }

                val rawLevel = when {
                    inspectedPhoto || retrievalResult.listing != null || retrievalResult.several || notFound -> null
                    llmService.answerLevels -> {
                        val slot = llmService.askedSlot(question)
                        retrievalPipeline.answerLevel(slot, finalAnswer, retrievalResult.evidence, refused = false)
                    }
                    retrievalResult.evidence.isNotBlank() -> {
                        val slot = SlotCheck.inferSlot(question)
                        retrievalPipeline.answerLevel(slot, finalAnswer, retrievalResult.evidence, refused = false)
                    }
                    else -> null
                }
                val level = if (rawLevel == AnswerLevel.FOUND &&
                    (SlotCheck.hasConflictingAcronym(question, finalAnswer, retrievalResult.evidence) || SlotCheck.hasConflictingDirection(question, finalAnswer))
                ) {
                    AnswerLevel.CHECK
                } else {
                    rawLevel
                }
                val visibleSources = if (notFound) emptyList() else finalSources
                val proofQuery = if (notFound) "" else {
                    ShareRedactor.termsFromAnswer(finalAnswer, retrievalResult.highlightWords).joinToString("|")
                }
                val actions = if (notFound || factDao == null) {
                    if (notFound) emptyList() else AnswerActions.fromAnswerAndFacts(finalAnswer, emptyList(), dateResolver, finalSources.firstOrNull()?.filename.orEmpty())
                } else {
                    val facts = withContext(ioDispatcher) {
                        visibleSources.take(2).flatMap { s -> runCatching { factDao.forMemory(s.fileId) }.getOrDefault(emptyList<FactEntity>()) }
                    }
                    AnswerActions.fromAnswerAndFacts(finalAnswer, facts, dateResolver, visibleSources.firstOrNull()?.filename.orEmpty())
                }
                _uiState.value = _uiState.value.copy(
                    isAnswering = false,
                    isRetrievingAnswer = false,
                    isInspectingPhoto = false,
                    inspectedPhotoDirectly = inspectedPhoto,
                    quickAnswer = finalAnswer,
                    answerWrittenByModel = inspectedPhoto || (!notFound && llmService.lastAnswerWrittenByModel),
                    answerSources = visibleSources,
                    proofQuery = proofQuery,
                    answerActions = actions,
                    answerLevel = level,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(
                    isAnswering = false,
                    isRetrievingAnswer = false,
                    isInspectingPhoto = false,
                    answerError = UserMessage.ANSWER_FAILED,
                )
            }
        }
    }

    fun clearAnswer() {
        answerJob?.cancel()
        _uiState.value = _uiState.value.copy(
            isAnswering = false,
            isRetrievingAnswer = false,
            isInspectingPhoto = false,
            inspectedPhotoDirectly = false,
            quickAnswer = "",
            answerWrittenByModel = false,
            answerSources = emptyList(),
            proofQuery = "",
            answerActions = emptyList(),
            answerError = null,
            answerLevel = null,
        )
    }

    private suspend fun findVisualFallbackCandidate(candidateIds: List<String>): com.memoryvault.app.core.domain.model.MemoryItem? {
        val repo = memoryRepository ?: return null
        val uniqueIds = candidateIds.distinct().take(4)
        val loaded = withContext(ioDispatcher) { uniqueIds.mapNotNull { repo.getMemoryById(it) } }
        return loaded.firstOrNull {
            it.type == MemoryType.IMAGE && it.localPath.isNotBlank() && OcrTiling.readableCharacters(it.ocrText) < 25
        }
    }

    private companion object {
        const val SEARCH_PAUSE_MS = 350L
    }
}
