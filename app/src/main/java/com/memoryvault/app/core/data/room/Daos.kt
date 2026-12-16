package com.memoryvault.app.core.data.room

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface MemoryDao {
    @Query("SELECT * FROM memories ORDER BY uploadDate DESC")
    fun getAllMemories(): Flow<List<MemoryEntity>>

    @Query("SELECT * FROM memories WHERE capturedDate >= :start AND capturedDate < :end ORDER BY capturedDate DESC LIMIT :limit")
    suspend fun getMemoriesCapturedBetween(start: Long, end: Long, limit: Int): List<MemoryEntity>

    @Query("SELECT * FROM memories ORDER BY uploadDate DESC LIMIT :limit")
    fun getRecentMemories(limit: Int): Flow<List<MemoryEntity>>

    @Query("SELECT * FROM memories WHERE id = :id")
    suspend fun getMemoryById(id: String): MemoryEntity?

    @Query("SELECT * FROM memories WHERE id = :id")
    fun observeMemoryById(id: String): Flow<MemoryEntity?>

    @Query("SELECT * FROM memories WHERE sourceUri = :sourceUri LIMIT 1")
    suspend fun getMemoryBySourceUri(sourceUri: String): MemoryEntity?

    @Query("SELECT COUNT(*) FROM memories")
    fun getMemoryCount(): Flow<Int>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertMemory(memory: MemoryEntity)

    @Update
    suspend fun updateMemory(memory: MemoryEntity)

    @Query("DELETE FROM memories WHERE id = :id")
    suspend fun deleteMemory(id: String)

    @Query("DELETE FROM memories")
    suspend fun deleteAllMemories()

    /** The ids of the memories whose title, note, text, file name or tags match a full-text expression from [FtsQuery], newest first. */
    @Query("SELECT id FROM memories WHERE rowid IN (SELECT docid FROM memories_fts WHERE memories_fts MATCH :match) ORDER BY uploadDate DESC")
    suspend fun searchMemoryIds(match: String): List<String>

    /** The items with these ids, in no particular order. At most 999 ids. */
    @Query("SELECT * FROM memories WHERE id IN (:ids)")
    suspend fun getMemoriesByIds(ids: List<String>): List<MemoryEntity>

    @Query("SELECT COUNT(*) FROM memories")
    suspend fun countMemories(): Int

    @Query("SELECT id FROM memories WHERE status = 'PROCESSING'")
    suspend fun getProcessingIds(): List<String>

    /**
     * The ids of the memories whose file name, title, tags or note match a full-text expression from [FtsQuery]: what the user called the
     * item. One MATCH per column, joined with UNION, because FTS4 cannot combine several MATCH terms with OR.
     */
    @Query(
        "SELECT id FROM memories WHERE rowid IN (" +
            "SELECT docid FROM memories_fts WHERE filename MATCH :match " +
            "UNION SELECT docid FROM memories_fts WHERE title MATCH :match " +
            "UNION SELECT docid FROM memories_fts WHERE tags MATCH :match " +
            "UNION SELECT docid FROM memories_fts WHERE userNote MATCH :match)",
    )
    suspend fun searchLabels(match: String): List<String>
}

@Dao
interface ChunkDao {
    @Query("SELECT * FROM chunks WHERE fileId = :fileId ORDER BY chunkIndex")
    suspend fun getChunksForFile(fileId: String): List<ChunkEntity>

    @Query("SELECT * FROM chunks WHERE id IN (:ids)")
    suspend fun getChunksByIds(ids: List<String>): List<ChunkEntity>

    @Query("SELECT COUNT(*) FROM chunks")
    suspend fun getChunkCount(): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertChunks(chunks: List<ChunkEntity>)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertDates(rows: List<ChunkDateEntity>)

    /** The chunks with a date from [from] to [to] (both included), the earliest date first. */
    @Query("SELECT chunkId FROM chunk_dates WHERE day >= :from AND day <= :to GROUP BY chunkId ORDER BY MIN(day) LIMIT :limit")
    suspend fun getChunkIdsWithDateBetween(from: Long, to: Long, limit: Int): List<String>

    /** Chunks whose text has not been read for dates yet (saved before dates were indexed). */
    @Query("SELECT * FROM chunks WHERE NOT EXISTS (SELECT 1 FROM chunk_dates WHERE chunk_dates.chunkId = chunks.id) LIMIT :limit")
    suspend fun getChunksNeedingDates(limit: Int): List<ChunkEntity>

    @Query("DELETE FROM chunks WHERE fileId = :fileId")
    suspend fun deleteChunksForFile(fileId: String)

