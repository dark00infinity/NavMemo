package com.memoryvault.app.ml.facts

import com.memoryvault.app.core.common.date.DateResolver
import com.memoryvault.app.core.data.room.FactDao
import com.memoryvault.app.core.data.room.FactEntity
import com.memoryvault.app.core.data.room.MemoryDao
import com.memoryvault.app.core.data.room.MemoryEntity
import com.memoryvault.app.core.domain.model.MemoryOrigin
import com.memoryvault.app.core.domain.model.Source
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs

/**
 * Deterministic neuro-symbolic ledger engine over [FactDao] + [MemoryDao].
 * Handles multi-document aggregations (sum, count, compare latest vs previous) with exact
 * minor-unit integer arithmetic so small on-device models never miscalculate totals or counts.
 */
@Singleton
class FactQueryEngine @Inject constructor(
    private val factDao: FactDao,
    private val memoryDao: MemoryDao,
    private val dateResolver: DateResolver? = null,
    private val tripFinder: TripFinder? = null,
) {

    enum class QueryKind { SUM, COMPARE, COUNT, OVERDUE, LOOKUP }

    internal var nowProvider: () -> Long = { System.currentTimeMillis() }

    data class DomainSpec(
        val key: String,
        val docType: String?,
        val label: String,
        val pluralLabel: String,
        val keywords: List<String>,
    )

    data class RoutedIntent(
        val kind: QueryKind,
        val domain: DomainSpec?,
    )

    data class LedgerAnswer(
        val text: String,
        val sources: List<Source>,
        val highlightWords: List<String>,
        val proofQuery: String,
    )

    suspend fun answer(question: String): LedgerAnswer? {
        val clean = question.trim()
        if (clean.isEmpty()) return null
        val routed = route(clean)
        if (routed.kind == QueryKind.LOOKUP) return tripFinder?.find(clean)?.let(::buildTripAnswer)

        val allFacts = factDao.recentAll(MAX_FACTS + 1)
        if (allFacts.isEmpty()) return null
        // A cut-off ledger would give a confident but wrong total or count: leave it to the normal answer path.
        if (allFacts.size > MAX_FACTS) return null
        val factsByMemory = allFacts.groupBy { it.memoryId }
        val memories = memoryDao.getMemoriesByIds(factsByMemory.keys.toList())
        if (memories.isEmpty()) return null

        val nowMillis = nowProvider()
        fun resolvePeriodRange(queryText: String): LongRange? {
            dateResolver?.resolve(queryText, nowMillis)?.range?.let { return it }
            val monthByWord = mapOf(
                "january" to 1, "jan" to 1, "february" to 2, "feb" to 2,
                "march" to 3, "mar" to 3, "april" to 4, "apr" to 4,
                "may" to 5, "june" to 6, "jun" to 6, "july" to 7, "jul" to 7,
                "august" to 8, "aug" to 8, "september" to 9, "sept" to 9, "sep" to 9,
                "october" to 10, "oct" to 10, "november" to 11, "nov" to 11,
                "december" to 12, "dec" to 12,
            )
            val monthYearRegex = Regex(
                """(?:(\b(?:19|20)\d{2})\s+)?\b(january|jan|february|feb|march|mar|april|apr|may|june|jun|july|jul|august|aug|september|sept|sep|october|oct|november|nov|december|dec)\b(?:\s*,?\s*(?:((?:19|20)\d{2})|'(\d{2}))\b)?""",
                RegexOption.IGNORE_CASE,
            )
            val zone = java.time.ZoneId.systemDefault()
            val match = monthYearRegex.find(queryText)
            if (match != null) {
                val monthWord = match.groupValues[2].lowercase(java.util.Locale.ROOT)
                val yearStr = match.groupValues[3].ifEmpty { match.groupValues[1] }
                val shortYearStr = match.groupValues[4]
                val explicitYear = yearStr.toIntOrNull()
                    ?: shortYearStr.toIntOrNull()?.let { 2000 + it }
                val allowAmbiguousMay = monthWord != "may" || explicitYear != null || Regex(
                    """\b(?:in|for|during|of|from|since|before|after)\s+may\b|\bmay\s+(?:bill|bills|ticket|tickets|travel|trip|trips|expense|expenses|receipt|receipts)\b""",
                    RegexOption.IGNORE_CASE,
                ).containsMatchIn(queryText)
                if (allowAmbiguousMay) {
                    val monthNum = monthByWord.getValue(monthWord)
                    val resolvedYear = explicitYear ?: run {
                        val nowYm = java.time.YearMonth.from(
                            java.time.Instant.ofEpochMilli(nowMillis).atZone(zone),
                        )
                        if (monthNum <= nowYm.monthValue) nowYm.year else nowYm.year - 1
                    }
                    val ym = java.time.YearMonth.of(resolvedYear, monthNum)
                    val start = ym.atDay(1).atStartOfDay(zone).toInstant().toEpochMilli()
                    val end = ym.atEndOfMonth().plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli() - 1L
                    return start..end
                }
            }
            val yearMatch = Regex(
                """\b(?:in|for|during|from|year)\s+((?:19|20)\d{2})\b""",
                RegexOption.IGNORE_CASE,
            ).find(queryText)
            if (yearMatch != null) {
                val yr = yearMatch.groupValues[1].toInt()
                val start = java.time.LocalDate.of(yr, 1, 1).atStartOfDay(zone).toInstant().toEpochMilli()
                val end = java.time.LocalDate.of(yr + 1, 1, 1).atStartOfDay(zone).toInstant().toEpochMilli() - 1L
                return start..end
            }
            return null
        }

        val dateRange = resolvePeriodRange(clean)
        // "How many train tickets to Chandigarh" counts the ones that go there, not every ticket that names it.
        val onRoute = if (routed.domain?.docType == "ticket") tripFinder?.idsOnAskedRoute(clean) else null
        val matched = memories.filter { mem ->
            val memFacts = factsByMemory[mem.id].orEmpty()
            if (onRoute != null && mem.id !in onRoute) return@filter false
            if (!matchesDomain(mem, memFacts, routed.domain, clean)) return@filter false
            if (dateRange == null) true else {
                val eff = effectiveTime(mem, memFacts)
                val cap = mem.capturedDate.takeIf { it > 0L } ?: mem.uploadDate
                eff in dateRange || cap in dateRange
            }
        }
        if (matched.isEmpty()) return null

        val ordered = deduplicateSameDocument(
            matched.sortedByDescending { effectiveTime(it, factsByMemory[it.id].orEmpty()) },
            factsByMemory,
        )
        return when (routed.kind) {
            QueryKind.COUNT -> buildCountAnswer(ordered, factsByMemory, routed.domain)
            QueryKind.SUM -> buildSumAnswer(ordered, factsByMemory, routed.domain, allowSingle = expectsAggregateAcrossItems(clean))
            QueryKind.COMPARE -> buildCompareAnswer(ordered, factsByMemory, routed.domain)
            QueryKind.OVERDUE -> buildOverdueAnswer(ordered, factsByMemory, routed.domain, nowMillis)
            QueryKind.LOOKUP -> null
        }
    }

    /** States the ticket a question is about from its facts; null when the question wants a detail only the ticket's text has. */
    private fun buildTripAnswer(match: TripMatch): LedgerAnswer? {
        if (!match.plain) return null
        val all = listOf(match.best) + match.others
        val text: String
        val shown: List<Trip>
        if (match.wantsList && all.size > 1) {
            shown = all.take(MAX_TRIPS_LISTED)
            text = "You have ${all.size} saved tickets for this: " + shown.joinToString("; ") { tripSummary(it) } +
                (if (all.size > shown.size) "; and ${all.size - shown.size} more." else ".")
        } else {
            val trip = match.best
            val others = match.others.take(MAX_OTHER_TRIPS)
            shown = listOf(trip) + others
            text = buildString {
                append(if (match.bestIsTheirs) "Your " else "The ").append(trip.mode?.let { "$it ticket" } ?: "ticket").append(routeText(trip))
                val saved = trip.memory.capturedDate.takeIf { it > 0L } ?: trip.memory.uploadDate
                append(trip.dateMillis?.let { " is for ${formatDate(it)}" } ?: " was saved on ${formatDate(saved)}")
                append(namesText(trip)).append('.')
                if (others.isNotEmpty()) append(" Also saved: ").append(others.joinToString("; ") { tripSummary(it) }).append('.')
            }
        }
        // A boarding pass may print only "BOM": then that is what shows where the answer came from.
        val places = listOfNotNull(match.best.origin, match.best.destination).flatMap { place ->
            if (match.best.memory.ocrText.contains(place, ignoreCase = true)) listOf(place)
            else TripParser.airportCodes(place).filter { it in match.best.memory.ocrText }.ifEmpty { listOf(place) }
        }
        return LedgerAnswer(
            text = text,
            sources = shown.map { trip -> toSource(trip.memory, emptyList(), tripSummary(trip)) },
            highlightWords = places,
            proofQuery = places.joinToString("|"),
        )
    }

    private fun routeText(trip: Trip): String =
        trip.origin?.let { " from ${PlaceNames.display(it)}" }.orEmpty() + trip.destination?.let { " to ${PlaceNames.display(it)}" }.orEmpty()

    private fun namesText(trip: Trip): String =
        if (trip.passengers.isEmpty()) "" else trip.passengers.joinToString(", ", " (", ")", transform = PlaceNames::display)

    private fun tripSummary(trip: Trip): String = (trip.dateMillis?.let(::formatDate) ?: "no date") + routeText(trip) + namesText(trip)

    internal fun route(question: String): RoutedIntent {
        val kind = when {
            COMPARE_REGEX.containsMatchIn(question) -> QueryKind.COMPARE
            OVERDUE_REGEX.containsMatchIn(question) -> QueryKind.OVERDUE
            SUM_REGEX.containsMatchIn(question) -> QueryKind.SUM
            COUNT_REGEX.containsMatchIn(question) -> QueryKind.COUNT
            else -> QueryKind.LOOKUP
        }
        val domain = DOMAINS.firstOrNull { (regex, _) -> regex.containsMatchIn(question) }?.second
        return RoutedIntent(kind, domain)
    }

    private fun buildOverdueAnswer(
        ordered: List<MemoryEntity>,
        factsByMemory: Map<String, List<FactEntity>>,
        domain: DomainSpec?,
        nowMillis: Long,
    ): LedgerAnswer? {
        val zone = java.time.ZoneId.systemDefault()
        val today = java.time.Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()
        val startOfToday = today.atStartOfDay(zone).toInstant().toEpochMilli()

        val withDue = ordered.mapNotNull { mem ->
            val facts = factsByMemory[mem.id].orEmpty()
            val due = facts.firstOrNull { it.role == "due_date" && it.normalized != null } ?: return@mapNotNull null
            Triple(mem, facts, due)
        }
        if (withDue.isEmpty()) return null

        val (targetMem, targetFacts, dueFact) = withDue.first()
        val dueMillis = dueFact.normalized ?: return null
        val dueDay = java.time.Instant.ofEpochMilli(dueMillis).atZone(zone).toLocalDate()

        val docTime = effectiveTime(targetMem, targetFacts)
        val hasLaterPaymentReceipt = ordered.any { other ->
            if (other.id == targetMem.id) return@any false
            val otherFacts = factsByMemory[other.id].orEmpty()
            val paid = otherFacts.any { it.role == "amount_paid" && it.normalized != null }
            paid && effectiveTime(other, otherFacts) >= docTime
        }
        val paidInline = targetFacts.any { it.role == "amount_paid" && it.normalized != null } &&
            targetFacts.none { it.role == "amount_due" }

        val amountFact = targetFacts.firstOrNull { it.role == "amount_due" && it.normalized != null }
            ?: targetFacts.firstOrNull { it.role == "amount_paid" && it.normalized != null }
        val amountClause = amountFact?.normalized?.let {
            " (${formatMoney(currencyPrefix(amountFact.valueText), it)})"
        }.orEmpty()
        val noun = domain?.label ?: targetMem.title.ifBlank { targetMem.filename }
        val dueDateLabel = formatDate(dueMillis)

        val text = when {
            hasLaterPaymentReceipt || paidInline ->
                "No, your $noun due on $dueDateLabel appears to be paid$amountClause."
            dueMillis < startOfToday && dueDay.isBefore(today) -> {
                val days = java.time.temporal.ChronoUnit.DAYS.between(dueDay, today).coerceAtLeast(1L)
                val unit = if (days == 1L) "day" else "days"
                "Yes, your $noun was due on $dueDateLabel ($days $unit overdue)$amountClause."
            }
            dueDay.isEqual(today) ->
                "No, your $noun is not overdue; it is due today ($dueDateLabel)$amountClause."
            else ->
                "No, your $noun is not overdue; it is due on $dueDateLabel$amountClause."
        }
        val proofTerms = listOfNotNull(dueFact.valueText, amountFact?.valueText).distinct()
        return LedgerAnswer(
            text = text,
            sources = listOf(toSource(targetMem, targetFacts, "${dueFact.role.replace('_', ' ')}: $dueDateLabel")),
            highlightWords = (proofTerms + domain?.keywords.orEmpty()).distinct().take(6),
            proofQuery = (proofTerms + dueDateLabel).distinct().joinToString("|"),
        )
    }

    private fun buildCountAnswer(
        ordered: List<MemoryEntity>,
        factsByMemory: Map<String, List<FactEntity>>,
        domain: DomainSpec?,
    ): LedgerAnswer? {
        if (domain == null) return null
        val count = ordered.size
        val newest = ordered.first()
        val oldest = ordered.last()
        val noun = if (count == 1) domain.label else domain.pluralLabel
        val text = if (count == 1) {
            val d = formatDate(effectiveTime(newest, factsByMemory[newest.id].orEmpty()))
            "You have 1 $noun saved (from $d)."
        } else {
            val newestDate = formatDate(effectiveTime(newest, factsByMemory[newest.id].orEmpty()))
            val oldestDate = formatDate(effectiveTime(oldest, factsByMemory[oldest.id].orEmpty()))
            "You have $count $noun saved, from $oldestDate to $newestDate."
        }
        val sources = ordered.take(5).map { toSource(it, factsByMemory[it.id].orEmpty()) }
        return LedgerAnswer(
            text = text,
            sources = sources,
            highlightWords = domain.keywords.take(4),
            proofQuery = domain.keywords.take(3).joinToString("|"),
        )
    }

    private data class PricedMemory(
        val memory: MemoryEntity,
        val amount: FactEntity,
        val currency: String,
        val minorUnits: Long,
        val dateMillis: Long,
    )

    private fun extractPricedMemories(
        ordered: List<MemoryEntity>,
        factsByMemory: Map<String, List<FactEntity>>,
    ): List<PricedMemory> {
        val out = ArrayList<PricedMemory>()
        for (mem in ordered) {
            val memFacts = factsByMemory[mem.id].orEmpty()
            val amount = memFacts.firstOrNull { it.role == "amount_paid" && it.normalized != null }
                ?: memFacts.firstOrNull { it.role == "amount_due" && it.normalized != null }
                ?: continue
            val minor = amount.normalized ?: continue
            out.add(
                PricedMemory(
                    memory = mem,
                    amount = amount,
                    currency = currencyPrefix(amount.valueText),
                    minorUnits = minor,
                    dateMillis = effectiveTime(mem, memFacts),
                ),
            )
        }
        return out
    }

    private fun buildSumAnswer(
        ordered: List<MemoryEntity>,
        factsByMemory: Map<String, List<FactEntity>>,
        domain: DomainSpec?,
        allowSingle: Boolean,
    ): LedgerAnswer? {
        val priced = extractPricedMemories(ordered, factsByMemory)
        if (priced.isEmpty()) return null
        if (priced.size == 1 && !allowSingle) return null
        val currency = priced.first().currency
        if (priced.any { it.currency != currency }) return null

        val totalMinor = priced.sumOf { it.minorUnits }
        val totalText = formatMoney(currency, totalMinor)
        val noun = if (domain != null) {
            if (priced.size == 1) domain.label else domain.pluralLabel
        } else {
            if (priced.size == 1) "item" else "items"
        }
        val text = if (priced.size == 1) {
            val date = formatDate(priced.first().dateMillis)
            "You have 1 $noun totaling $totalText (from $date)."
        } else {
            val latest = formatMoney(currency, priced.first().minorUnits)
            val earliest = formatMoney(currency, priced.last().minorUnits)
            "Across ${priced.size} $noun, the total is $totalText (latest: $latest, earliest: $earliest)."
        }
        val proofTerms = priced.take(4).map { it.amount.valueText }.distinct()
        return LedgerAnswer(
            text = text,
            sources = priced.take(5).map { toSource(it.memory, factsByMemory[it.memory.id].orEmpty(), it.amount.valueText) },
            highlightWords = (proofTerms + domain?.keywords.orEmpty()).distinct().take(6),
            proofQuery = proofTerms.joinToString("|"),
        )
    }

    private fun buildCompareAnswer(
        ordered: List<MemoryEntity>,
        factsByMemory: Map<String, List<FactEntity>>,
        domain: DomainSpec?,
    ): LedgerAnswer? {
        val priced = extractPricedMemories(ordered, factsByMemory)
        if (priced.size < 2) return null
        val newest = priced[0]
        val previous = priced[1]
        if (newest.currency != previous.currency) return null
        // "Compare my last two bills" with no named kind could set a gas bill against an electricity bill:
        // only compare two items that belong to the same account or reference.
        if (domain == null || domain.keywords.isEmpty()) {
            val a = accountKey(factsByMemory[newest.memory.id].orEmpty())
            val b = accountKey(factsByMemory[previous.memory.id].orEmpty())
            if (a == null || a != b) return null
        }

        val currency = newest.currency
        val latestAmt = formatMoney(currency, newest.minorUnits)
        val prevAmt = formatMoney(currency, previous.minorUnits)
        val diffMinor = newest.minorUnits - previous.minorUnits
        val diffAbs = formatMoney(currency, abs(diffMinor))
        val deltaClause = when {
            diffMinor > 0L -> "$diffAbs higher"
            diffMinor < 0L -> "$diffAbs lower"
            else -> "the same"
        }
        val noun = domain?.label ?: "item"
        val newestDate = formatDate(newest.dateMillis)
        val prevDate = formatDate(previous.dateMillis)
        val text = "Your latest $noun ($newestDate) is $latestAmt, compared to $prevAmt on $prevDate ($deltaClause)."
        val proofTerms = listOf(newest.amount.valueText, previous.amount.valueText).distinct()
        return LedgerAnswer(
            text = text,
            sources = listOf(
                toSource(newest.memory, factsByMemory[newest.memory.id].orEmpty(), newest.amount.valueText),
                toSource(previous.memory, factsByMemory[previous.memory.id].orEmpty(), previous.amount.valueText),
            ),
            highlightWords = (proofTerms + domain?.keywords.orEmpty()).distinct().take(6),
            proofQuery = proofTerms.joinToString("|"),
        )
    }

    private fun deduplicateSameDocument(
        ordered: List<MemoryEntity>,
        factsByMemory: Map<String, List<FactEntity>>,
    ): List<MemoryEntity> {
        val seenRefs = HashSet<String>()
        val out = ArrayList<MemoryEntity>(ordered.size)
        for (mem in ordered) {
            val facts = factsByMemory[mem.id].orEmpty()
            val ref = facts.firstOrNull { it.role == "reference_number" }?.valueText?.trim()?.lowercase(Locale.ROOT)
                ?: facts.firstOrNull { it.role == "policy_number" }?.valueText?.trim()?.lowercase(Locale.ROOT)
            val docType = facts.firstOrNull()?.docType ?: "other"
            if (ref != null && !seenRefs.add("$docType:$ref")) continue
            out.add(mem)
        }
        return out
    }

    private fun matchesDomain(
        mem: MemoryEntity,
        facts: List<FactEntity>,
        domain: DomainSpec?,
        question: String,
    ): Boolean {
        if (facts.isEmpty()) return false
        val hay = buildString {
            append(mem.title).append(' ')
            append(mem.filename).append(' ')
            append(mem.userNote).append(' ')
            append(mem.ocrText).append(' ')
            append(mem.extractedText)
        }

        if (domain != null) {
            // A railway ticket also advertises buses: what the ticket is for was read once, when it was saved.
            val mode = facts.firstOrNull { it.role == FactLedgerService.ROLE_TRAVEL_MODE }?.valueText
            if (mode != null && domain.key in TRAVEL_MODES) return domain.key == mode
            val typeMatch = domain.docType == null || facts.any { it.docType == domain.docType }
            val kwMatch = domain.keywords.isEmpty() || containsAnyTerm(hay, domain.keywords)
            // A named kind of item needs both: the right sort of document and the word in its text.
            return typeMatch && kwMatch
        }

        // Fall back to specific meaningful query nouns when no built-in domain matched.
        val tokens = question.lowercase(Locale.ROOT)
            .split(Regex("[^a-z0-9]+"))
            .filter { it.length >= 4 && it !in GENERIC_QUERY_WORDS }
        if (tokens.isEmpty()) return false
        return containsAnyTerm(hay, tokens)
    }

    private fun containsAnyTerm(haystack: String, terms: List<String>): Boolean {
        for (term in terms) {
            val pattern = Regex("(?<![A-Za-z0-9])${Regex.escape(term)}(?![A-Za-z0-9])", RegexOption.IGNORE_CASE)
            if (pattern.containsMatchIn(haystack)) return true
        }
        return false
    }

    private fun effectiveTime(mem: MemoryEntity, facts: List<FactEntity>): Long {
        val factDate = facts.firstOrNull { it.role == "start_time" && it.normalized != null }?.normalized
            ?: facts.firstOrNull { it.role == "issue_date" && it.normalized != null }?.normalized
            ?: facts.firstOrNull { it.role == "due_date" && it.normalized != null }?.normalized
        return factDate ?: mem.capturedDate.takeIf { it > 0L } ?: mem.uploadDate
    }

    private fun toSource(mem: MemoryEntity, facts: List<FactEntity>, snippetOverride: String? = null): Source {
        val snippet = snippetOverride
            ?: facts.joinToString(" · ") { "${it.role.replace('_', ' ')}: ${it.valueText}" }
        return Source(
            fileId = mem.id,
            filename = mem.title.ifBlank { mem.filename },
            snippet = snippet.take(180),
            mimeType = mem.mimeType,
            origin = runCatching { MemoryOrigin.valueOf(mem.origin) }.getOrDefault(MemoryOrigin.CAPTURED),
        )
    }

    private fun expectsAggregateAcrossItems(question: String): Boolean =
        MULTI_ITEM_HINT.containsMatchIn(question)

    private fun accountKey(facts: List<FactEntity>): String? =
        FactStore.KEY_ROLE_PRIORITY.firstNotNullOfOrNull { role ->
            facts.firstOrNull { it.role == role }?.valueText?.trim()?.lowercase(Locale.ROOT)
        }

    private fun currencyPrefix(valueText: String): String = when {
        valueText.contains('₹') ||
            valueText.contains("Rs", ignoreCase = true) ||
            valueText.contains("INR", ignoreCase = true) -> "₹"
        valueText.contains('$') -> "$"
        valueText.contains('€') -> "€"
        valueText.contains('£') -> "£"
        // No sign in the text: the currency of the phone's region, not an assumed rupee.
        else -> runCatching { java.util.Currency.getInstance(Locale.getDefault()).symbol }.getOrDefault("₹")
    }

    private fun formatMoney(currency: String, minorUnits: Long): String {
        val major = minorUnits / 100.0
        val locale = if (currency == "₹" || currency.startsWith("Rs")) Locale.forLanguageTag("en-IN") else Locale.US
        val nf = NumberFormat.getNumberInstance(locale).apply {
            minimumFractionDigits = if (minorUnits % 100L == 0L) 0 else 2
            maximumFractionDigits = 2
        }
        return "$currency${nf.format(major)}"
    }

    private fun formatDate(millis: Long): String =
        SimpleDateFormat("d MMM yyyy", Locale.ENGLISH).format(Date(millis))

    private companion object {
        const val MAX_FACTS = 5000
        const val MAX_TRIPS_LISTED = 8
        const val MAX_OTHER_TRIPS = 3
        val TRAVEL_MODES = setOf(TripParser.TRAIN, TripParser.FLIGHT, TripParser.BUS)
        val SUM_REGEX = Regex(
            """(?<![A-Za-z0-9])(?:how\s+much\s+total|total\s+(?:spend|spent|paid|amount|bills?|fares?|cost)|sum\s+of|altogether)(?![A-Za-z0-9])""",
            RegexOption.IGNORE_CASE,
        )
        val COMPARE_REGEX = Regex(
            """(?<![A-Za-z0-9])(?:compare|difference\s+between|last\s+(?:two|2)|previous\s+(?:bill|vs|versus))(?![A-Za-z0-9])""",
            RegexOption.IGNORE_CASE,
        )
        val COUNT_REGEX = Regex(
            """(?<![A-Za-z0-9])how\s+many\s+(?:[A-Za-z]+\s+){0,2}(?:tickets?|bills?|receipts?|polic(?:y|ies)|trips?|flights?|trains?|bookings?|invoices?|records?|rides?|visits?)(?![A-Za-z0-9])""",
            RegexOption.IGNORE_CASE,
        )
        val OVERDUE_REGEX = Regex(
            """(?<![A-Za-z0-9])(?:overdue|past\s+due|still\s+due|late\s+(?:bill|payment|fee))(?!\s*[a-z])(?![A-Za-z0-9])""",
            RegexOption.IGNORE_CASE,
        )
        val MULTI_ITEM_HINT = Regex(
            """(?<![A-Za-z0-9])(?:bills|tickets|receipts|policies|rides|trips|flights|trains|all|ever|altogether|spent)(?![A-Za-z0-9])""",
            RegexOption.IGNORE_CASE,
        )

        val DOMAINS: List<Pair<Regex, DomainSpec>> = listOf(
            Regex("""(?<![A-Za-z0-9])(?:gas|igl|png|cng|indraprastha)(?![A-Za-z0-9])""", RegexOption.IGNORE_CASE) to
                DomainSpec("gas", "bill", "gas bill", "gas bills", listOf("gas", "igl", "indraprastha", "png", "cng")),
            Regex("""(?<![A-Za-z0-9])(?:electricity|power|bses|tatapower|kwh)(?![A-Za-z0-9])""", RegexOption.IGNORE_CASE) to
                DomainSpec("electricity", "bill", "electricity bill", "electricity bills", listOf("electricity", "power", "bses", "tatapower")),
            Regex("""(?<![A-Za-z0-9])(?:water\s+bill|water)(?![A-Za-z0-9])""", RegexOption.IGNORE_CASE) to
                DomainSpec("water", "bill", "water bill", "water bills", listOf("water")),
            Regex("""(?<![A-Za-z0-9])(?:phone|mobile|postpaid|airtel|vodafone)(?![A-Za-z0-9])""", RegexOption.IGNORE_CASE) to
                DomainSpec("phone", "bill", "phone bill", "phone bills", listOf("phone", "mobile", "postpaid", "airtel", "vodafone")),
            Regex("""(?<![A-Za-z0-9])(?:broadband|wifi|internet|fiber|fibre|jiofiber)(?![A-Za-z0-9])""", RegexOption.IGNORE_CASE) to
                DomainSpec("broadband", "bill", "broadband bill", "broadband bills", listOf("broadband", "wifi", "internet", "fiber", "fibre", "jiofiber")),
            Regex("""(?<![A-Za-z0-9])uber(?![A-Za-z0-9])""", RegexOption.IGNORE_CASE) to
                DomainSpec("uber", "receipt", "Uber ride", "Uber rides", listOf("uber")),
            Regex("""(?<![A-Za-z0-9])(?:train|trains|irctc|rail|railway|shatabdi|shtbdi|rajdhani|vandebharat)(?![A-Za-z0-9])""", RegexOption.IGNORE_CASE) to
                DomainSpec("train", "ticket", "train ticket", "train tickets", listOf("train", "irctc", "rail", "railway", "shatabdi", "shtbdi", "rajdhani", "vandebharat")),
            Regex("""(?<![A-Za-z0-9])(?:flight|flights|plane|indigo|airline|airways|digi\s*yatra)(?![A-Za-z0-9])""", RegexOption.IGNORE_CASE) to
                DomainSpec("flight", "ticket", "flight", "flights", listOf("flight", "indigo", "airline", "airways", "boarding", "digi yatra")),
            Regex("""(?<![A-Za-z0-9])(?:bus|redbus|abhibus)(?![A-Za-z0-9])""", RegexOption.IGNORE_CASE) to
                DomainSpec("bus", "ticket", "bus ticket", "bus tickets", listOf("bus", "redbus", "abhibus")),
            Regex("""(?<![A-Za-z0-9])(?:medical|doctor|clinic|hospital|prescription)(?![A-Za-z0-9])""", RegexOption.IGNORE_CASE) to
                DomainSpec("medical", "medical", "medical record", "medical records", emptyList()),
            Regex("""(?<![A-Za-z0-9])(?:policy|policies|insurance)(?![A-Za-z0-9])""", RegexOption.IGNORE_CASE) to
                DomainSpec("policy", "policy", "insurance policy", "insurance policies", emptyList()),
            Regex("""(?<![A-Za-z0-9])(?:bill|bills|invoice|invoices)(?![A-Za-z0-9])""", RegexOption.IGNORE_CASE) to
                DomainSpec("bill", "bill", "bill", "bills", emptyList()),
            Regex("""(?<![A-Za-z0-9])(?:receipt|receipts)(?![A-Za-z0-9])""", RegexOption.IGNORE_CASE) to
                DomainSpec("receipt", "receipt", "receipt", "receipts", emptyList()),
            Regex("""(?<![A-Za-z0-9])(?:ticket|tickets)(?![A-Za-z0-9])""", RegexOption.IGNORE_CASE) to
                DomainSpec("ticket", "ticket", "ticket", "tickets", emptyList()),
        )

        val GENERIC_QUERY_WORDS = setOf(
            "what", "when", "where", "which", "much", "many", "total", "spent", "paid", "spend",
            "compare", "difference", "between", "last", "previous", "have", "booked", "saved",
            "bills", "receipts", "tickets", "items", "amount", "altogether",
        )
    }
}
