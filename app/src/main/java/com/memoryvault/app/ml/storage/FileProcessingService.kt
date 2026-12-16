package com.memoryvault.app.ml.storage

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.room.withTransaction
import com.memoryvault.app.core.common.error.UserFacingException
import com.memoryvault.app.core.common.error.UserMessage
import com.memoryvault.app.core.data.room.ChunkDao
import com.memoryvault.app.core.data.room.MemoryVaultDatabase
import com.memoryvault.app.core.data.room.toEntity
import com.memoryvault.app.core.domain.model.MemoryStatus
import com.memoryvault.app.core.domain.repository.FileStorageRepository
import com.memoryvault.app.core.domain.repository.MemoryRepository
import com.memoryvault.app.ml.ocr.OcrService
import com.memoryvault.app.ml.ocr.OcrTiling
import com.memoryvault.app.ml.ocr.PdfTextExtractor
import com.memoryvault.app.ml.rag.Chunker
import com.memoryvault.app.ml.rag.EmbeddingService
import com.memoryvault.app.ml.rag.ImageCaptioner
import com.memoryvault.app.ml.rag.NoImageCaptioner
import com.memoryvault.app.ml.vector.VectorStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Orchestrates the full processing pipeline for an uploaded file:
 * 1. Extract text (PDF text / image OCR / text file read)
 * 2. Chunk the text
 * 3. Generate embeddings for each chunk
 * 4. Store chunks and their vectors in the database (the in-memory search index is updated after the commit)
 * 5. Update the memory item status to READY
 */
