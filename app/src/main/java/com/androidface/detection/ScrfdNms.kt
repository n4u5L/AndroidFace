package com.androidface.detection

internal class ScrfdCandidate(
    val score: Float,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val headIndex: Int,
    val anchor: Int
) {
    private val area = (right.toDouble() - left) * (bottom.toDouble() - top)

    fun overlaps(other: ScrfdCandidate, threshold: Float): Boolean {
        val width = minOf(right, other.right).toDouble() - maxOf(left, other.left)
        if (width <= 0.0) return false
        val height = minOf(bottom, other.bottom).toDouble() - maxOf(top, other.top)
        if (height <= 0.0) return false
        val intersection = width * height
        return intersection > threshold.toDouble() * (area + other.area - intersection)
    }
}

internal fun suppressScrfdCandidates(
    candidates: MutableList<ScrfdCandidate>, overlap: Float
): List<ScrfdCandidate> {
    candidates.sortByDescending { it.score }
    val kept = ArrayList<ScrfdCandidate>()
    for (candidate in candidates) {
        if (kept.none { it.overlaps(candidate, overlap) }) kept.add(candidate)
    }
    return kept
}
