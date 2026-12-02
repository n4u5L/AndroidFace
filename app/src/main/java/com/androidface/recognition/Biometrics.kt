package com.androidface.recognition

import com.androidface.detection.EDGE_DIMENSIONS
import kotlin.math.abs
import kotlin.math.sqrt

internal data class Identity(
    val id: String,
    val name: String,
    val consentVersion: Int,
    val consentAt: Long,
    val updatedAt: Long,
    val space: String,
    val templates: List<FloatArray>
)

internal data class Roster(val revision: Long = 0, val identities: List<Identity> = emptyList())

internal object Biometrics {
    fun normalized(vector: FloatArray): FloatArray? {
        if (vector.size != EDGE_DIMENSIONS || vector.any { !it.isFinite() }) return null
        val squared = vector.sumOf { it.toDouble() * it }
        if (squared < 1e-12) return null
        val scale = sqrt(squared)
        return FloatArray(EDGE_DIMENSIONS) { (vector[it] / scale).toFloat() }
    }

    fun isUnit(vector: FloatArray) = vector.size == EDGE_DIMENSIONS && vector.all { it.isFinite() } &&
        abs(vector.sumOf { it.toDouble() * it } - 1) < 1e-4

    fun dot(first: FloatArray, second: FloatArray): Float {
        var score = 0.0
        for (index in first.indices) score += first[index].toDouble() * second[index]
        return score.toFloat().coerceIn(-1f, 1f)
    }

    fun center(samples: List<FloatArray>): FloatArray? = normalized(
        FloatArray(EDGE_DIMENSIONS) { index -> samples.sumOf { it[index].toDouble() }.toFloat() }
    )

    fun rank(vector: FloatArray, roster: List<Identity>): List<Rank> = roster.mapNotNull { identity ->
        val score = identity.templates.maxOfOrNull { dot(vector, it) }
        score?.let { Rank(identity, it) }
    }.sortedWith(compareByDescending<Rank> { it.score }.thenBy { it.identity.id })

    fun match(vector: FloatArray, preparedRoster: List<Identity>, profile: RecognitionProfile): Rank? {
        val ranks = rank(vector, preparedRoster)
        val best = ranks.firstOrNull() ?: return null
        val second = ranks.getOrNull(1)
        return best.takeIf { it.score >= profile.matchThreshold &&
            (second == null || (it.score > second.score && it.score - second.score >= profile.matchMargin)) }
    }

    data class Rank(val identity: Identity, val score: Float)
}
