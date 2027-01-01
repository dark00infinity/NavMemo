package com.memoryvault.app.ml.rag

import android.content.Context
import android.util.Log
import com.memoryvault.app.R
import com.memoryvault.app.core.common.ui.PlatformFormats
import com.memoryvault.app.core.data.prefs.SettingsDataStore
import com.memoryvault.app.core.domain.model.SavedListing
import com.memoryvault.app.core.domain.repository.ModelRepository
import com.memoryvault.app.ml.facts.AskedRoute
import com.memoryvault.app.ml.facts.RouteReader
import com.memoryvault.app.ml.llm.LiteRtGenerator
import com.memoryvault.app.ml.llm.OutputConstraint
import com.memoryvault.app.ml.llm.TextGenerator
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * LLM inference abstraction. Supports streaming token generation.
 * When the model is loaded it runs on the on-device LiteRT-LM runtime (GPU, or CPU when the GPU cannot be used); otherwise it answers with
 * the best matching sentence from the retrieved text, so the app works before the download.
 */
interface LlmProvider {
    /** What the app shows when nothing in the saved items answers the question. */
    val notFoundMessage: String

    fun generateStream(request: AnswerRequest): Flow<String>

    /** Whether the model wrote the last answer of [generateStream], not a passage copied from the saved text. */
    val lastAnswerWrittenByModel: Boolean get() = false
    suspend fun isModelLoaded(): Boolean
    suspend fun loadModel(path: String): Boolean
    fun stopGeneration()
}

