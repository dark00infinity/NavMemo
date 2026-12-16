package com.memoryvault.app.ml.facts

/** A stretch of an item's text: what it says and where it stands. */
data class TextSpan(val text: String, val start: Int, val end: Int)

/** What a ticket says about its journey. A part that the text does not settle is null (or empty), never guessed. */
data class ParsedTrip(
    val mode: String?,
    val origin: TextSpan?,
    val destination: TextSpan?,
    val passengers: List<TextSpan> = emptyList(),
)

/**
 * Reads the journey out of a ticket's text: train, flight or bus, where it starts, where it ends and who travels.
 *
 * Which end is which comes from the layout: a ticket prints the departure on the left and the arrival on the right, and
 * [com.memoryvault.app.ml.ocr.OcrLayout] keeps such a row on one line ("New Delhi (NDLS)  Chandigarh (CDG)"). Text read before that
 * lists the two stations apart from each other in any order, so there the order is not trusted; the line naming the boarding
 * station ("General | NEW DELHI - 06 Nov 2026") says where the journey starts instead.
 */
object TripParser {

    const val TRAIN = "train"
    const val FLIGHT = "flight"
    const val BUS = "bus"

    fun parse(text: String): ParsedTrip {
        val mode = modeOf(text)
        val isFlight = mode == FLIGHT
        val route = (if (isFlight) airportsOnOneRow(text) else null) ?: route(text) ?: return ParsedTrip(mode, null, null, passengers(text))
        // The same letters are an airport on a flight and a station on a train ("CDG" is Chandigarh there), so only a flight's are looked up.
        val (origin, destination) = if (isFlight) city(route.first) to city(route.second) else route
        return ParsedTrip(mode, origin, destination, passengers(text))
    }

    /** The seats a railway ticket gives, in words: "CNF/C8/39/WS" is "coach C8, seat 39, window side, confirmed". */
    fun seats(text: String): List<String> = SEAT.findAll(text).map { m ->
        val (status, coach, seat, side) = m.destructured
        listOfNotNull(
            "coach $coach",
            "seat $seat",
            when (side) { "" -> null; "WS" -> "window side"; else -> side },
            when (status) { "CNF" -> "confirmed"; "WL" -> "waiting list"; else -> status },
        ).joinToString(", ")
    }.distinct().toList()

    /** Railway marks come first: a railway ticket also advertises buses and hotels. The bare words decide only when nothing better does. */
    private fun modeOf(text: String): String? = when {
        TRAIN_MARKS.containsMatchIn(text) -> TRAIN
        FLIGHT_MARKS.containsMatchIn(text) -> FLIGHT
        BUS_MARKS.containsMatchIn(text) -> BUS
        else -> listOf(TRAIN, FLIGHT, BUS).singleOrNull { Regex("(?i)(?<![A-Za-z])$it(?![A-Za-z])").containsMatchIn(text) }
    }

    private fun route(text: String): Pair<TextSpan, TextSpan>? =
        stationsOnOneRow(text) ?: codesInHeading(text) ?: boardingStation(text) ?: namesInSentence(text)

    /** "BOM  02h 05m  DEL" */
    private fun airportsOnOneRow(text: String): Pair<TextSpan, TextSpan>? =
        AIRPORT_ROW.find(text)?.let { span(it.groups[1]!!) to span(it.groups[2]!!) }?.takeIf { (from, to) -> from.text != to.text }

    /** The city an airport code stands for: nobody asks for the flight to "BOM". */
    private fun city(span: TextSpan): TextSpan = AIRPORT_CITIES[span.text]?.let { span.copy(text = it) } ?: span

    /** The airport codes a ticket may print in place of the name of [city]. */
    fun airportCodes(city: String): List<String> = AIRPORT_CITIES.filterValues { it == city }.keys.toList()

    /** "New Delhi (NDLS)  Chandigarh (CDG)" */
    private fun stationsOnOneRow(text: String): Pair<TextSpan, TextSpan>? {
        var offset = 0
        for (line in text.split('\n')) {
            val found = stations(line, offset)
            if (found.size == 2 && found[0].code != found[1].code) return found[0].name to found[1].name
            offset += line.length + 1
        }
        return null
    }

    /** "CDG TO NDLS", with the names of the stations when the text has them. */
    private fun codesInHeading(text: String): Pair<TextSpan, TextSpan>? {
        val known = stations(text, 0).associateBy { it.code }
        for (m in CODE_PAIR.findAll(text)) {
            val (from, to) = m.groups[1]!! to m.groups[2]!!
            if (from.value == to.value || from.value in NOT_A_STATION || to.value in NOT_A_STATION) continue
            // An arrow or a dash between two short words is only a route when the text knows one of them as a station, or it is a flight.
            val spelled = m.value.contains(" TO ", ignoreCase = true)
            if (!spelled && from.value !in known && to.value !in known && !FLIGHT_MARKS.containsMatchIn(text)) continue
            return (known[from.value]?.name ?: span(from)) to (known[to.value]?.name ?: span(to))
        }
        return null
    }

