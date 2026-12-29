package com.freesmoothvideo.app.gl

import android.opengl.GLES30.*
import com.freesmoothvideo.engine.Stage
import com.freesmoothvideo.engine.StageListener

/**
 * Measures how long the GPU works on each [Stage] with GL_EXT_disjoint_timer_query.
 * Results arrive some frames later, so read them with [poll]. GL thread only.
 */
class GpuTimer(gl: AndroidGles) : StageListener {
    val supported = "GL_EXT_disjoint_timer_query" in gl.extensions && !gl.renderer.contains("Mali") && hasCounter()

    /** Set to false to leave out work that should not be measured. */
    var enabled = true

    private class Query(val id: Int, val stage: Stage) {
        var spoiled = false
    }

    private val free = ArrayDeque<Int>()
    private val waiting = ArrayDeque<Query>()
    private val scratch = IntArray(1)
    private var running = false

    override fun begin(stage: Stage) {
        if (!supported || !enabled || waiting.size >= MAX_WAITING) return
        val id = free.removeFirstOrNull() ?: run {
            glGenQueries(1, scratch, 0)
            scratch[0]
        }
        glBeginQuery(TIME_ELAPSED, id)
        waiting.addLast(Query(id, stage))
        running = true
    }

    override fun end() {
        if (!running) return
        glEndQuery(TIME_ELAPSED)
        running = false
    }

    /** Hands over finished measurements in order. After glFinish that is all of them. Spoiled ones are left out. */
    fun poll(onResult: (Stage, Double) -> Unit) {
        while (waiting.isNotEmpty()) {
            val query = waiting.first()
            glGetQueryObjectuiv(query.id, GL_QUERY_RESULT_AVAILABLE, scratch, 0)
            if (scratch[0] == 0) return
            glGetQueryObjectuiv(query.id, GL_QUERY_RESULT, scratch, 0)
            waiting.removeFirst()
            free.addLast(query.id)
            if (!query.spoiled) onResult(query.stage, (scratch[0].toLong() and 0xffffffffL) / 1e6)
        }
    }

    /**
     * True when something, such as a clock change, spoiled the measurements since the last call.
     * [poll] leaves out those that are still waiting then, so call this first.
     */
    fun disjoint(): Boolean {
        if (!supported) return false
        glGetIntegerv(GPU_DISJOINT, scratch, 0)
        if (scratch[0] == 0) return false
        waiting.forEach { it.spoiled = true }
        return true
    }

    fun release() {
        while (waiting.isNotEmpty()) free.addLast(waiting.removeFirst().id)
        if (free.isNotEmpty()) glDeleteQueries(free.size, free.toIntArray(), 0)
        free.clear()
    }

    private companion object {
        // Older drivers for Mali GPUs can crash when these timers are used during normal drawing.
        fun hasCounter(): Boolean {
            val bits = IntArray(1)
            glGetQueryiv(TIME_ELAPSED, QUERY_COUNTER_BITS, bits, 0)
            // A driver may refuse the question. The error must not turn up somewhere else.
            return glGetError() == GL_NO_ERROR && bits[0] > 0
        }

        const val QUERY_COUNTER_BITS = 0x8864
        const val TIME_ELAPSED = 0x88BF
        const val GPU_DISJOINT = 0x8FBB
        const val MAX_WAITING = 512
    }
}
