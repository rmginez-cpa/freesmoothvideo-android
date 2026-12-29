package com.freesmoothvideo.engine

/** Where to draw: a framebuffer (0 is the window) and the rectangle inside it. */
class Output(
    val framebuffer: Int,
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int,
    /** True when the first row of the source must end up at the top, as in a window. */
    val flip: Boolean,
    /** Draws only this many columns of the rectangle, from the left. Used to compare side by side. */
    val visibleWidth: Int = width,
)

/**
 * The shaders of one [Tier]. Any number of pipelines of any size can use them. Compiling them can
 * take a while, so [compileNext] does it in small steps.
 */
class MotionShaders(private val gl: Gles, val tier: Tier) {
    private val all = ArrayList<Lazy<Program>>()
    internal val copy by shader { render("copy.frag") }
    internal val luma by shader { render("luma.frag") }
    internal val downsample by shader { render("downsample.frag") }
    internal val search by shader { compute("search.comp", "STEP" to tier.sampleStep) }
    internal val median by shader { compute("median.comp") }
    internal val verdict by shader { compute("verdict.comp") }
    internal val warp by shader { render("warp.frag", "OVERLAPPED" to if (tier.overlapped) 1 else 0) }

    /** Compiles one shader. Returns false when there are no more. */
    fun compileNext(): Boolean {
        all.firstOrNull { !it.isInitialized() }?.value ?: return false
        return true
    }

    fun release() = all.forEach { if (it.isInitialized()) it.value.release() }

    private fun shader(compile: () -> Program) = lazy(LazyThreadSafetyMode.NONE, compile).also { all += it }

    private fun render(name: String, vararg defines: Pair<String, Int>) =
        Program(gl, gl.renderProgram(Shaders.load("fullscreen.vert"), Shaders.load(name, *defines)))

    private fun compute(name: String, vararg defines: Pair<String, Int>) =
        Program(gl, gl.computeProgram(Shaders.load(name, *defines)))
}

/**
 * Creates pictures between two video frames.
 *
 * Per frame: [import] a picture or draw into [Frame.framebuffer], then [prepare].
 * Per pair: [analyse]. Per output picture: [draw], as often as needed.
 *
 * @param shared shaders that stay in use elsewhere. Without them the pipeline compiles its own.
 */
