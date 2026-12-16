package com.memoryvault.app.ml.rag

import com.memoryvault.app.core.common.date.DateResolver
import com.memoryvault.app.core.common.text.WordTokenizer
import com.memoryvault.app.core.data.room.ChunkDao
import com.memoryvault.app.core.data.room.FactDao
import com.memoryvault.app.core.data.room.MemoryDao
import com.memoryvault.app.core.data.room.toDomain
import com.memoryvault.app.core.domain.model.Chunk
import com.memoryvault.app.core.domain.model.MemoryItem
import com.memoryvault.app.core.domain.model.RetrievalResult
import com.memoryvault.app.core.domain.model.SavedListing
import com.memoryvault.app.ml.vector.VectorStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Hybrid retrieval:
 * 1. Semantic search over chunk embeddings
 * 2. Keyword search for the question's informative words (chosen from the stored text itself)
 * 3. If the question names a date, the items saved then are added as a third ranking and boosted
 * 4. Reciprocal Rank Fusion of the rankings, then a bounded, de-duplicated context
 *
 * A date in the question is never taken to mean "only that day": "what did I upload today" and
 * "is my bill due today" are told apart by the model reading the context, which holds the items
 * saved that day and the best content matches from any day.
 */
@Singleton
class RetrievalPipeline @Inject constructor(
    private val vectorStore: VectorStore,
    private val memoryDao: MemoryDao,
    private val chunkDao: ChunkDao,
    private val keywordSearch: ChunkKeywordSearch,
    private val promptBuilder: PromptBuilder,
    private val dateResolver: DateResolver,
    private val expander: QueryExpander,
    private val vocabulary: VocabularyIndex,
    private val factDao: FactDao? = null,
    private val tripFinder: com.memoryvault.app.ml.facts.TripFinder? = null,
) {

    /** How many chunks go into the prompt for a question that names no date (set to five to measure the earlier behaviour). */
    @Volatile
    var topChunks: Int = FINAL_TOP_N

    /**
     * At most this many chunks of one item go into the prompt for a question that names no date. One long item cannot then
     * fill the context, which also limits what a single planted file can do. Null removes the limit (the earlier behaviour).
     */
    @Volatile
    var perFileLimit: Int? = DEFAULT_PER_FILE_LIMIT

    private val hubness = Hubness()

    /**
     * How far to stand behind [answer], given the kind of value the question asked for (see [SlotCheck]): found, possibly
     * right (check the source), or not found. [refused] is true when the model had no answer.
     */
    fun answerLevel(slot: Slot, answer: String, evidence: String, refused: Boolean): AnswerLevel =
        SlotCheck.level(
            refused = refused,
            valuesInEvidence = AnswerVerifier.unsupportedValues(answer, evidence).isEmpty(),
            slotSupported = SlotCheck.supported(slot, answer, evidence, dateResolver),
        )

    /** Whether a period in a question is also looked up in the items' own dates (on in the app; off only to measure what it adds). */
    @Volatile
    var datesInItems: Boolean = true

    /**
     * Whether a question with no rare word in common with the saved text is rewritten by the model into the words an
     * answering document would use (on in the app; off only to measure whether the rewriting makes near misses worse).
     */
    @Volatile
    var useExpansion: Boolean = true

    /** Whether a spell-corrected question also gets its own semantic search (on in the app; off only to measure it). */
    @Volatile
    var useCorrectedDense: Boolean = true

    /**
     * The context budget in estimated tokens (null: [CONTEXT_CHAR_BUDGET] characters). A digit-heavy chunk costs far more tokens
     * per character than prose (Gemma reads every digit as one token), so a character budget lets a statement crowd out
     * everything else. Measured on the S24 GPU (R2.10b): long-document set 44 -> 53 of 88, the older sets unchanged.
     */
    @Volatile
    var contextTokenBudget: Int? = DEFAULT_CONTEXT_TOKENS

    /** Receives what each search channel and the fusion did for a question (the fusion diagnostic of the quality tests); null in the app. */
    @Volatile
    var fusionTrace: ((FusionTrace) -> Unit)? = null

    suspend fun retrieve(asked: String): RetrievalResult = withContext(Dispatchers.Default) {
        val question = QueryNormalizer.normalize(asked)
        val now = System.currentTimeMillis()
        ticketAskedAbout(question, now)?.let { return@withContext it }
        val resolved = dateResolver.resolve(question, now)
        // With dates inside the items switched off (to measure the earlier behaviour) a future phrase is ignored, as it used to be.
        val mention = resolved?.takeUnless { !datesInItems && reachOf(it.range, now) == Reach.FUTURE }
        // A date in the past can refer either to when something was saved ("what did I add last week") or to a date
        // written inside an item ("train on 3 August 2026" saved on 30 July). Past dates check both when datesInItems is on.
        val reach = mention?.let { reachOf(it.range, now) }
        val savedSemantics = mention != null && reach != Reach.FUTURE
        val contentSemantics = datesInItems && mention != null

        // A word that is in none of the saved text and one typo away from a word that is gets
        // replaced by it ("passprt" becomes "passport"). The words that name the date are left alone.
        val questionWords = WordTokenizer.words(question)
        val temporal = TemporalIntent.detect(questionWords, mention)
        val vocab = vocabulary.snapshot()
        val spell = vocab.corrector
        val fixed = questionWords.mapIndexed { index, word ->
            val isDate = mention != null && index in mention.firstWord..mention.lastWord
            val isOrdering = index in temporal.modifierIndices
            if (isDate || isOrdering) null else spell.correction(word.text)
        }
        val searchQuestion = if (fixed.all { it == null }) question else applyCorrections(question, questionWords, fixed)

        // The words that name the date ("yesterday", "12 oct") or pure ordering modifiers ("last", "latest")
        // are not content keywords to filter out matching documents.
        val contentWords = questionWords.mapIndexedNotNull { index, word ->
            val skipDate = mention != null && index in mention.firstWord..mention.lastWord
            val skipOrdering = index in temporal.modifierIndices
            if (skipDate || skipOrdering) null else fixed[index] ?: word.text
        }.ifEmpty {
            questionWords.mapIndexedNotNull { index, word ->
                if (mention != null && index in mention.firstWord..mention.lastWord) null else fixed[index] ?: word.text
            }
        }

        val denseLimit = if (temporal.order != TemporalIntent.Order.NONE) DENSE_CANDIDATES_TEMPORAL else DENSE_CANDIDATES
        // The question as typed always gets its own semantic search: a word that is missing from the
        // saved text is often a fine word the user chose ("plane"), not a typo. The corrected
        // question and topic-only variant (without "last"/"latest") are searched as well and fused.
        val dense = vectorStore.search(question, topK = denseLimit)
        val correctedDense = if (!useCorrectedDense || searchQuestion == question) emptyList() else vectorStore.search(searchQuestion, topK = denseLimit)
        val topicQuestion = TemporalIntent.stripModifiers(searchQuestion, questionWords, temporal.modifierIndices)
        val topicDense = if (temporal.order == TemporalIntent.Order.NONE || topicQuestion.isBlank() || topicQuestion == question || topicQuestion == searchQuestion) {
            emptyList()
        } else {
            vectorStore.search(topicQuestion, topK = denseLimit)
        }
        // Identifiers the text recognition may have misread ("AI-101" saved as "Al-1O1") are searched
        // for under their saved spellings too.
        val misreads = contentWords.flatMap { vocab.confusables.variants(it) }
        val keywordResult = keywordSearch.search(contentWords + misreads)
        val keywordHits = keywordResult.chunks
        val topicKeywords = if (mention == null && temporal.order != TemporalIntent.Order.NONE) {
            val core = TemporalIntent.topicWords(contentWords)
            if (core.isEmpty()) {
                emptyList()
            } else {
                val coreMisreads = core.flatMap { vocab.confusables.variants(it) }
                val primary = keywordSearch.search(core + coreMisreads, minShare = 0.5, ignoreCommonRule = true).chunks
                val synonyms = TemporalIntent.topicSynonyms(core)
                val extra = if (synonyms.isEmpty()) {
                    emptyList()
                } else {
                    keywordSearch.search(synonyms, minShare = 0.0, ignoreCommonRule = true).chunks
                }
                (primary + extra).distinctBy { it.id }
            }
        } else {
            emptyList()
        }

        // No rare word in common with anything saved (only words like "my" or "where"): ask the
        // model what an answering document would say, and search for those words too. Skipped for
        // day questions and when the plain keyword search found real evidence.
        val expansion = if (useExpansion && !keywordResult.strong && mention == null) expander.expand(question) else emptyList()
        val expandedDense = if (expansion.isEmpty()) emptyList() else vectorStore.search(expansion.joinToString(" "), topK = denseLimit)
        val expandedKeyword = if (expansion.isEmpty()) emptyList() else keywordSearch.search(expansion).chunks

        val inRangeMemories = mention?.takeIf { savedSemantics }?.let {
            memoryDao.getMemoriesCapturedBetween(it.range.first, it.range.last + 1, DATE_MEMORIES)
        }.orEmpty()
        val inRangeChunks = inRangeMemories
            .flatMap { chunkDao.getChunksForFile(it.id) }
            .associate { it.id to it.toDomain() }
        // The chunks whose own text has a date in the period.
        val contentIds = mention?.takeIf { contentSemantics }?.let {
            chunkDao.getChunkIdsWithDateBetween(it.range.first, it.range.last, CONTENT_DATED_CHUNKS)
        }.orEmpty()
        val contentChunks = chunkDao.getChunksByIds(contentIds).associate { it.id to it.toDomain() }
        // When a date question also names a specific document/event ("train on 3 August 2026")
        // whose dated document matches the question's keywords, drop unrelated items that merely
        // happened to be screenshotted on that day so they don't flood the context with chat noise.
        val keywordHitIds = keywordHits.map { it.id }.toSet()
        val datedDocumentMatched = contentChunks.isNotEmpty() &&
            keywordHits.isNotEmpty() &&
            contentChunks.keys.any { it in keywordHitIds }
        val focusedInRange = if (datedDocumentMatched) {
            inRangeChunks.filterKeys { it in keywordHitIds }
        } else {
            inRangeChunks
        }
        val focusedInRangeMemories = if (focusedInRange.size == inRangeChunks.size) {
            inRangeMemories
        } else {
            val keptFiles = focusedInRange.values.map { it.fileId }.toSet()
            inRangeMemories.filter { it.id in keptFiles }
        }
        // Everything the date points at, whichever way it points.
        val dateFocus = focusedInRange + contentChunks

        val channels = linkedMapOf(
            "dense" to dense.map { it.chunkId },
            "correctedDense" to correctedDense.map { it.chunkId },
            "topicDense" to topicDense.map { it.chunkId },
            "keyword" to keywordHits.map { it.id },
            "topicKeyword" to topicKeywords.map { it.id },
            "expansionKeyword" to expandedKeyword.map { it.id },
            "expansionDense" to expandedDense.map { it.chunkId },
            // Lets items from the mentioned day surface even when nothing else matched them.
            "dateSaved" to focusedInRange.keys.toList(),
            "dateContent" to contentIds,
        )
        val fused = RankFusion.fuse(
            rankings = channels.values.filter { it.isNotEmpty() },
            boostedIds = if (dateFocus.isNotEmpty()) {
                dateFocus.keys
            } else {
                keywordHits.take(FINAL_TOP_N).map { it.id }.toSet()
            },
        )

        // Prompt processing dominates answer latency, so cap both the chunk count and the
        // total characters, and drop chunks whose text is already in the prompt.
        // When a day is asked about and items were saved then, everything else is only support:
        // a couple of the best matches from other days. More than that is filler, and a small
        // model reading filler can answer from it ("saved 12 Aug" is not "12 days ago").
        // "My flight ticket" is not answered by a train ticket, however alike the two read.
        val otherMode = tripFinder?.idsOfOtherModes(question).orEmpty()
            .flatMap { chunkDao.getChunksForFile(it) }.map { it.id }.toSet()
        val inOrder = fused.map { it.first }.filter { it !in otherMode }
        val rankedIds = if (dateFocus.isEmpty()) {
            inOrder
        } else {
            val fromThatDay = inOrder.filter { it in dateFocus }
            // Asked what falls in a coming period, items dated elsewhere would only invite a wrong answer.
            val supportCount = if (contentChunks.isNotEmpty() && (reach == Reach.FUTURE || (datedDocumentMatched && focusedInRange.isEmpty()))) 0 else MAX_OTHER_CHUNKS_WITH_DATE
            val elsewhere = inOrder.filter { it !in dateFocus }.take(supportCount)
            fromThatDay + dateFocus.keys.filter { it !in fromThatDay.toSet() && it !in otherMode } + elsewhere
        }
        // A question about a period that finds several dated items may be asking for the list of them ("which bills are due
        // this week"): then every one is needed, one chunk each, not the few best. Asking the model whether any question wants
        // a list was tried for all questions and made ordinary answers worse, so it is only asked here, where the dates have
        // already picked the items.
        val several = contentChunks.size >= 2 && expander.asksForSeveral(question)
        val poolLimit = when {
            several -> MAX_LIST_ITEMS
            mention != null -> FINAL_TOP_N_WITH_DATE
            temporal.order != TemporalIntent.Order.NONE -> TEMPORAL_POOL_N
            else -> RECENCY_POOL_N
        }
        val loadCount = maxOf(poolLimit * 3, if (several) MAX_LIST_ITEMS * 3 else FINAL_TOP_N_WITH_DATE * 4)
        val others = chunkDao.getChunksByIds(rankedIds.take(loadCount).filter { it !in dateFocus })
            .associate { it.id to it.toDomain() }
        val allCandidates = others + dateFocus
        val poolForSelection = if (mention == null && temporal.order != TemporalIntent.Order.NONE) {
            val keywordIdSet = if (topicKeywords.isNotEmpty()) {
                topicKeywords.map { it.id }.toSet()
            } else {
                (keywordHits + expandedKeyword).map { it.id }.toSet()
            }
            val denseTopSet = (dense + correctedDense + topicDense + expandedDense).take(DENSE_CANDIDATES).map { it.chunkId }.toSet()
            val topScore = fused.firstOrNull()?.second ?: 0.0
            val scoreById = fused.toMap()
            val filteredIds = rankedIds.filterIndexed { idx, id ->
                id in keywordIdSet ||
                    (keywordIdSet.isEmpty() && idx < topChunks) ||
                    (keywordIdSet.isEmpty() && id in denseTopSet && (scoreById[id] ?: 0.0) >= topScore * TEMPORAL_MIN_SCORE_SHARE)
            }
            val poolChunks = ContextSelector.select(
                rankedIds = filteredIds,
                candidates = allCandidates,
                maxChunks = TEMPORAL_POOL_N,
                charBudget = Int.MAX_VALUE,
                perFileCap = 1,
            )
            val poolMemories = effectiveDates(
                poolChunks.map { it.fileId }.distinct().mapNotNull { memoryDao.getMemoryById(it)?.toDomain() },
            )
            RecencyOrder.byTemporalOrder(
                chunks = poolChunks,
                savedAt = poolMemories,
                oldestFirst = temporal.order == TemporalIntent.Order.EARLIEST,
            ).map { it.id }
        } else if (mention == null && !several) {
            // Look slightly beyond top-5 before final selection so a newer matching bill/ticket ranked #6..#12 isn't cut off.
            val prePool = ContextSelector.select(
                rankedIds = rankedIds,
                candidates = allCandidates,
                maxChunks = RECENCY_POOL_N,
                charBudget = Int.MAX_VALUE,
                perFileCap = perFileLimit,
            )
            val preMemories = effectiveDates(
                prePool.map { it.fileId }.distinct().mapNotNull { memoryDao.getMemoryById(it)?.toDomain() },
            )
            RecencyOrder.newestFirst(prePool, preMemories, contentWords).map { it.id }
        } else {
            rankedIds
        }

        val skips = if (fusionTrace != null) LinkedHashMap<String, String>() else null
        val selected = ContextSelector.select(
            rankedIds = poolForSelection,
            candidates = allCandidates,
            maxChunks = if (several) MAX_LIST_ITEMS else if (mention != null) FINAL_TOP_N_WITH_DATE else topChunks,
            charBudget = contextTokenBudget ?: CONTEXT_CHAR_BUDGET,
            // When a day is asked about, keep one or two chunks per item so every item shows up.
            perFileCap = if (several) 1 else if (mention != null) 2 else perFileLimit,
            skipped = skips,
            cost = if (contextTokenBudget != null) { chunk -> TokenEstimate.of(chunk.text) } else { chunk -> chunk.text.length },
        )
        fusionTrace?.invoke(FusionTrace(channels, inOrder, poolForSelection, selected.map { it.id }, skips.orEmpty()))

        val datedItems = contentChunks.values.map { it.fileId }.distinct().mapNotNull { memoryDao.getMemoryById(it)?.filename }
        val dateNote = mention?.let {
            listOfNotNull(
                when {
                    !savedSemantics -> null
                    focusedInRangeMemories.isNotEmpty() -> promptBuilder.savedItemsNote(focusedInRangeMemories.map { memory -> memory.filename })
                    reach == Reach.PAST && datedItems.isNotEmpty() -> null
                    else -> promptBuilder.nothingSavedNote(it.range)
                },
                when {
                    !contentSemantics -> null
                    datedItems.isNotEmpty() -> promptBuilder.datedItemsNote(datedItems)
                    reach != Reach.PAST -> promptBuilder.nothingDatedNote(it.range)
                    else -> null
                },
            ).joinToString(" ").ifBlank { null }
        }

        // A pure date question with nothing saved then has no real sources: the nearest chunks
        // are only filler. They are left out of the prompt (the model would answer from them) and
        // out of the source list (it would suggest they hold the answer).
        // A coming period in which no item has a date, asked about in general terms ("what is due next week"), has nothing to
        // show. When the question names something specific ("my rent next month"), the item is still shown, since the
        // period may not be about the item's own date.
        val nothingInThatPeriod = reach == Reach.FUTURE && contentChunks.isEmpty() && !keywordResult.strong
        val noEvidence = mention != null && inRangeMemories.isEmpty() && contentChunks.isEmpty() && (keywordHits.isEmpty() || nothingInThatPeriod)
        // A date and nothing else to look for ("what did I upload today") is a list the database
        // can give exactly; the support chunks from other days would only be noise.
        // A question about a specific thing that matches nothing saved ("which movie did I watch
        // last week") also lands here; the list is then shown with a message saying so.
        val listing = if (mention != null && inRangeMemories.isNotEmpty() && keywordHits.isEmpty() && contentChunks.isEmpty()) {
            val onlyAsksForList = contentWords.isEmpty() || expander.asksOnlyForList(question)
            SavedListing(inRangeMemories.map { it.filename }, mention.range, contentNotFound = !onlyAsksForList)
        } else {
            null
        }
        val chunks = when {
            noEvidence -> emptyList()
            listing != null -> selected.filter { it.id in inRangeChunks }
            // The items the period picked are the candidates; the others would only be judged and dropped.
            several -> selected.filter { it.id in contentChunks }
            else -> selected
        }

        val fileIds = chunks.map { it.fileId }.distinct()
        val memories = fileIds.mapNotNull { memoryDao.getMemoryById(it)?.toDomain() }
        // Keep exact temporal order when explicitly asked; otherwise group same-kind documents newest-first.
        val dateByFile = effectiveDates(memories)
        val byRecency = when {
            mention != null -> chunks
            temporal.order != TemporalIntent.Order.NONE -> RecencyOrder.byTemporalOrder(
                chunks,
                dateByFile,
                oldestFirst = temporal.order == TemporalIntent.Order.EARLIEST,
            )
            else -> RecencyOrder.newestFirst(chunks, dateByFile, contentWords)
        }
        val orderedByLedger = if (temporal.order == TemporalIntent.Order.LATEST && factDao != null && byRecency.size > 1) {
            val superseded = factDao.supersededOnlyMemoryIds().toSet()
            if (superseded.isNotEmpty() && byRecency.any { it.fileId !in superseded }) {
                val (old, active) = byRecency.partition { it.fileId in superseded }
                active + old
            } else {
                byRecency
            }
        } else {
            byRecency
        }
        // A chunk that comes back for an implausible share of all questions, and arrived on its own, goes behind the others.
        hubness.record(question, orderedByLedger.map { it.id })
        val automatic = memories.filter { it.origin == com.memoryvault.app.core.domain.model.MemoryOrigin.AUTO_IMPORTED }.map { it.id }.toSet()
        val ordered = if (temporal.order != TemporalIntent.Order.NONE) {
            orderedByLedger
        } else {
            hubness.demote(orderedByLedger) { it.fileId in automatic }
        }

        // The question's own informative words (chosen from the saved text, so no list), for
        // marking them on screen.
        val highlightWords = keywordResult.keywords.map { it.word }

        RetrievalResult(
            chunks = ordered,
            sources = if (noEvidence) emptyList() else promptBuilder.buildSources(ordered, memories, highlightWords),
            augmentedPrompt = promptBuilder.buildPrompt(question, ordered, memories, dateNote, now, temporal.order),
            evidence = promptBuilder.buildEvidence(question, ordered, memories, dateNote, now),
            listing = listing,
            highlightWords = highlightWords,
            dateNote = dateNote,
            several = several && chunks.size >= 2,
            itemNames = memories.associate { it.id to it.filename },
            datesChecked = contentChunks.isNotEmpty(),
        )
    }

    /**
     * A question about a detail of one journey ("which seat do I have to Chandigarh") is answered from that ticket alone, found
     * by its route: beside other tickets with the same layout a small model picks the wrong one. Null for any other question.
     */
    private suspend fun ticketAskedAbout(question: String, now: Long): RetrievalResult? {
        val trip = tripFinder?.find(question)?.best ?: return null
        val stored = chunkDao.getChunksForFile(trip.memory.id).sortedBy { it.chunkIndex }.map { it.toDomain() }
        val chunks = ContextSelector.select(
            rankedIds = stored.map { it.id },
            candidates = stored.associateBy { it.id },
            maxChunks = topChunks,
            charBudget = contextTokenBudget ?: CONTEXT_CHAR_BUDGET,
            cost = if (contextTokenBudget != null) { chunk -> TokenEstimate.of(chunk.text) } else { chunk -> chunk.text.length },
        )
        if (chunks.isEmpty()) return null
        val memories = listOf(trip.memory.toDomain())
        val note = promptBuilder.tripNote(trip.mode, trip.origin, trip.destination, trip.dateMillis, trip.passengers, com.memoryvault.app.ml.facts.TripParser.seats(trip.memory.ocrText.ifBlank { trip.memory.extractedText }))
        val words = listOfNotNull(trip.origin, trip.destination)
        return RetrievalResult(
            chunks = chunks,
            sources = promptBuilder.buildSources(chunks, memories, words),
            augmentedPrompt = promptBuilder.buildPrompt(question, chunks, memories, note, now),
            evidence = promptBuilder.buildEvidence(question, chunks, memories, note, now),
            highlightWords = words,
            dateNote = note,
            itemNames = memories.associate { it.id to it.filename },
        )
    }

    private enum class Reach { PAST, PRESENT, FUTURE }

    /** Whether the period lies wholly before today, wholly after it, or includes it. */
    private fun reachOf(range: LongRange, nowMillis: Long): Reach {
        val today = java.util.Calendar.getInstance().apply {
            timeInMillis = nowMillis
            set(java.util.Calendar.HOUR_OF_DAY, 0); set(java.util.Calendar.MINUTE, 0); set(java.util.Calendar.SECOND, 0); set(java.util.Calendar.MILLISECOND, 0)
        }
        val startOfToday = today.timeInMillis
        val endOfToday = (today.clone() as java.util.Calendar).apply { add(java.util.Calendar.DAY_OF_YEAR, 1) }.timeInMillis - 1
        return when {
            range.last < startOfToday -> Reach.PAST
            range.first > endOfToday -> Reach.FUTURE
            else -> Reach.PRESENT
        }
    }

    /** [question] with each corrected word swapped in at its position, the rest untouched. */
    private fun applyCorrections(question: String, words: List<com.memoryvault.app.core.common.text.Word>, fixed: List<String?>): String {
        val out = StringBuilder()
        var last = 0
        words.forEachIndexed { index, word ->
            val replacement = fixed[index] ?: return@forEachIndexed
            out.append(question, last, word.start).append(replacement)
            last = word.end
        }
        return out.append(question, last, question.length).toString()
    }

    fun buildPrompt(question: String, chunks: List<Chunk>, memories: List<MemoryItem>): String {
        return promptBuilder.buildPrompt(question, chunks, memories)
    }

    /**
     * Resolves ordering timestamp per memory, preferring verified event/document dates
     * (`start_time` on tickets/appointments, `issue_date` on bills/receipts) over upload/capture time
     * when the fact ledger has normalized dates.
     */
    private suspend fun effectiveDates(memories: List<MemoryItem>): Map<String, Long> {
        if (memories.isEmpty()) return emptyMap()
        val base = memories.associate { it.id to if (it.capturedDate > 0) it.capturedDate else it.uploadDate }.toMutableMap()
        val dao = factDao ?: return base
        for (mem in memories) {
            val facts = dao.forMemory(mem.id)
            val eventDate = facts.firstOrNull { it.role == "start_time" && it.normalized != null }?.normalized
                ?: facts.firstOrNull { it.role == "issue_date" && it.normalized != null }?.normalized
            if (eventDate != null) {
                base[mem.id] = eventDate
            }
        }
        return base
    }

    private companion object {
        const val DENSE_CANDIDATES = 20
        const val DENSE_CANDIDATES_TEMPORAL = 30
        // Three chunks scored better than five on the PC (+7 of 386) but worse on the phone (-5 of 386), so five stay.
        const val FINAL_TOP_N = 5
        const val RECENCY_POOL_N = 12
        const val TEMPORAL_POOL_N = 25
        const val TEMPORAL_MIN_SCORE_SHARE = 0.45

        const val FINAL_TOP_N_WITH_DATE = 5
        const val DATE_MEMORIES = 10
        const val CONTENT_DATED_CHUNKS = 12
        const val MAX_LIST_ITEMS = 12
        const val CONTEXT_CHAR_BUDGET = 4000
        const val DEFAULT_CONTEXT_TOKENS = 2_200
        const val MAX_OTHER_CHUNKS_WITH_DATE = 2
        const val DEFAULT_PER_FILE_LIMIT = 2
    }
}
