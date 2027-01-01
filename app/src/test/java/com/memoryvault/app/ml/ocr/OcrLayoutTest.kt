package com.memoryvault.app.ml.ocr

import org.junit.Assert.assertEquals
import org.junit.Test

class OcrLayoutTest {

    @Test
    fun `pairs multi-column labels and fares on the same row`() {
        // ML Kit often emits left-column blocks first, then right-column price blocks separately.
        val lines = listOf(
            OcrLine("Go Intercity", left = 40, top = 200, right = 360, bottom = 240),
            OcrLine("XL Intercity", left = 40, top = 320, right = 360, bottom = 360),
            OcrLine("Sedan Intercity", left = 40, top = 440, right = 400, bottom = 480),
            OcrLine("₹4,608.40", left = 720, top = 202, right = 940, bottom = 242),
            OcrLine("₹6,051.35", left = 720, top = 318, right = 940, bottom = 358),
            OcrLine("₹5,337.01", left = 720, top = 442, right = 940, bottom = 482),
        )
        val formatted = OcrLayout.formatLines(lines)
        assertEquals(
            "Go Intercity  ₹4,608.40\nXL Intercity  ₹6,051.35\nSedan Intercity  ₹5,337.01",
            formatted,
        )
    }

    @Test
    fun `orders rows top to bottom and handles slight vertical skew`() {
        val lines = listOf(
            OcrLine("PNR: 2611110002", left = 40, top = 500, right = 300, bottom = 530),
            OcrLine("DDN SHTBDI EX", left = 40, top = 100, right = 450, bottom = 140),
            OcrLine("25 Oct 2026", left = 600, top = 112, right = 880, bottom = 146),
        )
        assertEquals(
            "DDN SHTBDI EX  25 Oct 2026\nPNR: 2611110002",
            OcrLayout.formatLines(lines),
        )
    }

    @Test
    fun `empty input returns empty string`() {
        assertEquals("", OcrLayout.formatLines(emptyList()))
    }

    @Test
    fun `normalizes misread rupee symbols without corrupting IDs or timestamps`() {
        val lines = listOf(
            OcrLine("Go Intercity 34", left = 40, top = 200, right = 360, bottom = 240),
            OcrLine("T4,608.40", left = 720, top = 202, right = 940, bottom = 242),
            OcrLine("F14.86 Lakh", left = 40, top = 300, right = 300, bottom = 340),
            OcrLine("T346.87 promotion applied", left = 40, top = 380, right = 500, bottom = 420),
            OcrLine("Model SM-F741BLGA at T9.31", left = 40, top = 460, right = 500, bottom = 500),
        )
        assertEquals(
            "Go Intercity 34  ₹4,608.40\n₹14.86 Lakh\n₹346.87 promotion applied\nModel SM-F741BLGA at T9.31",
            OcrLayout.formatLines(lines),
        )
    }
}
