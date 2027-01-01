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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class FactQueryEngineTest {

    private lateinit var db: MemoryVaultDatabase
    private lateinit var ledger: FactLedgerService
    private lateinit var engine: FactQueryEngine

    @Before
    fun setUp() {
        val ctx = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(ctx, MemoryVaultDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val locales = listOf(Locale.ENGLISH)
        val resolver = DateResolver(IcuRelativeDates(locales), locales)
        val llm = mockk<LlmService>(relaxed = true)
        ledger = FactLedgerService(ctx, resolver, FactStore(db.factDao()), db.factDao(), llm)
        engine = FactQueryEngine(db.factDao(), db.memoryDao(), resolver)
    }

    @After
    fun tearDown() {
        db.close()
    }

    private suspend fun addBill(id: String, text: String, capturedMillis: Long) {
        db.memoryDao().insertMemory(
            MemoryEntity(
                id = id,
                filename = "$id.jpg",
                title = id,
                uploadDate = capturedMillis,
                modifiedDate = capturedMillis,
                mimeType = "image/jpeg",
                size = 100,
                tags = "",
                userNote = "",
                ocrText = text,
                extractedText = "",
                chunkIds = "",
                localPath = "",
                status = "READY",
                type = "IMAGE",
                errorMessage = "",
                capturedDate = capturedMillis,
            ),
        )
        ledger.indexMemory(id, text, capturedMillis, useLlm = false)
    }

    @Test
    fun `sums historical and latest gas bills with exact integer arithmetic`() = runTest {
        val sepMillis = 1759017600000L
        val mayMillis = 1777939200000L
        addBill("igl_sep", "Indraprastha Gas (IGL)\nBill date: Aug 22, 2025\nBill number: 150000000001\nBP Number: 5000100001\n₹1,154.03 paid", sepMillis)
        addBill("igl_may", "Indraprastha Gas (IGL)\nBill date: Apr 29, 2026\nBill number: 190000000001\nBP Number: 5000100001\n₹842.15 paid", mayMillis)

        val sum = engine.answer("how much total did I pay on gas bills?")
        assertNotNull(sum)
        assertTrue(sum!!.text, sum.text.contains("2 gas bills"))
        assertTrue(sum.text, sum.text.contains("₹1,996.18"))
        assertEquals(listOf("igl_may", "igl_sep"), sum.sources.map { it.fileId })
    }

    @Test
    fun `compares latest and previous gas bills with exact difference`() = runTest {
        val sepMillis = 1759017600000L
        val mayMillis = 1777939200000L
        addBill("igl_sep", "Indraprastha Gas (IGL)\nBill date: Aug 22, 2025\nBill number: 150000000001\nBP Number: 5000100001\n₹1,154.03 paid", sepMillis)
        addBill("igl_may", "Indraprastha Gas (IGL)\nBill date: Apr 29, 2026\nBill number: 190000000001\nBP Number: 5000100001\n₹842.15 paid", mayMillis)

        val cmp = engine.answer("compare my last two gas bills")
        assertNotNull(cmp)
        assertTrue(cmp!!.text, cmp.text.contains("₹842.15"))
        assertTrue(cmp.text, cmp.text.contains("₹1,154.03"))
        assertTrue(cmp.text, cmp.text.contains("₹311.88 lower"))
    }

    @Test
    fun `counts matching train tickets accurately`() = runTest {
        val julMillis = 1785351401000L
        val octMillis = 1792774298000L
        addBill("t1", "IRCTC BOOKING DETAILS\nPNR: 2611110001\nDeparture: 03 Aug 2026", julMillis)
        addBill("t2", "DDN SHTBDI EX (12005)\nPNR: 2611110002\nDeparture: 25 Oct 2026", octMillis)

        val cnt = engine.answer("how many train tickets do I have?")
        assertNotNull(cnt)
        assertTrue(cnt!!.text, cnt.text.contains("2 train tickets"))
        assertEquals(listOf("t2", "t1"), cnt.sources.map { it.fileId })
    }

    @Test
    fun `lookup questions bypass aggregation and return null`() = runTest {
        val mayMillis = 1777939200000L
        addBill("igl_may", "Indraprastha Gas (IGL)\nBill date: Apr 29, 2026\n₹842.15 paid", mayMillis)
        assertNull(engine.answer("what is the amount of my latest gas bill?"))
    }

    @Test
    fun `combines mixed Rupee symbol and Rs notations and deduplicates identical receipts`() = runTest {
        val sepMillis = 1759017600000L
        val mayMillis = 1777939200000L
        addBill("igl_sep", "Indraprastha Gas (IGL)\nBill date: Aug 22, 2025\nBill number: 150000000001\nBP Number: 5000100001\nRs 1,154.03 paid", sepMillis)
        addBill("igl_may_a", "Indraprastha Gas (IGL)\nBill date: Apr 29, 2026\nBill number: 190000000001\nBP Number: 5000100001\n₹842.15 paid", mayMillis)
        addBill("igl_may_dup", "Indraprastha Gas (IGL)\nBill date: Apr 29, 2026\nBill number: 190000000001\nBP Number: 5000100001\n₹842.15 paid", mayMillis + 1000L)

        val sum = engine.answer("how much total did I pay on gas bills?")
        assertNotNull(sum)
        assertTrue(sum!!.text, sum.text.contains("2 gas bills"))
        assertTrue(sum.text, sum.text.contains("₹1,996.18"))
    }

    @Test
    fun `filters counts by resolved period and rejects substring domain false positives`() = runTest {
        val augMillis = 1785715200000L // Aug 2026
        val octMillis = 1792886400000L // Oct 2026
        addBill("t_aug", "IRCTC BOOKING DETAILS\nPNR: 2611110001\nDeparture: 03 Aug 2026", augMillis)
        addBill("t_oct", "DDN SHTBDI EX\nPNR: 2611110002\nDeparture: 25 Oct 2026", octMillis)
        addBill("biz_note", "Business travel expense note Bill number: 998877\n₹500.00 paid", octMillis)

        val octCount = engine.answer("how many train tickets in October 2026?")
        assertNotNull(octCount)
        assertTrue(octCount!!.text, octCount.text.contains("1 train ticket"))
        assertNull("business note must not match bus domain", engine.answer("how many bus tickets do I have?"))
    }

    @Test
    fun `a note that mentions gas is not counted as a gas bill`() = runTest {
        val sepMillis = 1759017600000L
        val mayMillis = 1777939200000L
        addBill("igl_sep", "Indraprastha Gas (IGL)\nBill date: Aug 22, 2025\nBill number: 150000000001\n₹1,154.03 paid", sepMillis)
        addBill("igl_may", "Indraprastha Gas (IGL)\nBill date: Apr 29, 2026\nBill number: 190000000001\n₹842.15 paid", mayMillis)
        addBill("note", "Remember gas cylinder booking\nPay by Jun 10, 2026", mayMillis + 1000L)

        val cnt = engine.answer("how many gas bills do I have?")
        assertNotNull(cnt)
        assertTrue(cnt!!.text, cnt.text.contains("2 gas bills"))
    }

    @Test
    fun `answers overdue bill status deterministically from due dates`() = runTest {
        val nov3 = 1793664000000L // 2026-11-03 00:00 UTC
        val nov5 = nov3 + 2L * 24 * 60 * 60 * 1000 // 2026-11-05 (today)
        val nov9 = nov3 + 6L * 24 * 60 * 60 * 1000 // 2026-11-09 (future)

        addBill("phone", "Airtel postpaid bill\nDue date: 3 November 2026\nAmount due: ₹799", nov3)
        addBill("broadband", "JioFiber broadband bill\nDue date: 9 November 2026\nAmount due: ₹1,180", nov5)
        engine.nowProvider = { nov5 + 12L * 60 * 60 * 1000 } // 5 Nov noon

        val phoneOverdue = engine.answer("is my phone bill overdue?")
        assertNotNull(phoneOverdue)
        assertTrue(phoneOverdue!!.text, phoneOverdue.text.startsWith("Yes,"))
        assertTrue(phoneOverdue.text, phoneOverdue.text.contains("overdue"))
        assertTrue(phoneOverdue.text, phoneOverdue.text.contains("₹799"))

        val broadbandOverdue = engine.answer("is my broadband bill overdue?")
        assertNotNull(broadbandOverdue)
        assertTrue(broadbandOverdue!!.text, broadbandOverdue.text.startsWith("No,"))
        assertTrue(broadbandOverdue.text, broadbandOverdue.text.contains("due on"))
        assertTrue(broadbandOverdue.text, broadbandOverdue.text.contains("₹1,180"))
    }

    @Test
    fun `comparing two different kinds of bill is left to the normal answer path`() = runTest {
        val sepMillis = 1759017600000L
        val mayMillis = 1777939200000L
        addBill("gas", "Indraprastha Gas (IGL)\nBill date: Aug 22, 2025\nBill number: 150000000001\nBP Number: 5000100001\n₹1,154.03 paid", sepMillis)
        addBill("elec", "BSES electricity bill\nBill date: Apr 29, 2026\nBill number: 777\nAccount number: 9988\n₹842.15 paid", mayMillis)

        assertNull(engine.answer("compare my last two bills"))
    }
}
