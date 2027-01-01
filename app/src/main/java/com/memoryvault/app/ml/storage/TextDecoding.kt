package com.memoryvault.app.ml.storage

/** Limits for plain-text files so one enormous file cannot exhaust memory while indexing. */
object TextDecoding {

    /**
     * The text is stored in one database row, and Android reads a row through a 2 MB window: a row larger than that
     * throws SQLiteBlobTooBigException on every query that loads it, so one big file would break the list. 512 KB keeps
     * the row well under the window, with room for the other columns; it is about 250 pages of plain text.
     */
    const val MAX_TEXT_BYTES = 512 * 1024

    /**
     * Decodes [bytes] as UTF-8, reading at most [maxBytes]. A multi-byte character cut by the
     * limit becomes a replacement character instead of failing. A UTF-8 byte order mark is dropped.
     */
    fun decodeCapped(bytes: ByteArray, maxBytes: Int = MAX_TEXT_BYTES): String {
        if (bytes.isEmpty()) return ""
        val length = minOf(bytes.size, maxBytes)
        val text = bytes.decodeToString(0, length)
        return text.removePrefix("\uFEFF")
    }
}
