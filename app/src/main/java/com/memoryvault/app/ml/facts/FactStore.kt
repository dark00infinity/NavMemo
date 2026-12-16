package com.memoryvault.app.ml.facts

import com.memoryvault.app.core.data.room.FactDao
import com.memoryvault.app.core.data.room.FactEntity
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** A fact before it is stored: a candidate from an item's text and the role the model gave it. */
data class ExtractedFact(val role: String, val candidate: Candidate, val chunkId: String = "")

/**
 * The fact ledger (task P11.3): writes the facts of one item and keeps the history straight. Facts are never edited. When an
 * item is read again its own facts are replaced; when a newer item has a fact of the same document type, role and
 * account or reference number as an older one, the older fact stops being valid ([FactEntity.validTo]) and points to the newer
 * ([FactEntity.supersededBy]); both stay, and the original text is never rewritten.
 */
@Singleton
class FactStore @Inject constructor(private val dao: FactDao) {

    /**
     * Stores [facts] for the item [memoryId] of [docType], dated [documentMillis] (when the document is from).
     * Returns the stored facts.
     */
    suspend fun replace(
        memoryId: String,
        docType: String,
        documentMillis: Long,
        facts: List<ExtractedFact>,
        nowMillis: Long = System.currentTimeMillis(),
    ): List<FactEntity> {
        dao.deleteForMemory(memoryId)
        val key = referenceKey(facts)
        val stored = facts.map {
            FactEntity(
                id = UUID.randomUUID().toString(), memoryId = memoryId, chunkId = it.chunkId, role = it.role, docType = docType,
                valueText = it.candidate.text, start = it.candidate.start, end = it.candidate.end, normalized = it.candidate.normalized,
                validFrom = documentMillis, validTo = null, supersededBy = null, createdAt = nowMillis,
            )
        }
        dao.insertAll(stored)
        for (fact in stored) supersedeOthers(fact, key)
        return stored
    }

    /**
     * The identity of the thing a document is about: the account, policy or reference number it carries. Two documents with
     * the same type, role and key are two versions of the same fact (this month and last month of one electricity account).
     */
    internal fun referenceKey(facts: List<ExtractedFact>): String =
        KEY_ROLE_PRIORITY.firstNotNullOfOrNull { role ->
            facts.firstOrNull { it.role == role }?.candidate?.text
        }.orEmpty()

    private suspend fun supersedeOthers(fact: FactEntity, key: String) {
        // Two documents that name no account or reference are not known to be about the same thing.
        if (key.isBlank()) return
        for (other in dao.currentOfOthers(fact.docType, fact.role, fact.memoryId)) {
            val otherFacts = dao.forMemory(other.memoryId)
            val otherKey = KEY_ROLE_PRIORITY.firstNotNullOfOrNull { role ->
                otherFacts.firstOrNull { it.role == role }?.valueText
            }.orEmpty()
            if (otherKey != key) continue
            // The newer document wins; if both carry the same date, the one stored later does.
            if (other.validFrom < fact.validFrom || (other.validFrom == fact.validFrom && other.createdAt <= fact.createdAt)) {
                dao.supersede(other.id, fact.validFrom, fact.id)
            } else {
                dao.supersede(fact.id, other.validFrom, other.id)
            }
        }
    }

    companion object {
        /** Roles whose value says which account, policy or reference a document belongs to, most stable first. */
        val KEY_ROLE_PRIORITY = listOf("account_number", "policy_number", "reference_number")
        val KEY_ROLES = KEY_ROLE_PRIORITY.toSet()
    }
}