@Singleton
class FileProcessingService @Inject constructor(
    @ApplicationContext private val context: Context,
    private val database: MemoryVaultDatabase,
    private val memoryRepository: MemoryRepository,
    private val fileStorageRepository: FileStorageRepository,
    private val chunkDao: ChunkDao,
    private val ocrService: OcrService,
    private val pdfTextExtractor: PdfTextExtractor,
    private val chunker: Chunker,
    private val embeddingService: EmbeddingService,
    private val vectorStore: VectorStore,
    private val chunkDates: ChunkDateIndexer,
    private val pacer: IndexingPacer,
    private val imageCaptioner: ImageCaptioner = NoImageCaptioner,
    private val ocrBoxStore: com.memoryvault.app.core.data.repository.OcrBoxStore? = null,
    private val factLedger: com.memoryvault.app.ml.facts.FactLedgerService? = null,
) {
    /** One item at a time, with a short rest after every few (see [IndexingPacer]). */
    suspend fun processFile(memoryId: String) = pacer.paced { process(memoryId) }

    private val attempts = ProcessingAttempts(context)

    private suspend fun process(memoryId: String) = withContext(Dispatchers.IO) {
        val memory = memoryRepository.getMemoryById(memoryId) ?: return@withContext
        // An item that has taken the process down every time it was tried is given up on, or it would be handed back at
        // every start for ever.
        if (attempts.begin(memoryId) > ProcessingAttempts.MAX_UNFINISHED) {
            attempts.end(memoryId)
            memoryRepository.updateMemory(memory.copy(status = MemoryStatus.ERROR, errorMessage = UserMessage.PROCESSING_FAILED.name))
            return@withContext
        }
        suspend fun giveUp(kind: UserMessage) {
            // Roll back any chunks/embeddings already written this run so a failed
            // file's content doesn't stay permanently searchable under an ERROR status.
            chunkDao.deleteChunksForFile(memoryId)
            vectorStore.deleteByFileId(memoryId)
            memoryRepository.updateMemory(memory.copy(status = MemoryStatus.ERROR, errorMessage = kind.name))
            attempts.end(memoryId)
        }
        try {
            val file = File(memory.localPath)
            if (!file.exists()) {
                memoryRepository.updateMemory(memory.copy(status = MemoryStatus.ERROR, errorMessage = UserMessage.FILE_NOT_FOUND.name))
                attempts.end(memoryId)
                return@withContext
            }

            // The old chunks (a re-index after a note was saved) stay searchable while the new text is read and embedded;
            // they are replaced in the one transaction below.

            // Read file bytes through the storage repository (handles EncryptedFile decryption).
            // A read failure is a real error (corrupt file, lost key); treating it as "empty"
            // would mark the item READY while it silently has nothing searchable in it.
            val fileBytes = if (memory.type == com.memoryvault.app.core.domain.model.MemoryType.OTHER) {
                // Nothing can be read from other kinds of file; do not load them into memory.
                ByteArray(0)
            } else try {
                fileStorageRepository.readFile(memory.localPath)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw UserFacingException(UserMessage.FILE_UNREADABLE, cause = e)
            }

            var ocrLayout: com.memoryvault.app.ml.ocr.OcrLayoutResult? = null
            val extractedText = when (memory.type) {
                com.memoryvault.app.core.domain.model.MemoryType.IMAGE -> {
                    if (fileBytes.isNotEmpty()) {
                        if (ocrBoxStore != null) {
                            ocrService.recognizeWithLayout(fileBytes).also { ocrLayout = it }.text
                        } else {
                            ocrService.recognizeText(fileBytes)
                        }
                    } else {
                        ""
                    }
                }
                com.memoryvault.app.core.domain.model.MemoryType.PDF -> pdfTextExtractor.extract(fileBytes)
                com.memoryvault.app.core.domain.model.MemoryType.TEXT -> TextDecoding.decodeCapped(fileBytes)
                com.memoryvault.app.core.domain.model.MemoryType.OTHER -> ""
            }

            // Photos with little or no readable text (selfies, landmarks, objects) get a short
            // visual description when an on-device vision model is available so they are searchable.
            val wantsCaption = memory.type == com.memoryvault.app.core.domain.model.MemoryType.IMAGE &&
                fileBytes.isNotEmpty() &&
                OcrTiling.readableCharacters(extractedText) < MIN_TEXT_CHARS_FOR_CAPTION
            val captionAvailable = wantsCaption && try {
                imageCaptioner.isAvailable()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            val imageCaption = if (captionAvailable) {
                try {
                    imageCaptioner.describe(fileBytes)?.trim().orEmpty()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    ""
                }
            } else {
                ""
            }
            if (captionAvailable) {
                // Record that captioning was attempted for this version of the image so empty
                // captions don't re-OCR, re-embed, and re-caption the same items every ReindexWorker run.
                captionPrefs.edit().putBoolean(captionAttemptKey(memory), true).apply()
            }

            store(memory, extractedText, imageCaption, ocrLayout)
            attempts.end(memoryId)
        } catch (e: CancellationException) {
            // Superseded by a newer run for the same memory (e.g. a note was just saved):
            // stay out of its way instead of writing an ERROR from a stale snapshot.
            attempts.end(memoryId)
            throw e
        } catch (e: Exception) {
            giveUp((e as? UserFacingException)?.kind ?: UserMessage.PROCESSING_FAILED)
        } catch (e: OutOfMemoryError) {
            // The item is too much for this phone's memory; what was allocated for it is free again by now.
            giveUp(UserMessage.PROCESSING_FAILED)
        }
    }

    /**
     * Cuts the text of [memory] into chunks, embeds them and puts them in place of the old ones in one transaction. With
     * [onlyIfUnchanged] nothing is written when the item was edited in the meantime. Returns whether it was written.
     */
    private suspend fun store(
        memory: com.memoryvault.app.core.domain.model.MemoryItem,
        extractedText: String,
        imageCaption: String,
        ocrLayout: com.memoryvault.app.ml.ocr.OcrLayoutResult?,
        onlyIfUnchanged: Boolean = false,
    ): Boolean {
        val memoryId = memory.id
        // Combine extracted text, visual description, and user note for better retrieval
        val combinedText = buildString {
            if (extractedText.isNotBlank()) {
                append(extractedText)
            }
            if (imageCaption.isNotBlank()) {
                if (isNotEmpty()) append("\n\n")
                append("Photo: $imageCaption")
            }
            if (memory.userNote.isNotBlank()) {
                if (isNotEmpty()) append("\n\n")
                append("User Note: ${memory.userNote}")
            }
        }

        val chunks = chunker.chunk(combinedText, memoryId)
        // Embedding generation is the slow part (ML inference) — do it before
        // opening a transaction so the transaction only covers fast DB writes.
        // The title helps a chunk be found by meaning ("flight ticket" for a question about
        // flying); it is only part of what is embedded, the stored chunk text stays as written.
        val label = TitleLabel.of(memory.title.ifBlank { memory.filename })
        val embeddings = if (chunks.isNotEmpty()) {
            embeddingService.embedLabelled(chunks.map { if (label.isEmpty()) it.text else "$label. ${it.text}" })
        } else {
            emptyList()
        }

        val ocrText = if (memory.type == com.memoryvault.app.core.domain.model.MemoryType.IMAGE) extractedText else ""
        val finalExtractedText = if (memory.type == com.memoryvault.app.core.domain.model.MemoryType.IMAGE) imageCaption else extractedText

        // Chunks, embeddings, and the READY status must land together — a crash
        // partway through used to leave chunks/embeddings committed with the
        // memory still stuck in PROCESSING (or vice versa).
        //
        // The item may have been deleted while the text was being read and embedded. The check
        // is made inside the transaction, which writers take one at a time, so a deletion
        // either completed before it (and nothing is written) or waits until after.
        val written = database.withTransaction {
            val current = memoryRepository.getMemoryById(memoryId) ?: return@withTransaction false
            if (onlyIfUnchanged && current != memory) return@withTransaction false
            chunkDao.deleteChunksForFile(memoryId)
            if (chunks.isNotEmpty()) {
                val entities = chunks.map { it.toEntity() }
                chunkDao.insertChunks(entities)
                chunkDates.index(entities)
                chunks.zip(embeddings).forEach { (chunk, embedding) ->
                    vectorStore.insert(chunk.id, memoryId, chunk.text, embedding.vector, embedding.modelId, indexNow = false)
                }
            }
            memoryRepository.updateMemory(
                memory.copy(
                    status = MemoryStatus.READY,
                    ocrText = ocrText,
                    extractedText = finalExtractedText,
                    chunkIds = chunks.map { it.id },
                    chunkerVersion = chunker.version,
                ),
            )
            true
        }
        // The in-memory index follows the database only once the transaction has committed. A search in between
        // may still find an old vector; it is dropped because its chunk is gone (see VectorStore.search).
        if (written) {
            vectorStore.deleteByFileId(memoryId)
            chunks.zip(embeddings).forEach { (chunk, embedding) ->
                vectorStore.addToIndex(chunk.id, memoryId, embedding.vector, embedding.modelId)
            }
            ocrLayout?.let { ocrBoxStore?.save(memoryId, it) }
            val capturedAt = memory.capturedDate.takeIf { it > 0L } ?: memory.uploadDate
            try {
                factLedger?.indexMemory(memoryId, combinedText, capturedAt, useLlm = false)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // The facts are read again by the backfill at the next start.
            }
        }
        return written
    }

    private val rereadPrefs by lazy { context.getSharedPreferences(REREAD_PREFS, Context.MODE_PRIVATE) }

    /**
     * Reads photos saved before text was kept in rows (R3.26) once more: their text lists the columns of a ticket or a bill
     * apart from each other, so nothing can tell which label, station or price belongs together. Saved text boxes alone do not
     * mean it was read in rows: opening an old photo saves them too, so their text has to be the text of the item.
     *
     * A photo keeps the text it has unless the new reading succeeds and holds about as much. Each photo is tried once, newest
     * first. At most [maxPerRun] are read, to stay well within the ten minutes a worker gets; true when more are waiting.
     */
    suspend fun rereadImagesWithoutRows(maxPerRun: Int = MAX_REREAD_PER_RUN): Boolean = withContext(Dispatchers.IO) {
        val boxes = ocrBoxStore ?: return@withContext false
        val waiting = memoryRepository.getAllMemories().first()
            .filter {
                it.type == com.memoryvault.app.core.domain.model.MemoryType.IMAGE &&
                    it.status == MemoryStatus.READY &&
                    it.ocrText.isNotBlank() &&
                    !rereadPrefs.getBoolean(it.id, false)
            }
            .sortedByDescending { it.capturedDate.takeIf { date -> date > 0L } ?: it.uploadDate }
        var read = 0
        for (listed in waiting) {
            if (read >= maxPerRun) return@withContext true
            // Looked up again: it may have been edited or deleted while the ones before it were read.
            val memory = memoryRepository.getMemoryById(listed.id) ?: continue
            // Marked first, and written at once: a photo that takes the process down is not tried again at every start.
            rereadPrefs.edit().putBoolean(memory.id, true).commit()
            try {
                if (boxes.get(memory.id)?.text == memory.ocrText) continue
                read++
                // Edited while it was being read: the edit stays, and the photo has its turn at the next run.
                if (!pacer.paced { reread(memory) }) rereadPrefs.edit().remove(memory.id).commit()
            } catch (e: CancellationException) {
                rereadPrefs.edit().remove(memory.id).commit()
                throw e
            } catch (_: Exception) {
                // The text it has stays.
            } catch (_: OutOfMemoryError) {
                // Too large for this phone's memory; the text it has stays.
            }
        }
        false
    }

    /** False when the item was edited in the meantime and has to be read another time. */
    private suspend fun reread(memory: com.memoryvault.app.core.domain.model.MemoryItem): Boolean {
        val layout = ocrService.recognizeWithLayout(fileStorageRepository.readFile(memory.localPath))
        val before = OcrTiling.readableCharacters(memory.ocrText)
        if (OcrTiling.readableCharacters(layout.text) < before * MIN_SHARE_OF_OLD_TEXT) return true
        // A photo's description is kept in extractedText.
        return store(memory, layout.text, memory.extractedText, layout, onlyIfUnchanged = true)
    }

    /**
     * Quietly rebuilds embeddings after a model change; no-op when everything is already embedded.
     * Only the vectors are rebuilt, from the text already stored (no second pass of text
     * recognition), so it is quick and an interrupted run simply continues next time.
     */
    suspend fun reindexIfNeeded() = withContext(Dispatchers.IO) {
        // Text left behind by an item deleted while it was being processed is not searchable content.
        if (chunkDao.deleteOrphanChunks() > 0) vectorStore.invalidate()
        // Items saved before dates were indexed: read their text once.
        chunkDates.backfill()
        val titles = HashMap<String, String>()
        // A chunk is tried once per run, so a vector that cannot be saved cannot loop this forever.
        val tried = HashSet<String>()
        while (true) {
            val batch = chunkDao.getNeedingEmbedding(REEMBED_BATCH, embeddingService.modelId).filter { tried.add(it.id) }
            if (batch.isEmpty()) break
            val labelled = batch.map { chunk ->
                val label = titles.getOrPut(chunk.fileId) {
                    val memory = memoryRepository.getMemoryById(chunk.fileId)
                    TitleLabel.of(memory?.title?.ifBlank { memory.filename }.orEmpty())
                }
                if (label.isEmpty()) chunk.text else "$label. ${chunk.text}"
            }
            pacer.paced(items = batch.size) {
                val embeddings = embeddingService.embedLabelled(labelled)
                batch.zip(embeddings).forEach { (chunk, embedding) ->
                    vectorStore.insert(chunk.id, chunk.fileId, chunk.text, embedding.vector, embedding.modelId)
                }
            }
        }
    }

    suspend fun reindexAll() = withContext(Dispatchers.IO) {
        // Each processFile() replaces that memory's own chunks, so nothing is wiped up front:
        // if the app is killed partway, the memories not yet reached keep their chunks and
        // the next reindexIfNeeded() (which looks for chunks without embeddings) finishes the job.
        vectorStore.deleteAll()
        val allMemories = memoryRepository.getAllMemories().first()

        for (memory in allMemories) {
            if (memory.status == MemoryStatus.READY || memory.status == MemoryStatus.ERROR) {
                processFile(memory.id)
            }
        }
    }


    private val captionPrefs by lazy {
        context.getSharedPreferences(CAPTION_ATTEMPT_PREFS, Context.MODE_PRIVATE)
    }

    private fun captionAttemptKey(memory: com.memoryvault.app.core.domain.model.MemoryItem): String =
        "${memory.id}:${memory.size}"

    /**
     * Generates visual descriptions for existing text-poor images that were imported before a
     * vision-capable model was available. Bounded per run so background indexing stays responsive.
     */
    suspend fun captionUncaptionedImages() = withContext(Dispatchers.IO) {
        if (!imageCaptioner.isAvailable()) return@withContext
        val candidates = memoryRepository.getAllMemories().first()
            .filter {
                it.type == com.memoryvault.app.core.domain.model.MemoryType.IMAGE &&
                    it.status == MemoryStatus.READY &&
                    it.extractedText.isBlank() &&
                    OcrTiling.readableCharacters(it.ocrText) < MIN_TEXT_CHARS_FOR_CAPTION &&
                    !captionPrefs.getBoolean(captionAttemptKey(it), false)
            }
            .take(MAX_CAPTION_BACKFILL_PER_RUN)
        for (memory in candidates) {
            processFile(memory.id)
        }
    }

    /** Populates typed bitemporal facts for existing READY memories that do not yet have any. */
    suspend fun backfillFacts() = withContext(Dispatchers.IO) {
        val ledger = factLedger ?: return@withContext
        ledger.backfillMissingFacts(memoryRepository.getAllMemories().first())
    }

    private companion object {
        const val REEMBED_BATCH = 20
        const val MIN_TEXT_CHARS_FOR_CAPTION = 25
        const val MAX_CAPTION_BACKFILL_PER_RUN = 10
        const val CAPTION_ATTEMPT_PREFS = "caption_backfill"
        const val REREAD_PREFS = "row_layout_reread"
        const val MIN_SHARE_OF_OLD_TEXT = 0.8
        const val MAX_REREAD_PER_RUN = 100
    }
}
