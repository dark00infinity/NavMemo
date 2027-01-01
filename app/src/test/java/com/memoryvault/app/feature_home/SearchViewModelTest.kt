package com.memoryvault.app.feature_home

import com.memoryvault.app.core.common.error.UserMessage
import com.memoryvault.app.core.domain.model.MemoryItem
import com.memoryvault.app.core.domain.model.RetrievalResult
import com.memoryvault.app.core.domain.model.SearchResult
import com.memoryvault.app.core.domain.model.Source
import com.memoryvault.app.core.domain.usecase.SearchMemoriesUseCase
import com.memoryvault.app.ml.rag.LlmService
import com.memoryvault.app.ml.rag.RetrievalPipeline
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SearchViewModelTest {

    private val search = mockk<SearchMemoriesUseCase>()
    private val pipeline = mockk<RetrievalPipeline>()
    private val llm = mockk<LlmService>(relaxed = true)
    private lateinit var vm: SearchViewModel

    private companion object {
        const val NOT_FOUND = "nothing found message"
    }

    private val source = Source(fileId = "f1", filename = "bill.png", mimeType = "image/png")

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        coEvery { search.invoke(any()) } returns emptyList()
        coEvery { llm.ensureModelLoaded() } returns true
        every { llm.notFoundMessage } returns NOT_FOUND
        vm = SearchViewModel(search, pipeline, llm, io.mockk.mockk(relaxed = true)).also { it.searchDelayMs = 0 } // typing pauses are tested in SearchDebounceTest
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun retrieval(prompt: String = "PROMPT", sources: List<Source> = listOf(source)) =
        RetrievalResult(chunks = emptyList(), sources = sources, augmentedPrompt = prompt)

    private fun result(name: String) = SearchResult(
        MemoryItem(filename = name, title = name, mimeType = "text/plain", size = 1),
        score = 1f,
    )

    // ---- asking ----

    @Test
    fun `tokens are collected into the answer and sources are shown`() {
        coEvery { pipeline.retrieve("hello there") } returns retrieval()
        every { llm.generateStream(any()) } returns flowOf("Hel", "lo")
        vm.onQueryChange("hello there")
        vm.askCurrentQuestion()
        val state = vm.uiState.value
        assertEquals("Hello", state.quickAnswer)
        assertEquals(listOf(source), state.answerSources)
        assertFalse(state.isAnswering)
        assertFalse(state.isRetrievingAnswer)
        assertNull(state.answerError)
    }

    @Test
    fun `the answer is marked as written by the model only when the model wrote it`() {
        coEvery { pipeline.retrieve(any()) } returns retrieval()
        every { llm.generateStream(any()) } returns flowOf("Rs 842")
        every { llm.lastAnswerWrittenByModel } returns true
        vm.onQueryChange("electricity bill amount")
        vm.askCurrentQuestion()
        assertTrue(vm.uiState.value.answerWrittenByModel)

        every { llm.lastAnswerWrittenByModel } returns false
        vm.clearAnswer()
        vm.askCurrentQuestion()
        assertFalse("a passage copied from the saved text", vm.uiState.value.answerWrittenByModel)
    }

    @Test
    fun `a not found reply is never marked as written by the model`() {
        coEvery { pipeline.retrieve(any()) } returns retrieval()
        every { llm.generateStream(any()) } returns flowOf(NOT_FOUND)
        every { llm.lastAnswerWrittenByModel } returns true
        vm.onQueryChange("passport number")
        vm.askCurrentQuestion()
        assertFalse(vm.uiState.value.answerWrittenByModel)
    }

    @Test
    fun `a not found reply hides the sources`() {
        coEvery { pipeline.retrieve(any()) } returns retrieval()
        every { llm.generateStream(any()) } returns flowOf(NOT_FOUND)
        vm.onQueryChange("passport number")
        vm.askCurrentQuestion()
        assertTrue(vm.uiState.value.answerSources.isEmpty())
        assertEquals(NOT_FOUND, vm.uiState.value.quickAnswer)
    }

    @Test
    fun `sources are visible while the answer is still streaming`() {
        val gate = CompletableDeferred<Unit>()
        coEvery { pipeline.retrieve(any()) } returns retrieval()
        every { llm.generateStream(any()) } returns flow { emit("Part"); gate.await(); emit("ial") }
        vm.onQueryChange("question here")
        vm.askCurrentQuestion()
        assertEquals("Part", vm.uiState.value.quickAnswer)
        assertEquals(listOf(source), vm.uiState.value.answerSources)
        assertTrue(vm.uiState.value.isAnswering)
        assertFalse(vm.uiState.value.isRetrievingAnswer)
        gate.complete(Unit)
        assertEquals("Partial", vm.uiState.value.quickAnswer)
        assertFalse(vm.uiState.value.isAnswering)
    }

    @Test
    fun `a blank question is ignored`() {
        vm.onQueryChange("   ")
        vm.askCurrentQuestion()
        coVerify(exactly = 0) { pipeline.retrieve(any()) }
        assertFalse(vm.uiState.value.isAnswering)
    }

    @Test
    fun `the question is trimmed before retrieval`() {
        coEvery { pipeline.retrieve("padded question") } returns retrieval()
        every { llm.generateStream(any()) } returns flowOf("ok")
        vm.onQueryChange("  padded question  ")
        vm.askCurrentQuestion()
        coVerify { pipeline.retrieve("padded question") }
    }

    @Test
    fun `asking again while an answer is running is ignored`() {
        val gate = CompletableDeferred<Unit>()
        coEvery { pipeline.retrieve(any()) } returns retrieval()
        every { llm.generateStream(any()) } returns flow { emit("a"); gate.await() }
        vm.onQueryChange("first question")
        vm.askCurrentQuestion()
        vm.askCurrentQuestion()
        vm.askCurrentQuestion()
        coVerify(exactly = 1) { pipeline.retrieve(any()) }
        gate.complete(Unit)
    }

    @Test
    fun `a failure while retrieving shows an error and stops`() {
        coEvery { pipeline.retrieve(any()) } throws IllegalStateException("database is locked")
        vm.onQueryChange("question here")
        vm.askCurrentQuestion()
        val state = vm.uiState.value
        assertEquals(UserMessage.ANSWER_FAILED, state.answerError)
        assertFalse(state.isAnswering)
        assertFalse(state.isRetrievingAnswer)
    }

    @Test
    fun `a failure with no message still shows a message`() {
        coEvery { pipeline.retrieve(any()) } throws RuntimeException()
        vm.onQueryChange("question here")
        vm.askCurrentQuestion()
        assertNotNull(vm.uiState.value.answerError)
        assertEquals(UserMessage.ANSWER_FAILED, vm.uiState.value.answerError)
    }

    @Test
    fun `a failure in the middle of generation keeps the partial text and shows an error`() {
        coEvery { pipeline.retrieve(any()) } returns retrieval()
        every { llm.generateStream(any()) } returns flow { emit("Half an"); throw IllegalStateException("model crashed") }
        vm.onQueryChange("question here")
        vm.askCurrentQuestion()
        val state = vm.uiState.value
        assertEquals("Half an", state.quickAnswer)
        assertEquals(UserMessage.ANSWER_FAILED, state.answerError)
        assertFalse(state.isAnswering)
    }

    @Test
    fun `the user can ask again after a failure`() {
        coEvery { pipeline.retrieve("first try") } throws RuntimeException("boom")
        coEvery { pipeline.retrieve("second try") } returns retrieval()
        every { llm.generateStream(any()) } returns flowOf("Fine")
        vm.onQueryChange("first try")
        vm.askCurrentQuestion()
        assertNotNull(vm.uiState.value.answerError)
        vm.onQueryChange("second try")
        vm.askCurrentQuestion()
        assertEquals("Fine", vm.uiState.value.quickAnswer)
        assertNull(vm.uiState.value.answerError)
    }

    @Test
    fun `an empty prompt falls back to a prompt built without context`() {
        coEvery { pipeline.retrieve(any()) } returns retrieval(prompt = "")
        every { pipeline.buildPrompt("question here", emptyList(), emptyList()) } returns "FALLBACK"
        every { llm.generateStream(match { it.prompt == "FALLBACK" }) } returns flowOf("answer")
        vm.onQueryChange("question here")
        vm.askCurrentQuestion()
        assertEquals("answer", vm.uiState.value.quickAnswer)
    }

    @Test
    fun `clearing an answer in progress cancels it and later tokens never appear`() {
        val gate = CompletableDeferred<Unit>()
        coEvery { pipeline.retrieve(any()) } returns retrieval()
        every { llm.generateStream(any()) } returns flow { emit("early"); gate.await(); emit("late") }
        vm.onQueryChange("question here")
        vm.askCurrentQuestion()
        vm.clearAnswer()
        gate.complete(Unit)
        val state = vm.uiState.value
        assertEquals("", state.quickAnswer)
        assertTrue(state.answerSources.isEmpty())
        assertFalse(state.isAnswering)
    }

    @Test
    fun `typing a new query cancels the running answer and clears it`() {
        val gate = CompletableDeferred<Unit>()
        coEvery { pipeline.retrieve(any()) } returns retrieval()
        every { llm.generateStream(any()) } returns flow { emit("old"); gate.await(); emit(" tail") }
        vm.onQueryChange("question here")
        vm.askCurrentQuestion()
        vm.onQueryChange("something else")
        gate.complete(Unit)
        assertEquals("", vm.uiState.value.quickAnswer)
        assertFalse(vm.uiState.value.isAnswering)
    }

    // ---- searching ----

    @Test
    fun `a single character does not search and clears results`() {
        vm.onQueryChange("a")
        coVerify(exactly = 0) { search.invoke(any()) }
        assertTrue(vm.uiState.value.results.isEmpty())
        assertFalse(vm.uiState.value.isSearching)
    }

    @Test
    fun `results appear for a normal query`() {
        coEvery { search.invoke("hotel") } returns listOf(result("hotel.txt"))
        vm.onQueryChange("hotel")
        assertEquals(listOf("hotel.txt"), vm.uiState.value.results.map { it.memoryItem.filename })
        assertFalse(vm.uiState.value.isSearching)
    }

    @Test
    fun `a failing search reports an error and a retry clears it`() {
        coEvery { search.invoke(any()) } throws RuntimeException("db error")
        vm.onQueryChange("hotel")
        assertTrue(vm.uiState.value.results.isEmpty())
        assertFalse(vm.uiState.value.isSearching)
        assertTrue(vm.uiState.value.searchFailed)
        coEvery { search.invoke("hotel") } returns listOf(result("hotel.txt"))
        vm.search("hotel")
        assertFalse(vm.uiState.value.searchFailed)
        assertEquals(1, vm.uiState.value.results.size)
    }

    @Test
    fun `an older slow search never overwrites a newer one`() {
        val slow = CompletableDeferred<List<SearchResult>>()
        coEvery { search.invoke("ho") } coAnswers { slow.await() }
        coEvery { search.invoke("hotel") } returns listOf(result("hotel.txt"))
        vm.onQueryChange("ho")
        vm.onQueryChange("hotel")
        slow.complete(listOf(result("stale.txt")))
        assertEquals(listOf("hotel.txt"), vm.uiState.value.results.map { it.memoryItem.filename })
    }

    @Test
    fun `shortening the query to one character cancels the pending search`() {
        val slow = CompletableDeferred<List<SearchResult>>()
        coEvery { search.invoke("ho") } coAnswers { slow.await() }
        vm.onQueryChange("ho")
        vm.onQueryChange("h")
        slow.complete(listOf(result("late.txt")))
        assertTrue(vm.uiState.value.results.isEmpty())
    }

    @Test
    fun `the model is warmed up once however many queries are typed`() {
        every { llm.keepsModelWarm() } returns true
        vm.onQueryChange("ho")
        vm.onQueryChange("hot")
        vm.onQueryChange("hote")
        vm.onQueryChange("hotel")
        coVerify(exactly = 1) { llm.ensureModelLoaded() }
    }

    @Test
    fun `a phone that does not keep the model warm does not load it while typing`() {
        every { llm.keepsModelWarm() } returns false
        vm.onQueryChange("hotel")
        coVerify(exactly = 0) { llm.ensureModelLoaded() }
    }

    @Test
    fun `typing one character does not warm the model up`() {
        vm.onQueryChange("h")
        coVerify(exactly = 0) { llm.ensureModelLoaded() }
    }

    @Test
    fun `special characters in a query are passed through unharmed`() {
        val nasty = "'; DROP TABLE memories;-- 100% _ \\ \"quoted\""
        coEvery { search.invoke(nasty) } returns emptyList()
        vm.onQueryChange(nasty)
        coVerify { search.invoke(nasty) }
    }

    @Test
    fun `a very long query does not break the state`() {
        val long = "word ".repeat(10_000)
        vm.onQueryChange(long)
        assertEquals(long, vm.uiState.value.query)
    }

    @Test
    fun `two-pass visual re-inspection answers from top photo when text RAG finds nothing`() {
        val photo = com.memoryvault.app.core.domain.model.MemoryItem(
            id = "img1",
            filename = "Screenshot_20261206_130412_Gallery.jpg",
            title = "Gallery photo",
            mimeType = "image/jpeg",
            size = 1024L,
            localPath = "/vault/img1",
            type = com.memoryvault.app.core.domain.model.MemoryType.IMAGE,
            ocrText = "",
        )
        val repo = mockk<com.memoryvault.app.core.domain.repository.MemoryRepository>(relaxed = true)
        val storage = mockk<com.memoryvault.app.core.domain.repository.FileStorageRepository>(relaxed = true)
        coEvery { repo.getMemoryById("img1") } returns photo
        coEvery { storage.readFile("/vault/img1") } returns byteArrayOf(1, 2, 3, 4)
        coEvery { llm.isAvailable() } returns true
        coEvery { llm.answerImage(any(), "what color is my shirt") } returns "You are wearing a white t-shirt with a red spider graphic."
        coEvery { pipeline.retrieve("what color is my shirt") } returns retrieval(
            sources = listOf(com.memoryvault.app.core.domain.model.Source(fileId = "img1", filename = photo.filename, mimeType = "image/jpeg")),
        )
        every { llm.generateStream(any()) } returns flowOf(llm.notFoundMessage)

        val twoPassVm = SearchViewModel(search, pipeline, llm, mockk(relaxed = true), null, repo, storage, null).apply {
            searchDelayMs = 0
            ioDispatcher = UnconfinedTestDispatcher()
        }
        twoPassVm.onQueryChange("what color is my shirt")
        twoPassVm.askCurrentQuestion()

        val state = twoPassVm.uiState.value
        assertTrue(state.inspectedPhotoDirectly)
        assertEquals("You are wearing a white t-shirt with a red spider graphic.", state.quickAnswer)
        assertEquals(listOf("img1"), state.answerSources.map { it.fileId })
    }

    @Test
    fun `two-pass visual re-inspection skips text-rich screenshots and stale search results`() {
        val textRichScreenshot = com.memoryvault.app.core.domain.model.MemoryItem(
            id = "screen1",
            filename = "Screenshot_bill.jpg",
            title = "Electricity bill",
            mimeType = "image/jpeg",
            size = 2048L,
            localPath = "/vault/screen1",
            type = com.memoryvault.app.core.domain.model.MemoryType.IMAGE,
            ocrText = "Electricity bill for consumer 5000100001 payable Rs 842.15 due May 20, 2026",
        )
        val unrelatedSparsePhoto = com.memoryvault.app.core.domain.model.MemoryItem(
            id = "photo_old",
            filename = "Gallery_old.jpg",
            title = "Old photo",
            mimeType = "image/jpeg",
            size = 1024L,
            localPath = "/vault/photo_old",
            type = com.memoryvault.app.core.domain.model.MemoryType.IMAGE,
            ocrText = "",
        )
        val repo = mockk<com.memoryvault.app.core.domain.repository.MemoryRepository>(relaxed = true)
        val storage = mockk<com.memoryvault.app.core.domain.repository.FileStorageRepository>(relaxed = true)
        coEvery { repo.getMemoryById("screen1") } returns textRichScreenshot
        coEvery { repo.getMemoryById("photo_old") } returns unrelatedSparsePhoto
        coEvery { search.invoke("old query") } returns listOf(SearchResult(unrelatedSparsePhoto, score = 0.9f))
        coEvery { llm.isAvailable() } returns true
        coEvery { pipeline.retrieve("what is the meter serial number") } returns retrieval(
            sources = listOf(com.memoryvault.app.core.domain.model.Source(fileId = "screen1", filename = textRichScreenshot.filename, mimeType = "image/jpeg")),
        )
        every { llm.generateStream(any()) } returns flowOf(NOT_FOUND)

        val testVm = SearchViewModel(search, pipeline, llm, mockk(relaxed = true), null, repo, storage, null).apply {
            searchDelayMs = 0
            ioDispatcher = UnconfinedTestDispatcher()
        }
        testVm.onQueryChange("old query")
        // User immediately changes query and asks before live search runs for the new query
        testVm.onQueryChange("what is the meter serial number")
        testVm.askCurrentQuestion()

        val state = testVm.uiState.value
        assertFalse(state.inspectedPhotoDirectly)
        assertEquals(NOT_FOUND, state.quickAnswer)
        coVerify(exactly = 0) { llm.answerImage(any(), any()) }
    }

    @Test
    fun `deterministic ledger engine answers totals without loading the LLM`() {
        val engine = mockk<com.memoryvault.app.ml.facts.FactQueryEngine>()
        val ledgerReply = com.memoryvault.app.ml.facts.FactQueryEngine.LedgerAnswer(
            text = "Across 2 gas bills, the total is ₹1,996.18 (latest: ₹842.15, earliest: ₹1,154.03).",
            sources = listOf(source),
            highlightWords = listOf("gas"),
            proofQuery = "842.15",
        )
        coEvery { engine.answer("how much total did I pay on gas bills?") } returns ledgerReply

        val ledgerVm = SearchViewModel(search, pipeline, llm, mockk(relaxed = true), null, null, null, null, engine).apply {
            searchDelayMs = 0
            ioDispatcher = UnconfinedTestDispatcher()
        }
        ledgerVm.askQuestion("how much total did I pay on gas bills?")

        val state = ledgerVm.uiState.value
        assertEquals(ledgerReply.text, state.quickAnswer)
        assertEquals(com.memoryvault.app.ml.rag.AnswerLevel.FOUND, state.answerLevel)
        assertEquals(listOf(source), state.answerSources)
        coVerify(exactly = 0) { llm.ensureModelLoaded() }
    }

    @Test
    fun `slot inference flags mismatched date answer as CHECK without extra LLM call`() {
        val evidenceText = "Gas bill amount Rs 842.15 due date 20 May 2026"
        coEvery { pipeline.retrieve("when is the gas bill due?") } returns RetrievalResult(
            chunks = emptyList(),
            sources = listOf(source),
            augmentedPrompt = "PROMPT",
            evidence = evidenceText,
        )
        every { llm.answerLevels } returns false
        every { pipeline.answerLevel(com.memoryvault.app.ml.rag.Slot.DATE, any(), evidenceText, false) } returns com.memoryvault.app.ml.rag.AnswerLevel.CHECK
        every { llm.generateStream(any()) } returns flowOf("Your gas bill is Rs 842.15.")

        vm.askQuestion("when is the gas bill due?")
        assertEquals(com.memoryvault.app.ml.rag.AnswerLevel.CHECK, vm.uiState.value.answerLevel)
    }
}
