package com.memoryvault.app.ml.rag

import android.content.Context
import androidx.room.Room
import com.memoryvault.app.core.common.date.DateAnnotator
import com.memoryvault.app.core.common.date.DateResolver
import com.memoryvault.app.core.common.date.IcuRelativeDates
import com.memoryvault.app.core.data.room.ChunkEntity
import com.memoryvault.app.core.data.room.MemoryEntity
import com.memoryvault.app.core.data.room.MemoryVaultDatabase
import com.memoryvault.app.ml.vector.VectorSearchResult
import com.memoryvault.app.ml.vector.VectorStore
import io.mockk.coEvery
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
import java.util.Calendar
import java.util.Locale

/** The real retrieval pipeline over a real database; only vector search is faked. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RetrievalPipelineIntegrationTest {

    private lateinit var db: MemoryVaultDatabase
    private val vectors = mockk<VectorStore>()
    private lateinit var pipeline: RetrievalPipeline
    private var expansion: List<String> = emptyList()
    private var onlyAsksForList = true
    private var onlyAsksForSeveral = false
    private var listIntentAsked = 0
    private val expander = object : QueryExpander {
        override suspend fun expand(question: String): List<String> = expansion
        override suspend fun asksOnlyForList(question: String): Boolean {
            listIntentAsked++
            return onlyAsksForList
        }
        override suspend fun asksForSeveral(question: String): Boolean = onlyAsksForSeveral
    }

    private val now = System.currentTimeMillis()
    private val day = 24L * 60 * 60 * 1000
    private lateinit var indexer: com.memoryvault.app.ml.storage.ChunkDateIndexer

    @Before
    fun setUp() {
        val context: Context = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(context, MemoryVaultDatabase::class.java).allowMainThreadQueries().build()
        coEvery { vectors.search(any(), any()) } returns emptyList()
        val locales = listOf(Locale.ENGLISH, Locale.FRENCH)
        val dates = IcuRelativeDates(locales)
        val resolver = DateResolver(dates, locales)
        indexer = com.memoryvault.app.ml.storage.ChunkDateIndexer(resolver, db.chunkDao())
        pipeline = RetrievalPipeline(
            vectors, db.memoryDao(), db.chunkDao(), ChunkKeywordSearch(db.chunkDao(), db.memoryDao()),
            PromptBuilder(DateAnnotator(resolver, dates)), resolver, expander, VocabularyIndex(db.chunkDao()),
        )
    }

    @After
    fun tearDown() {
        db.close()
    }

    private suspend fun memory(id: String, filename: String, captured: Long = now, note: String = "") {
        db.memoryDao().insertMemory(
            MemoryEntity(
                id = id, filename = filename, title = filename, uploadDate = captured, modifiedDate = captured,
                mimeType = "text/plain", size = 1, tags = "", userNote = note, ocrText = "", extractedText = "",
                chunkIds = "", localPath = "", status = "READY", type = "TEXT", errorMessage = "",
                sourceUri = "", capturedDate = captured,
            ),
        )
    }

    private suspend fun chunk(id: String, fileId: String, text: String, index: Int = 0) {
        db.chunkDao().insertChunks(listOf(ChunkEntity(id, text, fileId, index, null)))
    }

    private fun denseHit(chunkId: String, fileId: String, text: String = "") =
        VectorSearchResult(chunkId, fileId, text, 0.9f)

    // ---- ordinary questions ----

    @Test
    fun `an empty vault gives an empty context and still a usable prompt`() = runTest {
        val result = pipeline.retrieve("who is Aman")
        assertTrue(result.chunks.isEmpty())
        assertTrue(result.sources.isEmpty())
        assertTrue(result.augmentedPrompt.contains("Question: who is Aman"))
        assertFalse(result.augmentedPrompt.contains("<context>"))
    }

    @Test
    fun `keyword search alone finds the right chunk`() = runTest {
        memory("m1", "policy.txt")
        memory("m2", "hotel.txt")
        chunk("c1", "m1", "Health insurance premium Rs 14,200 due 30 November")
        chunk("c2", "m2", "Hotel Lakeview booking confirmation")
        val result = pipeline.retrieve("when is my insurance premium due")
        assertEquals(listOf("c1"), result.chunks.map { it.id })
        assertEquals(listOf("policy.txt"), result.sources.map { it.filename })
        assertTrue(result.augmentedPrompt.contains("Rs 14,200"))
    }

    @Test
    fun `a mistyped word still finds the item`() = runTest {
        memory("m1", "passport.txt")
        memory("m2", "dentist.txt")
        chunk("c1", "m1", "Passport renewal appointment at the Seva Kendra on 18 November")
        chunk("c2", "m2", "Dentist appointment on 9 November")
        // enough other text for ordinary words ("is", "my") to count as common
        for (i in 1..25) chunk("filler$i", "m1", "this is my unrelated filler text number $i", i)
        val result = pipeline.retrieve("when is my passprt appointment")
        assertEquals("c1", result.chunks.first().id)
    }

    @Test
    fun `the corrected question is searched semantically as well as the original`() = runTest {
        memory("m1", "passport.txt")
        chunk("c1", "m1", "Passport renewal appointment")
        pipeline.retrieve("where is my passprt")
        io.mockk.coVerify { vectors.search("where is my passport", any()) }
        io.mockk.coVerify { vectors.search("where is my passprt", any()) } // the question as typed is searched too
    }

    @Test
    fun `a word that is saved is not changed`() = runTest {
        memory("m1", "a.txt")
        chunk("c1", "m1", "Passport renewal appointment")
        pipeline.retrieve("where is my passport")
        io.mockk.coVerify { vectors.search("where is my passport", any()) }
    }

    @Test
    fun `words added later are known to the corrector`() = runTest {
        memory("m1", "a.txt")
        chunk("c1", "m1", "Passport renewal appointment")
        pipeline.retrieve("hello")
        memory("m2", "b.txt")
        chunk("c2", "m2", "Electricity bill for October")
        val result = pipeline.retrieve("electricty bill")
        assertEquals("c2", result.chunks.first().id)
    }

    @Test
    fun `an identifier misread by text recognition is still found`() = runTest {
        memory("m1", "flight.pdf")
        memory("m2", "wifi.txt")
        chunk("c1", "m1", "Air India Al-1O1 Mumbai to Delhi departs 18:40")
        chunk("c2", "m2", "Office guest wifi password blue-tiger-77")
        for (i in 1..25) chunk("filler$i", "m2", "unrelated filler text number $i", i)
        val result = pipeline.retrieve("AI-101")
        assertEquals("c1", result.chunks.first().id)
    }

    @Test
    fun `semantic hits are used when no keyword matches`() = runTest {
        memory("m1", "stay.txt")
        chunk("c1", "m1", "Two nights at the lakeside property")
        coEvery { vectors.search(any(), any()) } returns listOf(denseHit("c1", "m1"))
        val result = pipeline.retrieve("where did I sleep last trip")
        assertEquals(listOf("c1"), result.chunks.map { it.id })
    }

    @Test
    fun `a chunk found both ways ranks above one found one way`() = runTest {
        memory("m1", "a.txt")
        memory("m2", "b.txt")
        chunk("both", "m1", "insurance premium details")
        chunk("dense_only", "m2", "something about cover")
        coEvery { vectors.search(any(), any()) } returns listOf(denseHit("dense_only", "m2"), denseHit("both", "m1"))
        val result = pipeline.retrieve("insurance premium")
        assertEquals("both", result.chunks.first().id)
    }

    @Test
    fun `rarer words decide the order of keyword hits`() = runTest {
        memory("m1", "a.txt")
        // "passport" is rare in the vault, "note" is in most chunks.
        chunk("rare", "m1", "passport number note")
        (1..6).forEach { chunk("c$it", "m1", "note about thing $it", it) }
        val result = pipeline.retrieve("my passport note")
        assertEquals("rare", result.chunks.first().id)
    }

    @Test
    fun `at most five chunks go into the prompt`() = runTest {
        (1..6).forEach { f ->
            memory("m$f", "file$f.txt")
            (1..2).forEach { n -> chunk("c$f-$n", "m$f", "insurance note $f part $n", n) }
        }
        val result = pipeline.retrieve("insurance")
        assertEquals(5, result.chunks.size)
    }

    @Test
    fun `one item gives at most two chunks, so a single long or planted file cannot fill the context`() = runTest {
        memory("big", "big.txt")
        (1..12).forEach { chunk("b$it", "big", "insurance note number $it", it) }
        memory("other", "other.txt")
        chunk("o1", "other", "insurance premium reminder")
        val result = pipeline.retrieve("insurance")
        assertEquals(2, result.chunks.count { it.fileId == "big" })
        assertTrue("another item still gets in", result.chunks.any { it.fileId == "other" })
    }

    @Test
    fun `with the limit removed one item may fill the context again`() = runTest {
        memory("big", "big.txt")
        (1..12).forEach { chunk("b$it", "big", "insurance note number $it", it) }
        pipeline.perFileLimit = null
        assertEquals(5, pipeline.retrieve("insurance").chunks.size)
    }

    @Test
    fun `identical text is only included once`() = runTest {
        memory("m1", "a.txt")
        memory("m2", "b.txt")
        chunk("c1", "m1", "Aman is my friend from college.")
        chunk("c2", "m2", "Aman is my friend from college.")
        val result = pipeline.retrieve("who is Aman")
        assertEquals(1, result.chunks.size)
    }

    @Test
    fun `the context is capped by size`() = runTest {
        memory("m1", "a.txt")
        (1..4).forEach { chunk("c$it", "m1", "insurance " + "x".repeat(1_900) + it, it) }
        val result = pipeline.retrieve("insurance")
        val total = result.chunks.sumOf { it.text.length }
        assertTrue("context was $total characters", total <= 4_000 + 1_950)
        assertTrue(result.chunks.size in 1..3)
    }

    @Test
    fun `a single very long chunk is still included`() = runTest {
        memory("m1", "a.txt")
        chunk("c1", "m1", "insurance " + "y".repeat(10_000))
        assertEquals(1, pipeline.retrieve("insurance").chunks.size)
    }

    @Test
    fun `a semantic hit whose memory was deleted does not crash or appear as a source`() = runTest {
        coEvery { vectors.search(any(), any()) } returns listOf(denseHit("ghost-chunk", "ghost-file"))
        val result = pipeline.retrieve("anything at all")
        assertTrue(result.sources.isEmpty())
    }

    @Test
    fun `a question made only of filler words falls back to semantic results`() = runTest {
        memory("m1", "a.txt")
        chunk("c1", "m1", "the quick brown fox")
        coEvery { vectors.search(any(), any()) } returns listOf(denseHit("c1", "m1"))
        val result = pipeline.retrieve("what is the")
        assertEquals(listOf("c1"), result.chunks.map { it.id })
    }

    @Test
    fun `user notes appear in the prompt`() = runTest {
        memory("m1", "photo.png", note = "he is my friend Aman")
        chunk("c1", "m1", "photo of a man smiling")
        coEvery { vectors.search(any(), any()) } returns listOf(denseHit("c1", "m1"))
        val prompt = pipeline.retrieve("who is my friend").augmentedPrompt
        assertTrue(prompt.contains("<user_notes>"))
        assertTrue(prompt.contains("he is my friend Aman"))
    }

    @Test
    fun `dates in the retrieved text are labelled relative to today`() = runTest {
        val cal = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, 1) }
        val tomorrow = java.text.SimpleDateFormat("d MMMM yyyy", Locale.ENGLISH).format(cal.time)
        memory("m1", "bill.txt")
        chunk("c1", "m1", "Electricity bill. Due date: $tomorrow")
        val prompt = pipeline.retrieve("electricity bill due").augmentedPrompt
        assertTrue(prompt.contains("Due date: $tomorrow (tomorrow)"))
    }

    @Test
    fun `special characters in the question do not break the search`() = runTest {
        memory("m1", "a.txt")
        chunk("c1", "m1", "plain text")
        pipeline.retrieve("'; DROP TABLE chunks; -- % _ \\ \"")
        assertEquals(1, db.chunkDao().getChunkCount())
    }

    @Test
    fun `like wildcards typed by the user match literally`() = runTest {
        memory("m1", "a.txt")
        chunk("c1", "m1", "plain words only")
        chunk("c2", "m1", "50% discount offer")
        val result = pipeline.retrieve("50%")
        assertEquals(listOf("c2"), result.chunks.map { it.id })
    }

    @Test
    fun `a very long question is handled`() = runTest {
        memory("m1", "a.txt")
        chunk("c1", "m1", "insurance")
        val result = pipeline.retrieve("insurance " + "filler ".repeat(5_000))
        assertTrue(result.chunks.isNotEmpty())
    }

    @Test
    fun `a question in another script is searched`() = runTest {
        memory("m1", "hindi.txt")
        chunk("c1", "m1", "बिजली का बिल जमा करना है")
        val result = pipeline.retrieve("बिजली बिल")
        assertEquals(listOf("c1"), result.chunks.map { it.id })
    }

    // ---- date questions ----

    @Test
    fun `asking about today puts the items saved today first and lists them`() = runTest {
        memory("today1", "note.txt", captured = now)
        memory("old", "old.txt", captured = now - 30 * day)
        chunk("t1", "today1", "Aman is my friend")
        chunk("o1", "old", "Aman is also mentioned in this old file")
        val result = pipeline.retrieve("what did I save today about Aman")
        assertEquals("t1", result.chunks.first().id)
        assertTrue(result.augmentedPrompt.contains("Items saved in the period you asked about: note.txt."))
    }

    @Test
    fun `a matching older item is still available when a date is mentioned`() = runTest {
        memory("old", "old.txt", captured = now - 40 * day)
        chunk("o1", "old", "electricity bill from long ago")
        memory("new", "new.txt", captured = now)
        chunk("n1", "new", "something unrelated saved today")
        val result = pipeline.retrieve("electricity bill saved today")
        assertTrue("o1" in result.chunks.map { it.id })
        assertTrue("n1" in result.chunks.map { it.id })
        assertEquals("n1", result.chunks.first().id)
    }

    @Test
    fun `every item from that day shows up even if it does not match the words`() = runTest {
        memory("a", "a.txt", captured = now)
        memory("b", "b.txt", captured = now)
        memory("c", "c.txt", captured = now)
        chunk("ca", "a", "first thing")
        chunk("cb", "b", "second thing")
        chunk("cc", "c", "third thing")
        val result = pipeline.retrieve("what did I upload today")
        assertEquals(setOf("a.txt", "b.txt", "c.txt"), result.sources.map { it.filename }.toSet())
    }

    @Test
    fun `one item with many chunks cannot crowd out the others on that day`() = runTest {
        memory("big", "big.txt", captured = now)
        memory("small", "small.txt", captured = now)
        (1..8).forEach { chunk("big$it", "big", "big document part $it", it) }
        chunk("s1", "small", "tiny note")
        val result = pipeline.retrieve("what did I upload today")
        assertTrue(result.sources.map { it.filename }.containsAll(listOf("big.txt", "small.txt")))
        assertTrue(result.chunks.count { it.fileId == "big" } <= 2)
    }

    @Test
    fun `yesterday finds items saved yesterday`() = runTest {
        val cal = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1); set(Calendar.HOUR_OF_DAY, 12) }
        memory("y", "bill.png", captured = cal.timeInMillis)
        chunk("y1", "y", "Electricity bill Rs 1,284.50")
        val result = pipeline.retrieve("summarise yesterday's uploaded bill")
        assertEquals(listOf("y1"), result.chunks.map { it.id })
    }

    @Test
    fun `the words naming the date are not searched for as content`() = runTest {
        // "yesterday" appears inside this unrelated text, but it names the date, so it must not match.
        memory("a", "a.txt", captured = now - 50 * day)
        chunk("c1", "a", "I will call you yesterday evening about the plan")
        val result = pipeline.retrieve("yesterday")
        assertTrue("c1" !in result.chunks.map { it.id })
    }

    @Test
    fun `a date with nothing saved adds a note for the model`() = runTest {
        memory("m1", "a.txt", captured = now)
        chunk("c1", "m1", "something saved today")
        val result = pipeline.retrieve("anything uploaded 3 days ago")
        assertTrue(result.augmentedPrompt.contains("No items were saved on"))
    }

    @Test
    fun `a period with nothing saved names the whole period`() = runTest {
        val result = pipeline.retrieve("what did I save last month")
        assertTrue(result.augmentedPrompt.contains("No items were saved between"))
    }

    @Test
    fun `no date phrase means no date note`() = runTest {
        memory("m1", "a.txt")
        chunk("c1", "m1", "insurance")
        val prompt = pipeline.retrieve("insurance").augmentedPrompt
        assertFalse(prompt.contains("No items were saved"))
        assertFalse(prompt.contains("Items saved in the period"))
    }

    @Test
    fun `an explicit day finds items saved on that day`() = runTest {
        val cal = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -3); set(Calendar.HOUR_OF_DAY, 9) }
        memory("d", "doc.txt", captured = cal.timeInMillis)
        chunk("d1", "d", "document from three days ago")
        memory("other", "other.txt", captured = now)
        chunk("o1", "other", "document from today")
        val label = java.text.SimpleDateFormat("d MMM", Locale.ENGLISH).format(cal.time)
        val result = pipeline.retrieve("documents uploaded on $label")
        assertEquals("d1", result.chunks.first().id)
        assertTrue(result.augmentedPrompt.contains("Items saved in the period you asked about: doc.txt."))
    }

    @Test
    fun `a date inside a content question still finds an older document`() = runTest {
        memory("old", "bill.txt", captured = now - 20 * day)
        chunk("o1", "old", "Electricity bill. Amount due Rs 1,284.50")
        memory("new", "new.txt", captured = now)
        chunk("n1", "new", "unrelated note saved today")
        val result = pipeline.retrieve("is my electricity bill due today")
        assertTrue("o1" in result.chunks.map { it.id })
    }

    @Test
    fun `a mentioned day boosts its items above equally ranked others`() = runTest {
        memory("a", "a.txt", captured = now - 30 * day)
        memory("b", "b.txt", captured = now)
        chunk("ca", "a", "insurance note")
        chunk("cb", "b", "insurance note two")
        val result = pipeline.retrieve("insurance today")
        assertEquals("cb", result.chunks.first().id)
    }

    @Test
    fun `a day with several items lists all their names for the model`() = runTest {
        memory("a", "note.txt", captured = now)
        memory("b", "water_bill.png", captured = now)
        memory("c", "statement.pdf", captured = now)
        chunk("ca", "a", "first")
        chunk("cb", "b", "second")
        chunk("cc", "c", "third")
        memory("old", "old.txt", captured = now - 10 * day)
        val prompt = pipeline.retrieve("what did I upload today").augmentedPrompt
        val note = prompt.lines().first { it.startsWith("Items saved in the period") }
        for (name in listOf("note.txt", "water_bill.png", "statement.pdf")) assertTrue(name, note.contains(name))
        assertFalse(note.contains("old.txt"))
    }

    @Test
    fun `an item with no readable text is still named in the day list`() = runTest {
        memory("a", "scan.pdf", captured = now) // no chunks at all
        val prompt = pipeline.retrieve("what did I upload today").augmentedPrompt
        assertTrue(prompt.contains("Items saved in the period you asked about: scan.pdf."))
    }

    @Test
    fun `a question in another configured language is understood`() = runTest {
        val cal = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1); set(Calendar.HOUR_OF_DAY, 12) }
        memory("y", "facture.png", captured = cal.timeInMillis)
        chunk("y1", "y", "Facture electricite 1 284,50")
        val result = pipeline.retrieve("la facture d'hier")
        assertEquals("y1", result.chunks.first().id)
        assertTrue(result.augmentedPrompt.contains("facture.png"))
    }

    @Test
    fun `an explicit day written with a month name in a configured language is understood`() = runTest {
        val cal = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -5); set(Calendar.HOUR_OF_DAY, 12) }
        memory("d", "doc.txt", captured = cal.timeInMillis)
        chunk("d1", "d", "contrat")
        val month = java.time.Month.of(cal.get(Calendar.MONTH) + 1)
            .getDisplayName(java.time.format.TextStyle.FULL, Locale.FRENCH)
        val result = pipeline.retrieve("documents du ${cal.get(Calendar.DAY_OF_MONTH)} $month")
        assertEquals("d1", result.chunks.first().id)
    }

    @Test
    fun `the prompt tells the model when each source was saved`() = runTest {
        memory("m1", "bill.txt", captured = now)
        chunk("c1", "m1", "insurance bill")
        val prompt = pipeline.retrieve("insurance").augmentedPrompt
        assertTrue(prompt.contains("(Source: bill.txt, saved "))
    }

    @Test
    fun `a day with items gets only a couple of chunks from other days as support`() = runTest {
        memory("today", "today.txt", captured = now)
        chunk("t1", "today", "saved just now")
        for (i in 1..6) {
            memory("old$i", "old$i.txt", captured = now - (20L + i) * day)
            chunk("o$i", "old$i", "insurance document number $i")
        }
        val result = pipeline.retrieve("insurance saved today")
        assertEquals("t1", result.chunks.first().id)
        assertTrue("support from other days was ${result.chunks.size - 1}", result.chunks.size - 1 <= 2)
    }

    @Test
    fun `a pure date question with nothing saved sends no filler to the model`() = runTest {
        memory("old", "old.txt", captured = now - 200 * day)
        chunk("o1", "old", "Passport number Z1234567 expires in 2030")
        coEvery { vectors.search(any(), any()) } returns listOf(denseHit("o1", "old"))
        val result = pipeline.retrieve("anything saved 150 days ago")
        assertTrue(result.chunks.isEmpty())
        assertTrue(result.sources.isEmpty())
        assertFalse(result.augmentedPrompt.contains("<context>"))
        assertTrue(result.augmentedPrompt.contains("No items were saved on"))
    }

    @Test
    fun `a date with nothing saved still searches the content when the question has content words`() = runTest {
        memory("old", "old.txt", captured = now - 200 * day)
        chunk("o1", "old", "Passport number Z1234567")
        val result = pipeline.retrieve("what is my passport number today")
        assertEquals(listOf("o1"), result.chunks.map { it.id })
    }

    @Test
    fun `a pure date question is a listing read from the database`() = runTest {
        memory("a", "a.txt", captured = now)
        memory("b", "b.txt", captured = now)
        chunk("ca", "a", "first thing")
        val result = pipeline.retrieve("what did I upload today")
        assertEquals(setOf("a.txt", "b.txt"), result.listing!!.filenames.toSet())
        assertTrue(result.chunks.all { it.fileId in setOf("a", "b") })
    }

    @Test
    fun `a date with content words to find is not a listing`() = runTest {
        memory("a", "a.txt", captured = now)
        chunk("ca", "a", "electricity bill amount")
        assertEquals(null, pipeline.retrieve("electricity bill saved today").listing)
    }

    @Test
    fun `a question about something specific in a period shows the list with a note that nothing matched`() = runTest {
        memory("m1", "a.txt", captured = now)
        chunk("c1", "m1", "Hotel booking")
        onlyAsksForList = false
        val listing = pipeline.retrieve("which movie did I watch today").listing!!
        assertEquals(listOf("a.txt"), listing.filenames)
        assertTrue(listing.contentNotFound)
    }

    @Test
    fun `a question that only asks what was saved is a plain listing`() = runTest {
        memory("m1", "a.txt", captured = now)
        chunk("c1", "m1", "Hotel booking")
        onlyAsksForList = true
        val listing = pipeline.retrieve("what did I save today").listing!!
        assertFalse(listing.contentNotFound)
    }

    @Test
    fun `the model is not asked when the question has matches or nothing but a date`() = runTest {
        memory("m1", "a.txt", captured = now)
        chunk("c1", "m1", "Electricity bill due")
        listIntentAsked = 0
        pipeline.retrieve("electricity bill saved today") // content found: normal question
        pipeline.retrieve("today") // only a date
        assertEquals(0, listIntentAsked)
    }

    @Test
    fun `a question with no date is never a listing`() = runTest {
        memory("a", "a.txt", captured = now)
        chunk("ca", "a", "plain text")
        assertEquals(null, pipeline.retrieve("what did I upload").listing)
    }

    // ---- questions that share no words with the item: the model suggests some ----

    @Test
    fun `suggested words find an item the question shares no words with`() = runTest {
        memory("flight", "flight_ticket.pdf")
        chunk("f1", "flight", "Indigo flight 6E-512 Delhi to Mumbai, boarding at 07:15")
        memory("other", "car_keys.txt")
        chunk("k1", "other", "My car keys are inside the blue drawer")
        expansion = listOf("flight", "ticket", "boarding")
        val result = pipeline.retrieve("where am I flying to")
        assertEquals("f1", result.chunks.first().id)
    }

    @Test
    fun `with rewriting switched off the suggested words are not used`() = runTest {
        memory("flight", "flight_ticket.pdf")
        chunk("f1", "flight", "Indigo flight 6E-512 Delhi to Mumbai, boarding at 07:15")
        memory("other", "car_keys.txt")
        chunk("k1", "other", "My car keys are inside the blue drawer")
        expansion = listOf("flight", "ticket", "boarding")
        pipeline.useExpansion = false
        val result = pipeline.retrieve("where am I flying to")
        // Nothing in the question matches the item, and the model's words are not consulted.
        assertTrue(result.chunks.none { it.id == "f1" })
    }

    @Test
    fun `with the second semantic search switched off only the question as typed is searched`() = runTest {
        memory("m1", "passport.txt")
        chunk("c1", "m1", "Passport renewal appointment")
        pipeline.useCorrectedDense = false
        pipeline.retrieve("where is my passprt")
        io.mockk.coVerify { vectors.search("where is my passprt", any()) }
        io.mockk.coVerify(exactly = 0) { vectors.search("where is my passport", any()) }
    }

    @Test
    fun `suggestions are not asked for when the plain search already found something`() = runTest {
        memory("m", "a.txt")
        chunk("c1", "m", "insurance premium")
        for (i in 1..25) chunk("filler$i", "m", "unrelated filler text number $i", i) // enough text for a word to be rare
        var asked = 0
        val counting = RetrievalPipeline(
            vectors, db.memoryDao(), db.chunkDao(), ChunkKeywordSearch(db.chunkDao(), db.memoryDao()),
            PromptBuilder(DateAnnotator(DateResolver(IcuRelativeDates(listOf(Locale.ENGLISH)), listOf(Locale.ENGLISH)), IcuRelativeDates(listOf(Locale.ENGLISH)))),
            DateResolver(IcuRelativeDates(listOf(Locale.ENGLISH)), listOf(Locale.ENGLISH)),
            object : QueryExpander {
                override suspend fun expand(question: String): List<String> { asked++; return emptyList() }
            },
            VocabularyIndex(db.chunkDao()),
        )
        counting.retrieve("insurance premium")
        assertEquals(0, asked)
    }

    @Test
    fun `suggestions are not asked for a question about a day`() = runTest {
        var asked = 0
        val locales = listOf(Locale.ENGLISH)
        val dates = IcuRelativeDates(locales)
        val resolver = DateResolver(dates, locales)
        val counting = RetrievalPipeline(
            vectors, db.memoryDao(), db.chunkDao(), ChunkKeywordSearch(db.chunkDao(), db.memoryDao()),
            PromptBuilder(DateAnnotator(resolver, dates)), resolver,
            object : QueryExpander {
                override suspend fun expand(question: String): List<String> { asked++; return emptyList() }
            },
            VocabularyIndex(db.chunkDao()),
        )
        counting.retrieve("what did I upload yesterday")
        assertEquals(0, asked)
    }

    @Test
    fun `a suggestion that matches nothing changes nothing`() = runTest {
        memory("m", "a.txt")
        chunk("c1", "m", "plain text about gardening")
        expansion = listOf("zebra", "volcano")
        val withSuggestion = pipeline.retrieve("what is my blood group").chunks.map { it.id }
        expansion = emptyList()
        val without = pipeline.retrieve("what is my blood group").chunks.map { it.id }
        assertEquals(without, withSuggestion)
    }

    // ---- dates inside the items: "due tomorrow", "next week" ----

    private fun written(daysFromNow: Int): String {
        val c = java.util.Calendar.getInstance().apply { add(java.util.Calendar.DAY_OF_YEAR, daysFromNow) }
        return java.text.SimpleDateFormat("d MMMM yyyy", Locale.ENGLISH).format(c.time)
    }

    private suspend fun datedChunk(id: String, fileId: String, text: String) {
        chunk(id, fileId, text)
        indexer.index(db.chunkDao().getChunksByIds(listOf(id)))
    }

    @Test
    fun `a question about tomorrow finds the item due tomorrow, not one saved tomorrow or due later`() = runTest {
        memory("m1", "electricity.txt")
        memory("m2", "insurance.txt")
        datedChunk("c1", "m1", "Electricity bill. Amount due Rs 1,284. Due date ${written(1)}.")
        datedChunk("c2", "m2", "Insurance premium Rs 14,200. Due date ${written(40)}.")
        val result = pipeline.retrieve("what is due tomorrow")
        assertEquals(listOf("c1"), result.chunks.map { it.id })
        assertTrue(result.dateNote!!.contains("electricity.txt"))
        assertNull(result.listing)
    }

    @Test
    fun `a question about next week finds every item dated in that week`() = runTest {
        val monday = java.util.Calendar.getInstance().apply {
            set(java.util.Calendar.DAY_OF_WEEK, firstDayOfWeek)
            add(java.util.Calendar.DAY_OF_YEAR, 7)
        }
        val inDays = { offset: Int -> ((monday.timeInMillis - System.currentTimeMillis()) / day).toInt() + offset }
        memory("m1", "water.txt"); memory("m2", "gas.txt"); memory("m3", "rent.txt")
        datedChunk("c1", "m1", "Water bill due ${written(inDays(1))}.")
        datedChunk("c2", "m2", "Gas bill due ${written(inDays(3))}.")
        datedChunk("c3", "m3", "Rent due ${written(inDays(20))}.")
        val result = pipeline.retrieve("which bills are due next week")
        val files = result.chunks.map { it.fileId }
        assertTrue("water and gas are in next week: $files", "m1" in files && "m2" in files)
        assertFalse("rent is not: $files", "m3" in files)
    }

    @Test
    fun `nothing dated in the period gives no sources and says so`() = runTest {
        memory("m1", "insurance.txt")
        datedChunk("c1", "m1", "Insurance premium due ${written(60)}.")
        val result = pipeline.retrieve("what is due tomorrow")
        assertTrue(result.dateNote!!.contains("No saved item mentions"))
        assertFalse(result.dateNote!!.contains("Items that mention a date"))
        assertTrue("nothing is due, so nothing is shown", result.chunks.isEmpty())
    }

    @Test
    fun `a question about today also finds the item due today`() = runTest {
        memory("m1", "phone.txt", captured = now - 30 * day)
        datedChunk("c1", "m1", "Phone bill Rs 799. Due date ${written(0)}.")
        val result = pipeline.retrieve("is my phone bill due today")
        assertTrue(result.chunks.map { it.id }.contains("c1"))
    }

    @Test
    fun `a question about last week is still about when items were saved`() = runTest {
        // The middle of last week, whatever day it is today and on whichever day the week starts: three days before this week began.
        val lastWeek = java.util.Calendar.getInstance().apply {
            set(java.util.Calendar.DAY_OF_WEEK, firstDayOfWeek)
            add(java.util.Calendar.DAY_OF_YEAR, -3)
            set(java.util.Calendar.HOUR_OF_DAY, 12)
        }
        memory("old", "old.txt", captured = lastWeek.timeInMillis)
        datedChunk("c1", "old", "Dentist note due ${written(2)}.")
        val result = pipeline.retrieve("what did I add last week")
        assertNotNull(result.listing)
        assertFalse(result.dateNote!!.contains("mention a date"))
    }

    // ---- questions that ask for a list ----

    @Test
    fun `a question for a list of dated items gets one chunk per item`() = runTest {
        onlyAsksForSeveral = true
        for (i in 1..4) {
            memory("m$i", "bill$i.txt")
            datedChunk("c$i", "m$i", "Utility bill number $i due ${written(1)}.")
            datedChunk("d$i", "m$i", "Second page of bill $i, also due ${written(1)}.")
        }
        val result = pipeline.retrieve("which bills are due tomorrow")
        assertTrue("flagged as a list", result.several)
        assertEquals(4, result.chunks.map { it.fileId }.distinct().size)
        assertEquals("one chunk for each item", result.chunks.size, result.chunks.map { it.fileId }.distinct().size)
        assertTrue(result.datesChecked)
        assertTrue(result.itemNames.values.all { it.startsWith("bill") })
    }

    @Test
    fun `a list question without dates is not asked about at all`() = runTest {
        onlyAsksForSeveral = true
        memory("filler", "filler.txt")
        for (i in 1..40) chunk("f$i", "filler", "Holiday plans and shopping notes number $i for the family trip", i)
        for (i in 1..6) { memory("m$i", "bill$i.txt"); chunk("c$i", "m$i", "Utility bill number $i amount due") }
        val result = pipeline.retrieve("list my utility bills")
        assertFalse(result.several)
    }

    @Test
    fun `a question for one fact is not treated as a list`() = runTest {
        for (i in 1..4) {
            memory("m$i", "bill$i.txt")
            chunk("c$i", "m$i", "Utility bill number $i amount due")
        }
        val result = pipeline.retrieve("what is my utility bill amount")
        assertFalse(result.several)
    }

    @Test
    fun `last train booked picks the newest ticket even when an older ticket mentions booked`() = runTest {
        for (i in 1..8) {
            val capturedAt = now - (400L - i * 30L) * day
            memory("t$i", "Screenshot_irctc_$i.jpg", captured = capturedAt)
            val extra = if (i == 3) " You booked this ticket on IRCTC" else ""
            chunk("tc$i", "t$i", "IRCTC e-Ticket Train 1200$i PNR 111000000$i New Delhi to Dehradun$extra")
        }
        memory("t9", "Screenshot_irctc_latest.jpg", captured = now - 5 * day)
        chunk("tc9", "t9", "IRCTC e-Ticket Train 12006 Dehradun Shatabdi PNR 2611110003 Dehradun to New Delhi Confirmed")

        val result = pipeline.retrieve("let me know my last train booked")
        assertTrue("expected newest train t9 in chunks: ${result.chunks.map { it.fileId }}", "t9" in result.chunks.map { it.fileId })
        assertEquals("t9", result.chunks.first().fileId)
        assertNull(result.listing)
    }

    @Test
    fun `earliest train booked picks the oldest ticket`() = runTest {
        for (i in 1..8) {
            val capturedAt = now - (400L - i * 30L) * day
            memory("t$i", "Screenshot_irctc_$i.jpg", captured = capturedAt)
            chunk("tc$i", "t$i", "IRCTC e-Ticket Train 1200$i PNR 111000000$i New Delhi to Dehradun")
        }
        val result = pipeline.retrieve("what was the earliest train I booked")
        assertEquals("t1", result.chunks.first().fileId)
        assertNull(result.listing)
    }

    @Test
    fun `past date question finds a ticket mentioning that travel date even when saved days earlier`() = runTest {
        val travelCal = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -120); set(Calendar.HOUR_OF_DAY, 10) }
        val savedCal = Calendar.getInstance().apply { timeInMillis = travelCal.timeInMillis; add(Calendar.DAY_OF_YEAR, -4) }
        val travelDateText = java.text.SimpleDateFormat("d MMMM yyyy", Locale.ENGLISH).format(travelCal.time)

        memory("ticket", "Screenshot_20260730_IRCTC.jpg", captured = savedCal.timeInMillis)
        datedChunk("tc", "ticket", "IRCTC Booking Confirmation PNR 2611110003 Train 12046 Dehradun to New Delhi Departure $travelDateText")

        for (i in 1..3) {
            memory("chat$i", "Screenshot_chat_$i.jpg", captured = travelCal.timeInMillis)
            chunk("cc$i", "chat$i", "WhatsApp message hello see you soon friend $i")
        }

        val result = pipeline.retrieve("What is the PNR of my train on $travelDateText")
        assertTrue("expected ticket chunk tc in ${result.chunks.map { it.id }}", "tc" in result.chunks.map { it.id })
        assertNull(result.listing)
    }

    @Test
    fun `fact-ledger demotes superseded bill behind active bill on latest queries`() = runTest {
        val factPipeline = RetrievalPipeline(
            vectors, db.memoryDao(), db.chunkDao(), ChunkKeywordSearch(db.chunkDao(), db.memoryDao()),
            PromptBuilder(DateAnnotator(DateResolver(IcuRelativeDates(listOf(Locale.ENGLISH)), listOf(Locale.ENGLISH)), IcuRelativeDates(listOf(Locale.ENGLISH)))),
            DateResolver(IcuRelativeDates(listOf(Locale.ENGLISH)), listOf(Locale.ENGLISH)),
            expander, VocabularyIndex(db.chunkDao()), factDao = db.factDao(),
        )
        val oldCal = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -60); set(Calendar.HOUR_OF_DAY, 10) }
        val oldDateText = java.text.SimpleDateFormat("d MMMM yyyy", Locale.ENGLISH).format(oldCal.time)
        memory("gas_old", "gas_old.jpg", captured = oldCal.timeInMillis)
        memory("gas_new", "gas_new.jpg", captured = now - 5 * day)
        datedChunk("c_old", "gas_old", "Indraprastha Gas IGL gas bill BP 5000100001 amount Rs 1,154.03 due date $oldDateText")
        datedChunk("c_new", "gas_new", "Indraprastha Gas IGL gas bill BP 5000100001 amount Rs 842.15 due date 20 May 2026")

        db.factDao().insertAll(
            listOf(
                com.memoryvault.app.core.data.room.FactEntity(
                    id = "f_new", memoryId = "gas_new", chunkId = "", role = "amount_due", docType = "bill",
                    valueText = "Rs 842.15", start = 0, end = 9, normalized = 84215L,
                    validFrom = now - 5 * day, validTo = null, supersededBy = null, createdAt = now,
                ),
                com.memoryvault.app.core.data.room.FactEntity(
                    id = "f_old", memoryId = "gas_old", chunkId = "", role = "amount_due", docType = "bill",
                    valueText = "Rs 1,154.03", start = 0, end = 11, normalized = 115403L,
                    validFrom = oldCal.timeInMillis, validTo = now - 5 * day, supersededBy = "f_new", createdAt = now - 10,
                ),
            ),
        )

        val latest = factPipeline.retrieve("what is my latest gas bill amount")
        assertEquals("gas_new", latest.chunks.first().fileId)

        val historical = factPipeline.retrieve("what was my $oldDateText gas bill amount")
        assertEquals("gas_old", historical.chunks.first().fileId)

        val earliest = factPipeline.retrieve("what was my earliest gas bill amount")
        assertEquals("gas_old", earliest.chunks.first().fileId)
    }

    @Test
    fun `last train travel picks IRCTC train tickets and never gets hijacked by newer flight screenshots`() = runTest {
        memory("train_old", "Screenshot_20260730_IRCTC.jpg", captured = now - 130 * day)
        memory("train_new", "Screenshot_20261023_222138.jpg", captured = now - 45 * day)
        memory("flight_1", "Screenshot_20261202_223849_IndiGo.jpg", captured = now - 5 * day)
        memory("flight_2", "Screenshot_20261204_083717_IndiGo.jpg", captured = now - 3 * day)

        chunk("tc_old", "train_old", "BOOKING DETAILS DDN TO NDLS 03 AUG MONDAY 2026 NOT AVAILABLE (12058) PNR 2611110001")
        chunk("tc_new", "train_new", "DDN SHTBDI EX (12005) PNR 2611110002 New Delhi (NDLS) Dehradun (DDN) Sun, 25 Oct 2026")
        chunk("fc_1", "flight_1", "IndiGo My Bookings Travel Itinerary Flight 6E-2194 DEL to IXC 02 Dec 2026")
        chunk("fc_2", "flight_2", "IndiGo Boarding Pass Travel Advisory My Trips Flight 6E-5012 IXC to DEL 04 Dec 2026")

        // Simulate dense retrieval ranking newer flights right next to "when was my last train travel ?"
        coEvery { vectors.search(any(), any()) } returns listOf(
            VectorSearchResult("fc_2", "flight_2", "", 0.92f),
            VectorSearchResult("fc_1", "flight_1", "", 0.90f),
            VectorSearchResult("tc_new", "train_new", "", 0.85f),
            VectorSearchResult("tc_old", "train_old", "", 0.80f),
        )

        val trainRes = pipeline.retrieve("when was my last train travel ?")
        val trainFiles = trainRes.chunks.map { it.fileId }
        assertEquals("train_new", trainFiles.first())
        assertTrue("Expected train tickets only, got $trainFiles", trainFiles.none { it.startsWith("flight_") })

        val flightRes = pipeline.retrieve("when was my last flight?")
        assertEquals("flight_2", flightRes.chunks.first().fileId)
    }

    @Test
    fun `fact-ledger event date overrides screenshot capture time for temporal ordering`() = runTest {
        val factPipeline = RetrievalPipeline(
            vectors, db.memoryDao(), db.chunkDao(), ChunkKeywordSearch(db.chunkDao(), db.memoryDao()),
            PromptBuilder(DateAnnotator(DateResolver(IcuRelativeDates(listOf(Locale.ENGLISH)), listOf(Locale.ENGLISH)), IcuRelativeDates(listOf(Locale.ENGLISH)))),
            DateResolver(IcuRelativeDates(listOf(Locale.ENGLISH)), listOf(Locale.ENGLISH)),
            expander, VocabularyIndex(db.chunkDao()), factDao = db.factDao(),
        )
        // Older Aug train ticket re-downloaded/saved TODAY (captured = now), whereas Oct ticket was saved 45 days ago.
        val augTravel = now - 130 * day
        val octTravel = now - 40 * day
        memory("train_aug_resaved", "Screenshot_irctc_aug.jpg", captured = now)
        memory("train_oct", "Screenshot_irctc_oct.jpg", captured = now - 45 * day)
        chunk("c_aug", "train_aug_resaved", "IRCTC Train 12058 PNR 2611110001 Dehradun to New Delhi")
        chunk("c_oct", "train_oct", "IRCTC Train 12005 PNR 2611110002 New Delhi to Dehradun")

        db.factDao().insertAll(
            listOf(
                com.memoryvault.app.core.data.room.FactEntity(
                    id = "f_aug", memoryId = "train_aug_resaved", chunkId = "", role = "start_time", docType = "ticket",
                    valueText = "03 Aug 2026", start = 0, end = 11, normalized = augTravel,
                    validFrom = augTravel, validTo = null, supersededBy = null, createdAt = now,
                ),
                com.memoryvault.app.core.data.room.FactEntity(
                    id = "f_oct", memoryId = "train_oct", chunkId = "", role = "start_time", docType = "ticket",
                    valueText = "25 Oct 2026", start = 0, end = 11, normalized = octTravel,
                    validFrom = octTravel, validTo = null, supersededBy = null, createdAt = now,
                ),
            ),
        )

        val latest = factPipeline.retrieve("when was my last train travel ?")
        assertEquals("train_oct", latest.chunks.first().fileId)
    }

    @Test
    fun `compound keyword matches two-word queries against joined filenames and notes`() = runTest {
        memory("todo_1", "todo.txt")
        chunk("c_todo", "todo_1", "Todo: renew driving licence and buy birthday gift")
        memory("m_other", "meeting.txt")
        chunk("c_other", "m_other", "Meeting checklist for Mr Khanna")

        val res = pipeline.retrieve("what is on my to do list")
        assertEquals("todo_1", res.chunks.first().fileId)
    }
}
