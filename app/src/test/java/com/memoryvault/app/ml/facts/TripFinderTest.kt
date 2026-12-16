package com.memoryvault.app.ml.facts

import androidx.room.Room
import com.memoryvault.app.core.common.date.DateResolver
import com.memoryvault.app.core.common.date.IcuRelativeDates
import com.memoryvault.app.core.data.room.MemoryEntity
import com.memoryvault.app.core.data.room.MemoryVaultDatabase
import com.memoryvault.app.ml.rag.LlmService
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

/** The tickets have the layouts of real railway screenshots; names and numbers are made up. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class TripFinderTest {

    private lateinit var db: MemoryVaultDatabase
    private lateinit var ledger: FactLedgerService
    private lateinit var finder: TripFinder
    private lateinit var engine: FactQueryEngine
    private var modelSays: AskedRoute? = null
    private var modelCalls = 0

    private fun day(y: Int, m: Int, d: Int) = LocalDate.of(y, m, d).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()

    @Before
    fun setUp() {
        val ctx = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(ctx, MemoryVaultDatabase::class.java).allowMainThreadQueries().build()
        val resolver = DateResolver(IcuRelativeDates(listOf(Locale.ENGLISH)), listOf(Locale.ENGLISH))
        ledger = FactLedgerService(ctx, resolver, FactStore(db.factDao()), db.factDao(), mockk<LlmService>(relaxed = true))
        val reader = object : RouteReader {
            override suspend fun readRoute(question: String, places: List<String>): AskedRoute? { modelCalls++; return modelSays }
        }
        finder = TripFinder(db.factDao(), db.memoryDao(), resolver, reader).apply { nowProvider = { day(2026, 12, 16) } }
        engine = FactQueryEngine(db.factDao(), db.memoryDao(), resolver, finder)
    }

    @After
    fun tearDown() = db.close()

    private suspend fun save(id: String, text: String, captured: Long) {
        db.memoryDao().insertMemory(
            MemoryEntity(
                id = id, filename = "$id.jpg", title = id, uploadDate = captured, modifiedDate = captured, mimeType = "image/jpeg", size = 1,
                tags = "", userNote = "", ocrText = text, extractedText = "", chunkIds = "", localPath = "", status = "READY", type = "IMAGE",
                errorMessage = "", capturedDate = captured,
            ),
        )
        ledger.indexMemory(id, text, captured)
    }

    private fun ticket(train: String, pnr: String, from: String, to: String, date: String, name: String, ad: String = "") =
        "BOOKING DETAILS\n$train  PNR: $pnr\n17:15  3h:15m  20:30\n$from  $to\n$date  $date\n" +
            "1 Adult | AC Chair car | General | ${from.substringBefore(" (").uppercase()} - ${date.substringAfter(", ")} 2026\n" +
            "BOOK RETURN JOURNEY  Cancellation & Refund\nPassenger Information\n1  $name\nMale | 27 yrs\nBooking Status  Current Status\n$ad"

    /** The vault of the question that went wrong: the newest own ticket there never says "train", the one leaving does. */
    private suspend fun saveAll() {
        save("aug", ticket("NOT AVAILABLE (12058)", "2600000001", "Chandigarh (CDG)", "New Delhi (NDLS)", "Mon, 03 Aug", "ARUN MEHTA", "Order Food - In Train"), day(2026, 7, 30))
        save("oct", ticket("KALKA SHTBDI EX (12005)", "2200000002", "New Delhi (NDLS)", "Chandigarh (CDG)", "Sun, 25 Oct", "VIKRAM RAO", "Order Food\n- In Train"), day(2026, 10, 23))
        save("nov6", ticket("KALKA SHTBDI EX (12005)", "2300000003", "New Delhi (NDLS)", "Chandigarh (CDG)", "Fri, 06 Nov", "ARUN MEHTA"), day(2026, 11, 6))
        save("nov24", ticket("NDLS SHATABDI (12046)", "2400000004", "Chandigarh (CDG)", "New Delhi (NDLS)", "Tue, 24 Nov", "ARUN MEHTA"), day(2026, 11, 24))
        save("nov28", ticket("CDG VANDEBHARAT (20977)", "2200000005", "Jaipur Jn (JP)", "Chandigarh (CDG)", "Sat, 28 Nov", "VIKRAM RAO"), day(2026, 11, 15))
    }

    @Test
    fun `a ticket to a place is the newest own one that goes there`() = runTest {
        saveAll()
        val answer = engine.answer("my train ticket to chandigarh")
        assertNotNull(answer)
        assertTrue(answer!!.text, answer.text.startsWith("Your train ticket from New Delhi to Chandigarh is for 6 Nov 2026 (Arun Mehta)."))
        assertEquals("nov6", answer.sources.first().fileId)
        assertFalse("tickets leaving the place are not shown", answer.sources.any { it.fileId == "aug" || it.fileId == "nov24" })
        assertEquals("plain wording needs no model", 0, modelCalls)
    }

    @Test
    fun `a ticket from a place, a typo and a station code are understood`() = runTest {
        saveAll()
        assertEquals("nov24", finder.find("my train from chandigarh")!!.best.memory.id)
        assertEquals("nov6", finder.find("my ticket to chandigrah")!!.best.memory.id)
        assertEquals("nov6", finder.find("when did I go from delhi to chandigarh")!!.best.memory.id)
        assertEquals("nov28", finder.find("ticket from jaipur to chandigarh")!!.best.memory.id)
        assertEquals("nov28", finder.find("vikram's ticket to chandigarh")!!.best.memory.id)
        assertEquals("oct", finder.find("ticket to chandigarh on 25 october")!!.best.memory.id)
    }

    @Test
    fun `last and next travel need no place`() = runTest {
        saveAll()
        assertEquals("nov24", finder.find("When was my last train travel?")!!.best.memory.id)
        assertNull(finder.find("my next train"))
        finder.nowProvider = { day(2026, 11, 20) }
        assertEquals("nov24", finder.find("my next train")!!.best.memory.id)
    }

    @Test
    fun `the model settles the direction only when the wording does not`() = runTest {
        saveAll()
        modelSays = AskedRoute(null, "Chandigarh")
        assertEquals("nov6", finder.find("chandigarh jaane wali meri ticket")!!.best.memory.id)
        assertEquals(1, modelCalls)
        // Without an answer from the model either direction fits.
        modelSays = null
        assertEquals("nov24", finder.find("my chandigarh ticket")!!.best.memory.id)
        // A question in another script is matched to the saved names by the model.
        modelSays = AskedRoute(null, "Chandigarh")
        assertEquals("nov6", finder.find("मेरी चंडीगढ़ की ट्रेन टिकट")!!.best.memory.id)
    }

    @Test
    fun `questions about other things or unknown places are left to the search`() = runTest {
        saveAll()
        modelSays = AskedRoute(null, "Chandigarh")
        for (q in listOf(
            "my train ticket to lucknow", "my last train to lucknow", "uber to chandigarh", "how much did I pay for my ticket to chandigarh",
            "what is my wifi password", "who trains at the gym", "where did I go for dinner",
        )) assertNull(q, finder.find(q))
    }

    @Test
    fun `a detail of the ticket is not stated from the ledger`() = runTest {
        saveAll()
        assertNull(engine.answer("what is the pnr of my ticket to chandigarh"))
        assertEquals("nov6", finder.find("what is the pnr of my ticket to chandigarh")!!.best.memory.id)
    }

    @Test
    fun `counts follow the route and railway tickets are not bus tickets`() = runTest {
        saveAll()
        assertTrue(engine.answer("how many train tickets to chandigarh do I have")!!.text.contains("3 train tickets"))
        assertTrue(engine.answer("how many train tickets do I have")!!.text.contains("5 train tickets"))
        save("ad", ticket("KALKA SHTBDI EX (12005)", "2200000009", "New Delhi (NDLS)", "Ambala (UMB)", "Sun, 01 Nov", "ARUN MEHTA", "Hotel  Bus"), day(2026, 10, 30))
        assertNull(engine.answer("how many bus tickets do I have"))
    }

    @Test
    fun `a ticket for another kind of travel is kept out`() = runTest {
        saveAll()
        assertNull(finder.find("my flight ticket"))
        assertEquals(setOf("aug", "oct", "nov6", "nov24", "nov28"), finder.idsOfOtherModes("my flight ticket"))
        assertEquals(emptySet<String>(), finder.idsOfOtherModes("my train ticket"))
        assertEquals(emptySet<String>(), finder.idsOfOtherModes("flight or train"))
        assertEquals("nov24", finder.find("my train ticket")!!.best.memory.id)
    }

    @Test
    fun `several tickets are listed`() = runTest {
        saveAll()
        val text = engine.answer("show all tickets to chandigarh")!!.text
        assertTrue(text, text.startsWith("You have 3 saved tickets"))
    }

    @Test
    fun `flights are found by the cities of their airports`() = runTest {
        saveAll()
        save("out", "Itinerary  6Eska\nFlight details\nThu, 03 Dec  PNR: A7B4CD\nDEL  02h 5m  NMI\nDELHI (T3)  Nonstop  NAVI MUMBAI", day(2026, 12, 2))
        val pass = "Boarding Pass  6Eska\nMUMBAI\n(T2)  DELHI (T1)\nBOM  02h 05m  DEL\nDEPARTS DATE  ARRIVES DATE\n04 Dec, 26  05 Dec, 26\nMR ARUN MEHTA\nPNR  Flight  Date"
        save("back", pass, day(2026, 12, 4))
        save("backAgain", pass, day(2026, 12, 4) + 1)
        assertTrue(engine.answer("my flight ticket")!!.text.startsWith("Your flight ticket from Mumbai to Delhi is for 4 Dec 2026 (Arun Mehta). Also saved: 3 Dec 2026 from Delhi to Navi Mumbai."))
        assertEquals("out", finder.find("my flight to mumbai")!!.best.memory.id)
        assertEquals("nov6", finder.find("my train to chandigarh")!!.best.memory.id)
    }

    @Test
    fun `a place no ticket has is not answered with another journey`() = runTest {
        saveAll()
        assertNull(engine.answer("how many train tickets to lucknow do I have"))
        assertNull(engine.answer("how many train tickets to lucknow"))
        assertNull(finder.find("my delhi to lucknow train"))
        assertNull(finder.find("train ticket from lucknow to chandigarh"))
        assertEquals(0, modelCalls)
        // Dates, passengers and everyday words after "to", "from" and "for" are no places.
        assertTrue(engine.answer("how many train tickets do I have for november")!!.text.contains("3 train tickets"))
        assertTrue(engine.answer("how many train tickets from 2026")!!.text.contains("5 train tickets"))
        assertEquals("nov28", finder.find("train ticket to chandigarh for vikram")!!.best.memory.id)
    }

    @Test
    fun `both ends are read from the wording without the model`() = runTest {
        saveAll()
        assertEquals("nov24", finder.find("my Chandigarh to Delhi train")!!.best.memory.id)
        assertEquals("nov24", finder.find("ticket for chandigarh to new delhi")!!.best.memory.id)
        assertEquals("nov6", finder.find("delhi se chandigarh ki meri ticket")!!.best.memory.id)
        assertEquals("nov6", finder.find("my chandigarh ticket from delhi")!!.best.memory.id)
        assertEquals(0, modelCalls)
    }

    @Test
    fun `two places without a direction both count`() = runTest {
        saveAll()
        assertEquals("nov28", finder.find("chandigarh jaipur ticket")!!.best.memory.id)
        assertEquals(1, modelCalls)
        modelSays = AskedRoute("Chandigarh", "New Delhi")
        assertEquals("nov24", finder.find("my chandigarh delhi ticket")!!.best.memory.id)
    }

    @Test
    fun `the model is asked once for a question and not at all when no place is named`() = runTest {
        saveAll()
        modelSays = AskedRoute(null, "Chandigarh")
        val question = "pnr of my chandigarh ticket"
        assertNull(engine.answer(question))
        assertEquals("nov6", finder.find(question)!!.best.memory.id)
        assertEquals(1, modelCalls)
        finder.find("मेरी आखिरी ट्रेन कौन सी थी?")
        assertEquals(1, modelCalls)
    }

    @Test
    fun `the model's reply is read leniently but only for known places`() {
        val places = listOf("New Delhi", "Chandigarh")
        assertEquals(AskedRoute(null, "Chandigarh"), RouteReader.parse(" FROM=NONE; TO=Chandigarh.", places))
        assertEquals(AskedRoute("New Delhi", "Chandigarh"), RouteReader.parse("from = delhi; to = CHANDIGARH\n", places))
        assertNull(RouteReader.parse("FROM=NONE; TO=Lucknow", places))
        assertNull(RouteReader.parse("I cannot tell", places))
    }

    @Test
    fun `the same ticket in two spellings is one trip`() = runTest {
        save("a", ticket("KALKA SHTBDI EX (12005)", "2300000003", "New Delhi (NDLS)", "Chandigarh (CDG)", "Fri, 06 Nov", "ARUN MEHTA"), day(2026, 11, 5))
        save("b", ticket("KALKA SHTBDI EX (12005)", "2300000003", "NEW DELHI (NDLS)", "CHANDIGARH (CDG)", "Fri, 06 Nov", "Arun Mehta"), day(2026, 11, 6))
        assertTrue(finder.find("my train ticket to chandigarh")!!.others.isEmpty())
    }

    @Test
    fun `a boarding pass with codes only shows the codes as proof, and old city names are understood`() = runTest {
        save("pass", "Boarding Pass IndiGo\nBOM  02h 05m  BLR\n04 Dec, 26\nMr. Arun Mehta  Seat 26F", day(2026, 12, 4))
        val answer = engine.answer("my flight to bangalore")!!
        assertTrue(answer.text, answer.text.startsWith("Your flight ticket from Mumbai to Bengaluru is for 4 Dec 2026 (Arun Mehta)."))
        assertEquals("BOM|BLR", answer.proofQuery)
    }
}
