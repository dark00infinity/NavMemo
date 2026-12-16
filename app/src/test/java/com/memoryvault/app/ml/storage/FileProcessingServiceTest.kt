package com.memoryvault.app.ml.storage

import android.content.Context
import androidx.room.Room
import com.memoryvault.app.core.common.error.UserFacingException
import com.memoryvault.app.core.common.error.UserMessage
import com.memoryvault.app.core.data.repository.MemoryRepositoryImpl
import com.memoryvault.app.core.data.room.MemoryVaultDatabase
import com.memoryvault.app.core.domain.model.MemoryItem
import com.memoryvault.app.core.domain.model.MemoryStatus
import com.memoryvault.app.core.domain.model.MemoryType
import com.memoryvault.app.core.domain.repository.FileStorageRepository
import com.memoryvault.app.ml.ocr.OcrService
import com.memoryvault.app.ml.ocr.PdfTextExtractor
import com.memoryvault.app.ml.rag.Chunker
import com.memoryvault.app.ml.rag.Embedded
import com.memoryvault.app.ml.rag.EmbeddingService
import com.memoryvault.app.ml.vector.VectorStore
import io.mockk.coEvery
import io.mockk.every
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/** The real processing pipeline on a real database; OCR, embeddings and file decryption are faked. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FileProcessingServiceTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var db: MemoryVaultDatabase
    private lateinit var repo: MemoryRepositoryImpl
    private lateinit var service: FileProcessingService
    private val storage = mockk<FileStorageRepository>(relaxed = true)
    private val ocr = mockk<OcrService>()
    private val pdf = mockk<PdfTextExtractor>()
    private val embeddings = mockk<EmbeddingService>()
    private val vectors = mockk<VectorStore>(relaxed = true)

    @Before
    fun setUp() {
        val context: Context = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(context, MemoryVaultDatabase::class.java).allowMainThreadQueries().build()
        repo = MemoryRepositoryImpl(db, db.memoryDao(), db.chunkDao(), vectors, storage)
        service = FileProcessingService(context, db, repo, storage, db.chunkDao(), ocr, pdf, Chunker(), embeddings, vectors, ChunkDateIndexer(com.memoryvault.app.core.common.date.DateResolver(com.memoryvault.app.core.common.date.IcuRelativeDates(listOf(java.util.Locale.ENGLISH)), listOf(java.util.Locale.ENGLISH)), db.chunkDao()), IndexingPacer(pauseMillis = 0))
        every { embeddings.modelId } returns "test-model"
        coEvery { embeddings.embedLabelled(any()) } coAnswers { firstArg<List<String>>().map { Embedded(FloatArray(100) { 0.1f }, "test-model") } }
        coEvery { ocr.recognizeText(any<ByteArray>()) } returns ""
        coEvery { pdf.extract(any()) } returns ""
    }

    @After
    fun tearDown() {
        db.close()
    }

    private suspend fun add(
        type: MemoryType,
        bytes: ByteArray?,
        note: String = "",
        id: String = "m-${System.nanoTime()}",
        fileExists: Boolean = true,
    ): String {
        val file = File(tmp.root, id).also { if (fileExists) it.writeBytes(bytes ?: ByteArray(0)) }
        coEvery { storage.readFile(file.absolutePath) } returns (bytes ?: ByteArray(0))
        repo.insertMemory(
            MemoryItem(
                id = id, filename = "$id.dat", title = id, mimeType = "x/y", size = 1,
                localPath = file.absolutePath, status = MemoryStatus.PROCESSING, type = type, userNote = note,
            ),
        )
        return id
    }

    private suspend fun status(id: String) = repo.getMemoryById(id)!!

    // ---- success paths ----

    @Test
    fun `a text file becomes searchable and ready`() = runTest {
        val id = add(MemoryType.TEXT, "Aman is my friend from college.".toByteArray())
        service.processFile(id)
        val m = status(id)
        assertEquals(MemoryStatus.READY, m.status)
        assertEquals("Aman is my friend from college.", m.extractedText)
        assertEquals(1, db.chunkDao().getChunksForFile(id).size)
        assertEquals(1, m.chunkIds.size)
        coVerify(exactly = 1) { vectors.insert(any(), id, any(), any(), any(), any()) }
    }

    @Test
    fun `vectors join the index only after the transaction has committed`() = runTest {
        val openAtCall = ArrayList<Boolean>()
        coEvery { vectors.addToIndex(any(), any(), any(), any()) } coAnswers { openAtCall.add(db.inTransaction()) }
        val id = add(MemoryType.TEXT, "Aman is my friend from college.".toByteArray())
        service.processFile(id)
        assertEquals(listOf(false), openAtCall)
        // The write inside the transaction does not touch the index.
        coVerify(exactly = 1) { vectors.insert(any(), id, any(), any(), any(), false) }
    }

    @Test
    fun `the old text stays searchable while a re-process is still embedding`() = runTest {
        val id = add(MemoryType.TEXT, "The insurance policy number is HDFC-7788.".toByteArray())
        service.processFile(id)
        val before = db.chunkDao().getChunksForFile(id).map { it.id }
        assertEquals(1, before.size)

        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        coEvery { embeddings.embedLabelled(any()) } coAnswers {
            started.complete(Unit)
            release.await()
            firstArg<List<String>>().map { Embedded(FloatArray(100) { 0.1f }, "test-model") }
        }
        val job = launch(Dispatchers.Default) { service.processFile(id) }
        started.await()
        // Reading and embedding take the longest; during that time the item still has its old chunk.
        assertEquals(before, db.chunkDao().getChunksForFile(id).map { it.id })

        release.complete(Unit)
        job.join()
        val after = db.chunkDao().getChunksForFile(id).map { it.id }
        assertEquals(1, after.size)
        assertTrue(after.single() !in before)
    }

    @Test
    fun `an image uses the recognised text and stores it as ocr text`() = runTest {
        coEvery { ocr.recognizeText(any<ByteArray>()) } returns "ELECTRICITY BILL Amount due Rs 1,284.50"
        val id = add(MemoryType.IMAGE, ByteArray(100) { 1 })
        service.processFile(id)
        val m = status(id)
        assertEquals(MemoryStatus.READY, m.status)
        assertEquals("ELECTRICITY BILL Amount due Rs 1,284.50", m.ocrText)
        assertEquals("", m.extractedText)
        assertTrue(db.chunkDao().getChunksForFile(id).single().text.contains("Rs 1,284.50"))
    }

    @Test
    fun `a pdf is indexed from the text read out of its pages`() = runTest {
        coEvery { pdf.extract(any()) } returns "Health insurance policy HDFC-7788\n\nPremium due 30 November"
        val id = add(MemoryType.PDF, ByteArray(500) { 1 })
        service.processFile(id)
        val m = status(id)
        assertEquals(MemoryStatus.READY, m.status)
        assertTrue(m.extractedText.contains("HDFC-7788"))
        assertTrue(db.chunkDao().getChunksForFile(id).joinToString(" ") { it.text }.contains("Premium due"))
    }

    @Test
    fun `a pdf with no readable text is still ready and keeps its note searchable`() = runTest {
        val id = add(MemoryType.PDF, ByteArray(500), note = "scanned tax form")
        service.processFile(id)
        assertEquals(MemoryStatus.READY, status(id).status)
        assertTrue(db.chunkDao().getChunksForFile(id).single().text.contains("scanned tax form"))
    }

    @Test
    fun `a pdf that cannot be opened is an error with a readable message`() = runTest {
        coEvery { pdf.extract(any()) } throws UserFacingException(UserMessage.PDF_PASSWORD_PROTECTED)
        val id = add(MemoryType.PDF, ByteArray(500))
        service.processFile(id)
        val m = status(id)
        assertEquals(MemoryStatus.ERROR, m.status)
        assertEquals(UserMessage.PDF_PASSWORD_PROTECTED.name, m.errorMessage)
    }

    @Test
    fun `the user note is indexed together with the text`() = runTest {
        val id = add(MemoryType.TEXT, "Hotel Lakeview booking".toByteArray(), note = "for the wedding trip")
        service.processFile(id)
        val text = db.chunkDao().getChunksForFile(id).joinToString(" ") { it.text }
        assertTrue(text.contains("Hotel Lakeview booking"))
        assertTrue(text.contains("User Note: for the wedding trip"))
    }

    @Test
    fun `an image with no readable text but a note is still searchable by its note`() = runTest {
        val id = add(MemoryType.IMAGE, ByteArray(10), note = "this is Aman, my friend")
        service.processFile(id)
        assertEquals(MemoryStatus.READY, status(id).status)
        assertTrue(db.chunkDao().getChunksForFile(id).single().text.contains("my friend"))
    }

    @Test
    fun `a file with no text and no note is ready with no chunks`() = runTest {
        val id = add(MemoryType.IMAGE, ByteArray(10))
        service.processFile(id)
        assertEquals(MemoryStatus.READY, status(id).status)
        assertEquals(0, db.chunkDao().getChunksForFile(id).size)
    }

    @Test
    fun `an unsupported file type is ready with nothing indexed`() = runTest {
        val id = add(MemoryType.OTHER, ByteArray(10) { 5 })
        service.processFile(id)
        assertEquals(MemoryStatus.READY, status(id).status)
        assertEquals(0, db.chunkDao().getChunkCount())
    }

    @Test
    fun `processing twice replaces the chunks instead of duplicating them`() = runTest {
        val id = add(MemoryType.TEXT, "Short fact.".toByteArray())
        service.processFile(id)
        service.processFile(id)
        assertEquals(1, db.chunkDao().getChunksForFile(id).size)
    }

    @Test
    fun `a long text file produces several chunks each embedded`() = runTest {
        val id = add(MemoryType.TEXT, ("A sentence about nothing in particular. ".repeat(400)).toByteArray())
        service.processFile(id)
        val chunks = db.chunkDao().getChunksForFile(id)
        assertTrue(chunks.size > 1)
        coVerify(exactly = chunks.size) { vectors.insert(any(), id, any(), any(), any(), any()) }
    }

    @Test
    fun `a huge text file is cut off instead of exhausting memory`() = runTest {
        val big = ByteArray(5 * 1024 * 1024) { 'a'.code.toByte() }
        val id = add(MemoryType.TEXT, big)
        service.processFile(id)
        val m = status(id)
        assertEquals(MemoryStatus.READY, m.status)
        assertEquals(TextDecoding.MAX_TEXT_BYTES, m.extractedText.length)
    }

    @Test
    fun `unicode text is kept`() = runTest {
        val id = add(MemoryType.TEXT, "बिजली का बिल जमा करना है".toByteArray())
        service.processFile(id)
        assertEquals("बिजली का बिल जमा करना है", status(id).extractedText)
    }

    // ---- failures ----

    @Test
    fun `a missing file is marked as an error`() = runTest {
        val id = add(MemoryType.TEXT, null, fileExists = false)
        service.processFile(id)
        val m = status(id)
        assertEquals(MemoryStatus.ERROR, m.status)
        assertEquals(UserMessage.FILE_NOT_FOUND.name, m.errorMessage)
    }

    @Test
    fun `a file that cannot be read is an error not an empty success`() = runTest {
        val id = add(MemoryType.TEXT, "content".toByteArray())
        val path = status(id).localPath
        coEvery { storage.readFile(path) } throws java.io.IOException("decryption failed")
        service.processFile(id)
        val m = status(id)
        assertEquals(MemoryStatus.ERROR, m.status)
        assertEquals(UserMessage.FILE_UNREADABLE.name, m.errorMessage)
        assertEquals(0, db.chunkDao().getChunksForFile(id).size)
    }

    @Test
    fun `an embedding failure leaves no half indexed chunks behind`() = runTest {
        coEvery { embeddings.embedLabelled(any()) } throws IllegalStateException("embedder crashed")
        val id = add(MemoryType.TEXT, "Some content to index.".toByteArray())
        service.processFile(id)
        assertEquals(MemoryStatus.ERROR, status(id).status)
        assertEquals(0, db.chunkDao().getChunksForFile(id).size)
        coVerify { vectors.deleteByFileId(id) }
    }

    @Test
    fun `a failure while writing rolls the whole transaction back`() = runTest {
        coEvery { vectors.insert(any(), any(), any(), any(), any(), any()) } throws IllegalStateException("disk full")
        val id = add(MemoryType.TEXT, "Some content to index.".toByteArray())
        service.processFile(id)
        assertEquals(MemoryStatus.ERROR, status(id).status)
        assertEquals(0, db.chunkDao().getChunksForFile(id).size)
    }

    @Test
    fun `ocr failure is reported as an error and does not crash`() = runTest {
        coEvery { ocr.recognizeText(any<ByteArray>()) } throws IllegalStateException("ml kit unavailable")
        val id = add(MemoryType.IMAGE, ByteArray(10))
        service.processFile(id)
        assertEquals(MemoryStatus.ERROR, status(id).status)
        assertEquals(UserMessage.PROCESSING_FAILED.name, status(id).errorMessage)
    }

    @Test
    fun `an item too big for memory ends as an error instead of staying in processing`() = runTest {
        coEvery { ocr.recognizeText(any<ByteArray>()) } throws OutOfMemoryError("too big")
        val id = add(MemoryType.IMAGE, ByteArray(10))
        service.processFile(id)
        assertEquals(MemoryStatus.ERROR, status(id).status)
    }

    @Test
    fun `an item that never let a run finish is given up on without being read again`() = runTest {
        val id = add(MemoryType.TEXT, "content".toByteArray())
        // As left behind by runs that took the process down: begun, never ended.
        repeat(ProcessingAttempts.MAX_UNFINISHED) { ProcessingAttempts(RuntimeEnvironment.getApplication()).begin(id) }
        service.processFile(id)
        assertEquals(MemoryStatus.ERROR, status(id).status)
        coVerify(exactly = 0) { storage.readFile(status(id).localPath) }
    }

    @Test
    fun `asked again after giving up, the item is read`() = runTest {
        val id = add(MemoryType.TEXT, "content".toByteArray())
        repeat(ProcessingAttempts.MAX_UNFINISHED) { ProcessingAttempts(RuntimeEnvironment.getApplication()).begin(id) }
        service.processFile(id)
        service.processFile(id)
        assertEquals(MemoryStatus.READY, status(id).status)
    }

    @Test
    fun `runs that end leave no count behind`() = runTest {
        val id = add(MemoryType.TEXT, "content".toByteArray())
        repeat(ProcessingAttempts.MAX_UNFINISHED + 2) { service.processFile(id) }
        assertEquals(MemoryStatus.READY, status(id).status)
    }

    @Test
    fun `an unknown memory id is ignored`() = runTest {
        service.processFile("does-not-exist")
        assertEquals(0, db.chunkDao().getChunkCount())
    }

    @Test
    fun `cancellation is passed on instead of being turned into an error`() = runTest {
        val id = add(MemoryType.TEXT, "content".toByteArray())
        val path = status(id).localPath
        coEvery { storage.readFile(path) } throws CancellationException("replaced by a newer run")
        val outcome = runCatching { service.processFile(id) }
        assertTrue(outcome.exceptionOrNull() is CancellationException)
    }

    @Test
    fun `a cancelled run leaves the status for the newer run to set`() = runTest {
        val id = add(MemoryType.TEXT, "content".toByteArray())
        val path = status(id).localPath
        coEvery { storage.readFile(path) } throws CancellationException("replaced")
        runCatching { service.processFile(id) }
        assertEquals(MemoryStatus.PROCESSING, status(id).status)
    }

    // ---- re-indexing ----

    @Test
    fun `reindexing rebuilds every ready memory`() = runTest {
        val a = add(MemoryType.TEXT, "First document.".toByteArray())
        val b = add(MemoryType.TEXT, "Second document.".toByteArray())
        service.processFile(a)
        service.processFile(b)
        service.reindexAll()
        assertEquals(1, db.chunkDao().getChunksForFile(a).size)
        assertEquals(1, db.chunkDao().getChunksForFile(b).size)
    }

    @Test
    fun `reindexing does not wipe chunks of memories it has not reached yet`() = runTest {
        val a = add(MemoryType.TEXT, "First document.".toByteArray(), id = "a")
        val b = add(MemoryType.TEXT, "Second document.".toByteArray(), id = "b")
        service.processFile(a)
        service.processFile(b)
        var calls = 0
        coEvery { embeddings.embedLabelled(any()) } coAnswers {
            if (++calls == 2) throw CancellationException("app killed")
            firstArg<List<String>>().map { Embedded(FloatArray(100) { 0.1f }, "test-model") }
        }
        runCatching { service.reindexAll() }
        // Whatever happened to the memory being processed, the one never reached is untouched.
        val untouched = listOf(a, b).count { db.chunkDao().getChunksForFile(it).isNotEmpty() }
        assertTrue("at least one memory must keep its chunks", untouched >= 1)
    }

    @Test
    fun `reindex if needed does nothing when every chunk has an embedding`() = runTest {
        val id = add(MemoryType.TEXT, "Document.".toByteArray())
        service.processFile(id)
        // The vector store is faked, so write a real blob the way VectorStore.insert would.
        db.chunkDao().getChunksForFile(id).forEach { db.chunkDao().updateEmbedding(it.id, ByteArray(400), "test-model") }
        val before = db.chunkDao().getChunksForFile(id).map { it.id }
        service.reindexIfNeeded()
        assertEquals(before, db.chunkDao().getChunksForFile(id).map { it.id })
    }

    @Test
    fun `reindex if needed re-embeds chunks that lost their embeddings from the stored text`() = runTest {
        val id = add(MemoryType.TEXT, "Document.".toByteArray())
        service.processFile(id)
        // The vector store is faked, so chunks have no embedding blob, as after a model change.
        assertTrue(db.chunkDao().countNeedingEmbedding("test-model") > 0)
        val before = db.chunkDao().getChunksForFile(id)
        service.reindexIfNeeded()
        // The text is not read or recognised again: the same chunks get new vectors.
        assertEquals(before.map { it.id }, db.chunkDao().getChunksForFile(id).map { it.id })
        before.forEach { chunk -> coVerify(atLeast = 1) { vectors.insert(chunk.id, id, chunk.text, any(), any()) } }
    }

    @Test
    fun `reindex if needed does nothing when every chunk has a vector`() = runTest {
        val id = add(MemoryType.TEXT, "Document.".toByteArray())
        service.processFile(id)
        db.chunkDao().getChunksForFile(id).forEach { db.chunkDao().updateEmbedding(it.id, ByteArray(4), "test-model") }
        io.mockk.clearMocks(vectors, answers = false)
        service.reindexIfNeeded()
        coVerify(exactly = 0) { vectors.insert(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `reindex if needed stops even when vectors cannot be saved`() = runTest {
        val id = add(MemoryType.TEXT, "Document.".toByteArray())
        service.processFile(id)
        service.reindexIfNeeded() // the fake store never saves a vector; this must still end
        assertTrue(db.chunkDao().countNeedingEmbedding("test-model") > 0)
    }

    @Test
    fun `an item deleted while it is being processed leaves nothing behind`() = runTest {
        val id = add(MemoryType.TEXT, "Content that is still being embedded.".toByteArray())
        // The person deletes the item during the slow embedding step.
        coEvery { embeddings.embedLabelled(any()) } coAnswers {
            repo.deleteMemory(id)
            firstArg<List<String>>().map { Embedded(FloatArray(100) { 0.1f }, "test-model") }
        }
        service.processFile(id)
        assertEquals("no chunk for an item that no longer exists", 0, db.chunkDao().getChunkCount())
        assertEquals(null, repo.getMemoryById(id))
        coVerify(exactly = 0) { vectors.insert(any(), id, any(), any(), any(), any()) }
    }

    @Test
    fun `chunks whose item is gone are swept before re-embedding`() = runTest {
        val kept = add(MemoryType.TEXT, "Kept document.".toByteArray())
        service.processFile(kept)
        db.chunkDao().insertChunks(listOf(com.memoryvault.app.core.data.room.ChunkEntity("orphan", "left behind", "deleted-item", 0)))
        service.reindexIfNeeded()
        assertTrue(db.chunkDao().getChunksForFile("deleted-item").isEmpty())
        assertTrue(db.chunkDao().getChunksForFile(kept).isNotEmpty())
        coVerify { vectors.invalidate() }
    }

    @Test
    fun `a file of an unsearchable kind is not read into memory`() = runTest {
        val id = add(MemoryType.OTHER, ByteArray(10) { 1 })
        service.processFile(id)
        coVerify(exactly = 0) { storage.readFile(any()) }
        assertEquals(MemoryStatus.READY, status(id).status)
    }

    @Test
    fun `a text-poor photo gets an image caption stored for search`() = runTest {
        var captionCalls = 0
        val captioner = object : com.memoryvault.app.ml.rag.ImageCaptioner {
            override suspend fun isAvailable(): Boolean = true
            override suspend fun describe(imageBytes: ByteArray): String? {
                captionCalls++
                return "Man wearing a blue t-shirt standing outside an airport terminal."
            }
        }
        val context: Context = RuntimeEnvironment.getApplication()
        val withVision = FileProcessingService(
            context, db, repo, storage, db.chunkDao(), ocr, pdf, Chunker(), embeddings, vectors,
            ChunkDateIndexer(
                com.memoryvault.app.core.common.date.DateResolver(
                    com.memoryvault.app.core.common.date.IcuRelativeDates(listOf(java.util.Locale.ENGLISH)),
                    listOf(java.util.Locale.ENGLISH),
                ),
                db.chunkDao(),
            ),
            IndexingPacer(pauseMillis = 0),
            captioner,
        )
        coEvery { ocr.recognizeText(any<ByteArray>()) } returns "EXIT"
        val id = add(MemoryType.IMAGE, ByteArray(16) { 2 })
        withVision.processFile(id)

        assertEquals(1, captionCalls)
        val saved = status(id)
        assertEquals(MemoryStatus.READY, saved.status)
        assertTrue(saved.extractedText.contains("blue t-shirt"))
        val chunks = db.chunkDao().getChunksForFile(id)
        assertTrue("photo caption must be searchable in chunks: ${chunks.map { it.text }}", chunks.any { it.text.contains("Photo: Man wearing a blue t-shirt") })
    }

    @Test
    fun `a screenshot with plenty of OCR text skips image captioning`() = runTest {
        var captionCalls = 0
        val captioner = object : com.memoryvault.app.ml.rag.ImageCaptioner {
            override suspend fun isAvailable(): Boolean = true
            override suspend fun describe(imageBytes: ByteArray): String? {
                captionCalls++
                return "Should not be called"
            }
        }
        val context: Context = RuntimeEnvironment.getApplication()
        val withVision = FileProcessingService(
            context, db, repo, storage, db.chunkDao(), ocr, pdf, Chunker(), embeddings, vectors,
            ChunkDateIndexer(
                com.memoryvault.app.core.common.date.DateResolver(
                    com.memoryvault.app.core.common.date.IcuRelativeDates(listOf(java.util.Locale.ENGLISH)),
                    listOf(java.util.Locale.ENGLISH),
                ),
                db.chunkDao(),
            ),
            IndexingPacer(pauseMillis = 0),
            captioner,
        )
        coEvery { ocr.recognizeText(any<ByteArray>()) } returns "IRCTC e-Ticket PNR 2746273926 Train 12006 Kalka Shatabdi Express"
        val id = add(MemoryType.IMAGE, ByteArray(16) { 3 })
        withVision.processFile(id)

        assertEquals(0, captionCalls)
        assertEquals(MemoryStatus.READY, status(id).status)
    }

    @Test
    fun `caption backfill marks tried images so empty captions do not loop on later runs`() = runTest {
        var captionCalls = 0
        val emptyCaptioner = object : com.memoryvault.app.ml.rag.ImageCaptioner {
            override suspend fun isAvailable(): Boolean = true
            override suspend fun describe(imageBytes: ByteArray): String? {
                captionCalls++
                return null
            }
        }
        val context: Context = RuntimeEnvironment.getApplication()
        val withVision = FileProcessingService(
            context, db, repo, storage, db.chunkDao(), ocr, pdf, Chunker(), embeddings, vectors,
            ChunkDateIndexer(
                com.memoryvault.app.core.common.date.DateResolver(
                    com.memoryvault.app.core.common.date.IcuRelativeDates(listOf(java.util.Locale.ENGLISH)),
                    listOf(java.util.Locale.ENGLISH),
                ),
                db.chunkDao(),
            ),
            IndexingPacer(pauseMillis = 0),
            emptyCaptioner,
        )
        coEvery { ocr.recognizeText(any<ByteArray>()) } returns ""
        val id = add(MemoryType.IMAGE, ByteArray(16) { 4 })
        withVision.processFile(id)
        assertEquals(1, captionCalls)

        // Subsequent backfill runs must skip this image instead of looping on an empty caption.
        withVision.captionUncaptionedImages()
        withVision.captionUncaptionedImages()
        assertEquals(1, captionCalls)
    }

    // ---- reading old photos again ----

    private fun withBoxes(): Pair<FileProcessingService, com.memoryvault.app.core.data.repository.OcrBoxStore> {
        val context: Context = RuntimeEnvironment.getApplication()
        val boxes = mockk<com.memoryvault.app.core.data.repository.OcrBoxStore>(relaxed = true)
        // Opening an old photo in the viewer saves its boxes while the item keeps its old text.
        coEvery { boxes.get(any()) } returns com.memoryvault.app.ml.ocr.OcrLayoutResult("read by the viewer")
        val dates = com.memoryvault.app.core.common.date.DateResolver(
            com.memoryvault.app.core.common.date.IcuRelativeDates(listOf(java.util.Locale.ENGLISH)), listOf(java.util.Locale.ENGLISH),
        )
        return FileProcessingService(
            context, db, repo, storage, db.chunkDao(), ocr, pdf, Chunker(), embeddings, vectors,
            ChunkDateIndexer(dates, db.chunkDao()), IndexingPacer(pauseMillis = 0), ocrBoxStore = boxes,
        ) to boxes
    }

    private suspend fun oldPhoto(text: String): String {
        val id = add(MemoryType.IMAGE, ByteArray(16) { 4 })
        coEvery { ocr.recognizeText(any<ByteArray>()) } returns text
        service.processFile(id)
        return id
    }

    @Test
    fun `an old photo is read again once and its text is replaced by the rows`() = runTest {
        val id = oldPhoto("Chandigarh (CDG)\n20:30\nNew Delhi (NDLS)")
        val (reader, boxes) = withBoxes()
        val rows = com.memoryvault.app.ml.ocr.OcrLayoutResult("17:15  20:30\nNew Delhi (NDLS)  Chandigarh (CDG)")
        coEvery { ocr.recognizeWithLayout(any()) } returns rows

        reader.rereadImagesWithoutRows()
        assertEquals(rows.text, status(id).ocrText)
        assertEquals(MemoryStatus.READY, status(id).status)
        assertEquals(listOf(rows.text), db.chunkDao().getChunksForFile(id).map { it.text })
        coVerify(exactly = 1) { boxes.save(id, rows) }

        reader.rereadImagesWithoutRows()
        coVerify(exactly = 1) { ocr.recognizeWithLayout(any()) }
    }

    @Test
    fun `a failed or poorer second reading leaves the old text in place`() = runTest {
        val text = "Chandigarh (CDG) 20:30 New Delhi (NDLS)"
        val failing = oldPhoto(text)
        val (reader, _) = withBoxes()
        coEvery { ocr.recognizeWithLayout(any()) } throws com.memoryvault.app.core.common.error.UserFacingException(com.memoryvault.app.core.common.error.UserMessage.OCR_FAILED)
        reader.rereadImagesWithoutRows()
        val poorer = oldPhoto(text)
        coEvery { ocr.recognizeWithLayout(any()) } returns com.memoryvault.app.ml.ocr.OcrLayoutResult("Chandi")
        reader.rereadImagesWithoutRows()
        for (id in listOf(failing, poorer)) {
            assertEquals(text, status(id).ocrText)
            assertEquals(MemoryStatus.READY, status(id).status)
            assertEquals(1, db.chunkDao().getChunksForFile(id).size)
        }
    }

    @Test
    fun `a large library is read in bounded runs`() = runTest {
        repeat(3) { oldPhoto("Chandigarh $it") }
        val (reader, _) = withBoxes()
        coEvery { ocr.recognizeWithLayout(any()) } returns com.memoryvault.app.ml.ocr.OcrLayoutResult("Chandigarh in rows")
        assertTrue("more are waiting", reader.rereadImagesWithoutRows(maxPerRun = 2))
        coVerify(exactly = 2) { ocr.recognizeWithLayout(any()) }
        assertEquals(false, reader.rereadImagesWithoutRows(maxPerRun = 2))
        coVerify(exactly = 3) { ocr.recognizeWithLayout(any()) }
    }

    @Test
    fun `a photo edited while it is read again keeps the edit and gets another turn`() = runTest {
        val id = oldPhoto("Chandigarh")
        val (reader, _) = withBoxes()
        var edits = 0
        coEvery { ocr.recognizeWithLayout(any()) } coAnswers {
            if (edits++ == 0) repo.updateMemory(status(id).copy(userNote = "my ticket"))
            com.memoryvault.app.ml.ocr.OcrLayoutResult("Chandigarh in rows")
        }
        reader.rereadImagesWithoutRows()
        assertEquals("my ticket" to "Chandigarh", status(id).userNote to status(id).ocrText)
        reader.rereadImagesWithoutRows()
        assertEquals("my ticket" to "Chandigarh in rows", status(id).userNote to status(id).ocrText)
    }
}
