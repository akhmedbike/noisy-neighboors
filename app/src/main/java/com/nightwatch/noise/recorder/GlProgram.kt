package com.nightwatch.noise.recorder

import android.opengl.GLES11Ext
import android.opengl.GLES20
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

internal const val VERTEX_SHADER = """
uniform mat4 uMVPMatrix;
uniform mat4 uTexMatrix;
attribute vec4 aPosition;
attribute vec4 aTexCoord;
varying vec2 vTexCoord;
void main() {
    gl_Position = uMVPMatrix * aPosition;
    vTexCoord = (uTexMatrix * aTexCoord).xy;
}
"""

internal const val FRAGMENT_SHADER_EXTERNAL = """
#extension GL_OES_EGL_image_external : require
precision mediump float;
varying vec2 vTexCoord;
uniform samplerExternalOES sTexture;
void main() {
    gl_FragColor = texture2D(sTexture, vTexCoord);
}
"""

internal const val FRAGMENT_SHADER_TEXTURE = """
precision mediump float;
varying vec2 vTexCoord;
uniform sampler2D sTexture;
void main() {
    gl_FragColor = texture2D(sTexture, vTexCoord);
}
"""

/** Полноэкранный квад в clip-space (triangle strip): (x, y) и текстурные координаты (u, v). */
internal val FULL_RECT_COORDS = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
internal val FULL_RECT_TEX_COORDS = floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)
/** То же, но с перевёрнутой V — для Bitmap-текстур, загруженных через GLUtils.texImage2D. */
internal val FULL_RECT_TEX_COORDS_FLIPPED_V = floatArrayOf(0f, 1f, 1f, 1f, 0f, 0f, 1f, 0f)

/** Скомпилированная пара шейдеров и расположения её uniform/attribute. */
internal class GlProgram(vertexSource: String, fragmentSource: String) {
    val id: Int
    val positionHandle: Int
    val texCoordHandle: Int
    val mvpHandle: Int
    val texMatrixHandle: Int
    val textureHandle: Int

    init {
        val vertexShader = compileShader(GLES20.GL_VERTEX_SHADER, vertexSource)
        val fragmentShader = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentSource)
        id = GLES20.glCreateProgram()
        check(id != 0) { "glCreateProgram failed: 0x${Integer.toHexString(GLES20.glGetError())}" }
        GLES20.glAttachShader(id, vertexShader)
        GLES20.glAttachShader(id, fragmentShader)
        GLES20.glLinkProgram(id)
        val status = IntArray(1)
        GLES20.glGetProgramiv(id, GLES20.GL_LINK_STATUS, status, 0)
        if (status[0] != GLES20.GL_TRUE) {
            val log = GLES20.glGetProgramInfoLog(id)
            GLES20.glDeleteProgram(id)
            throw IllegalStateException("Program link failed: $log")
        }
        // Шейдерные стадии после линковки программе не нужны
        GLES20.glDeleteShader(vertexShader)
        GLES20.glDeleteShader(fragmentShader)
        positionHandle = GLES20.glGetAttribLocation(id, "aPosition")
        texCoordHandle = GLES20.glGetAttribLocation(id, "aTexCoord")
        mvpHandle = GLES20.glGetUniformLocation(id, "uMVPMatrix")
        texMatrixHandle = GLES20.glGetUniformLocation(id, "uTexMatrix")
        textureHandle = GLES20.glGetUniformLocation(id, "sTexture")
    }

    fun use() {
        GLES20.glUseProgram(id)
    }

    fun delete() {
        GLES20.glDeleteProgram(id)
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] != GLES20.GL_TRUE) {
            val log = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
            throw IllegalStateException("Shader compile failed (${if (type == GLES20.GL_VERTEX_SHADER) "vertex" else "fragment"}): $log")
        }
        return shader
    }
}

internal fun floatBuffer(values: FloatArray): FloatBuffer =
    ByteBuffer.allocateDirect(values.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
        put(values)
        position(0)
    }

internal fun setTextureParams(target: Int) {
    GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
    GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
    GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
    GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
}

internal fun bindQuad(program: GlProgram, positions: FloatBuffer, texCoords: FloatBuffer) {
    GLES20.glEnableVertexAttribArray(program.positionHandle)
    GLES20.glVertexAttribPointer(program.positionHandle, 2, GLES20.GL_FLOAT, false, 8, positions)
    GLES20.glEnableVertexAttribArray(program.texCoordHandle)
    GLES20.glVertexAttribPointer(program.texCoordHandle, 2, GLES20.GL_FLOAT, false, 8, texCoords)
}
