package com.freesmoothvideo.core

/** The value below which [share] (0 to 1) of the numbers lie. 0 for an empty list. */
fun List<Double>.percentile(share: Double): Double {
    if (isEmpty()) return 0.0
    val sorted = sorted()
    return sorted[((sorted.size - 1) * share + 0.5).toInt().coerceIn(sorted.indices)]
}

fun List<Double>.median() = percentile(0.5)
