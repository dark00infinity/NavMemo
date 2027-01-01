package com.memoryvault.app.feature_viewer

import android.graphics.Bitmap
import android.graphics.Color
import com.memoryvault.app.core.data.room.FactEntity
import com.memoryvault.app.ml.ocr.OcrLayoutResult
import com.memoryvault.app.ml.ocr.OcrLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ShareRedactorTest {

    @Test
    fun `matchingBoxes maps answer values to normalized pixel rectangles`() {
        val ocr = OcrLayoutResult(
            text = "PNR:2611110001\nFare ₹4,608.40",
            lines = listOf(
                OcrLine("PNR:2611110001", left = 100, top = 200, right = 500, bottom = 260),
                OcrLine("Fare ₹4,608.40", left = 100, top = 400, right = 450, bottom = 460),
            ),
            width = 1000,
            height = 1000,
        )
        val boxes = ShareRedactor.matchingBoxes(ocr, listOf("4608.40"))
        assertEquals(1, boxes.size)
        assertEquals(0.1f, boxes.first().left, 0.001f)
        assertEquals(0.4f, boxes.first().top, 0.001f)
    }

    @Test
    fun `sensitiveLines detects phones IDs and amounts and redactBitmap blacks them out`() {
        val linePnr = OcrLine("PNR:2611110001", left = 20, top = 20, right = 80, bottom = 40)
        val linePlain = OcrLine("Dehradun to New Delhi", left = 20, top = 60, right = 90, bottom = 80)
        val ocr = OcrLayoutResult("PNR:2611110001\nDehradun to New Delhi", listOf(linePnr, linePlain), width = 100, height = 100)
        val fact = FactEntity(
            id = "f1",
            memoryId = "m1",
            chunkId = "",
            role = "reference_number",
            docType = "ticket",
            valueText = "2611110001",
            start = 0,
            end = 10,
            normalized = null,
            validFrom = 1L,
            validTo = null,
            supersededBy = null,
            createdAt = 1L,
        )
        val sensitive = ShareRedactor.sensitiveLines(ocr, listOf(fact), null)
        assertEquals(listOf(linePnr), sensitive)

        val src = Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        val redacted = ShareRedactor.redactBitmap(src, sensitive, 100, 100)
        assertEquals(Color.BLACK, redacted.getPixel(50, 30))
        assertEquals(Color.WHITE, redacted.getPixel(50, 70))
        src.recycle()
        redacted.recycle()
    }
}
