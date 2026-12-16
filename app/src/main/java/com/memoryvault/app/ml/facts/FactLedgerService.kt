package com.memoryvault.app.ml.facts

import android.content.Context
import com.memoryvault.app.core.common.date.DateResolver
import com.memoryvault.app.core.data.room.FactDao
import com.memoryvault.app.core.data.room.FactEntity
import com.memoryvault.app.core.domain.model.MemoryItem
import com.memoryvault.app.core.domain.model.MemoryStatus
import com.memoryvault.app.ml.rag.LlmService
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Coordinates pointer-constrained structured extraction ([FactExtractor] when the 2B model is
 * loaded, paired with deterministic label classification for fast background ingest) and writes
 * versioned facts into the bitemporal [FactStore].
 */
@Singleton
class FactLedgerService @Inject constructor(
    @ApplicationContext private val context: Context,
    private val dateResolver: DateResolver,
    private val factStore: FactStore,
    private val factDao: FactDao,
    private val llmService: LlmService,
) {
    private val candidateExtractor = CandidateExtractor(dateResolver)
    private val prefs by lazy { context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }

    suspend fun indexMemory(
        memoryId: String,
        text: String,
        capturedMillis: Long,
        useLlm: Boolean = false,
    ): List<FactEntity> = withContext(Dispatchers.IO) {
        val stored = readFacts(memoryId, text, capturedMillis, useLlm)
        markRead(memoryId, text)
        stored
    }

    private suspend fun readFacts(memoryId: String, text: String, capturedMillis: Long, useLlm: Boolean): List<FactEntity> {
        if (text.isBlank()) {
            factDao.deleteForMemory(memoryId)
            return emptyList()
        }
        val candidates = candidateExtractor.extract(text, capturedMillis)
        val llmResult = if (useLlm && llmService.isModelLoaded() && candidates.isNotEmpty()) {
            val extractor = FactExtractor(candidateExtractor) { prompt, constraint ->
                llmService.complete(prompt, maxTokens = 256, greedy = true, constraint = constraint)
            }
            runCatching { extractor.extract(text, capturedMillis) }.getOrNull()
        } else {
            null
        }

        val deterministic = classifyByContext(text, candidates)
        val docType = llmResult?.docType?.takeIf { it != "other" } ?: deterministic.docType
        val mergedFacts = if (llmResult != null && llmResult.facts.isNotEmpty()) {
            val existingIds = llmResult.facts.map { it.candidate.id }.toHashSet()
            llmResult.facts + deterministic.facts.filter { it.candidate.id !in existingIds }
        } else {
            deterministic.facts
        }
        if (mergedFacts.isEmpty()) {
            factDao.deleteForMemory(memoryId)
            return emptyList()
        }

        val docMillis = resolvedDocumentMillis(mergedFacts, capturedMillis)
        return factStore.replace(memoryId, docType, docMillis, mergedFacts, System.currentTimeMillis())
    }

    private fun markRead(memoryId: String, text: String) {
        prefs.edit().putBoolean(attemptKey(memoryId, text.length), true).apply()
    }

    /** Reads the facts of existing READY memories that this version of the rules ([LEDGER_VERSION]) has not read yet. */
    suspend fun backfillMissingFacts(memories: List<MemoryItem>, maxPerRun: Int = MAX_BACKFILL_PER_RUN) =
        withContext(Dispatchers.IO) {
            forgetOlderVersions()
            val pending = memories.asSequence()
                .filter { it.status == MemoryStatus.READY }
                .map { mem ->
                    val text = listOf(mem.ocrText, mem.extractedText, mem.userNote)
                        .filter { it.isNotBlank() }
                        .joinToString("\n\n")
                    mem to text
                }
                .filter { (mem, text) ->
                    text.isNotBlank() && !prefs.getBoolean(attemptKey(mem.id, text.length), false)
                }
                .take(maxPerRun)
                .toList()
            for ((mem, text) in pending) {
                val docMillis = mem.capturedDate.takeIf { it > 0L } ?: mem.uploadDate
                try {
                    indexMemory(mem.id, text, docMillis, useLlm = false)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // One item that cannot be read must not keep the rest waiting at every start.
                    markRead(mem.id, text)
                }
            }
        }

    /** Drops the marks of earlier rule versions, which would otherwise pile up, one per item and version. */
    private fun forgetOlderVersions() {
        val old = prefs.all.keys.filter { !it.startsWith("v$LEDGER_VERSION:") }
        if (old.isNotEmpty()) prefs.edit().apply { old.forEach(::remove) }.apply()
    }

    internal fun classifyByContext(text: String, candidates: List<Candidate>): Classification {
        val docType = detectDocType(text)
        val facts = ArrayList<ExtractedFact>()
        for (c in candidates) {
            val role = roleFor(text, c, docType)
            if (role != null) {
                facts.add(ExtractedFact(role, c))
            }
        }
        if (facts.none { it.role == "amount_paid" || it.role == "amount_due" } &&
            (docType == "bill" || docType == "receipt")
        ) {
            extractFallbackPaymentAmount(text, candidates)?.let { facts.add(it) }
        }
        if (docType == "ticket") facts.addAll(tripFacts(text, (candidates.maxOfOrNull { it.id } ?: 0) + 2))
        return Classification(docType, facts)
    }

    /** Where a ticket's journey starts and ends, how it is made and who travels (see [TripParser]). */
    private fun tripFacts(text: String, firstId: Int): List<ExtractedFact> {
        val trip = TripParser.parse(text)
        var id = firstId
        fun fact(role: String, span: TextSpan) =
            ExtractedFact(role, Candidate(id++, CandidateKind.IDENTIFIER, span.text, span.start, span.end))
        return buildList {
            trip.mode?.let { add(fact(ROLE_TRAVEL_MODE, TextSpan(it, 0, 0))) }
            trip.origin?.let { add(fact(ROLE_ORIGIN, it)) }
            trip.destination?.let { add(fact(ROLE_DESTINATION, it)) }
            trip.passengers.forEach { add(fact(ROLE_PASSENGER, it)) }
        }
    }

    /**
     * Recovers payment amounts from UPI / GPay screenshots where ML Kit drops the hero currency glyph
     * (e.g. `842.15\nCompleted` or `78,250\nPaid`), strictly when accompanied by completed/paid markers.
     */
    private fun extractFallbackPaymentAmount(
        text: String,
        existingCandidates: List<Candidate>,
    ): ExtractedFact? {
        val paymentContext = Regex("""(?<![A-Za-z0-9])(?:completed|paid|payment\s+to)(?![A-Za-z0-9])""", RegexOption.IGNORE_CASE)
        if (!paymentContext.containsMatchIn(text)) return null
        val occupied = existingCandidates.map { it.start until it.end }
        val nextId = (existingCandidates.maxOfOrNull { it.id } ?: 0) + 1
        for (m in UNPREFIXED_AMOUNT_REGEX.findAll(text)) {
            val r = m.range
            if (occupied.any { it.first <= r.last && r.first <= it.last }) continue
            val ctxStart = maxOf(0, r.first - 48)
            val ctxEnd = minOf(text.length, r.last + 48)
            val window = text.substring(ctxStart, ctxEnd)
            if (!paymentContext.containsMatchIn(window)) continue
            val minor = CandidateExtractor.minorUnits(m.value) ?: continue
            if (minor <= 0L) continue
            return ExtractedFact(
                role = "amount_paid",
                candidate = Candidate(nextId, CandidateKind.AMOUNT, m.value, r.first, r.last + 1, minor),
            )
        }
        return null
    }

    internal data class Classification(val docType: String, val facts: List<ExtractedFact>)

    private fun resolvedDocumentMillis(facts: List<ExtractedFact>, fallbackMillis: Long): Long {
        val preferred = facts.firstOrNull { it.role == "issue_date" }?.candidate?.normalized
            ?: facts.firstOrNull { it.role == "start_time" }?.candidate?.normalized
            ?: facts.firstOrNull { it.role == "due_date" }?.candidate?.normalized
        return preferred ?: fallbackMillis
    }

    private fun detectDocType(text: String): String = when {
        MEDICAL_REGEX.containsMatchIn(text) -> "medical"
        TICKET_REGEX.containsMatchIn(text) -> "ticket"
        POLICY_REGEX.containsMatchIn(text) -> "policy"
        WARRANTY_REGEX.containsMatchIn(text) -> "warranty"
        BILL_REGEX.containsMatchIn(text) -> "bill"
        RECEIPT_REGEX.containsMatchIn(text) -> "receipt"
        APPOINTMENT_REGEX.containsMatchIn(text) -> "appointment"
        BANK_REGEX.containsMatchIn(text) -> "bank"
        ID_REGEX.containsMatchIn(text) -> "id_document"
        else -> "note"
    }

    private fun roleFor(text: String, c: Candidate, docType: String): String? {
        val lineStart = text.lastIndexOf('\n', (c.start - 1).coerceAtLeast(0)).let { if (it < 0) 0 else it + 1 }
        val prevLineStart = if (lineStart > 1) {
            text.lastIndexOf('\n', (lineStart - 2).coerceAtLeast(0)).let { if (it < 0) 0 else it + 1 }
        } else {
            lineStart
        }
        val windowStart = maxOf(prevLineStart, c.start - 56)
        val windowEnd = minOf(text.length, c.end + 28)
        val ctx = text.substring(windowStart, windowEnd)
        val before = text.substring(windowStart, c.start)

        return when (c.kind) {
            CandidateKind.EMAIL -> "email"
            CandidateKind.PHONE -> identifierRoleFromLabel(before) ?: "phone"
            CandidateKind.DATE -> when {
                DUE_DATE_REGEX.containsMatchIn(before) -> "due_date"
                EXPIRY_DATE_REGEX.containsMatchIn(before) -> "expiry_date"
                docType == "ticket" || START_TICKET_REGEX.containsMatchIn(before) -> "start_time"
                docType == "appointment" || START_APPT_REGEX.containsMatchIn(before) -> "start_time"
                ISSUE_DATE_BEFORE_REGEX.containsMatchIn(before) || ISSUE_DATE_CTX_REGEX.containsMatchIn(ctx) -> "issue_date"
                else -> null
            }
            CandidateKind.AMOUNT -> when {
                AMOUNT_DUE_CTX_REGEX.containsMatchIn(ctx) || AMOUNT_DUE_BEFORE_REGEX.containsMatchIn(before) -> "amount_due"
                AMOUNT_PAID_CTX_REGEX.containsMatchIn(ctx) -> "amount_paid"
                AMOUNT_TOTAL_BEFORE_REGEX.containsMatchIn(before) -> if (docType == "receipt") "amount_paid" else "amount_due"
                else -> null
            }
            // "KALKA SHTBDI EX (12005)" is the number of the train: every trip on it has the same one.
            CandidateKind.IDENTIFIER -> if (docType == "ticket" && before.endsWith("(")) null else identifierRoleFromLabel(before)
            CandidateKind.QUANTITY -> null
        }
    }

    private fun identifierRoleFromLabel(before: String): String? = when {
        POLICY_ROLE_REGEX.containsMatchIn(before) -> "policy_number"
        ACCOUNT_ROLE_REGEX.containsMatchIn(before) -> "account_number"
        REF_ROLE_REGEX.containsMatchIn(before) -> "reference_number"
        else -> null
    }

    private fun attemptKey(memoryId: String, length: Int): String = "v$LEDGER_VERSION:$memoryId:$length"

    companion object {
        const val ROLE_TRAVEL_MODE = "travel_mode"
        const val ROLE_ORIGIN = "origin"
        const val ROLE_DESTINATION = "destination"
        const val ROLE_PASSENGER = "passenger"

        /** Raise it when the rules find more than they did: saved items are then read once more. */
        private const val LEDGER_VERSION = 5
        private const val PREFS_NAME = "fact_ledger_backfill"

        /** The rules are plain code, a few milliseconds an item. */
        private const val MAX_BACKFILL_PER_RUN = 500

        private fun termsRegex(vararg terms: String): Regex {
            val pattern = terms
                .sortedByDescending { it.length }
                .joinToString("|") { Regex.escape(it) }
            return Regex("(?<![A-Za-z0-9])(?:$pattern)(?![A-Za-z0-9])", RegexOption.IGNORE_CASE)
        }

        private val MEDICAL_REGEX = termsRegex("prescription", "uhid", "doctor", "dr.", "clinic", "hospital", "tablet", "medical centre")
        private val TICKET_REGEX = termsRegex("pnr", "irctc", "boarding", "flight", "shatabdi", "shatabadi", "shtbdi", "vandebharat", "indigo", "train", "bus", "ticket details")
        private val POLICY_REGEX = termsRegex("policy no", "policy number", "insurance", "sum insured", "insurer")
        private val WARRANTY_REGEX = termsRegex("warranty", "serial no", "guarantee")
        private val BILL_REGEX = termsRegex("bill number", "bill date", "due date", "electricity", "indraprastha gas", "igl", "water bill", "invoice")
        private val RECEIPT_REGEX = termsRegex("subtotal", "grand total", "order summary", "receipt", "uber", "promotion applied")
        private val APPOINTMENT_REGEX = termsRegex("appointment", "scheduled for", "visit on")
        private val BANK_REGEX = termsRegex("ifsc", "bank statement", "account balance", "upi ref")
        private val ID_REGEX = termsRegex("passport", "driving licence", "driver license", "aadhaar", "pan card")

        private val DUE_DATE_REGEX = termsRegex("due", "pay by", "last date")
        private val EXPIRY_DATE_REGEX = termsRegex("expiry", "expires", "expired", "expiration", "valid till", "valid until", "valid thru")
        private val START_TICKET_REGEX = termsRegex("departure", "boarding", "pickup")
        private val START_APPT_REGEX = termsRegex("visit on", "appointment")
        private val ISSUE_DATE_BEFORE_REGEX = termsRegex("bill date", "issued")
        private val ISSUE_DATE_CTX_REGEX = termsRegex("paid")
        private val AMOUNT_DUE_CTX_REGEX = termsRegex("due", "payable")
        private val AMOUNT_DUE_BEFORE_REGEX = termsRegex("bill")
        private val AMOUNT_PAID_CTX_REGEX = termsRegex("paid", "completed")
        private val AMOUNT_TOTAL_BEFORE_REGEX = termsRegex("total", "price", "fare")
        private val POLICY_ROLE_REGEX = termsRegex("policy", "policy no", "policy number")
        private val ACCOUNT_ROLE_REGEX = termsRegex("account", "bp no", "bp number", "consumer")
        private val REF_ROLE_REGEX = termsRegex("pnr", "uhid", "bill no", "bill number", "booking", "transaction", "order", "invoice", "ref", "reference", "reference no", "reference number", "hip id")
        private val UNPREFIXED_AMOUNT_REGEX = Regex("""(?<![\d.])(?:\d{1,3}(?:,\d{2,3})+(?:\.\d{1,2})?|\d{1,7}\.\d{2})(?![\d.])""")
    }
}