@Singleton
class LlmService @Inject constructor(
    @ApplicationContext private val context: Context,
    private val modelRepository: ModelRepository,
    private val settingsDataStore: SettingsDataStore,
) : LlmProvider, QueryExpander, ImageCaptioner, RouteReader {

    @Volatile
    private var isLoaded = false

    @Volatile
    private var loadedModelPath: String? = null

    @Volatile
    private var stopRequested = false

    @Volatile
    override var lastAnswerWrittenByModel = false
        private set

    /**
     * For finding where text is lost on its way to the screen: called with a stage ("raw", "filtered", "model", "detector",
     * "answer", "verifier", "typed") and the text at that stage. Null in the app; the quality harness sets it with -e trace on.
     */
    @Volatile
    var streamTrace: ((String, String) -> Unit)? = null

    // Serialises native calls: the Search quick-answer and the chat flow share one engine.
    // stopGeneration() deliberately does NOT take this lock so it can interrupt a running call.
    private val engineMutex = Mutex()

    /**
     * Tells "what did I save last week" (the list is the answer) from "which movie did I watch
     * last week" (it is not). Only asked for questions about a period that matched nothing by
     * content, and only when the model is already loaded, so it never delays a plain list.
     */
    override suspend fun asksOnlyForList(question: String): Boolean {
        if (!isLoaded) return true
        val prompt = "Decide what kind of question this is.\n" +
            "LIST: it asks which items were saved, uploaded or added in a period of time, and a list of items answers it.\n" +
            "OTHER: it asks about something specific, such as a topic, a person, an amount, a colour or a kind of content.\n" +
            "Examples:\n" +
            "\"what did I add on Monday\" is LIST\n" +
            "\"which song did I listen to last week\" is OTHER\n" +
            "\"anything saved last month\" is LIST\n" +
            "\"who did I call on Tuesday\" is OTHER\n" +
            "\"show what I uploaded two days ago\" is LIST\n" +
            "\"which restaurant did I visit last month\" is OTHER\n" +
            "\"how much was the receipt I saved on Friday\" is OTHER\n" +
            "Question: \"${question.trim()}\" is"
        val reply = complete(prompt, LIST_INTENT_TOKENS, greedy = greedyJudgements, constraint = constraint("(LIST|OTHER)")) ?: return true
        return !reply.trim().startsWith("OTHER", ignoreCase = true)
    }

    /** See [RouteReader]: one short greedy call, whose reply only counts where it repeats a name of [places]. */
    override suspend fun readRoute(question: String, places: List<String>): AskedRoute? {
        if (places.isEmpty() || !ensureModelLoaded()) return null
        val prompt = "A question is about a journey. Say where the journey starts and where it ends.\n" +
            "Use only names from this list: ${places.joinToString(", ") { PromptText.sanitize(it) }}. Write NONE for an end the question does not give.\n" +
            "Examples:\n" +
            "\"pune jaane wali ticket\" is FROM=NONE; TO=Pune\n" +
            "\"when do I leave Pune\" is FROM=Pune; TO=NONE\n" +
            "\"pune se goa ki train\" is FROM=Pune; TO=Goa\n" +
            "\"my Goa trip\" is FROM=NONE; TO=Goa\n" +
            "Question: \"${PromptText.sanitize(question.trim())}\" is"
        val reply = complete(prompt, ROUTE_TOKENS, greedy = true) ?: return null
        return RouteReader.parse(reply, places)
    }

    /**
     * Tells "which bills are due this week" (a list of items) from "what is my wifi password" (one fact). Asked once per
     * question with a few examples and read from the first word of the reply.
     */
    override suspend fun asksForSeveral(question: String): Boolean {
        if (!isLoaded) return false
        val prompt = "Decide whether a question asks for one thing or for a list of several things.\n" +
            "ONE: the answer is a single fact.\n" +
            "MANY: the answer is a list of the items that match.\n" +
            "Examples:\n" +
            "\"what is my wifi password\" is ONE\n" +
            "\"which bills are due this week\" is MANY\n" +
            "\"when is my doctor appointment\" is ONE\n" +
            "\"list my insurance policies\" is MANY\n" +
            "\"how much is the rent\" is ONE\n" +
            "\"what is due tomorrow\" is MANY\n" +
            "\"who is my landlord\" is ONE\n" +
            "\"what appointments do I have\" is MANY\n" +
            "Question: \"${question.trim()}\" is"
        val reply = complete(prompt, SEVERAL_INTENT_TOKENS, greedy = greedyJudgements, constraint = constraint("(ONE|MANY)")) ?: return false
        return reply.trim().startsWith("MANY", ignoreCase = true)
    }

    /**
     * Whether one retrieved item is one of the things a question asks for. A failed call counts as a yes, so an item is
     * never dropped because the model could not be asked.
     */
    private suspend fun isOneOfThem(question: String, itemText: String, datesChecked: Boolean): Boolean {
        val prompt = "Decide whether an item is one of the things a question asks for.\n" +
            (if (datesChecked) "The items were already checked to fall in the period the question names: judge only the kind of thing asked for.\n" else "") +
            "Examples:\n" +
            "Question: \"which bills are due this week\" Item: \"Water bill. Amount Rs 420. Due 28 October.\" Answer: YES\n" +
            "Question: \"which bills are due this week\" Item: \"Doctor appointment on 28 October at 4 PM.\" Answer: NO\n" +
            "Question: \"what do I have tomorrow\" Item: \"Dentist appointment tomorrow at 9 AM.\" Answer: YES\n" +
            "Question: \"list my insurance policies\" Item: \"Gym membership expires in March.\" Answer: NO\n" +
            "Question: \"${question.trim()}\" Item: \"${itemText.trim().replace('\n', ' ').take(SET_ITEM_CHARS)}\" Answer:"
        val reply = complete(prompt, SET_VERDICT_TOKENS, greedy = greedyJudgements, constraint = constraint("(YES|NO)")) ?: return true
        return !reply.trim().startsWith("NO", ignoreCase = true)
    }

    /** The matching items as a list, built from the saved text itself; null when the question cannot be treated as a list. */
    private suspend fun listOfMatches(request: AnswerRequest): String? {
        val items = request.chunks.distinctBy { it.fileId }.take(MAX_SET_ITEMS)
        if (items.size < 2) return null
        val matching = items.filter { isOneOfThem(request.question, it.text, request.datesChecked) }
        if (matching.isEmpty()) return notFoundMessage
        val lines = matching.joinToString("\n") { chunk ->
            context.getString(
                R.string.answer_set_line,
                request.itemNames[chunk.fileId] ?: chunk.fileId,
                chunk.text.trim().replace('\n', ' ').take(SET_LINE_CHARS),
            )
        }
        return context.getString(R.string.answer_set_header, matching.size) + "\n" + lines
    }

    /**
     * Whether the one-word judgements (list or not, one or many, is this item one of them) are answered under a format
     * the runtime enforces, so that the reply can only be one of the allowed words. Off in the app until a quality run
     * shows it is no worse; on only to measure it (harness argument `-e constrain on`).
     */
    @Volatile
    var constrainedJudgements: Boolean = false

    /** Whether the one-word judgements take the most likely token (patch 05 / M6). Off only to measure what it changed (`-e greedy off`). */
    @Volatile
    var greedyJudgements: Boolean = true

    /** Whether an answer's values are checked against the saved text only (patch 01 / H1), not the whole prompt. Off only to measure (`-e evidence prompt`). */
    @Volatile
    var verifyEvidenceOnly: Boolean = true

    /**
     * Whether a number the model garbled while copying is repaired to the value of the saved text it was meant to be
     * (ValueSnapper) before the answer is checked. Off until it has been measured (harness: -e snap on).
     */
    @Volatile
    var snapValues: Boolean = false

    /** Groups the amounts of an answer again in the phone's way (see PromptBuilder.ungroupAmounts). Off in the app; -e ungroup on. */
    @Volatile
    var regroupAmounts: Boolean = false

    /**
     * Whether an answer is labelled "found" or "possibly, please check" (see [SlotCheck]). Off until a quality run shows that
     * it catches wrong answers without turning right ones into "check"; on only to measure it (`-e levels on`).
     */
    @Volatile
    var answerLevels: Boolean = false

    /**
     * The kind of value [question] asks for, from one short greedy call. [Slot.OTHER] when no model is loaded or the call
     * fails, which the check treats as "not checked".
     */
    suspend fun askedSlot(question: String): Slot {
        if (!isLoaded) return Slot.OTHER
        val prompt = "Decide what kind of value a question asks for.\n" +
            "AMOUNT: a price, a payment or another sum of money.\n" +
            "DATE: a day, a date or a deadline.\n" +
            "NUMBER: a quantity or a count that is not money.\n" +
            "ID: a reference, account, policy, phone or serial number.\n" +
            "PERSON: a name of a person.\n" +
            "PLACE: a name of a place or an address.\n" +
            "OTHER: anything else.\n" +
            "Examples:\n" +
            "\"how much is the rent\" is AMOUNT\n" +
            "\"when is my passport valid till\" is DATE\n" +
            "\"what is my policy number\" is ID\n" +
            "\"who is my landlord\" is PERSON\n" +
            "\"where is the party\" is PLACE\n" +
            "\"how many kids are invited\" is NUMBER\n" +
            "\"what is the wifi network called\" is OTHER\n" +
            "Question: \"${question.trim()}\" is"
        return SlotCheck.parse(complete(prompt, SLOT_TOKENS, greedy = greedyJudgements, constraint = constraint("(AMOUNT|DATE|NUMBER|ID|PERSON|PLACE|OTHER)")))
    }

    private fun constraint(pattern: String): OutputConstraint? =
        if (constrainedJudgements) OutputConstraint.Regex(pattern) else null

    // The model runs on LiteRT-LM (GPU, or CPU when the GPU cannot be used).
    private val liteRt: LiteRtGenerator by lazy { LiteRtGenerator(context) }

    @Volatile
    private var active: TextGenerator? = null

    /** The phone's memory class; replaced in tests. */
    @androidx.annotation.VisibleForTesting
    internal var ramTier: () -> com.memoryvault.app.ml.model.DeviceSupport.Tier = { com.memoryvault.app.ml.model.DeviceSupport.tier(context) }

    /** True when the model is worth loading while the person is still typing: only on phones with plenty of memory. */
    fun keepsModelWarm(): Boolean = ramTier() == com.memoryvault.app.ml.model.DeviceSupport.Tier.WARM

    private val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Default)
    private var idleUnload: kotlinx.coroutines.Job? = null

    /** How long the model stays loaded after its last use on a phone that does not keep it warm. */
    @androidx.annotation.VisibleForTesting
    internal var idleUnloadMillis: Long = IDLE_UNLOAD_MILLIS

    /** Restarts the idle timer. On phones that keep the model warm nothing is scheduled. */
    private fun touch() {
        idleUnload?.cancel()
        if (ramTier() == com.memoryvault.app.ml.model.DeviceSupport.Tier.WARM) return
        idleUnload = scope.launch {
            kotlinx.coroutines.delay(idleUnloadMillis)
            unloadModel()
        }
    }

    /**
     * The system is running short of memory: free the model (it loads again at the next question). Waits for an answer that
     * is being written, because freeing the model under it would end the answer.
     */
    suspend fun onMemoryPressure() {
        if (active != null) unloadModel()
    }

    /** Replaces the real runtimes, for tests with a fake model. */
    @androidx.annotation.VisibleForTesting
    internal var generatorOverride: TextGenerator? = null

    /** How long to wait for a model before giving up on it (see [GenerationWatchdog]); tests make it short. */
    @androidx.annotation.VisibleForTesting
    internal var limitsFor: (TextGenerator) -> WatchdogLimits = { generator ->
        WatchdogLimits.forRuntime(gpu = (generator as? LiteRtGenerator)?.backendInUse == "gpu")
    }

    private fun generatorFor(path: String): TextGenerator =
        generatorOverride ?: liteRt

    override val notFoundMessage: String
        get() = context.getString(R.string.answer_not_found)

    override fun generateStream(request: AnswerRequest): Flow<String> = flow {
        stopRequested = false
        lastAnswerWrittenByModel = false
        val sanitizer = ResponseSanitizer()
        request.listing?.let { listing ->
            // Read straight from the database, no model needed.
            typed(listingText(listing), sanitizer)
            return@flow
        }
        ensureModelLoaded()
        if (isLoaded && request.several) {
            // A list: every retrieved item is judged on its own, and the answer is built from the items' text, so it
            // names all of them and nothing that is not saved.
            val list = listOfMatches(request)
            if (list != null) {
                typed(list, sanitizer)
                return@flow
            }
        }
        if (isLoaded) {
            // The whole answer is read before any of it is shown, so that the values in it can be
            // checked against the text the model was given. Answers are short and most of the wait
            // is the model reading the context, so the difference to streaming is small.
            val detector = NoAnswerDetector()
            val answer = StringBuilder()
            try {
                engineMutex.withLock {
                    generateWithModel(request.prompt, ANSWER_TOKENS).collect { token ->
                        if (stopRequested) return@collect
                        streamTrace?.invoke("model", token)
                        val released = detector.accept(token)
                        streamTrace?.invoke("detector", released)
                        answer.append(released)
                    }
                }
            } catch (e: GenerationStalledException) {
                // The model was stopped; show what the saved text says instead of making the person wait for ever.
                Log.w(TAG, "The model stalled: ${e.message}")
                typed(tookTooLong(request), sanitizer)
                return@flow
            }
            answer.append(detector.finish())
            streamTrace?.invoke("answer", answer.toString())
            when {
                detector.matched -> emit(notFoundMessage)
                stopRequested -> if (answer.isNotEmpty()) {
                    lastAnswerWrittenByModel = true
                    emit(sanitizer.clean(answer.toString()))
                }
                else -> {
                    // Checked against the saved text only: the instructions' worked examples and today's date are not evidence.
                    val evidence = if (verifyEvidenceOnly) request.evidence.ifBlank { AnswerVerifier.evidenceIn(request.prompt) } else request.prompt
                    var shownText = answer.toString()
                    var unsupported = AnswerVerifier.unsupportedValues(shownText, evidence)
                    if (unsupported.isNotEmpty() && snapValues) {
                        // A number the model garbled while copying (see ValueSnapper): used only if the repaired answer passes the same check.
                        val repaired = ValueSnapper.snap(shownText, evidence)
                        if (repaired.replacements.isNotEmpty() && AnswerVerifier.unsupportedValues(repaired.text, evidence).isEmpty()) {
                            streamTrace?.invoke("snapped", repaired.replacements.joinToString { "${it.first} -> ${it.second}" })
                            shownText = repaired.text
                            unsupported = emptyList()
                        }
                    }
                    streamTrace?.invoke("verifier", if (unsupported.isEmpty()) "accepted" else "rejected, values not in the evidence: $unsupported")
                    if (unsupported.isEmpty()) {
                        // The model read the amounts without grouping (PromptBuilder.ungroupAmounts): group them again for the person.
                        if (regroupAmounts) shownText = AmountGrouping.regroup(shownText, evidence, context.resources.configuration.locales[0])
                        lastAnswerWrittenByModel = true
                        typed(shownText, sanitizer)
                    } else {
                        // A value the saved text does not contain: do not show the answer, show what the text says.
                        // The count only: the values are amounts and reference numbers from the person's items.
                        Log.w(TAG, "Answer rejected: ${unsupported.size} value(s) not in the saved text")
                        typed(extractiveAnswer(request), sanitizer)
                    }
                }
            }
        } else {
            typed(extractiveAnswer(request), sanitizer)
        }
    }

    /** What to show when the model had to be stopped: the closest text, if there is any, with the reason it is not a written answer. */
    private fun tookTooLong(request: AnswerRequest): String {
        // The best sentence if the text has one, otherwise the passage with the question's words (text read from a photo has no sentences).
        val closest = ExtractiveAnswerer.bestSentence(request.question, request.chunks)
            ?: ExtractiveAnswerer.bestPassage(request.focusWords, request.chunks)
        return if (closest == null) context.getString(R.string.answer_took_too_long_nothing)
        else context.getString(R.string.answer_took_too_long, closest)
    }

    /** The sentence or passage of the retrieved text that best covers the question, or the not-found message. */
    private fun extractiveAnswer(request: AnswerRequest): String {
        if (!isLoaded) {
            // No model to write an answer: show the passage that holds the question's words, and say why it is not a sentence.
            ExtractiveAnswerer.bestPassage(request.focusWords, request.chunks)?.let {
                return context.getString(R.string.answer_closest_text, it)
            }
        }
        val match = ExtractiveAnswerer.bestSentence(request.question, request.chunks)
            ?: ExtractiveAnswerer.bestPassage(request.focusWords, request.chunks)
        return if (match == null) notFoundMessage else context.getString(R.string.answer_from_saved_items, match)
    }

    /** Word by word, for a typing effect. */
    private suspend fun kotlinx.coroutines.flow.FlowCollector<String>.typed(text: String, sanitizer: ResponseSanitizer) {
        for ((index, word) in text.split(' ').withIndex()) {
            if (stopRequested) break
            val shown = sanitizer.clean(if (index == 0) word else " $word")
            streamTrace?.invoke("typed", shown)
            emit(shown)
        }
    }

    private fun listingText(listing: SavedListing): String {
        val period = PlatformFormats.period(context, listing.range)
        val names = listing.filenames
        return when {
            listing.contentNotFound && names.size == 1 ->
                context.getString(R.string.answer_saved_unmatched_one, period, names.first())
            listing.contentNotFound ->
                context.getString(R.string.answer_saved_unmatched_many, period, names.size, names.joinToString(", "))
            names.size == 1 -> context.getString(R.string.answer_saved_one, period, names.first())
            else -> context.getString(R.string.answer_saved_many, period, names.size, names.joinToString(", "))
        }
    }

    /**
     * Asks the model which words an answering document might contain. Only used for questions
     * the plain search found nothing for, so most questions never pay for it.
     */
    override suspend fun expand(question: String): List<String> {
        if (!isLoaded) return emptyList()
        val prompt = "List up to 8 single words that would appear in a saved document, note or bill that answers " +
            "this question. Reply with only the words, separated by commas.\nQuestion: $question"
        val reply = StringBuilder()
        try {
            engineMutex.withLock {
                generateWithModel(prompt, EXPANSION_TOKENS, greedy = true).collect { reply.append(it) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Query expansion failed", e)
            return emptyList()
        }
        return ExpansionParser.words(reply.toString(), question)
    }

    /**
     * One short, stateless completion for checks that are not answers to the user. Null when no
     * model is loaded or the call fails.
     */
    suspend fun complete(prompt: String, maxTokens: Int, greedy: Boolean = false, constraint: OutputConstraint? = null): String? {
        if (!isLoaded) return null
        val reply = StringBuilder()
        try {
            engineMutex.withLock {
                generateWithModel(prompt, maxTokens, greedy, constraint).collect { reply.append(it) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Completion failed", e)
            return null
        }
        return reply.toString()
    }

    override suspend fun isAvailable(): Boolean = withContext(Dispatchers.IO) {
        if (generatorOverride?.supportsVision == true) return@withContext true
        findVisionModelPath() != null
    }

    override suspend fun describe(imageBytes: ByteArray): String? =
        runVisionPrompt(imageBytes, CAPTION_PROMPT, CAPTION_TOKENS)

    override suspend fun answerImage(imageBytes: ByteArray, question: String): String? {
        val clean = question.trim()
        if (clean.isEmpty()) return null
        val prompt = buildString {
            append("Answer the user's question using ONLY what is clearly visible in this image. ")
            append("Reply in one concise sentence that starts with \"The\" and describes what the image shows. ")
            append("If the answer is not visible, reply exactly ${NoAnswerDetector.NO_ANSWER_MARKER}.\n\n")
            append("Question: $clean")
        }
        val raw = runVisionPrompt(imageBytes, prompt, ANSWER_VISION_TOKENS) ?: return null
        if (raw.contains(NoAnswerDetector.NO_ANSWER_MARKER, ignoreCase = true)) return null
        return raw
    }

    private suspend fun runVisionPrompt(imageBytes: ByteArray, prompt: String, maxTokens: Int): String? = withContext(Dispatchers.IO) {
        if (imageBytes.isEmpty()) return@withContext null
        val prepared = ImageCaptioning.prepareVisionBytes(imageBytes) ?: return@withContext null
        val visionPath = if (generatorOverride?.supportsVision == true) null else findVisionModelPath()
        if (generatorOverride?.supportsVision != true && visionPath == null) return@withContext null

        val reply = StringBuilder()
        try {
            engineMutex.withLock {
                val generator = if (generatorOverride?.supportsVision == true) {
                    generatorOverride!!
                } else {
                    val targetPath = visionPath!!
                    if (active?.isLoaded != true || loadedModelPath != targetPath || active?.supportsVision != true) {
                        val reloadStart = System.currentTimeMillis()
                        val hadTextEngine = active?.isLoaded == true
                        runCatching { active?.unload() }
                        active = null
                        loadedModelPath = null
                        isLoaded = false
                        val gen = generatorFor(targetPath)
                        if (!gen.load(targetPath, withVision = true)) return@withLock null
                        active = gen
                        loadedModelPath = targetPath
                        isLoaded = true
                        Log.i(TAG, "Vision engine ready in ${System.currentTimeMillis() - reloadStart} ms (reloadedFromText=$hadTextEngine)")
                    }
                    active!!
                }
                if (!generator.supportsVision) return@withLock null
                idleUnload?.cancel()
                try {
                    generator.describeImage(CAPTION_SYSTEM_PROMPT, prepared, prompt, maxTokens)
                        .withWatchdog(limitsFor(generator)) { generator.stop() }
                        .collect { raw ->
                            val txt = raw.replace("<end_of_turn>", "").replace("<eos>", "")
                            if (txt.isNotEmpty()) reply.append(txt)
                        }
                } finally {
                    touch()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Image vision failed: ${e.message}")
            return@withContext null
        }
        reply.toString().trim().takeIf { it.isNotEmpty() }
    }

    private fun findVisionModelPath(): String? {
        val dir = java.io.File(context.filesDir, "models")
        if (!dir.exists()) return null
        // Prefer the full multimodal Gemma 4 E2B file when present on disk.
        val preferred = java.io.File(dir, "${com.memoryvault.app.core.data.repository.ModelCatalog.GEMMA_ID}.${TextGenerator.LITERT_EXTENSION}")
        if (preferred.exists() && LiteRtGenerator.supportsVision(preferred.absolutePath)) return preferred.absolutePath
        return dir.listFiles { f -> f.extension.equals(TextGenerator.LITERT_EXTENSION, ignoreCase = true) }
            ?.sortedBy { it.name }
            ?.firstOrNull { LiteRtGenerator.supportsVision(it.absolutePath) }
            ?.absolutePath
    }

    override suspend fun isModelLoaded(): Boolean = active?.isLoaded == true

    override suspend fun loadModel(path: String): Boolean = withContext(Dispatchers.IO) {
        engineMutex.withLock {
            // A warm-up and a question can race here; the second caller finds it loaded.
            if (active?.isLoaded == true && (loadedModelPath == null || loadedModelPath == path)) {
                isLoaded = true
                return@withLock true
            }
            if (active?.isLoaded == true && loadedModelPath != path) {
                runCatching { active?.unload() }
                active = null
                loadedModelPath = null
            }
            isLoaded = false
            val generator = generatorFor(path)
            try {
                isLoaded = generator.load(path)
                if (isLoaded) {
                    active = generator
                    loadedModelPath = path
                }
                if ((generator as? LiteRtGenerator)?.gpuFileFailed == true) onGpuFileFailed?.invoke()
                if (isLoaded && (generator as? LiteRtGenerator)?.backendInUse == "gpu" && com.memoryvault.app.core.data.repository.ModelCatalog.isGpuOnly(path)) onGpuFileReady?.invoke()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Model load failed", e)
            }
            isLoaded
        }
    }

    suspend fun unloadModel() = withContext(Dispatchers.IO) {
        engineMutex.withLock {
            runCatching { active?.unload() }
            active = null
            loadedModelPath = null
            isLoaded = false
        }
    }

    /** Called when the GPU-only model file could not start (AiModelManager then offers the choices). */
    @Volatile
    var onGpuFileFailed: (() -> Unit)? = null

    /** Called when the GPU-only model successfully starts after an earlier failure. */
    @Volatile
    var onGpuFileReady: (() -> Unit)? = null

    /** Debug builds only, see [LiteRtGenerator.simulatesGpuFailure]. */
    fun simulatesGpuFailure(): Boolean = liteRt.simulatesGpuFailure()

    suspend fun setSimulateGpuFailure(on: Boolean) {
        unloadModel()
        liteRt.setSimulateGpuFailure(on)
    }

    /** Lets the next model load try the GPU again, even if it failed on this phone before. */
    suspend fun retryGpu() {
        unloadModel()
        liteRt.forgetGpuFailures()
    }

    override fun stopGeneration() {
        stopRequested = true
        active?.stop()
    }

    suspend fun ensureModelLoaded(): Boolean = withContext(Dispatchers.IO) {
        val activeModelId = settingsDataStore.activeModelId.first()
        val model = activeModelId?.let { modelRepository.getModelById(it) }
        val targetPath = model?.localPath.orEmpty()
        if (active?.isLoaded == true && (targetPath.isEmpty() || loadedModelPath == targetPath)) {
            isLoaded = true
            return@withContext true
        }
        if (targetPath.isNotEmpty()) {
            isLoaded = loadModel(targetPath)
        }
        isLoaded
    }

    /** Prepare answers in the background; on smaller phones the existing idle timer frees the model. */
    suspend fun prepareModel() {
        if (ensureModelLoaded()) touch()
    }

    /**
     * Streams text from the loaded model. Every call is stateless: earlier questions never leak
     * into this one. Caller must hold [engineMutex].
     */
    private fun generateWithModel(prompt: String, maxTokens: Int, greedy: Boolean = false, constraint: OutputConstraint? = null): Flow<String> = flow {
        val generator = active ?: return@flow
        // The idle timer runs from the end of the last use.
        idleUnload?.cancel()
        try {
            generator.generate(SYSTEM_PROMPT, prompt.trim(), maxTokens, greedy, constraint)
                .withWatchdog(limitsFor(generator)) { generator.stop() }
                .collect { raw ->
                    streamTrace?.invoke("raw", raw)
                    val txt = raw.replace("<end_of_turn>", "").replace("<eos>", "")
                    streamTrace?.invoke("filtered", txt)
                    if (txt.isNotEmpty()) emit(txt)
                }
        } catch (e: CancellationException) {
            throw e
        } catch (e: GenerationStalledException) {
            // The model stays loaded: one slow answer does not mean it is broken. The caller decides what to show.
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Generation failed", e)
            // A prompt over the context window says nothing about the model: keep it loaded for the next question.
            if (e.message?.contains("too long", ignoreCase = true) != true) {
                runCatching { generator.unload() }
                active = null
                isLoaded = false
            }
            emit("\n" + context.getString(R.string.error_answer_failed))
        } finally {
            touch()
        }
    }

    private companion object {
        const val TAG = "LlmService"
        const val IDLE_UNLOAD_MILLIS = 3 * 60 * 1000L
        const val ANSWER_TOKENS = 1024
        const val EXPANSION_TOKENS = 48
        const val LIST_INTENT_TOKENS = 3
        const val SEVERAL_INTENT_TOKENS = 3
        const val SET_VERDICT_TOKENS = 3
        const val SLOT_TOKENS = 4
        const val ROUTE_TOKENS = 32
        const val CAPTION_TOKENS = 140
        const val ANSWER_VISION_TOKENS = 160
        const val MAX_SET_ITEMS = 12
        const val SET_ITEM_CHARS = 300
        const val SET_LINE_CHARS = 160
        const val SYSTEM_PROMPT =
            "You are NavMemo, a private memory assistant."
        const val CAPTION_SYSTEM_PROMPT =
            "Describe images concisely and accurately using only what is clearly visible."
        const val CAPTION_PROMPT =
            "Describe this image in 2-3 plain sentences for personal search: state who or what is in it, clothing/colors, visible objects, setting/landmark, and any readable text. Do not guess names you cannot verify."
    }
}