    /** "General | NEW DELHI - 06 Nov 2026" names where the journey starts; the one other station is then where it ends. */
    private fun boardingStation(text: String): Pair<TextSpan, TextSpan>? {
        val all = stations(text, 0).distinctBy { it.code }
        if (all.size != 2) return null
        val boarding = BOARDING_LINE.findAll(text).map { PlaceNames.key(it.groupValues[1]) }.firstOrNull { it.isNotEmpty() } ?: return null
        val start = all.filter { PlaceNames.key(it.name.text) == boarding }
        if (start.size != 1) return null
        return start.single().name to all.single { it !== start.single() }.name
    }

    /** "Train from Pune to Mumbai" in a note or a message. */
    private fun namesInSentence(text: String): Pair<TextSpan, TextSpan>? =
        NAMES_TO.find(text)?.let { span(it.groups[1]!!) to span(it.groups[2]!!) }

    private class Station(val name: TextSpan, val code: String)

    private fun stations(text: String, offset: Int): List<Station> = STATION.findAll(text).mapNotNull { m ->
        val code = m.groupValues[2].ifEmpty { m.groupValues[3] }
        val name = m.groups[1]!!
        if (code in NOT_A_STATION || NOT_A_PLACE.containsMatchIn(name.value)) return@mapNotNull null
        Station(TextSpan(name.value, name.range.first + offset, name.range.last + 1 + offset), code)
    }.toList()

    private fun passengers(text: String): List<TextSpan> =
        (PASSENGER.findAll(text) + FLYER.findAll(text)).map { span(it.groups[1]!!) }.filter { !NOT_A_PERSON.containsMatchIn(it.text) }.distinctBy { it.text.uppercase() }.toList()

    private fun span(group: MatchGroup) = TextSpan(group.value, group.range.first, group.range.last + 1)

    // Station names are read within one line; two spaces separate the columns of a row.
    private const val NAME = """[A-Z][A-Za-z.']*(?: [A-Za-z.']+){0,3}"""

    /** Text recognition now and then loses one of the two brackets: "Jaipur Jn JP)". */
    private val STATION = Regex("""($NAME)(?: ?\(([A-Z]{2,5})(?![A-Za-z])\)?| ([A-Z]{2,5})\))""")
    private val SEAT = Regex("""(?<![A-Za-z])(CNF|RAC|WL) ?/ ?([A-Z]{1,3}\d{1,2}) ?/ ?(\d{1,3})(?: ?/ ?([A-Z]{2}))?(?![A-Za-z\d])""")
    private val CODE_PAIR = Regex("""(?<![A-Za-z])([A-Z]{2,5}) *(?:TO|to|→|➔|–|-|>) *([A-Z]{2,5})(?![A-Za-z])""")
    private val BOARDING_LINE = Regex("""\|\s*([A-Za-z][A-Za-z. ]{2,30}?)\s*(?:\([A-Z]{2,5}\)\s*)?[-–|]\s*\d{1,2}\s+[A-Za-z]{3}""")
    private val NAMES_TO = Regex("""(?:[Tt]rain|[Ff]light|[Bb]us|[Tt]icket|[Jj]ourney|[Tt]ravel)[^\n.]{0,24}?\b(?:from )?([A-Z][a-z]+(?: [A-Z][a-z]+)?) to ([A-Z][a-z]+(?: [A-Z][a-z]+)?)\b""")
    private val PASSENGER = Regex("""(?m)^\s*(?:\d{1,2}[.)]?\s+)?([A-Z][A-Za-z.']*(?: [A-Z][A-Za-z.']*){0,3})\s*\n\s*(?:Male|Female|Transgender)\b""")

    /** "MR ARUN MEHTA" or "Mr. Arun Mehta", alone on its line or in a column of a row. */
    private val FLYER = Regex("""(?m)(?:^\s*| {2})(?:MR|MRS|MS|MISS|MSTR|Mr|Mrs|Ms|Miss|Mstr)\.? ([A-Z][A-Za-z.']*(?: [A-Z][A-Za-z.']*){0,3})(?=\s*$| {2})""")
    private val AIRPORT_ROW = Regex("""(?<![A-Za-z])([A-Z]{3})\s+\d{1,2} ?h[ :]*(?:\d{1,2} ?m)?\s+([A-Z]{3})(?![A-Za-z])""")

