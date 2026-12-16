package com.memoryvault.app.ml.facts

import com.memoryvault.app.core.common.date.DateResolver
import com.memoryvault.app.core.common.text.WordTokenizer
import com.memoryvault.app.core.data.room.FactDao
import com.memoryvault.app.core.data.room.MemoryDao
import com.memoryvault.app.core.data.room.MemoryEntity
import com.memoryvault.app.ml.rag.SpellCorrector
import com.memoryvault.app.ml.rag.TemporalIntent
import java.util.Calendar
import javax.inject.Inject
import javax.inject.Singleton

/** The two ends of a journey a question names; null for an end it does not name. */
data class AskedRoute(val origin: String?, val destination: String?)

/**
 * Reads with the language model which way a question travels, when its wording does not say so plainly ("my chandigarh ticket",
 * "chandigarh jaane wali train", a question in another script). Answers only with names from the list it is given.
 */
interface RouteReader {
    /** Null when there is no model or it could not tell. */
    suspend fun readRoute(question: String, places: List<String>): AskedRoute?
}

/** One saved ticket. */
data class Trip(
    val memory: MemoryEntity,
    val mode: String?,
    val origin: String?,
    val destination: String?,
    val dateMillis: Long?,
    val passengers: List<String>,
    val reference: String?,
)

/**
 * The saved tickets a question is about. [best] is the one it most likely means, [others] the rest that fit.
 * [plain] is true when the question wants the ticket itself or its date, which the ledger can state; otherwise it wants a
 * detail (the seat, the PNR) that has to be read from the ticket's text.
 */
data class TripMatch(
    val best: Trip,
    val others: List<Trip>,
    val plain: Boolean,
    val wantsList: Boolean,
    val bestIsTheirs: Boolean,
)

/**
 * Finds saved tickets by what they say (from where, to where, train or flight, when, who) instead of by shared words. A search
 * by words cannot tell the ticket to a city from the one leaving it, and "train" is often missing from a train ticket.
 */