    @Query("DELETE FROM chunks")
    suspend fun deleteAllChunks()

    /** Removes chunks whose saved item no longer exists, which a deletion racing background work can leave behind. Returns how many. */
    @Query("DELETE FROM chunks WHERE fileId NOT IN (SELECT id FROM memories)")
    suspend fun deleteOrphanChunks(): Int

    /** Number of chunks whose text matches a full-text expression from [FtsQuery]. */
    @Query("SELECT COUNT(*) FROM chunks_fts WHERE chunks_fts MATCH :match")
    suspend fun countMatching(match: String): Int

    /** Up to [limit] chunks whose text matches a full-text expression from [FtsQuery], newest items first. */
    @Query(
        "SELECT c.* FROM chunks c " +
            "LEFT JOIN memories m ON c.fileId = m.id " +
            "WHERE c.rowid IN (SELECT docid FROM chunks_fts WHERE chunks_fts MATCH :match) " +
            "ORDER BY COALESCE(CASE WHEN m.capturedDate > 0 THEN m.capturedDate ELSE m.uploadDate END, c.rowid) DESC, c.chunkIndex ASC " +
            "LIMIT :limit",
    )
    suspend fun findMatching(match: String, limit: Int): List<ChunkEntity>

    /** How many chunks were embedded by each model ('' for none), for a debug log line when the index is built. */
    @Query("SELECT embeddingModel AS model, COUNT(*) AS chunks FROM chunks GROUP BY embeddingModel")
    suspend fun modelCensus(): List<ModelCount>

    /** The highest row id of any chunk (0 when there are none); with the count it tells whether the saved text has changed. */
    @Query("SELECT IFNULL(MAX(rowid), 0) FROM chunks")
    suspend fun maxRowId(): Long

    /** The text of [limit] chunks added after row [after], oldest first, for building the word list of the saved text. */
    @Query("SELECT rowid AS rowId, text FROM chunks WHERE rowid > :after ORDER BY rowid LIMIT :limit")
    suspend fun getTextsAfter(after: Long, limit: Int): List<ChunkText>


    /** How many chunks exist and how many still wait for an embedding, for showing progress. */
    @Query("SELECT COUNT(*) FROM chunks")
    fun observeCount(): kotlinx.coroutines.flow.Flow<Int>


    @Query("SELECT * FROM chunks WHERE embeddingBlob IS NOT NULL")
    suspend fun getChunksWithEmbeddings(): List<ChunkEntity>

    /** The saved vectors a page at a time, without their texts, so loading a large library stays small. */
    @Query(
        "SELECT rowid AS rowId, id, fileId, embeddingBlob FROM chunks " +
            "WHERE rowid > :after AND embeddingBlob IS NOT NULL AND embeddingModel = :model ORDER BY rowid LIMIT :limit",
    )
    suspend fun getEmbeddingRows(limit: Int, after: Long, model: String): List<EmbeddingRow>

    @Query("SELECT COUNT(*) FROM chunks WHERE embeddingBlob IS NOT NULL AND embeddingModel = :model")
    suspend fun getChunksWithEmbeddingsCount(model: String): Int

    /** Saves a vector together with the model that made it. */
    @Query("UPDATE chunks SET embeddingBlob = :embeddingBlob, embeddingModel = :model WHERE id = :chunkId")
    suspend fun updateEmbedding(chunkId: String, embeddingBlob: ByteArray, model: String)

    /** Chunks with no vector from [model]: never embedded, or embedded by an earlier model. */
    @Query("SELECT COUNT(*) FROM chunks WHERE embeddingBlob IS NULL OR embeddingModel != :model")
    suspend fun countNeedingEmbedding(model: String): Int

    @Query("SELECT * FROM chunks WHERE embeddingBlob IS NULL OR embeddingModel != :model ORDER BY fileId, chunkIndex LIMIT :limit")
    suspend fun getNeedingEmbedding(limit: Int, model: String): List<ChunkEntity>

    @Query("SELECT COUNT(*) FROM chunks WHERE embeddingBlob IS NULL OR embeddingModel != :model")
    fun observeNeedingEmbedding(model: String): kotlinx.coroutines.flow.Flow<Int>

}




@Dao
interface ModelDao {
    @Query("SELECT * FROM models")
    fun getModels(): Flow<List<ModelEntity>>

    @Query("SELECT * FROM models WHERE isActive = 1 AND kind = :kind LIMIT 1")
    suspend fun getActiveModel(kind: String): ModelEntity?

