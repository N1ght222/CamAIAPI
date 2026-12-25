package com.example.camaiapi.video

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Камера → шумодав по времени → подсветка теней + LUT → экран и видеокодер. Всё на GPU.
 * [onReady] получает Surface, в который должна писать камера.
 */
class VideoRenderer(
    private val screen: Surface,
    private val width: Int,
    private val height: Int,
    private val steady: Stabilizer?,
    private val onReady: (Surface) -> Unit
) {
    private val thread = HandlerThread("video-gl").apply { start() }
    private val handler = Handler(thread.looper)

    @Volatile var light = true
    @Volatile var denoise = true
    /** Сколько кадров в секунду реально приходит и обрабатывается. */
    @Volatile var measuredFps = 0
        private set
    private var fpsFrames = 0
    private var fpsStart = 0L

    private val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    private var config: EGLConfig? = null
    private var context = EGL14.EGL_NO_CONTEXT
    private var screenSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var encoderSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private var cameraTexture = 0
    private var surfaceTexture: SurfaceTexture? = null
    private var cameraSurface: Surface? = null
    private val frames = IntArray(2)
    private val buffers = IntArray(2)
    private var current = 0
    private var denoiseProgram = 0
    private var lookProgram = 0
    private var lutTexture = 0
    private var lutSize = 0
    private val matrix = FloatArray(16)
    private var released = false

    init {
        handler.post {
            try {
                setup()
                cameraSurface?.let(onReady)
            } catch (e: Exception) {
                Log.e("VideoRenderer", "не удалось запустить OpenGL", e)
            }
        }
    }

    private fun window(surface: Surface): EGLSurface =
        EGL14.eglCreateWindowSurface(display, config, surface, intArrayOf(EGL14.EGL_NONE), 0)

    private fun setup() {
        val version = IntArray(2)
        EGL14.eglInitialize(display, version, 0, version, 1)
        val configs = arrayOfNulls<EGLConfig>(1)
        val attributes = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
            0x3142 /* EGL_RECORDABLE_ANDROID */, 1, EGL14.EGL_NONE
        )
        EGL14.eglChooseConfig(display, attributes, 0, configs, 0, 1, IntArray(1), 0)
        config = configs[0]
        context = EGL14.eglCreateContext(
            display, config, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0
        )
        screenSurface = window(screen)
        EGL14.eglMakeCurrent(display, screenSurface, screenSurface, context)

        val ids = IntArray(1)
        GLES30.glGenTextures(1, ids, 0)
        cameraTexture = ids[0]
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTexture)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)

        GLES30.glGenTextures(2, frames, 0)
        GLES30.glGenFramebuffers(2, buffers, 0)
        for (i in 0..1) {
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, frames[i])
            GLES30.glTexStorage2D(GLES30.GL_TEXTURE_2D, 32 - Integer.numberOfLeadingZeros(maxOf(width, height)), GLES30.GL_RGBA8, width, height)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR_MIPMAP_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, buffers[i])
            GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, frames[i], 0)
        }
        denoiseProgram = program(DENOISE)
        lookProgram = program(LOOK)

        val texture = SurfaceTexture(cameraTexture)
        texture.setDefaultBufferSize(height, width) // камера отдаёт кадр боком
        texture.setOnFrameAvailableListener({ draw() }, handler)
        surfaceTexture = texture
        cameraSurface = Surface(texture)
    }

    private fun program(fragment: String): Int {
        val id = GLES30.glCreateProgram()
        for ((type, source) in listOf(GLES30.GL_VERTEX_SHADER to VERTEX, GLES30.GL_FRAGMENT_SHADER to fragment)) {
            val shader = GLES30.glCreateShader(type)
            GLES30.glShaderSource(shader, source)
            GLES30.glCompileShader(shader)
            val ok = IntArray(1)
            GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, ok, 0)
            check(ok[0] != 0) { GLES30.glGetShaderInfoLog(shader) }
            GLES30.glAttachShader(id, shader)
        }
        GLES30.glLinkProgram(id)
        return id
    }

    private fun uniform(program: Int, name: String) = GLES30.glGetUniformLocation(program, name)

    private fun bind(unit: Int, target: Int, texture: Int, program: Int, name: String) {
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0 + unit)
        GLES30.glBindTexture(target, texture)
        GLES30.glUniform1i(uniform(program, name), unit)
    }

    private fun draw() {
        if (released) return
        val texture = surfaceTexture ?: return
        texture.updateTexImage()
        fpsFrames++
        val now = System.nanoTime()
        if (now - fpsStart >= 1_000_000_000L) {
            measuredFps = if (fpsStart == 0L) 0 else Math.round(fpsFrames * 1e9f / (now - fpsStart))
            fpsFrames = 0
            fpsStart = now
        }
        texture.getTransformMatrix(matrix)

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, buffers[current])
        GLES30.glViewport(0, 0, width, height)
        GLES30.glUseProgram(denoiseProgram)
        bind(0, GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTexture, denoiseProgram, "uCamera")
        bind(1, GLES30.GL_TEXTURE_2D, frames[1 - current], denoiseProgram, "uPrevious")
        GLES30.glUniformMatrix4fv(uniform(denoiseProgram, "uMatrix"), 1, false, matrix, 0)
        GLES30.glUniform1f(uniform(denoiseProgram, "uStrength"), if (!denoise) 0f else if (light) 0.75f else 0.4f)
        GLES30.glUniform2f(uniform(denoiseProgram, "uTexel"), 1f / width, 1f / height)
        val shift = steady?.correction(texture.timestamp) ?: floatArrayOf(0f, 0f, 0f)
        GLES30.glUniform2f(uniform(denoiseProgram, "uSize"), width.toFloat(), height.toFloat())
        GLES30.glUniform2f(uniform(denoiseProgram, "uShift"), shift[0], shift[1])
        GLES30.glUniform1f(uniform(denoiseProgram, "uRoll"), shift[2])
        GLES30.glUniform1f(uniform(denoiseProgram, "uCrop"), if (steady != null) Stabilizer.CROP else 1f)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, frames[current])
        GLES30.glGenerateMipmap(GLES30.GL_TEXTURE_2D)

        val size = IntArray(2)
        EGL14.eglQuerySurface(display, screenSurface, EGL14.EGL_WIDTH, size, 0)
        EGL14.eglQuerySurface(display, screenSurface, EGL14.EGL_HEIGHT, size, 1)
        look(size[0], size[1])
        EGL14.eglSwapBuffers(display, screenSurface)

        if (encoderSurface != EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(display, encoderSurface, encoderSurface, context)
            look(width, height)
            EGLExt.eglPresentationTimeANDROID(display, encoderSurface, System.nanoTime())
            EGL14.eglSwapBuffers(display, encoderSurface)
            EGL14.eglMakeCurrent(display, screenSurface, screenSurface, context)
        }
        current = 1 - current
    }

    private fun look(w: Int, h: Int) {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glViewport(0, 0, w, h)
        GLES30.glUseProgram(lookProgram)
        bind(1, GLES30.GL_TEXTURE_2D, frames[current], lookProgram, "uFrame")
        bind(2, GLES30.GL_TEXTURE_3D, lutTexture, lookProgram, "uLut")
        GLES30.glUniform1f(uniform(lookProgram, "uLight"), if (light) 1f else 0f)
        GLES30.glUniform1f(uniform(lookProgram, "uLutSize"), lutSize.toFloat())
        // уровень пирамиды, где остаётся ~17 пикселей по ширине: это локальная яркость
        GLES30.glUniform1f(uniform(lookProgram, "uLod"), (kotlin.math.ln(width / 17.0) / kotlin.math.ln(2.0)).toFloat())
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
    }

    fun setLut(lut: Lut?) {
        handler.post {
            if (released) return@post
            if (lut == null) {
                lutSize = 0
                return@post
            }
            if (lutTexture == 0) {
                val ids = IntArray(1)
                GLES30.glGenTextures(1, ids, 0)
                lutTexture = ids[0]
            }
            val pixels = ByteBuffer.allocateDirect(lut.data.size)
            pixels.put(lut.data)
            pixels.position(0)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTexture)
            GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
            GLES30.glTexImage3D(
                GLES30.GL_TEXTURE_3D, 0, GLES30.GL_RGB8, lut.size, lut.size, lut.size, 0,
                GLES30.GL_RGB, GLES30.GL_UNSIGNED_BYTE, pixels
            )
            for (p in intArrayOf(GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_TEXTURE_MAG_FILTER)) {
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, p, GLES30.GL_LINEAR)
            }
            for (p in intArrayOf(GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_TEXTURE_WRAP_R)) {
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, p, GLES30.GL_CLAMP_TO_EDGE)
            }
            lutSize = lut.size
        }
    }

    private fun await(block: () -> Unit) {
        val done = CountDownLatch(1)
        handler.post {
            try { block() } finally { done.countDown() }
        }
        done.await(2, TimeUnit.SECONDS)
    }

    fun startEncoding(surface: Surface) = await { encoderSurface = window(surface) }

    fun stopEncoding() = await {
        if (encoderSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, encoderSurface)
        encoderSurface = EGL14.EGL_NO_SURFACE
    }

    fun release() {
        await {
            released = true
            cameraSurface?.release()
            surfaceTexture?.release()
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(display, screenSurface)
            EGL14.eglDestroyContext(display, context)
        }
        thread.quitSafely()
    }

    private companion object {
        const val VERTEX = """#version 300 es
out vec2 vUv;
void main() {
    vec2 p = vec2(float(gl_VertexID & 1), float(gl_VertexID >> 1));
    vUv = p;
    gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);
}"""

        // Шумодав по времени. Прошлый кадр зажимаем в диапазон соседей нового: так не остаётся шлейфов.
        const val DENOISE = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
uniform samplerExternalOES uCamera;
uniform sampler2D uPrevious;
uniform mat4 uMatrix;
uniform float uStrength;
uniform vec2 uTexel;
in vec2 vUv;
out vec4 color;
uniform vec2 uSize;
uniform vec2 uShift;
uniform float uRoll;
uniform float uCrop;
vec3 camera(vec2 uv) {
    vec2 p = (uv - 0.5) * uSize / uCrop;
    p = mat2(cos(uRoll), sin(uRoll), -sin(uRoll), cos(uRoll)) * p + uShift;
    uv = p / uSize + 0.5;
    return texture(uCamera, (uMatrix * vec4(uv, 0.0, 1.0)).xy).rgb;
}
void main() {
    vec3 now = camera(vUv);
    vec3 low = now;
    vec3 high = now;
    vec3 mean = now;
    for (int i = 0; i < 4; i++) {
        vec2 o = vec2(i < 2 ? (i == 0 ? 1.5 : -1.5) : 0.0, i >= 2 ? (i == 2 ? 1.5 : -1.5) : 0.0) * uTexel;
        vec3 s = camera(vUv + o);
        low = min(low, s);
        high = max(high, s);
        mean += s;
    }
    vec3 old = clamp(texture(uPrevious, vUv).rgb, low, high);
    float motion = length(mean / 5.0 - texture(uPrevious, vUv).rgb);
    float keep = uStrength * (1.0 - smoothstep(0.02, 0.09, motion));
    color = vec4(mix(now, old, keep), 1.0);
}"""

        // Подсветка теней по локальной яркости (как локальный тонмаппинг), цвет в тенях сглаживаем, затем LUT.
        const val LOOK = """#version 300 es
precision highp float;
precision highp sampler3D;
uniform sampler2D uFrame;
uniform sampler3D uLut;
uniform float uLight;
uniform float uLutSize;
uniform float uLod;
in vec2 vUv;
out vec4 color;
const vec3 W = vec3(0.2126, 0.7152, 0.0722);
void main() {
    vec3 c = texture(uFrame, vUv).rgb;
    float local = 0.0;
    for (int i = 0; i < 4; i++) {
        vec2 o = vec2((i & 1) == 0 ? -0.03 : 0.03, i < 2 ? -0.017 : 0.017);
        local += dot(textureLod(uFrame, vUv + o, uLod).rgb, W) * 0.25;
    }
    float gain = mix(1.0, clamp(pow(0.38 / (local + 0.015), 0.75), 1.0, 6.0), uLight);
    vec3 sharp = c * gain / (1.0 + c * (gain - 1.0));
    vec3 s = textureLod(uFrame, vUv, 2.0).rgb;
    vec3 soft = s * gain / (1.0 + s * (gain - 1.0));
    float y = dot(sharp, W);
    float smoothColor = clamp((gain - 1.0) / 2.0, 0.0, 1.0);
    vec3 result = clamp(mix(sharp, vec3(y) + soft - vec3(dot(soft, W)), smoothColor), 0.0, 1.0);
    // свет: вместе с яркостью поднимаем мелкие детали, слабые (шум) отсекаем
    float detail = dot(c, W) - dot(s, W);
    detail = sign(detail) * max(abs(detail) - 0.008, 0.0);
    result = clamp(result + uLight * detail * min(gain, 2.5) * 0.7, 0.0, 1.0);
    if (uLutSize > 1.0) {
        result = texture(uLut, result * ((uLutSize - 1.0) / uLutSize) + 0.5 / uLutSize).rgb;
    }
    color = vec4(result, 1.0);
}"""
    }
}
