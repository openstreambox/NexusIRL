package io.github.mesmerize08.nexusirl.media.pipeline.gl

import android.opengl.GLES11Ext
import android.opengl.GLES20
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * Draws a camera OES texture into a pixel rectangle on the canvas with optional anti-aliased
 * rounded corners and a coloured border (for Moblin's "Video source" widget).
 *
 * Lazily created only when a scene actually contains a video source widget, so scenes without one
 * allocate no GL program or buffers.
 */
internal class VideoSourceRectRenderer {
    private val program = GlPrograms.create(VERTEX_SHADER, FRAGMENT_SHADER)
    private val positionLocation = GLES20.glGetAttribLocation(program, "aPosition")
    private val textureCoordinateLocation = GLES20.glGetAttribLocation(program, "aTextureCoordinate")
    private val localPosLocation = GLES20.glGetAttribLocation(program, "aLocalPos")
    private val textureMatrixLocation = GLES20.glGetUniformLocation(program, "uTextureMatrix")
    private val halfSizeLocation = GLES20.glGetUniformLocation(program, "uHalfSize")
    private val cornerRadiusLocation = GLES20.glGetUniformLocation(program, "uCornerRadius")
    private val borderWidthLocation = GLES20.glGetUniformLocation(program, "uBorderWidth")
    private val borderColorLocation = GLES20.glGetUniformLocation(program, "uBorderColor")

    // 4 vertices x (x, y, u, v, localX, localY) x 4 bytes, reused every frame with zero allocation.
    private val vertexData = FloatArray(4 * 6)
    private val vertices: FloatBuffer = ByteBuffer.allocateDirect(4 * 6 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()

    fun draw(
        textureId: Int,
        textureMatrix: FloatArray,
        x: Float,
        y: Float,
        width: Float,
        height: Float,
        targetWidth: Int,
        targetHeight: Int,
        cornerRadiusPx: Float,
        borderWidthPx: Float,
        borderColorArgb: Int,
    ) {
        if (width <= 0f || height <= 0f) {
            return
        }
        val left = x / targetWidth * 2f - 1f
        val right = (x + width) / targetWidth * 2f - 1f
        val top = 1f - y / targetHeight * 2f
        val bottom = 1f - (y + height) / targetHeight * 2f
        val halfW = width * 0.5f
        val halfH = height * 0.5f

        // Bottom-left
        vertexData[0] = left
        vertexData[1] = bottom
        vertexData[2] = 0f
        vertexData[3] = 0f
        vertexData[4] = -halfW
        vertexData[5] = -halfH
        // Bottom-right
        vertexData[6] = right
        vertexData[7] = bottom
        vertexData[8] = 1f
        vertexData[9] = 0f
        vertexData[10] = halfW
        vertexData[11] = -halfH
        // Top-left
        vertexData[12] = left
        vertexData[13] = top
        vertexData[14] = 0f
        vertexData[15] = 1f
        vertexData[16] = -halfW
        vertexData[17] = halfH
        // Top-right
        vertexData[18] = right
        vertexData[19] = top
        vertexData[20] = 1f
        vertexData[21] = 1f
        vertexData[22] = halfW
        vertexData[23] = halfH

        vertices.clear()
        vertices.put(vertexData)

        GLES20.glUseProgram(program)
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        GLES20.glUniformMatrix4fv(textureMatrixLocation, 1, false, textureMatrix, 0)
        GLES20.glUniform2f(halfSizeLocation, halfW, halfH)
        GLES20.glUniform1f(cornerRadiusLocation, cornerRadiusPx.coerceIn(0f, minOf(halfW, halfH)))
        GLES20.glUniform1f(borderWidthLocation, borderWidthPx.coerceIn(0f, minOf(halfW, halfH)))
        val r = ((borderColorArgb ushr 16) and 0xFF) / 255f
        val g = ((borderColorArgb ushr 8) and 0xFF) / 255f
        val b = (borderColorArgb and 0xFF) / 255f
        GLES20.glUniform3f(borderColorLocation, r, g, b)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)

        val stride = 6 * 4
        vertices.position(0)
        GLES20.glVertexAttribPointer(positionLocation, 2, GLES20.GL_FLOAT, false, stride, vertices)
        GLES20.glEnableVertexAttribArray(positionLocation)
        vertices.position(2)
        GLES20.glVertexAttribPointer(textureCoordinateLocation, 2, GLES20.GL_FLOAT, false, stride, vertices)
        GLES20.glEnableVertexAttribArray(textureCoordinateLocation)
        vertices.position(4)
        GLES20.glVertexAttribPointer(localPosLocation, 2, GLES20.GL_FLOAT, false, stride, vertices)
        GLES20.glEnableVertexAttribArray(localPosLocation)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(localPosLocation)
        GLES20.glDisable(GLES20.GL_BLEND)
    }

    fun release() {
        GLES20.glDeleteProgram(program)
    }

    private companion object {
        const val VERTEX_SHADER = """
            attribute vec4 aPosition;
            attribute vec4 aTextureCoordinate;
            attribute vec2 aLocalPos;
            uniform mat4 uTextureMatrix;
            varying vec2 vTextureCoordinate;
            varying vec2 vLocalPos;
            void main() {
                gl_Position = vec4(aPosition.xy, 0.0, 1.0);
                vTextureCoordinate = (uTextureMatrix * aTextureCoordinate).xy;
                vLocalPos = aLocalPos;
            }
        """
        const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTextureCoordinate;
            varying vec2 vLocalPos;
            uniform samplerExternalOES uTexture;
            uniform vec2 uHalfSize;
            uniform float uCornerRadius;
            uniform float uBorderWidth;
            uniform vec3 uBorderColor;
            void main() {
                vec2 q = abs(vLocalPos) - (uHalfSize - vec2(uCornerRadius));
                float dist = length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - uCornerRadius;
                float outerAlpha = 1.0 - smoothstep(-0.5, 0.5, dist);
                if (outerAlpha <= 0.001) {
                    discard;
                }
                vec3 color = texture2D(uTexture, vTextureCoordinate).rgb;
                if (uBorderWidth > 0.0) {
                    float borderMix = smoothstep(-uBorderWidth - 0.5, -uBorderWidth + 0.5, dist);
                    color = mix(color, uBorderColor, borderMix);
                }
                gl_FragColor = vec4(color * outerAlpha, outerAlpha);
            }
        """
    }
}
