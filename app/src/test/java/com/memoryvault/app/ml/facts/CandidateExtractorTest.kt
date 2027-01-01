package com.memoryvault.app.ml.facts

import com.memoryvault.app.core.common.date.DateResolver
import com.memoryvault.app.core.common.date.IcuRelativeDates
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class CandidateExtractorTest {

    private val locales = listOf(Locale.ENGLISH)
    private val extractor = CandidateExtractor(DateResolver(IcuRelativeDates(locales), locales))
    private val now = 1_790_000_000_000L // a fixed day in 2026

    private fun find(text: String) = extractor.extract(text, now)

    @Test
    fun `an amount with a currency sign is found with its value in minor units`() {
        val c = find("Amount due: Rs 1,284.50 by the due date").single { it.kind == CandidateKind.AMOUNT }
        assertEquals("Rs 1,284.50", c.text)
        assertEquals(128450L, c.normalized)
    }

    @Test
    fun `Indian grouping, the rupee sign and currency codes are amounts`() {
        val amounts = find("Sum insured Rs 10,00,000. Fee ₹ 45,000 plus 18 percent. Paid USD 250.00.").filter { it.kind == CandidateKind.AMOUNT }
        assertEquals(listOf("Rs 10,00,000", "₹ 45,000", "USD 250.00"), amounts.map { it.text })
        assertEquals(listOf(100000000L, 4500000L, 25000L), amounts.map { it.normalized })
    }

    @Test
    fun `a number with no currency is not an amount`() {
        assertTrue(find("Class 6B, 18 kids invited").none { it.kind == CandidateKind.AMOUNT })
    }

    @Test
    fun `dates keep their position and local midnight`() {
        val text = "Bill date 05 Sep 2026, due 20 Sep 2026."
        val dates = find(text).filter { it.kind == CandidateKind.DATE }
        assertEquals(2, dates.size)
        assertEquals("05 Sep 2026", dates[0].text)
        assertEquals("20 Sep 2026", dates[1].text)
        assertEquals(text.indexOf("20 Sep 2026"), dates[1].start)
        assertTrue(dates[1].normalized!! > dates[0].normalized!!)
    }

    @Test
    fun `emails and phone numbers are found and are not mistaken for identifiers`() {
        val found = find("Write to care@northfieldbank.example or call 1800 425 7720 / +91 98000 00002.")
        assertEquals("care@northfieldbank.example", found.single { it.kind == CandidateKind.EMAIL }.text)
        val phones = found.filter { it.kind == CandidateKind.PHONE }.map { it.text }
        assertTrue(phones.toString(), phones.any { it.replace(" ", "").endsWith("9800000002") })
        assertTrue(found.none { it.kind == CandidateKind.IDENTIFIER && it.text.all { c -> c.isDigit() } && it.text.length < 6 })
    }

    @Test
    fun `identifiers are words with digits, not small numbers`() {
        val ids = find("Loan HL-884210, flight 6E-2194, seat 14A, floor 4, room 12.").filter { it.kind == CandidateKind.IDENTIFIER }.map { it.text }
        assertTrue(ids.toString(), "HL-884210" in ids)
        assertTrue(ids.toString(), "6E-2194" in ids)
        assertTrue("floor 4 is not an identifier", ids.none { it == "4" || it == "12" })
    }

    @Test
    fun `every candidate is a stretch of the original text`() {
        val text = "Invoice 2026-0431 from Bright Pixel Studio. Amount Rs 45,000 plus 18 percent GST. Due 10 Oct 2026. Ref HL-884210."
        for (c in find(text)) assertEquals(c.text, text.substring(c.start, c.end))
    }

    @Test
    fun `candidates are numbered from one in the order they appear and never overlap`() {
        val found = find("Due 10 Oct 2026, pay Rs 1,248.50 to HL-884210 or mail a@b.co")
        assertEquals((1..found.size).toList(), found.map { it.id })
        assertEquals(found.sortedBy { it.start }, found)
        found.zipWithNext().forEach { (a, b) -> assertTrue("$a overlaps $b", a.end <= b.start) }
    }

    @Test
    fun `minor units handle commas, missing decimals and one decimal`() {
        assertEquals(128450L, CandidateExtractor.minorUnits("1,284.50"))
        assertEquals(4500000L, CandidateExtractor.minorUnits("45,000"))
        assertEquals(1050L, CandidateExtractor.minorUnits("10.5"))
        assertNull(CandidateExtractor.minorUnits("abc"))
    }

    @Test
    fun `the numbered lines for the prompt name the kind and the text`() {
        val lines = extractor.render(find("Pay Rs 1,248.50 to HL-884210")).lines()
        assertEquals("[1] amount: Rs 1,248.50", lines[0])
        assertEquals("[2] identifier: HL-884210", lines[1])
    }

    @Test
    fun `without a date reader no dates are returned`() {
        assertTrue(CandidateExtractor(null).extract("Due 10 Oct 2026", now).none { it.kind == CandidateKind.DATE })
    }

    @Test
    fun `a number with a unit is a quantity`() {
        val locales = listOf(java.util.Locale.ENGLISH)
        val extractor = CandidateExtractor(com.memoryvault.app.core.common.date.DateResolver(com.memoryvault.app.core.common.date.IcuRelativeDates(locales), locales))
        val found = extractor.extract("Used 412 kWh this month, 38.90 GB of data and 30 days left. Chapter 12 starts at 10th.", 1_790_000_000_000L)
        assertEquals(listOf("412 kWh", "38.90 GB", "30 days"), found.filter { it.kind.name == "QUANTITY" }.map { it.text })
    }

    @Test
    fun `unformatted 11 to 13 digit numbers except toll-free stay identifiers while 10-digit or formatted numbers are phones`() {
        val found = find("Bill 190000000001 code 919876543210 tollfree 18004257720 mobile 9876543210 intl +91 98765 43210")
        val ids = found.filter { it.kind == CandidateKind.IDENTIFIER }.map { it.text }
        val phones = found.filter { it.kind == CandidateKind.PHONE }.map { it.text }
        assertTrue("Expected 12-digit unformatted bill ID in $ids", "190000000001" in ids)
        assertTrue("Expected unformatted 12-digit 91-number as IDENTIFIER in $ids", "919876543210" in ids)
        assertTrue("Expected toll-free 18004257720 in $phones", "18004257720" in phones)
        assertTrue("Expected 10-digit mobile 9876543210 in $phones", "9876543210" in phones)
        assertTrue("Expected formatted +91 98765 43210 in $phones", "+91 98765 43210" in phones)
    }
}