class MotionPipeline(
    private val gl: Gles,
    val width: Int,
    val height: Int,
    val tier: Tier,
    private val listener: StageListener? = null,
    private val shared: MotionShaders? = null,
) {
    /** One video frame with its brightness pyramid. */
    inner class Frame internal constructor() {
        val texture = gl.texture(width, height, TextureFormat.RGBA8, linear = true)
        val framebuffer = gl.framebuffer(texture)
        internal val luma = IntArray(levels) { gl.texture(levelWidth[it], levelHeight[it], TextureFormat.R8, linear = true) }
        internal val lumaTargets = IntArray(levels) { gl.framebuffer(luma[it]) }

        fun release() {
            gl.deleteFramebuffer(framebuffer)
            gl.deleteTexture(texture)
            lumaTargets.forEach(gl::deleteFramebuffer)
            luma.forEach(gl::deleteTexture)
        }
    }

    // Small videos can afford one level finer: 960x540 then costs about as much as 1080p.
    private val finest = if (width * height <= 960 * 540) tier.finestLevel - 1 else tier.finestLevel
    private val levels: Int
    private val levelWidth: IntArray
    private val levelHeight: IntArray
    private val rawFields: IntArray
    private val fields: IntArray
    private val verdict: Int

    private val shaders: MotionShaders

    init {
        require(fits(width, height)) { "Video is too small to smooth: ${width}x$height" }
        require(shared == null || shared.tier == tier)
        // Small videos get fewer levels, so the coarsest one still holds a few blocks.
        var count = 5
        while (count > finest + 2 && (minOf(width, height) shr (count - 1)) < 32) count--
        levels = count
        levelWidth = IntArray(levels)
        levelHeight = IntArray(levels)
        for (i in 0 until levels) {
            levelWidth[i] = if (i == 0) width else (levelWidth[i - 1] + 1) / 2
            levelHeight[i] = if (i == 0) height else (levelHeight[i - 1] + 1) / 2
        }
        shaders = shared ?: MotionShaders(gl, tier).apply { while (compileNext()) Unit }
        rawFields = IntArray(levels) { fieldTexture(it) }
        fields = IntArray(levels) { fieldTexture(it) }
        verdict = gl.texture(1, 1, TextureFormat.RGBA16F, linear = false)
        gl.checkErrors("pipeline setup")
    }

    fun newFrame() = Frame()

    /** Copies [source], which must have the video's size, into [frame]. */
    fun import(source: Int, frame: Frame) = timed(Stage.IMPORT) {
        shaders.copy.use()
        gl.bindTexture(0, source)
        gl.draw(frame.framebuffer, 0, 0, width, height)
    }

    /** Builds the brightness pyramid after the frame's picture has been drawn. */
    fun prepare(frame: Frame) = timed(Stage.PYRAMID) {
        shaders.luma.use()
        gl.bindTexture(0, frame.texture)
        gl.draw(frame.lumaTargets[0], 0, 0, width, height)
        shaders.downsample.use()
        for (i in 1 until levels) {
            gl.bindTexture(0, frame.luma[i - 1])
            gl.draw(frame.lumaTargets[i], 0, 0, levelWidth[i], levelHeight[i])
        }
    }

    /** Finds the motion from [a] to [b] and whether there is a scene cut between them. */
    fun analyse(a: Frame, b: Frame) = timed(Stage.SEARCH) {
        // The GPU may still be drawing a picture with the results of the pair before.
        gl.beforeOverwriting()
        for (level in levels - 1 downTo finest) {
            shaders.search.use()
            gl.bindTexture(0, a.luma[level])
            gl.bindTexture(1, b.luma[level])
            // The shader ignores the parent on the coarsest level, but the units must hold
            // something that is not being written.
            gl.bindTexture(2, if (level == levels - 1) verdict else fields[level + 1])
            gl.bindTexture(3, if (level == levels - 1) verdict else rawFields[level + 1])
            shaders.search.set("coarsest", if (level == levels - 1) 1 else 0)
            shaders.search.set("finest", if (level == finest) 1 else 0)
            val groupsX = groups(gridWidth(level), 4)
            val groupsY = groups(gridHeight(level), 4)
            gl.compute(rawFields[level], TextureFormat.RGBA16F, groupsX, groupsY)
            shaders.median.use()
            gl.bindTexture(0, rawFields[level])
            gl.compute(fields[level], TextureFormat.RGBA16F, groupsX, groupsY)
        }
        shaders.verdict.use()
        val small = minOf(3, levels - 1)
        gl.bindTexture(0, fields[finest])
        gl.bindTexture(1, a.luma[small])
        gl.bindTexture(2, b.luma[small])
        gl.compute(verdict, TextureFormat.RGBA16F, 1, 1)
    }

    /**
     * Draws the picture at [t] between [a] (0) and [b] (1), which must be the last analysed pair.
     * At 0 and 1 this is the real frame, unaltered.
     */
    fun draw(a: Frame, b: Frame, t: Float, output: Output) = timed(Stage.WARP) {
        shaders.warp.use()
        gl.bindTexture(0, a.texture)
        gl.bindTexture(1, b.texture)
        gl.bindTexture(2, fields[finest])
        gl.bindTexture(3, verdict)
        shaders.warp.set("t", t)
        shaders.warp.set("origin", output.x.toFloat(), output.y.toFloat())
        shaders.warp.set("scale", width.toFloat() / output.width, height.toFloat() / output.height)
        shaders.warp.set("flip", if (output.flip) 1 else 0)
        shaders.warp.set("fieldScale", (1 shl finest).toFloat())
        gl.draw(output.framebuffer, output.x, output.y, output.visibleWidth, output.height)
    }

    /** Motion vectors of the last pair in full-resolution pixels, as x, y, error, unused. For tests. */
    fun readField(): Field {
        val w = gridWidth(finest)
        val h = gridHeight(finest)
        val values = readTexture(fields[finest], w, h)
        val scale = (1 shl finest).toFloat()
        for (i in values.indices step 4) {
            values[i] *= scale
            values[i + 1] *= scale
        }
        return Field(w, h, BLOCK * (1 shl finest), values)
    }

    /** Scene-cut decision for the last pair. For tests. */
    fun readVerdict(): Verdict = readTexture(verdict, 1, 1).let { Verdict(it[0] > 0.5f, it[1], it[2]) }

    fun release() {
        if (shared == null) shaders.release()
        rawFields.forEach(gl::deleteTexture)
        fields.forEach(gl::deleteTexture)
        gl.deleteTexture(verdict)
    }

    private fun readTexture(texture: Int, w: Int, h: Int): FloatArray {
        val framebuffer = gl.framebuffer(texture)
        return gl.readFloats(framebuffer, w, h).also { gl.deleteFramebuffer(framebuffer) }
    }

    private inline fun timed(stage: Stage, work: () -> Unit) {
        listener?.begin(stage)
        work()
        listener?.end()
    }

    private fun fieldTexture(level: Int) =
        gl.texture(gridWidth(level), gridHeight(level), TextureFormat.RGBA16F, linear = true)

    private fun gridWidth(level: Int) = groups(levelWidth[level], BLOCK)
    private fun gridHeight(level: Int) = groups(levelHeight[level], BLOCK)
    private fun groups(size: Int, group: Int) = (size + group - 1) / group

    companion object {
        private const val BLOCK = 8

        fun fits(width: Int, height: Int) = width >= 64 && height >= 64
    }
}

class Verdict(val cut: Boolean, val badShare: Float, val histogramDistance: Float)

class Field(val width: Int, val height: Int, val blockSize: Int, private val values: FloatArray) {
    fun x(column: Int, row: Int) = values[(row * width + column) * 4]
    fun y(column: Int, row: Int) = values[(row * width + column) * 4 + 1]
    fun error(column: Int, row: Int) = values[(row * width + column) * 4 + 2]
}
