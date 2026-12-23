package com.freesmoothvideo.engine

internal object Shaders {
    private const val PATH = "/com/freesmoothvideo/engine/shaders/"

    /** Loads a shader and inserts [defines] right after its #version line. */
    fun load(name: String, vararg defines: Pair<String, Int>): String {
        val stream = Shaders::class.java.getResourceAsStream(PATH + name)
            ?: throw GlesException("Shader $name is missing from the app")
        val source = stream.use { it.readBytes().decodeToString() }
        if (defines.isEmpty()) return source
        val lineEnd = source.indexOf('\n') + 1
        val inserted = defines.joinToString("") { (key, value) -> "#define $key $value\n" }
        return source.substring(0, lineEnd) + inserted + source.substring(lineEnd)
    }
}

/** A linked program that remembers its uniform locations. */
internal class Program(private val gl: Gles, private val id: Int) {
    private val locations = HashMap<String, Int>()

    fun use() = gl.useProgram(id)
    fun set(name: String, value: Int) = gl.uniform1i(location(name), value)
    fun set(name: String, value: Float) = gl.uniform1f(location(name), value)
    fun set(name: String, x: Float, y: Float) = gl.uniform2f(location(name), x, y)
    fun release() = gl.deleteProgram(id)

    private fun location(name: String) = locations.getOrPut(name) { gl.uniformLocation(id, name) }
}
