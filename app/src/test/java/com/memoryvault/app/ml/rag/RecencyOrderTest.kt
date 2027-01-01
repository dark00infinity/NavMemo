package com.memoryvault.app.ml.rag

import com.memoryvault.app.core.domain.model.Chunk
import org.junit.Assert.assertEquals
import org.junit.Test

class RecencyOrderTest {

    private val septemberBill = chunk(
        "sep",
        "Indraprastha Gas (IGL) Bill date 1,154.03 Aug 22, 2025 28 Sept 2025, 2:41 pm Bill number 150000000001 " +
            "Account holder Vinod Kakkar Completed Share 1,154.03 paid Due date Sep 12, 2025 Bill period NA BP Number 5000100001",
    )
    private val mayBill = chunk(
        "may",
        "Indraprastha Gas (IGL) Bill date 842.15 Apr 29, 2026 5 May 2026, 9:21 pm Bill number 190000000001 " +
            "Account holder Vinod Kakkar Completed Due date May 20, 2026 Bill period NA BP number 5000100001 842.15 paid",
    )
    private val unrelated = chunk("race", "Marathon registration confirmed for the 21 km run on Sunday morning")
    private val savedAt = mapOf("sep" to 100L, "may" to 200L, "race" to 300L)

    private fun chunk(file: String, text: String) = Chunk(text = text, fileId = file, chunkIndex = 0)

    @Test
    fun newerBillComesFirstWhenTheOlderWasRankedHigher() {
        val ordered = RecencyOrder.newestFirst(listOf(septemberBill, mayBill), savedAt)
        assertEquals(listOf("may", "sep"), ordered.map { it.fileId })
    }

    @Test
    fun anItemOfAnotherKindKeepsItsPlace() {
        val ordered = RecencyOrder.newestFirst(listOf(septemberBill, unrelated, mayBill), savedAt)
        assertEquals(listOf("may", "race", "sep"), ordered.map { it.fileId })
    }

    @Test
    fun aNewerUnrelatedItemDoesNotJumpTheBestMatch() {
        val ordered = RecencyOrder.newestFirst(listOf(septemberBill, unrelated), savedAt)
        assertEquals(listOf("sep", "race"), ordered.map { it.fileId })
    }

    @Test
    fun singleChunkIsUnchanged() {
        assertEquals(listOf(mayBill), RecencyOrder.newestFirst(listOf(mayBill), savedAt))
    }

    @Test
    fun newestBillWinsTheNoModelPassage() {
        val ordered = RecencyOrder.newestFirst(listOf(septemberBill, mayBill), savedAt)
        val passage = ExtractiveAnswerer.bestPassage(listOf("gas", "bill"), ordered)
        assert(passage!!.contains("842.15")) { passage }
    }

    @Test
    fun newerTemplatedListingWithoutAskedEntityDoesNotOvertakeAnchor() {
        val vitara = com.memoryvault.app.core.domain.model.Chunk(
            id = "v",
            text = "Spinny Assured 2023 Maruti Suzuki Grand Vitara Alpha Plus 37K km Spinny Car Hub Gaur City Valid for 1 day Rs 14.86 Lakh On-road charges Starting EMI",
            fileId = "vitara.jpg",
            chunkIndex = 0,
        )
        val elevate = com.memoryvault.app.core.domain.model.Chunk(
            id = "e",
            text = "Spinny Assured 2024 Honda Elevate ZX CVT 38K km Spinny Car Hub Ghaziabad Valid for 1 day Rs 11.72 Lakh On-road charges Starting EMI",
            fileId = "elevate.jpg",
            chunkIndex = 0,
        )
        val dates = mapOf("vitara.jpg" to 100L, "elevate.jpg" to 200L)
        val ordered = RecencyOrder.newestFirst(
            listOf(vitara, elevate),
            dates,
            queryTerms = listOf("price", "2023", "grand", "vitara", "spinny"),
        )
        assertEquals(listOf("v", "e"), ordered.map { it.id })
    }
}
