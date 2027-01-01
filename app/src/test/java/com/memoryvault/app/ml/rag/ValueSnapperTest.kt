package com.memoryvault.app.ml.rag

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ValueSnapperTest {

    private val statement = """
        31 Aug | UPI/BOOKMYSHOW/7300000001 | 760500000001 | 1,067.47 | - | 19,378.56
        11 Aug | UPI/TATA PLAY DTH/8800000001/Recharge | TP2608800001 | 1,184.00 | - | 1,02,300.10
        25 Aug | ACH D/AXIS MF SIP/FOLIO 20931877 | AC2608004417 | 7,500.00 | - | 1,12,884.20
        Closing balance as on 31 Aug 2026: Rs 19,378.56
    """.trimIndent()

    @Test
    fun `the garbled numbers seen on the phone are repaired`() {
        // Each of these is what the model wrote for a value that is in the text (see reports/device-runs/longdoc_explain_v2.txt).
        val cases = listOf(
            "Your closing balance was Rs 19,3,3785.67 on 31 Aug." to "Your closing balance was Rs 19,378.56 on 31 Aug.",
            "You paid Rs 1,18.08 for the recharge." to "You paid Rs 1,184.00 for the recharge.",
            "The SIP debit was Rs 7,5000.000." to "The SIP debit was Rs 7,500.00.",
        )
        for ((garbled, expected) in cases) {
            val result = ValueSnapper.snap(garbled, statement)
            assertEquals(expected, result.text)
            assertTrue("the repaired answer must pass the check", AnswerVerifier.isSupported(result.text, statement))
        }
    }

    @Test
    fun `a supported answer is left alone`() {
        val answer = "Your closing balance was Rs 19,378.56."
        val result = ValueSnapper.snap(answer, statement)
        assertEquals(answer, result.text)
        assertTrue(result.replacements.isEmpty())
    }

    @Test
    fun `a value that is nothing like the saved ones is not invented`() {
        val result = ValueSnapper.snap("The balance was Rs 52,000.00.", statement)
        assertEquals("The balance was Rs 52,000.00.", result.text)
        assertTrue(result.replacements.isEmpty())
    }

    @Test
    fun `two values about equally close are not guessed between`() {
        val text = "Rent 18,500.00 and rent 18,600.00 were paid."
        // 18,550.00 is one digit away from both
        val result = ValueSnapper.snap("The rent was Rs 18,550.00.", text)
        assertEquals("The rent was Rs 18,550.00.", result.text)
    }

    @Test
    fun `short numbers are never touched`() {
        val result = ValueSnapper.snap("It is on floor 4.", "The office is on floor 5, room 12.")
        assertEquals("It is on floor 4.", result.text)
    }

    @Test
    fun `a different date is not snapped to another date`() {
        // 12 and 21 differ by two characters but start differently, and have fewer than 3 digits anyway.
        val result = ValueSnapper.snap("Due on 12 Dec 2026.", "Due on 21 Dec 2026.")
        assertEquals("Due on 12 Dec 2026.", result.text)
    }

    @Test
    fun `the edit distance is the usual one`() {
        assertEquals(2, ValueSnapper.distance("118.08", "1184.00"))
        assertEquals(0, ValueSnapper.distance("", ""))
        assertEquals(3, ValueSnapper.distance("abc", ""))
    }
}
