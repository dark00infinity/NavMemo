package com.memoryvault.app.ml.rag

import com.memoryvault.app.ml.facts.TripFinder
import com.memoryvault.app.core.common.date.DateResolver
import java.util.Currency
import java.util.Locale

/** What kind of value a question asks for. */
enum class Slot { AMOUNT, DATE, NUMBER, ID, PERSON, PLACE, OTHER }

/** How much the app stands behind an answer. */
enum class AnswerLevel {
    /** The answer holds a value of the kind asked for and that value is in the saved text. */
    FOUND,

    /** The answer is in the saved text word for word, but it does not hold a value of the kind the question asks for. */
    CHECK,

    /** The model had no answer, or its answer was not supported by the saved text. */
    NOT_FOUND,
}

/**
 * Checks, without a model, that an answer holds a value of the kind the question asked for, and that this value is in the
 * saved text. The kind comes from one short model call on the question (see [LlmService.askedSlot]); the check itself is
 * code. Only the kinds that can be recognised in text are checked: an amount, a date, a number or an identifier.
 * A person, a place or anything else cannot be told from text without a word list, so those are not checked.
 *
 * Why this exists: a small model asked for "the due date" sometimes answers with a nearby amount, and the amount is in the
 * saved text, so the value check passes. Asking what kind of value the answer should hold catches that.
 */
object SlotCheck {

    /**
     * Whether [answer] holds a value of kind [slot] that [evidence] also holds; null for a kind that is not checked.
     * [resolver] reads dates; [now] only decides the year of a date written without one.
     */
    fun supported(slot: Slot, answer: String, evidence: String, resolver: DateResolver, now: Long = System.currentTimeMillis()): Boolean? =
        when (slot) {
            Slot.AMOUNT -> amountSupported(answer, evidence)
            Slot.DATE -> dateSupported(answer, evidence, resolver, now)
            Slot.NUMBER, Slot.ID -> valueSupported(answer, evidence)
            Slot.PERSON, Slot.PLACE, Slot.OTHER -> null
        }

    /** The kind named by the model's one-word reply ("AMOUNT", "date" ...), or [Slot.OTHER] for anything else. */
    fun parse(reply: String?): Slot {
        val word = reply?.trim()?.takeWhile { it.isLetter() }?.uppercase(Locale.ROOT).orEmpty()
        return Slot.values().firstOrNull { it.name == word } ?: Slot.OTHER
    }

    /** The level shown to the person. [slotSupported] is null when the kind is not checked. */
    fun level(refused: Boolean, valuesInEvidence: Boolean, slotSupported: Boolean?): AnswerLevel = when {
        refused || !valuesInEvidence -> AnswerLevel.NOT_FOUND
        slotSupported == false -> AnswerLevel.CHECK
        else -> AnswerLevel.FOUND
    }

    /**
     * Detects non-numeric entity swaps such as answering a question about "USA" roaming with a
     * "UAE" pack: returns true when the question names an uppercase acronym (>= 3 letters) that is
     * missing from [evidence] while [answer] introduces a different acronym from the context.
     */
    fun hasConflictingAcronym(question: String, answer: String, evidence: String): Boolean {
        if (evidence.isBlank()) return false
        val qAcronyms = ACRONYM_REGEX.findAll(question)
            .map { it.value }
            .filter { it !in COMMON_ACRONYMS }
            .toList()
        if (qAcronyms.isEmpty()) return false
        val missingInEvidence = qAcronyms.any { acronym ->
            !Regex("""(?<![A-Za-z0-9])${Regex.escape(acronym)}(?![A-Za-z0-9])""", RegexOption.IGNORE_CASE)
                .containsMatchIn(evidence)
        }
        if (!missingInEvidence) return false
        val aAcronyms = ACRONYM_REGEX.findAll(answer)
            .map { it.value }
            .filter { it !in COMMON_ACRONYMS && it !in qAcronyms }
            .toList()
        return aAcronyms.isNotEmpty()
    }

    /**
     * Whether [answer] travels the other way: the question asks for something "to Chandigarh" and the answer is about
     * something "from Chandigarh" and never says "to" it, or the reverse. Only for questions about travel: a bill "from" a company
     * is paid "to" it.
     */
    fun hasConflictingDirection(question: String, answer: String): Boolean {
        if (!TripFinder.isAboutTravel(question)) return false
        fun places(text: String, way: String) = Regex("(?<![\\p{L}])$way\\s+(?:the\\s+|new\\s+)?([\\p{L}]{3,})", RegexOption.IGNORE_CASE)
            .findAll(text).map { it.groupValues[1].lowercase(Locale.ROOT) }.toSet()
        val answerTo = places(answer, "to")
        val answerFrom = places(answer, "from")
        return places(question, "to").any { it in answerFrom && it !in answerTo } ||
            places(question, "from").any { it in answerTo && it !in answerFrom }
    }

