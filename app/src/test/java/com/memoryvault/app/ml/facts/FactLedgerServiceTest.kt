package com.memoryvault.app.ml.facts

import android.content.Context
import androidx.room.Room
import com.memoryvault.app.core.common.date.DateResolver
import com.memoryvault.app.core.common.date.IcuRelativeDates
import com.memoryvault.app.core.data.room.MemoryEntity
import com.memoryvault.app.core.data.room.MemoryVaultDatabase
import com.memoryvault.app.core.domain.model.MemoryItem
import com.memoryvault.app.core.domain.model.MemoryStatus
import com.memoryvault.app.core.domain.model.MemoryType
import com.memoryvault.app.ml.rag.LlmService
import io.mockk.every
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
@Config(sdk = [34])
class FactLedgerServiceTest {

    private lateinit var db: MemoryVaultDatabase
    private lateinit var ledger: FactLedgerService

    @Before
    fun setUp() {
        val context: Context = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(context, MemoryVaultDatabase::class.java).allowMainThreadQueries().build()
        val locales = listOf(Locale.ENGLISH)
        val resolver = DateResolver(IcuRelativeDates(locales), locales)
        val llm = mockk<LlmService>(relaxed = true)
        every { llm.notFoundMessage } returns "I couldn't find this information in your saved items."
        ledger = FactLedgerService(context, resolver, FactStore(db.factDao()), db.factDao(), llm)
    }

    @After
    fun tearDown() {
        db.close()
    }

    private suspend fun insertMem(id: String, date: Long) {
        db.memoryDao().insertMemory(
            MemoryEntity(
                id = id,
                filename = "$id.jpg",
                title = id,
                uploadDate = date,
                modifiedDate = date,
                mimeType = "image/jpeg",
                size = 100,
                tags = "",
                userNote = "",
                ocrText = "",
                extractedText = "",
                chunkIds = "",
                localPath = "",
                status = "READY",
                type = "IMAGE",
                errorMessage = "",
                capturedDate = date,
            ),
        )
    }

    @Test
    fun `newer bill for same account supersedes the older bill fact`() = runTest {
        val sepMillis = 1759017600000L // Sep 2025
        val mayMillis = 1777939200000L // May 2026
        insertMem("igl_sep", sepMillis)
        insertMem("igl_may", mayMillis)

        ledger.indexMemory(
            "igl_sep",
            "Indraprastha Gas (IGL)\nBill date: Aug 22, 2025 Due date: Sep 12, 2025\nBill number: 150000000001\nBP Number: 5000100001\n₹1,154.03 paid",
            sepMillis,
        )
        ledger.indexMemory(
            "igl_may",
            "Indraprastha Gas (IGL)\nBill date: Apr 29, 2026 Due date: May 20, 2026\nBill number: 190000000001\nBP number: 5000100001\n₹842.15 paid",
            mayMillis,
        )

        val sepFacts = db.factDao().forMemory("igl_sep")
        val mayFacts = db.factDao().forMemory("igl_may")
        assertTrue(sepFacts.any { it.role == "account_number" && it.valueText == "5000100001" && it.validTo != null })
        assertTrue(mayFacts.any { it.role == "account_number" && it.valueText == "5000100001" && it.validTo == null })
        assertTrue(mayFacts.any { it.role == "due_date" && it.normalized != null })
        assertEquals(listOf("igl_sep"), db.factDao().supersededOnlyMemoryIds())
    }

    @Test
    fun `backfillMissingFacts skips memories that already have facts`() = runTest {
        val now = 1785351401000L
        insertMem("t1", now)
        val text = "IRCTC BOOKING DETAILS\nPNR: 2611110001\nDeparture: 03 Aug 2026"
        val item = MemoryItem(
            id = "t1",
            filename = "ticket.jpg",
            title = "ticket",
            mimeType = "image/jpeg",
            size = 100,
            localPath = "",
            status = MemoryStatus.READY,
            type = MemoryType.IMAGE,
            ocrText = text,
            capturedDate = now,
        )
        ledger.backfillMissingFacts(listOf(item))
        val firstFacts = db.factDao().forMemory("t1")
        assertTrue(firstFacts.any { it.role == "reference_number" && it.valueText.contains("2611110001") })
        assertNotNull(firstFacts.firstOrNull { it.role == "start_time" }?.normalized)

        val idsBefore = firstFacts.map { it.id }
        ledger.backfillMissingFacts(listOf(item))
        assertEquals(idsBefore, db.factDao().forMemory("t1").map { it.id })
    }

    @Test
    fun `word boundaries avoid substring false positives in docType and role detection`() = runTest {
        val now = 1785351401000L
        insertMem("note1", now)
        val note = "Business meeting planned on May 20, 2026\nStrength training schedule preferred 120456.\nCheck residue overdue amount."
        val stored = ledger.indexMemory("note1", note, now)
        assertTrue(stored.all { it.docType == "note" })
        assertTrue(stored.none { it.role == "due_date" || it.role == "start_time" || it.role == "reference_number" })
    }

    @Test
    fun `reference label gives the reference_number role`() = runTest {
        val now = 1785351401000L
        insertMem("ref1", now)
        val stored = ledger.indexMemory("ref1", "Payment receipt\nReference number: TXN4839201\nPaid on May 20, 2026", now)
        assertTrue(stored.any { it.role == "reference_number" && it.valueText.contains("TXN4839201") })
    }

    @Test
    fun `recovers unprefixed GPay payment amounts near Completed or Paid markers`() = runTest {
        val now = 1777996331000L
        insertMem("gpay1", now)
        val ocr = "Indraprastha Gas (IGL)\n842.15\nCompleted\n5 May 2026, 9:21 pm\nBill number: 190000000001"
        val stored = ledger.indexMemory("gpay1", ocr, now)
        val paid = stored.firstOrNull { it.role == "amount_paid" }
        assertNotNull(paid)
        assertEquals(84215L, paid!!.normalized)
        assertEquals("842.15", paid.valueText)
    }
}