    @Query("SELECT * FROM models WHERE id = :id")
    suspend fun getModelById(id: String): ModelEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertModel(model: ModelEntity)

    @Update
    suspend fun updateModel(model: ModelEntity)

    @Query("UPDATE models SET isActive = (id = :modelId) WHERE kind = :kind")
    suspend fun setActiveModel(modelId: String, kind: String)

    @Query("DELETE FROM models WHERE id = :id")
    suspend fun deleteModel(id: String)
}

@Dao
interface FactDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(facts: List<FactEntity>)

    @Query("SELECT * FROM facts WHERE memoryId = :memoryId ORDER BY start")
    suspend fun forMemory(memoryId: String): List<FactEntity>

    @Query("SELECT * FROM facts WHERE memoryId = :memoryId ORDER BY start")
    fun observeForMemory(memoryId: String): Flow<List<FactEntity>>

    @Query("DELETE FROM facts WHERE memoryId = :memoryId")
    suspend fun deleteForMemory(memoryId: String)

    /** The facts that are still valid for a document type and role, newest document first. */
    @Query("SELECT * FROM facts WHERE docType = :docType AND role = :role AND validTo IS NULL ORDER BY validFrom DESC")
    suspend fun current(docType: String, role: String): List<FactEntity>

    @Query("SELECT * FROM facts WHERE validTo IS NULL ORDER BY validFrom DESC LIMIT :limit")
    suspend fun allCurrent(limit: Int = 100): List<FactEntity>

    @Query("SELECT * FROM facts ORDER BY validFrom DESC LIMIT :limit")
    suspend fun recentAll(limit: Int = 1000): List<FactEntity>

    @Query("SELECT * FROM facts WHERE validTo IS NULL AND normalized IS NOT NULL AND role IN ('due_date', 'expiry_date', 'start_time') ORDER BY normalized ASC")
    fun observeUpcomingTimedFacts(): Flow<List<FactEntity>>

    /** Every fact of the items of one document type, older versions included. */
    @Query("SELECT * FROM facts WHERE docType = :docType ORDER BY memoryId, start")
    suspend fun ofDocType(docType: String): List<FactEntity>

    @Query("SELECT DISTINCT docType FROM facts WHERE validTo IS NULL")
    fun observeDocTypes(): Flow<List<String>>

    @Query("SELECT DISTINCT memoryId FROM facts")
    suspend fun indexedMemoryIds(): List<String>

    @Query("SELECT DISTINCT f.memoryId FROM facts f WHERE f.validTo IS NOT NULL AND NOT EXISTS (SELECT 1 FROM facts f2 WHERE f2.memoryId = f.memoryId AND f2.validTo IS NULL)")
    suspend fun supersededOnlyMemoryIds(): List<String>

    @Query("SELECT * FROM facts WHERE docType = :docType AND role = :role AND validTo IS NULL AND memoryId != :memoryId")
    suspend fun currentOfOthers(docType: String, role: String, memoryId: String): List<FactEntity>

    @Query("UPDATE facts SET validTo = :validTo, supersededBy = :supersededBy WHERE id = :id")
    suspend fun supersede(id: String, validTo: Long, supersededBy: String)

    @Query("SELECT COUNT(*) FROM facts")
    suspend fun count(): Int

    @Query("SELECT COUNT(DISTINCT memoryId) FROM facts")
    suspend fun countItems(): Int
}

@Dao
interface AnswerReportDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(report: AnswerReportEntity)

    @Query("SELECT * FROM answer_reports ORDER BY createdAt DESC")
    suspend fun all(): List<AnswerReportEntity>

    @Query("SELECT COUNT(*) FROM answer_reports")
    fun count(): Flow<Int>

    @Query("DELETE FROM answer_reports")
    suspend fun clear()
}

@Dao
interface IndexedFolderDao {
    @Query("SELECT * FROM indexed_folders ORDER BY addedDate DESC")
    fun getAllFolders(): Flow<List<IndexedFolderEntity>>

    @Query("SELECT * FROM indexed_folders")
    suspend fun getAllFoldersOnce(): List<IndexedFolderEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertFolder(folder: IndexedFolderEntity)

    @Query("DELETE FROM indexed_folders WHERE uri = :uri")
    suspend fun deleteFolder(uri: String)

    @Query("UPDATE indexed_folders SET lastScanDate = :timestamp WHERE uri = :uri")
    suspend fun updateLastScanDate(uri: String, timestamp: Long)
}

/** How many chunks one embedding model made. */
data class ModelCount(val model: String, val chunks: Int)

/** The text of one chunk and its row id. */
data class ChunkText(val rowId: Long, val text: String)