@Singleton
class TripFinder @Inject constructor(
    private val factDao: FactDao,
    private val memoryDao: MemoryDao,
    private val dateResolver: DateResolver,
    private val routeReader: RouteReader,
) {
    internal var nowProvider: () -> Long = { System.currentTimeMillis() }

    /** Null when the question is not about a journey, or no saved ticket fits it; the ordinary search then takes over. */
    suspend fun find(question: String): TripMatch? {
        val tokens = WordTokenizer.words(question)
        val words = tokens.map { it.text }
        if (words.any { it in OTHER_SUBJECTS || it in MONEY_WORDS }) return null
        if (words.none { it in TRAVEL_WORDS || it in MOVING_WORDS }) return null
        val trips = trips()
        if (trips.isEmpty()) return null

        val now = nowProvider()
        val mention = dateResolver.resolve(question, now)
        val order = TemporalIntent.detect(tokens, mention).order
        val wantsNext = words.any { it in NEXT_WORDS }
        val mode = modeAsked(words)
        val route = routeAsked(question, words, trips)
        if (route == null) {
            // Without a place, only "my last train travel", "my next flight" or a bare "my train ticket" says which ticket is meant.
            val picksOne = order != TemporalIntent.Order.NONE || wantsNext || words.all { it in BARE_TICKET_WORDS || it in TRAVEL_WORDS }
            if (mode == null || !picksOne || namesUnknownPlace(words)) return null
        }

        var fitting = trips.filter { (mode == null || it.mode == null || it.mode == mode) && (route == null || route.fits(it)) }
        if (mention != null && !wantsNext) {
            val days = dateResolver.findExplicitDates(question, now).map { it.dayStartMillis }.toSet()
            fitting = fitting.filter { trip -> trip.dateMillis?.let { it in mention.range || it in days } == true }
        }
        val named = fitting.filter { trip -> trip.passengers.any { name -> nameWords(name).any { it in words } } }
        val owner = ownerOf(trips)
        val theirs = fitting.filter { trip -> owner != null && trip.passengers.any { nameKey(it) == owner } }
        val saysMine = words.any { it in MINE_WORDS }
        val candidates = when {
            named.isNotEmpty() -> named
            // A ticket whose passenger could not be read may be theirs too.
            saysMine && theirs.isNotEmpty() -> fitting.filter { it in theirs || it.passengers.isEmpty() }
            else -> fitting
        }
        val booked = words.any { it in BOOKED_WORDS }
        val ranked = rank(candidates, order, wantsNext, booked, now)
        val best = ranked.firstOrNull() ?: return null
        val rest = rank(fitting.filter { it !in candidates }, order, wantsNext, booked, now)
        return TripMatch(
            best = best,
            others = ranked.drop(1) + rest,
            plain = words.none { it in DETAIL_WORDS },
            wantsList = words.any { it in LIST_WORDS } && order == TemporalIntent.Order.NONE && !wantsNext,
            bestIsTheirs = saysMine && (best.passengers.isEmpty() || best in theirs || (owner == null && named.isEmpty())),
        )
    }

    /** The items whose ticket fits the places named in [question]; null when it names none, so that nothing is filtered. */
    suspend fun idsOnAskedRoute(question: String): Set<String>? {
        val trips = trips()
        if (trips.isEmpty()) return null
        val route = routeAsked(question, WordTokenizer.words(question).map { it.text }, trips) ?: return null
        return trips.filter(route::fits).map { it.memory.id }.toSet()
    }

    /** The saved tickets for another kind of travel than the one [question] names; empty when it names none, or several. */
    suspend fun idsOfOtherModes(question: String): Set<String> {
        val words = WordTokenizer.words(question).map { it.text }
        val asked = listOf(TRAIN_WORDS, FLIGHT_WORDS, BUS_WORDS).count { kind -> words.any { it in kind } }
        val mode = modeAsked(words)?.takeIf { asked == 1 } ?: return emptySet()
        return factDao.ofDocType(TICKET)
            .filter { it.role == FactLedgerService.ROLE_TRAVEL_MODE && it.valueText != mode }.map { it.memoryId }.toSet()
    }

    private suspend fun trips(): List<Trip> {
        val byMemory = factDao.ofDocType(TICKET).groupBy { it.memoryId }
        if (byMemory.isEmpty()) return emptyList()
        val memories = byMemory.keys.chunked(SQL_BATCH).flatMap { memoryDao.getMemoriesByIds(it) }
        val all = memories.mapNotNull { memory ->
            val facts = byMemory.getValue(memory.id)
            fun one(role: String) = facts.firstOrNull { it.role == role }?.valueText
            Trip(
                memory = memory,
                mode = one(FactLedgerService.ROLE_TRAVEL_MODE),
                origin = one(FactLedgerService.ROLE_ORIGIN),
                destination = one(FactLedgerService.ROLE_DESTINATION),
                dateMillis = facts.firstOrNull { it.role == "start_time" && it.normalized != null }?.normalized,
                passengers = facts.filter { it.role == FactLedgerService.ROLE_PASSENGER }.map { it.valueText },
                reference = one("reference_number"),
            ).takeIf { it.origin != null && it.destination != null }
        }
        // Two screenshots of one ticket are one trip: the later one is kept.
        return all.sortedByDescending(::savedAt).distinctBy { trip ->
            if (trip.dateMillis == null) trip.reference ?: trip.memory.id
            else listOf(trip.dateMillis, trip.origin, trip.destination, trip.passengers.map(::nameKey)).joinToString("|")
        }
    }

    private fun savedAt(trip: Trip): Long = trip.memory.capturedDate.takeIf { it > 0 } ?: trip.memory.uploadDate

    private fun rank(trips: List<Trip>, order: TemporalIntent.Order, wantsNext: Boolean, booked: Boolean, now: Long): List<Trip> {
        val today = Calendar.getInstance().apply {
            timeInMillis = now
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        val undated = trips.filter { it.dateMillis == null }.sortedByDescending(::savedAt)
        val ahead = trips.filter { (it.dateMillis ?: -1) >= today }.sortedBy { it.dateMillis }
        val past = trips.filter { it.dateMillis != null && it.dateMillis < today }.sortedByDescending { it.dateMillis }
        return when {
            wantsNext -> ahead
            order == TemporalIntent.Order.EARLIEST -> (past + ahead).sortedBy { it.dateMillis }
            order == TemporalIntent.Order.LATEST && booked -> trips.sortedByDescending(::savedAt)
            order == TemporalIntent.Order.LATEST -> past + ahead + undated
            // The ticket still to be used, or else the last one that was.
            else -> ahead + past + undated
        }
    }

    /** The passenger who is on most of the saved tickets; null when nobody clearly is. */
    private fun ownerOf(trips: List<Trip>): String? {
        val withNames = trips.filter { it.passengers.isNotEmpty() }
        val top = withNames.flatMap { trip -> trip.passengers.map(::nameKey).distinct() }
            .groupingBy { it }.eachCount().maxByOrNull { it.value } ?: return null
        return top.key.takeIf { top.value >= MIN_TRIPS_FOR_OWNER && top.value * 2 > withNames.size }
    }

    private fun nameKey(name: String): String = nameWords(name).joinToString(" ")

    private fun nameWords(name: String): List<String> = name.lowercase().split(NOT_LETTERS).filter { it.length >= 3 }

    /** Place names as [PlaceNames.key]s. [either] is a place whose end the question leaves open. */
    private class Route(val origin: String?, val destination: String?, val either: String?) {
        fun fits(trip: Trip): Boolean {
            val from = trip.origin?.let(PlaceNames::key)
            val to = trip.destination?.let(PlaceNames::key)
            return (origin == null || origin == from) && (destination == null || destination == to) &&
                (either == null || either == from || either == to)
        }
    }

    private suspend fun routeAsked(question: String, words: List<String>, trips: List<Trip>): Route? {
        val names = trips.flatMap { listOfNotNull(it.origin, it.destination) }
        val keys = names.map(PlaceNames::key).filter { it.isNotEmpty() }.distinct()
        var origin: String? = null
        var destination: String? = null
        var unclear: String? = null
        for (key in keys) {
            val place = key.split(' ')
            val at = indexOfPlace(place, words)
            if (at < 0) continue
            val before = words.take(at).lastOrNull { it !in SKIPPED_BEFORE_PLACE }
            val after = words.getOrNull(at + place.size)
            when {
                before in TOWARDS_WORDS -> destination = key
                before in AWAY_WORDS || after in AWAY_AFTER_WORDS -> origin = key
                else -> unclear = key
            }
        }
        if (unclear == null && (origin != null || destination != null)) return Route(origin, destination, null)
        // The wording does not give the direction, or the question is in a script the tickets are not written in: ask the model.
        val otherScript = question.any { it.isLetter() && Character.UnicodeScript.of(it.code) != Character.UnicodeScript.LATIN }
        if (unclear == null && !otherScript) return null
        val places = names.groupBy(PlaceNames::key).map { (_, same) -> PlaceNames.display(same.first()) }.take(MAX_PLACES_FOR_MODEL)
        val read = routeReader.readRoute(question, places)
        // The model may place a name the question holds; only for another script may it also say which name that is.
        fun usable(name: String?): String? = name?.let(PlaceNames::key)?.takeIf { it in keys && (otherScript || it == unclear) }
        val from = origin ?: usable(read?.origin)
        val to = destination ?: usable(read?.destination)?.takeIf { it != from }
        return when {
            unclear != null && from != unclear && to != unclear -> Route(origin, destination, unclear)
            from == null && to == null -> null
            else -> Route(from, to, null)
        }
    }

    private fun indexOfPlace(place: List<String>, words: List<String>): Int =
        (0..words.size - place.size).firstOrNull { i ->
            place.indices.all { j ->
                val asked = words[i + j]
                val longEnough = minOf(asked.length, place[j].length) >= MIN_LENGTH_FOR_TYPO
                asked == place[j] || (longEnough && SpellCorrector.withinOneEdit(asked, place[j]))
            }
        } ?: -1

    /** "my next train to lucknow" when no ticket names Lucknow: no saved ticket answers it. */
    private fun namesUnknownPlace(words: List<String>): Boolean =
        words.zipWithNext().any { (a, b) -> (a == "to" || a == "from" || a == "for") && b !in WORDS_AFTER_TO }

    private fun modeAsked(words: List<String>): String? = when {
        words.any { it in TRAIN_WORDS } -> TripParser.TRAIN
        words.any { it in FLIGHT_WORDS } -> TripParser.FLIGHT
        words.any { it in BUS_WORDS } -> TripParser.BUS
        else -> null
    }

    private companion object {
        const val TICKET = "ticket"
        const val MIN_TRIPS_FOR_OWNER = 3
        const val MIN_LENGTH_FOR_TYPO = 6
        const val MAX_PLACES_FOR_MODEL = 20
        const val SQL_BATCH = 500
        val NOT_LETTERS = Regex("[^\\p{L}\\p{M}]+")

        val TRAIN_WORDS = setOf("train", "trains", "irctc", "rail", "railway", "shatabdi", "rajdhani", "vandebharat", "ट्रेन", "रेल")
        val FLIGHT_WORDS = setOf("flight", "flights", "plane", "fly", "flying", "flew", "indigo", "फ्लाइट", "विमान")
        val BUS_WORDS = setOf("bus", "buses", "redbus", "बस")
        val TRAVEL_WORDS = TRAIN_WORDS + FLIGHT_WORDS + BUS_WORDS + setOf(
            "ticket", "tickets", "trip", "trips", "journey", "journeys", "travel", "traveled", "travelled", "travelling",
            "traveling", "pnr", "टिकट", "यात्रा",
        )

        /** These count only together with a place that some ticket names. */
        val MOVING_WORDS = setOf("go", "going", "went", "gone", "reach", "reaching", "leave", "leaving", "visit", "visited", "visiting")
        val OTHER_SUBJECTS = setOf(
            "cab", "cabs", "uber", "ola", "taxi", "hotel", "hotels", "metro", "movie", "concert", "match", "event", "parking", "weather",
        )

        /** What was paid is often in another item (a bank message), and totals belong to the ledger's own sums. */
        val MONEY_WORDS = setOf("fare", "fares", "price", "cost", "costs", "much", "many", "paid", "pay", "amount", "refund", "spent", "spend", "total")
        val DETAIL_WORDS = setOf(
            "pnr", "seat", "seats", "coach", "berth", "time", "depart", "departs", "departure", "arrive", "arrives", "arrival", "platform",
            "status", "class", "number", "name", "named", "who", "whom", "whose", "passenger", "passengers", "reach", "reaches", "long",
            "duration", "id", "transaction", "confirmed", "waiting", "waitlist", "age",
        )
        val LIST_WORDS = setOf("tickets", "trips", "flights", "trains", "buses", "journeys", "all", "list", "every")
        val BARE_TICKET_WORDS = setOf("my", "the", "a", "show", "me", "find", "get", "open", "where", "is", "are", "when", "i", "have", "do", "all", "list", "please")
        val NEXT_WORDS = setOf("next", "upcoming", "coming")
        val MINE_WORDS = setOf("my", "i", "me", "mine", "meri", "mera", "mere", "mujhe", "मेरी", "मेरा", "मैं")
        val BOOKED_WORDS = setOf("booked", "booking", "book", "bought")
        val TOWARDS_WORDS = setOf(
            "to", "for", "towards", "toward", "till", "until", "into", "go", "going", "reach", "reaching", "visit", "visited", "visiting",
        )
        val AWAY_WORDS = setOf("from", "leave", "leaving", "departing")
        val AWAY_AFTER_WORDS = setOf("se", "से")
        val SKIPPED_BEFORE_PLACE = setOf("the", "new", "old")
        val WORDS_AFTER_TO = setOf(
            "me", "my", "be", "go", "travel", "the", "a", "know", "see", "take", "catch", "board", "use", "show", "today", "tomorrow",
        )
    }
}
