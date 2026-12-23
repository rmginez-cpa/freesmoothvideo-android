package com.freesmoothvideo.engine

/**
 * Quality levels, best first.
 *
 * @param sampleStep spacing of the samples in the 16x16 matching window
 * @param finestLevel pyramid level where the motion search stops: 1 is half resolution
 * @param overlapped whether four neighbouring blocks predict each pixel
 */
enum class Tier(val sampleStep: Int, val finestLevel: Int, val overlapped: Boolean) {
    QUALITY(2, 1, true),
    BALANCED(4, 1, false),
    LIGHT(4, 2, false),
}

/** The parts of the work that are timed separately. */
enum class Stage { IMPORT, PYRAMID, SEARCH, WARP }

/** Receives the start and end of each [Stage]. Stages never overlap. */
interface StageListener {
    fun begin(stage: Stage)
    fun end()
}
