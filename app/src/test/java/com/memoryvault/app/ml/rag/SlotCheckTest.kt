package com.memoryvault.app.ml.rag

import com.memoryvault.app.testing.TestDates
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class SlotCheckTest {

    private val resolver = TestDates.resolver()
    private val now = TestDates.at(2026, java.util.Calendar.NOVEMBER, 3)

    private fun check(slot: Slot, answer: String, evidence: String) = SlotCheck.supported(slot, answer, evidence, resolver, now)

    private val bill = "Mahanagar Gas bill Rs 742 due 8 November 2026. Consumer number 1100234."

    // ---- amounts ----

    @Test
    fun `an amount with a currency sign that is in the text is supported`() {
        assertEquals(true, check(Slot.AMOUNT, "Your gas bill is Rs 742.", bill))
        assertEquals(true, check(Slot.AMOUNT, "The bill is Rs. 742", bill))
        assertEquals(true, check(Slot.AMOUNT, "It comes to ₹742.", "Total ₹742 paid"))
        assertEquals(true, check(Slot.AMOUNT, "That is 742 INR.", "Amount 742 INR"))
    }

    @Test
    fun `a different kind of number is not an amount`() {
        // The consumer number is in the text, but it is not an amount.
        assertEquals(false, check(Slot.AMOUNT, "Your consumer number is 1100234.", bill))
    }

    @Test
    fun `an amount that is not in the text is not supported`() {
        assertEquals(false, check(Slot.AMOUNT, "Your bill is Rs 9,999.", bill))
    }

    @Test
    fun `grouped and ungrouped amounts agree`() {
        assertEquals(true, check(Slot.AMOUNT, "Rent is Rs 28,000.", "Rent Rs 28000 per month"))
        assertEquals(true, check(Slot.AMOUNT, "Deposit is Rs 1,00,000.", "Deposit Rs 100000"))
    }

    // ---- dates ----

    @Test
    fun `a date in the answer that is in the text is supported`() {
        assertEquals(true, check(Slot.DATE, "It is due on 8 November 2026.", bill))
    }

    @Test
    fun `an amount where a date was asked for is not supported`() {
        // The case this check exists for: the question asked when, the answer gave how much.
        assertEquals(false, check(Slot.DATE, "Your gas bill is Rs 742.", bill))
    }

    @Test
    fun `a date that is not in the text is not supported`() {
        assertEquals(false, check(Slot.DATE, "It is due on 20 December 2026.", bill))
    }

    // ---- numbers and identifiers ----

    @Test
    fun `an identifier that is in the text is supported`() {
        assertEquals(true, check(Slot.ID, "Your consumer number is 1100234.", bill))
        assertEquals(true, check(Slot.NUMBER, "It is 1100234", bill))
    }

    @Test
    fun `an identifier that is not in the text is not supported`() {
        assertEquals(false, check(Slot.ID, "Your consumer number is 7654321.", bill))
        assertEquals(false, check(Slot.NUMBER, "Your gas bill has no number in this answer", bill))
    }

    // ---- kinds that are not checked ----

    @Test
    fun `people, places and anything else are not checked`() {
        assertNull(check(Slot.PERSON, "It is Dr Meera Joshi.", bill))
        assertNull(check(Slot.PLACE, "It is in Pune.", bill))
        assertNull(check(Slot.OTHER, "Whatever.", bill))
    }

    // ---- reading the model's reply ----

    @Test
    fun `the model's one word reply is read leniently`() {
        assertEquals(Slot.AMOUNT, SlotCheck.parse("AMOUNT"))
        assertEquals(Slot.DATE, SlotCheck.parse("  date.\n"))
        assertEquals(Slot.ID, SlotCheck.parse("ID because it is a number"))
        assertEquals(Slot.OTHER, SlotCheck.parse("something unexpected"))
        assertEquals(Slot.OTHER, SlotCheck.parse(null))
        assertEquals(Slot.OTHER, SlotCheck.parse(""))
    }

    // ---- the level shown ----

    @Test
    fun `the level follows from the checks`() {
        assertEquals(AnswerLevel.FOUND, SlotCheck.level(refused = false, valuesInEvidence = true, slotSupported = true))
        assertEquals(AnswerLevel.FOUND, SlotCheck.level(refused = false, valuesInEvidence = true, slotSupported = null))
        assertEquals(AnswerLevel.CHECK, SlotCheck.level(refused = false, valuesInEvidence = true, slotSupported = false))
        assertEquals(AnswerLevel.NOT_FOUND, SlotCheck.level(refused = true, valuesInEvidence = true, slotSupported = true))
        assertEquals(AnswerLevel.NOT_FOUND, SlotCheck.level(refused = false, valuesInEvidence = false, slotSupported = true))
    }

    @Test
    fun `currency signs come from the platform's data`() {
        val markers = SlotCheck.currencyMarkers
        assertTrue("INR" in markers && "USD" in markers && "EUR" in markers)
        assertTrue("Rs" in markers)
        assertFalse(markers.any { m -> m.any { it.isDigit() } })
    }

    @Test
    fun `inferSlot recognises plain amount date and id questions`() {
        assertEquals(Slot.AMOUNT, SlotCheck.inferSlot("How much is my electricity premium?"))
        assertEquals(Slot.DATE, SlotCheck.inferSlot("When does my policy expire?"))
        assertEquals(Slot.ID, SlotCheck.inferSlot("What is my PNR?"))
    }

    @Test
    fun `inferSlot leaves ambiguous questions unchecked`() {
        assertEquals(Slot.OTHER, SlotCheck.inferSlot("Who paid the plumber?"))
        assertEquals(Slot.OTHER, SlotCheck.inferSlot("What is the postal code of my office?"))
    }

    @Test
    fun `hasConflictingAcronym catches entity swaps like USA vs UAE while allowing matching acronyms`() {
        val evidence = "Roaming UAE pack Rs 2,799.00 active on Airtel"
        assertTrue(
            SlotCheck.hasConflictingAcronym(
                question = "What is the charge for roaming in the USA?",
                answer = "The charge for roaming in the UAE pack is Rs 2,799.00.",
                evidence = evidence,
            ),
        )
        assertFalse(
            SlotCheck.hasConflictingAcronym(
                question = "What is the charge for roaming in the UAE?",
                answer = "The charge for roaming in the UAE pack is Rs 2,799.00.",
                evidence = evidence,
            ),
        )
    }

    @Test
    fun `an answer that travels the other way is caught`() {
        assertTrue(SlotCheck.hasConflictingDirection("my train ticket to chandigarh", "The ticket from Chandigarh (CDG) to New Delhi (NDLS) is for 3 Aug."))
        assertTrue(SlotCheck.hasConflictingDirection("train from new delhi", "Your train to Delhi is on 3 Aug."))
        assertFalse(SlotCheck.hasConflictingDirection("my train ticket to chandigarh", "Your ticket from New Delhi to Chandigarh is for 6 Nov."))
        assertFalse(SlotCheck.hasConflictingDirection("when do I have to pay rent", "The rent from Ramesh is due on the 1st."))
    }

    @Test
    fun `a payment to the company a bill came from is no wrong direction`() {
        assertFalse(SlotCheck.hasConflictingDirection("How much electricity bill did I get from Sunrise Power?", "You paid Rs 1,284.50 to Sunrise Power."))
    }
}
