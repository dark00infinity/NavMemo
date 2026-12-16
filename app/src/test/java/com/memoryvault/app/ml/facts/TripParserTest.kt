package com.memoryvault.app.ml.facts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TripParserTest {

    private fun route(text: String) = TripParser.parse(text).let { it.origin?.text to it.destination?.text }

    @Test
    fun `the left station of a row is where the journey starts`() {
        assertEquals("New Delhi (NDLS)".substringBefore(" (") to "Chandigarh", route("17:15  20:30\nNew Delhi (NDLS)  Chandigarh (CDG)\nFri, 06 Nov"))
    }

    @Test
    fun `text whose columns were read apart uses the boarding station, not the order`() {
        val scrambled = "Chandigarh (CDG)\nSun, 06 Sep\n1 Adult| AC Chair car | General| CHANDIGARH - 06\nSep 2026\n21:50\nNew Delhi (NDLS)"
        assertEquals("Chandigarh" to "New Delhi", route(scrambled))
        val arrivalFirst = "20:30\nChandigarh (CDG)\n1 Adult | AC Chair car | General | NEW DELHI - 25\nOct 2026\nNew Delhi (NDLS)"
        assertEquals("New Delhi" to "Chandigarh", route(arrivalFirst))
        assertEquals("nothing says which comes first", null to null, route("Chandigarh (CDG)\n20:30\nNew Delhi (NDLS)"))
    }

    @Test
    fun `a heading of codes is read with the names of the stations`() {
        assertEquals("Chandigarh" to "New Delhi", route("CDG TO NDLS | 03 AUG\nNew Delhi (NDLS)\nMon, 03 Aug\nChandigarh (CDG)"))
        assertEquals("Delhi" to "Bengaluru", route("IndiGo flight 6E 2194\nDEL → BLR"))
    }

    @Test
    fun `classes and other bracketed codes are not stations`() {
        assertEquals(null to null, route("Chair Car (CC)  General (GN)\nAdhaar Card (ID)"))
    }

    @Test
    fun `the kind of travel is not taken from an advert`() {
        assertEquals("train", TripParser.parse("KALKA SHTBDI EX (12005)\nYou can now book\nHotel  Bus").mode)
        assertEquals("flight", TripParser.parse("IndiGo boarding pass\nBus to aircraft").mode)
        assertNull(TripParser.parse("train or bus").mode)
    }

    @Test
    fun `every passenger is read`() {
        val text = "Passenger Information\n1  ARUN MEHTA\nMale | 30 yrs\nBooking Status\n2  SARA KHAN\nFemale | 26 yrs"
        assertEquals(listOf("ARUN MEHTA", "SARA KHAN"), TripParser.parse(text).passengers.map { it.text })
    }

    @Test
    fun `a station that lost a bracket is still a station`() {
        assertEquals("Jaipur Jn" to "Chandigarh", route("07:47  14:45\nJaipur Jn JP)  Chandigarh (CDG)\nSat, 28 Nov"))
        assertEquals("New Delhi" to "Chandigarh", route("New Delhi (NDLS  Chandigarh (CDG)"))
    }

    @Test
    fun `seats are put into words`() {
        assertEquals(listOf("coach C8, seat 39, window side, confirmed"), TripParser.seats("CNF/C8/39/WS  *CNF/C8/39/WS"))
        assertEquals(emptyList<String>(), TripParser.seats("Booking Status 12/08/2026"))
    }

    @Test
    fun `flyers are read in either case and beside another column`() {
        fun names(line: String) = TripParser.parse("Boarding Pass\n$line\nPNR").passengers.map { it.text }
        assertEquals(listOf("ARUN MEHTA"), names("MR ARUN MEHTA"))
        assertEquals(listOf("Arun Mehta"), names("Mr. Arun Mehta  Seat 26F"))
        assertEquals(emptyList<String>(), names("Mr. Mehta is waiting at the gate"))
    }

    @Test
    fun `letters that are an airport on a flight stay a station on a train`() {
        assertEquals("CDG" to "DEL", route("IRCTC\nCDG TO DEL"))
        assertEquals("CDG" to "Delhi", route("IndiGo flight\nCDG TO DEL"))
        assertEquals(null to null, route("Exec. Anubhuti (EA)  Vistadome (EV)\nFirst (FC)"))
    }
}
