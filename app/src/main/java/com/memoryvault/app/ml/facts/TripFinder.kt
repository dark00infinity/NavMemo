package com.memoryvault.app.ml.facts

import com.memoryvault.app.core.common.date.DateResolver
import com.memoryvault.app.core.common.text.WordTokenizer
import com.memoryvault.app.core.data.room.FactDao
import com.memoryvault.app.core.data.room.MemoryDao
import com.memoryvault.app.core.data.room.MemoryEntity
import com.memoryvault.app.ml.rag.SpellCorrector
import com.memoryvault.app.ml.rag.TemporalIntent
import kotlinx.coroutines.CancellationException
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

    companion object {
        /** Reads "FROM=Pune; TO=NONE." as ends of a journey; a name counts only when it is one of [places]. */
        fun parse(reply: String, places: List<String>): AskedRoute? {
            fun end(label: String): String? {
                val said = Regex("""$label\s*=\s*([^;\n]+)""", RegexOption.IGNORE_CASE).find(reply)?.groupValues?.get(1) ?: return null
                return places.firstOrNull { PlaceNames.key(it) == PlaceNames.key(said) }
            }
            return AskedRoute(end("FROM"), end("TO")).takeIf { it.origin != null || it.destination != null }
        }
    }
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

    /** One question is looked at by the ledger and then by the search: the model is asked once for both. */
    private class ModelReading(val question: String, val places: List<String>, val route: AskedRoute?, val atMillis: Long)

    @Volatile
    private var lastReading: ModelReading? = null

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
        val asked = routeAsked(question, words, trips)
        // "Delhi to Jaipur" with no ticket to Jaipur: another ticket from Delhi is not the answer.
        if (asked.namesUnknownPlace) return null
        val route = asked.route
        if (route == null) {
            // Without a place, only "my last train travel", "my next flight" or a bare "my train ticket" says which ticket is meant.
            val picksOne = order != TemporalIntent.Order.NONE || wantsNext || words.all { it in BARE_TICKET_WORDS || it in TRAVEL_WORDS }
            if (mode == null || !picksOne) return null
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

    /**
     * The items whose ticket fits the places named in [question]: none of them when it names a place that no ticket has, and
     * null when it names no place at all, so that nothing is filtered.
     */
    suspend fun idsOnAskedRoute(question: String): Set<String>? {
        val trips = trips()
        if (trips.isEmpty()) return null
        val asked = routeAsked(question, WordTokenizer.words(question).map { it.text }, trips)
        if (asked.namesUnknownPlace) return emptySet()
        val route = asked.route ?: return null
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
            else listOf(trip.dateMillis, trip.origin?.let(PlaceNames::key), trip.destination?.let(PlaceNames::key), trip.passengers.map(::nameKey).sorted()).joinToString("|")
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

    /** Place names as [PlaceNames.key]s. [open] holds the places whose end the question leaves open: they are one end or the other. */
    private class Route(val origin: String?, val destination: String?, val open: Set<String> = emptySet()) {
        fun fits(trip: Trip): Boolean {
            val from = trip.origin?.let(PlaceNames::key)
            val to = trip.destination?.let(PlaceNames::key)
            return (origin == null || origin == from) && (destination == null || destination == to) && open.all { it == from || it == to }
        }
    }

    private class AskedPlaces(val route: Route?, val namesUnknownPlace: Boolean)

    /** A saved place that the question names, at the words [first]..[last]. */
    private class Mention(val key: String, val first: Int, val last: Int)

    private suspend fun routeAsked(question: String, words: List<String>, trips: List<Trip>): AskedPlaces {
        val names = trips.flatMap { listOfNotNull(it.origin, it.destination) }
        val mentions = mentionsOf(names.map(PlaceNames::key).distinct(), words)
        if (namesUnknownPlace(question, words, mentions, trips)) return AskedPlaces(null, namesUnknownPlace = true)

        var origin: String? = null
        var destination: String? = null
        val open = LinkedHashSet<String>()
        for (place in mentions) {
            val before = words.take(place.first).lastOrNull { it !in SKIPPED_BEFORE_PLACE }
            val after = words.drop(place.last + 1).firstOrNull()
            val another = mentions.any { it.first > place.last && it.key != place.key }
            when {
                // "for Chandigarh to Delhi": the word between two places outweighs the one before.
                after in BETWEEN_PLACES && another || after in AWAY_AFTER_WORDS -> origin = place.key
                before in TOWARDS_WORDS -> destination = place.key
                before in AWAY_WORDS -> origin = place.key
                else -> open += place.key
            }
        }
        open -= setOfNotNull(origin, destination)
        // "Chandigarh ticket from Delhi": with one end given, the other place is the other end.
        if (open.size == 1 && (origin == null) != (destination == null)) {
            if (origin == null) origin = open.first() else destination = open.first()
            open.clear()
        }
        if (open.isEmpty() && mentions.isNotEmpty()) return AskedPlaces(Route(origin, destination), namesUnknownPlace = false)

        // The wording leaves the direction open, or names something in a script the tickets are not written in: ask the model.
        val otherScript = mentions.isEmpty() && words.any { word -> word !in OTHER_SCRIPT_PLAIN_WORDS && word.any(::isOtherScript) }
        if (open.isEmpty() && !otherScript) return AskedPlaces(null, namesUnknownPlace = false)
        val places = names.groupBy(PlaceNames::key).map { (_, same) -> PlaceNames.display(same.first()) }.take(MAX_PLACES_FOR_MODEL)
        val read = modelReading(question, places)
        // The model may say which end a named place is; only for another script may it also say which place is named.
        fun usable(name: String?): String? = name?.let(PlaceNames::key)?.takeIf { otherScript || it in open }
        val from = origin ?: usable(read?.origin)
        val to = destination ?: usable(read?.destination)?.takeIf { it != from }
        val stillOpen = open - setOfNotNull(from, to)
        val route = Route(from, to, stillOpen).takeIf { from != null || to != null || stillOpen.isNotEmpty() }
        return AskedPlaces(route, namesUnknownPlace = false)
    }

    private suspend fun modelReading(question: String, places: List<String>): AskedRoute? {
        val now = System.currentTimeMillis()
        lastReading?.takeIf { it.question == question && it.places == places && now - it.atMillis in 0..READING_KEPT_MILLIS }?.let { return it.route }
        val route = try {
            routeReader.readRoute(question, places)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        lastReading = ModelReading(question, places, route, System.currentTimeMillis())
        return route
    }

    private fun isOtherScript(c: Char): Boolean =
        c.isLetter() && Character.UnicodeScript.of(c.code).let { it != Character.UnicodeScript.LATIN && it != Character.UnicodeScript.COMMON }

    /** Where [words] name one of [keys], in reading order; a longer name takes its words before a shorter one can. */
    private fun mentionsOf(keys: List<String>, words: List<String>): List<Mention> {
        val said = words.map(PlaceNames::word)
        val taken = HashSet<Int>()
        val found = ArrayList<Mention>()
        for (key in keys.filter { it.isNotEmpty() }.sortedByDescending { it.count { c -> c == ' ' } }) {
            val place = key.split(' ')
            for (i in 0..said.size - place.size) {
                if (place.indices.any { i + it in taken } || !place.indices.all { sameWord(said[i + it], place[it]) }) continue
                taken += place.indices.map { i + it }
                found += Mention(key, i, i + place.size - 1)
            }
        }
        return found.sortedBy { it.first }
    }

    private fun sameWord(said: String, saved: String): Boolean =
        said == saved || (minOf(said.length, saved.length) >= MIN_LENGTH_FOR_TYPO && SpellCorrector.withinOneEdit(said, saved))

    /**
     * Whether "to" or "from" leads to a word that can only be a place no saved ticket has ("my next train to lucknow"). Dates,
     * passengers and ordinary words after them are not places.
     */
    private fun namesUnknownPlace(question: String, words: List<String>, mentions: List<Mention>, trips: List<Trip>): Boolean {
        val dateWords = dateResolver.resolve(question, nowProvider())?.let { it.firstWord..it.lastWord } ?: IntRange.EMPTY
        val people by lazy { trips.flatMap { it.passengers }.flatMap(::nameWords).toSet() }
        return words.indices.any { i ->
            if (words[i] !in LEADS_TO_PLACE) return@any false
            val next = (i + 1 until words.size).firstOrNull { words[it] !in SKIPPED_BEFORE_PLACE } ?: return@any false
            val word = words[next]
            mentions.none { next in it.first..it.last } && next !in dateWords && word !in WORDS_AFTER_TO && word !in TRAVEL_WORDS &&
                word !in MOVING_WORDS && word !in DETAIL_WORDS && word.none { it.isDigit() } && word !in people
        }
    }

    private fun modeAsked(words: List<String>): String? = when {
        words.any { it in TRAIN_WORDS } -> TripParser.TRAIN
        words.any { it in FLIGHT_WORDS } -> TripParser.FLIGHT
        words.any { it in BUS_WORDS } -> TripParser.BUS
        else -> null
    }

    companion object {
        /** Whether [question] is about getting from one place to another. */
        fun isAboutTravel(question: String): Boolean =
            WordTokenizer.words(question).any { it.text in TRAVEL_WORDS || it.text in MOVING_WORDS || it.text in RIDE_WORDS }

        private const val TICKET = "ticket"
        private const val MIN_TRIPS_FOR_OWNER = 3
        private const val MIN_LENGTH_FOR_TYPO = 6
        private const val MAX_PLACES_FOR_MODEL = 20
        private const val SQL_BATCH = 500
        private const val READING_KEPT_MILLIS = 60_000L
        private val NOT_LETTERS = Regex("[^\\p{L}\\p{M}]+")

        /** Rides that are no ticket, but still go from one place to another. */
        private val RIDE_WORDS = setOf("cab", "cabs", "uber", "ola", "taxi", "metro", "ride", "rides")
        private val TRAIN_WORDS = setOf("train", "trains", "irctc", "rail", "railway", "shatabdi", "rajdhani", "vandebharat", "ट्रेन", "रेल")
        private val FLIGHT_WORDS = setOf("flight", "flights", "plane", "fly", "flying", "flew", "indigo", "फ्लाइट", "विमान")
        private val BUS_WORDS = setOf("bus", "buses", "redbus", "बस")
        private val TRAVEL_WORDS = TRAIN_WORDS + FLIGHT_WORDS + BUS_WORDS + setOf(
            "ticket", "tickets", "trip", "trips", "journey", "journeys", "travel", "traveled", "travelled", "travelling",
            "traveling", "pnr", "टिकट", "यात्रा",
        )

        /** These count only together with a place that some ticket names. */
        private val MOVING_WORDS = setOf("go", "going", "went", "gone", "reach", "reaching", "leave", "leaving", "visit", "visited", "visiting")
        private val OTHER_SUBJECTS = setOf(
            "cab", "cabs", "uber", "ola", "taxi", "hotel", "hotels", "metro", "movie", "concert", "match", "event", "parking", "weather",
        )

        /** What was paid is often in another item (a bank message), and totals belong to the ledger's own sums. */
        private val MONEY_WORDS = setOf("fare", "fares", "price", "cost", "costs", "much", "many", "paid", "pay", "amount", "refund", "spent", "spend", "total")
        private val DETAIL_WORDS = setOf(
            "pnr", "seat", "seats", "coach", "berth", "time", "depart", "departs", "departure", "arrive", "arrives", "arrival", "platform",
            "status", "class", "number", "name", "named", "who", "whom", "whose", "passenger", "passengers", "reach", "reaches", "long",
            "duration", "id", "transaction", "confirmed", "waiting", "waitlist", "age",
        )
        private val LIST_WORDS = setOf("tickets", "trips", "flights", "trains", "buses", "journeys", "all", "list", "every")
        private val BARE_TICKET_WORDS = setOf("my", "the", "a", "show", "me", "find", "get", "open", "where", "is", "are", "when", "i", "have", "do", "all", "list", "please")
        private val NEXT_WORDS = setOf("next", "upcoming", "coming")
        private val MINE_WORDS = setOf("my", "i", "me", "mine", "meri", "mera", "mere", "mujhe", "मेरी", "मेरा", "मैं")
        private val BOOKED_WORDS = setOf("booked", "booking", "book", "bought")
        private val TOWARDS_WORDS = setOf(
            "to", "for", "towards", "toward", "till", "until", "into", "go", "going", "reach", "reaching", "visit", "visited", "visiting",
        )
        private val AWAY_WORDS = setOf("from", "leave", "leaving", "departing")
        private val AWAY_AFTER_WORDS = setOf("se", "से")
        private val BETWEEN_PLACES = setOf("to", "till", "until")
        private val LEADS_TO_PLACE = setOf("to", "from", "for")
        private val SKIPPED_BEFORE_PLACE = setOf("the", "new", "old", "navi")

        /** Hindi words of a travel question that name no place, so that they alone do not wake the model. */
        private val OTHER_SCRIPT_PLAIN_WORDS = setOf(
            "मेरी", "मेरा", "मेरे", "मैं", "मुझे", "हमारी", "ट्रेन", "रेल", "फ्लाइट", "विमान", "बस", "टिकट", "यात्रा", "सफर", "आखिरी", "पिछली", "अगली",
            "पहली", "नई", "कौन", "कौनसी", "सी", "सा", "कब", "कहाँ", "कहां", "क्या", "कितनी", "कितने", "थी", "था", "है", "हैं", "की", "का", "के", "को",
            "से", "में", "पर", "वाली", "वाला", "दिखाओ", "दिखाएं", "बताओ", "जाने", "जाना", "गया", "गई", "सब", "सभी", "और",
        )
        private val WORDS_AFTER_TO = setOf(
            "me", "my", "mine", "us", "our", "you", "your", "him", "her", "them", "be", "know", "see", "take", "catch", "board", "use",
            "show", "book", "pay", "get", "find", "have", "check", "today", "tomorrow", "yesterday", "now", "this", "that", "last", "next", "each",
            "every", "all", "both", "any", "a", "an", "one", "two", "both", "work", "home", "date", "which", "where", "when", "what", "who",
            "january", "february", "march", "april", "may", "june", "july", "august", "september", "october", "november", "december",
            "jan", "feb", "mar", "apr", "jun", "jul", "aug", "sep", "sept", "oct", "nov", "dec",
            "monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday",
        )
    }
}