    private val AIRPORT_CITIES = mapOf(
        "DEL" to "Delhi", "BOM" to "Mumbai", "NMI" to "Navi Mumbai", "BLR" to "Bengaluru", "MAA" to "Chennai", "HYD" to "Hyderabad",
        "CCU" to "Kolkata", "AMD" to "Ahmedabad", "PNQ" to "Pune", "GOI" to "Goa", "GOX" to "Goa", "COK" to "Kochi", "IXC" to "Chandigarh",
        "JAI" to "Jaipur", "LKO" to "Lucknow", "PAT" to "Patna", "GAU" to "Guwahati", "BBI" to "Bhubaneswar", "IDR" to "Indore",
        "NAG" to "Nagpur", "SXR" to "Srinagar", "IXJ" to "Jammu", "ATQ" to "Amritsar", "VNS" to "Varanasi", "UDR" to "Udaipur",
        "JDH" to "Jodhpur", "IXL" to "Leh", "DED" to "Dehradun", "TRV" to "Thiruvananthapuram", "VTZ" to "Visakhapatnam",
        "CJB" to "Coimbatore", "STV" to "Surat", "BDQ" to "Vadodara", "RPR" to "Raipur", "IXR" to "Ranchi", "BHO" to "Bhopal",
        "IXB" to "Bagdogra", "IXE" to "Mangaluru", "AYJ" to "Ayodhya", "DXB" to "Dubai", "AUH" to "Abu Dhabi", "SIN" to "Singapore",
        "BKK" to "Bangkok", "LHR" to "London", "JFK" to "New York",
    )

    private val NOT_A_STATION = setOf("CC", "EC", "EA", "EV", "FC", "VS", "SL", "GN", "TQ", "PT", "LD", "CNF", "RAC", "WL", "PDF", "PNR", "INR", "AC", "IN", "ID", "AM", "PM", "IST", "GST", "IRCTC")
    private val NOT_A_PLACE = Regex("""(?i)\b(?:car|chair|class|executive|anubhuti|vistadome|sitting|quota|tier|sleeper|general|shatabdi|express|rajdhani|fare|status|id|number)\b""")
    private val NOT_A_PERSON = Regex("""(?i)\b(?:passenger|information|status|details|adult|child|journey)\b""")

    private val TRAIN_MARKS = Regex("""(?i)(?<![A-Za-z])(?:irctc|shatabdi|shatabadi|shtbdi|rajdhani|vande ?bharat|duronto|jan ?shatabdi|garib ?rath|retiring room|railways?|chair car|order food ?- ?in train|ncrtc)(?![A-Za-z])""")
    private val FLIGHT_MARKS = Regex("""(?i)(?<![A-Za-z])(?:flight|indigo|air india|spicejet|vistara|akasa|airlines?|airways|boarding pass|digi ?yatra|web check-?in)(?![A-Za-z])""")
    private val BUS_MARKS = Regex("""(?i)(?<![A-Za-z])(?:redbus|abhibus|bus operator|boarding point|volvo)(?![A-Za-z])""")
}

/** Compares place names the way people write them: "Delhi" is "New Delhi (NDLS)", "Jaipur" is "JAIPUR JN.". */
object PlaceNames {

    /** The telling words of a place name, lower case; every word when there is none but filler. */
    fun key(name: String): String {
        val words = name.lowercase().split(NOT_LETTERS).filter { it.isNotEmpty() }.map(::word)
        return words.filter { it !in FILLER }.ifEmpty { words }.joinToString(" ")
    }

    /** "NEW DELHI" as "New Delhi"; a name already in mixed case, or a bare code, is left as it is. */
    fun display(name: String): String =
        if (name.length <= 5 && ' ' !in name && name.all { it.isUpperCase() }) name
        else if (name.any { it.isLowerCase() }) name
        else name.lowercase().split(' ').joinToString(" ") { word -> word.replaceFirstChar { it.uppercase() } }

    /** One lower-case word of a name, under the name the city has today: "bombay" is "mumbai". */
    fun word(said: String): String = TODAYS_NAMES[said] ?: said

    private val NOT_LETTERS = Regex("[^\\p{L}\\p{M}]+")
    private val TODAYS_NAMES = mapOf(
        "bangalore" to "bengaluru", "bombay" to "mumbai", "calcutta" to "kolkata", "madras" to "chennai", "cochin" to "kochi",
        "poona" to "pune", "baroda" to "vadodara", "trivandrum" to "thiruvananthapuram", "mangalore" to "mangaluru",
        "vizag" to "visakhapatnam", "benares" to "varanasi", "banaras" to "varanasi", "gurgaon" to "gurugram", "allahabad" to "prayagraj",
    )
    private val FILLER = setOf("new", "old", "navi", "jn", "junction", "city", "cantt", "central", "airport", "railway", "station", "terminus", "terminal", "intl", "international")
}