    /**
     * Zero-latency deterministic slot inference from obvious question keywords so factual
     * grounding & slot-type verification can run on every answer without waiting for a second LLM call.
     */
    fun inferSlot(question: String): Slot {
        val q = question.trim()
        return when {
            ID_SLOT_REGEX.containsMatchIn(q) -> Slot.ID
            DATE_SLOT_REGEX.containsMatchIn(q) -> Slot.DATE
            AMOUNT_SLOT_REGEX.containsMatchIn(q) -> Slot.AMOUNT
            NUMBER_SLOT_REGEX.containsMatchIn(q) -> Slot.NUMBER
            else -> Slot.OTHER
        }
    }

    private val ID_SLOT_REGEX = Regex(
        """(?<![A-Za-z0-9])(?:pnr|policy\s+number|account\s+number|bill\s+number|bp\s+number|invoice\s+number|transaction\s+id|booking\s+id|reference\s+number|ref\s+no|uhid|ifsc|gst|password|passcode|pin)(?![A-Za-z0-9])""",
        RegexOption.IGNORE_CASE,
    )
    private val DATE_SLOT_REGEX = Regex(
        """(?<![A-Za-z0-9])(?:when|what\s+date|due\s+date|expiry|expires|valid\s+till|valid\s+until|renewal\s+date|deadline)(?![A-Za-z0-9])""",
        RegexOption.IGNORE_CASE,
    )
    private val AMOUNT_SLOT_REGEX = Regex(
        """(?<![A-Za-z0-9])(?:how\s+much|price|cost|amount|fare|fee|premium|balance|salary)(?![A-Za-z0-9])""",
        RegexOption.IGNORE_CASE,
    )
    private val NUMBER_SLOT_REGEX = Regex(
        """(?<![A-Za-z0-9])(?:how\s+many|count\s+of)(?![A-Za-z0-9])""",
        RegexOption.IGNORE_CASE,
    )

    // ---- the checks ----

    private fun valueSupported(answer: String, evidence: String): Boolean {
        val context = evidence.lowercase(Locale.ROOT)
        return AnswerVerifier.exactValues(answer).any { it.lowercase(Locale.ROOT) in context }
    }

    private fun amountSupported(answer: String, evidence: String): Boolean {
        val values = AnswerVerifier.exactValues(answer)
        val markers = currencyMarkers
        // A value with a currency sign or code stuck to it ("Rs 1,284.50", "₹842", "USD 20", "20 EUR").
        val words = answer.split(Regex("\\s+")).filter { it.isNotBlank() }
        val amounts = values.filter { value ->
            val index = words.indexOfFirst { it.contains(value) }
            if (index < 0) return@filter false
            val here = words[index]
            val before = words.getOrNull(index - 1).orEmpty().trim { it in PUNCTUATION }
            val after = words.getOrNull(index + 1).orEmpty().trim { it in PUNCTUATION }
            markers.any { marker ->
                here.startsWith(marker) || here.trimEnd('.').endsWith(marker) ||
                    before == marker || before.trimEnd('.') == marker || after == marker || after.trimEnd('.') == marker
            }
        }
        // "9,600" and "9600" are the same amount.
        val context = AnswerVerifier.digitGroups(AnswerVerifier.ungrouped(evidence))
        return amounts.any { amount ->
            AnswerVerifier.digitGroups(AnswerVerifier.ungrouped(amount)).let { groups -> groups.isNotEmpty() && context.containsAll(groups) }
        }
    }

    private fun dateSupported(answer: String, evidence: String, resolver: DateResolver, now: Long): Boolean {
        val inAnswer = resolver.findExplicitDates(answer, now).map { it.dayStartMillis }.toSet()
        if (inAnswer.isEmpty()) return false
        val inEvidence = resolver.findExplicitDates(evidence, now).map { it.dayStartMillis }.toSet()
        return inAnswer.any { it in inEvidence }
    }

    /**
     * The signs and codes that currencies are written with: each locale's own currency, as that locale writes it
     * ("₹", "Rs", "$", "€", "kr", "INR", "USD" ...), taken from the platform's data, so no list is kept here.
     */
    internal val currencyMarkers: Set<String> by lazy {
        val found = HashSet<String>()
        for (locale in Locale.getAvailableLocales()) {
            val currency = runCatching { Currency.getInstance(locale) }.getOrNull() ?: continue
            found.add(currency.currencyCode)
            currency.getSymbol(locale).takeIf { it.isNotBlank() && !hasDigit(it) }?.let { found.add(it) }
        }
        // The informal way the rupee is written in everyday text; ICU gives it only for a few locales.
        found.addAll(listOf("Rs", "Rs."))
        found
    }

    private const val PUNCTUATION = ",;:!?()\"'"
    private val ACRONYM_REGEX = Regex("""\b[A-Z]{3,6}\b""")
    private val COMMON_ACRONYMS = setOf("PDF", "SMS", "OTP", "PIN", "PAN", "GST", "EMI", "UPI", "ATM", "FAQ", "URL", "DOB", "PNR", "MRP")

    private fun hasDigit(symbol: String) = symbol.any { it.isDigit() }
}
