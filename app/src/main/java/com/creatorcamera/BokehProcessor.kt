package com.creatorcamera

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.opengl.EGL14.*
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext.GL_TEXTURE_EXTERNAL_OES
import android.opengl.GLES20.*
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.Surface
import androidx.camera.core.CameraEffect
import androidx.camera.core.SurfaceOutput
import androidx.camera.core.SurfaceProcessor
import androidx.camera.core.SurfaceRequest
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executor
import kotlin.math.max

/** A single camera stream feeds both the preview and the video encoder. */
internal class BokehProcessor(
    private val onError: (Throwable) -> Unit,
    private val onMaskReady: (Boolean) -> Unit,
) : SurfaceProcessor {
    @Volatile var strength = 0f
    @Volatile var compare = false

    private val thread = HandlerThread("CreatorCamera.GL").apply { start() }
    private val handler = Handler(thread.looper)
    private val worker = Executor { handler.post(it) }
    val effect = object : CameraEffect(PREVIEW or VIDEO_CAPTURE, worker, this, onError) {}

    private val segmenter = Segmentation.getClient(
        SelfieSegmenterOptions.Builder().setDetectorMode(SelfieSegmenterOptions.STREAM_MODE).build()
    )
    private val outputs = linkedMapOf<SurfaceOutput, EGLSurface>()
    private var active: Input? = null
    private var inputCount = 0
    private var pendingMask = false
    private var maskAt = -1000L
    private var maskBlend = 0f
    private var lastDraw = 0L
    private var maskReady = false
    private var errorReported = false
    private var closed = false

    private var display = EGL_NO_DISPLAY
    private var context = EGL_NO_CONTEXT
    private var pbuffer = EGL_NO_SURFACE
    private lateinit var config: android.opengl.EGLConfig
    private lateinit var oes: Quad
    private lateinit var horizontal: Quad
    private lateinit var vertical: Quad
    private lateinit var composite: Quad
    private val identity = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }
    private val rawMatrix = FloatArray(16)
    private val inverseRawMatrix = FloatArray(16)
    private val outputMatrix = FloatArray(16)
    private val samplingMatrix = FloatArray(16)

    private class Input(val textureId: Int, val texture: SurfaceTexture, val surface: Surface,
        val width: Int, val height: Int) {
        var rotation = 0
        var frame: Target? = null
        var analysis: Target? = null
        var blurIn: Target? = null
        var blurOut: Target? = null
        var mask = 0
        var readback: ByteBuffer? = null
        var bitmapColors: IntArray? = null
        var maskPixels: ByteBuffer? = null
        var subject: SubjectMask? = null
        var confidence: FloatArray? = null

        fun release() {
            surface.release()
            texture.release()
            frame?.release()
            analysis?.release()
            blurIn?.release()
            blurOut?.release()
            glDeleteTextures(2, intArrayOf(textureId, mask), 0)
        }
    }

    override fun onInputSurface(request: SurfaceRequest) {
        if (closed || errorReported) {
            request.willNotProvideSurface()
            return
        }
        guard {
            initialize()
            current(pbuffer)
            val (width, height) = request.resolution.let { it.width to it.height }
            val textureId = texture(GL_TEXTURE_EXTERNAL_OES)
            val texture = SurfaceTexture(textureId).apply { setDefaultBufferSize(width, height) }
            val input = Input(textureId, texture, Surface(texture), width, height)
            active = input
            maskAt = -1000L
            maskBlend = 0f
            publishMaskState(false)
            inputCount++
            request.provideSurface(input.surface, worker) {
                if (active === input) active = null
                current(pbuffer)
                input.release()
                inputCount--
                finishIfIdle()
            }
            request.setTransformationInfoListener(worker) { info ->
                if (input.rotation != info.rotationDegrees) {
                    input.rotation = info.rotationDegrees
                    if (active === input) { maskAt = -1000L; maskBlend = 0f; input.subject?.clear() }
                }
            }
            texture.setOnFrameAvailableListener({ guard { draw(input) } }, handler)
        }
        if (errorReported) request.willNotProvideSurface()
    }

    override fun onOutputSurface(surfaceOutput: SurfaceOutput) {
        if (closed || errorReported) {
            surfaceOutput.close()
            return
        }
        guard {
            initialize()
            val surface = surfaceOutput.getSurface(worker) { event ->
                if (event.eventCode == SurfaceOutput.Event.EVENT_REQUEST_CLOSE) remove(surfaceOutput)
            }
            val eglSurface = eglCreateWindowSurface(display, config, surface, intArrayOf(EGL_NONE), 0)
            check(eglSurface != EGL_NO_SURFACE) { "Camera output surface unavailable" }
            outputs[surfaceOutput] = eglSurface
        }
        if (errorReported) surfaceOutput.close()
    }

    fun close() {
        worker.execute {
            closed = true
            outputs.keys.toList().forEach(::remove)
            segmenter.close()
            finishIfIdle()
        }
    }

    private fun remove(output: SurfaceOutput) {
        outputs.remove(output)?.let {
            current(pbuffer)
            eglDestroySurface(display, it)
        }
        output.close()
    }

    private fun finishIfIdle() {
        if (!closed || inputCount != 0 || pendingMask) return
        if (display != EGL_NO_DISPLAY) {
            if (pbuffer != EGL_NO_SURFACE && context != EGL_NO_CONTEXT) {
                current(pbuffer)
                if (::oes.isInitialized) oes.release()
                if (::horizontal.isInitialized) horizontal.release()
                if (::vertical.isInitialized) vertical.release()
                if (::composite.isInitialized) composite.release()
            }
            eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT)
            if (pbuffer != EGL_NO_SURFACE) eglDestroySurface(display, pbuffer)
            if (context != EGL_NO_CONTEXT) eglDestroyContext(display, context)
            eglTerminate(display)
            display = EGL_NO_DISPLAY
        }
        thread.quitSafely()
    }

    private fun guard(operation: () -> Unit) {
        if (errorReported || closed) return
        try {
            operation()
        } catch (failure: Exception) {
            errorReported = true
            onError(failure)
        }
    }

    private fun initialize() {
        if (display != EGL_NO_DISPLAY) return
        display = eglGetDisplay(EGL_DEFAULT_DISPLAY)
        check(display != EGL_NO_DISPLAY && eglInitialize(display, null, 0, null, 0))
        val attributes = intArrayOf(
            EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8,
            EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT,
            EGL_SURFACE_TYPE, EGL_WINDOW_BIT or EGL_PBUFFER_BIT,
            0x3142, 1, EGL_NONE, // EGL_RECORDABLE_ANDROID
        )
        val choices = arrayOfNulls<android.opengl.EGLConfig>(1)
        check(eglChooseConfig(display, attributes, 0, choices, 0, 1, IntArray(1), 0))
        config = checkNotNull(choices[0]) { "No recordable EGL configuration" }
        context = eglCreateContext(display, config, EGL_NO_CONTEXT,
            intArrayOf(EGL_CONTEXT_CLIENT_VERSION, 2, EGL_NONE), 0)
        pbuffer = eglCreatePbufferSurface(display, config, intArrayOf(EGL_WIDTH, 1, EGL_HEIGHT, 1, EGL_NONE), 0)
        current(pbuffer)
        oes = Quad(OES_COPY)
        horizontal = Quad(HORIZONTAL)
        vertical = Quad(VERTICAL)
        composite = Quad(COMPOSITE)
    }

    private fun current(surface: EGLSurface) {
        check(eglMakeCurrent(display, surface, surface, context)) { "EGL context unavailable" }
    }

    private fun draw(input: Input) {
        if (active !== input) return
        current(pbuffer)
        input.texture.updateTexImage()
        if (outputs.isEmpty()) return
        input.texture.getTransformMatrix(rawMatrix)
        if (!Matrix.invertM(inverseRawMatrix, 0, rawMatrix, 0)) return

        val amount = strength
        val now = SystemClock.elapsedRealtime()
        if (amount > 0 && !pendingMask) runInference(input, now)
        val maskAge = now - maskAt
        // Ease back into tracking after a missed detection, independent of camera FPS.
        val elapsed = (now - lastDraw).coerceIn(0L, 100L)
        lastDraw = now
        val available = input.mask != 0 && amount > 0 && maskAge < 700
        maskBlend = if (available) minOf(1f, maskBlend + elapsed / 150f) else 0f
        val freshness = maskBlend * ((700 - maskAge) / 350f).coerceIn(0f, 1f)
        val hasMask = freshness > 0f
        publishMaskState(amount > 0 && hasMask)
        val blur = !compare && amount > 0 && hasMask
        if (blur) drawBlur(input, amount)

        for ((output, window) in outputs) {
            current(window)
            glBindFramebuffer(GL_FRAMEBUFFER, 0)
            glViewport(0, 0, output.size.width, output.size.height)
            output.updateTransformMatrix(outputMatrix, rawMatrix)
            if (blur) {
                Matrix.multiplyMM(samplingMatrix, 0, inverseRawMatrix, 0, outputMatrix, 0)
                composite.begin(samplingMatrix)
                composite.bind("image", input.frame!!.id, 0)
                composite.bind("soft", input.blurOut!!.id, 1)
                composite.bind("subject", input.mask, 2)
                composite.scalar("freshness", freshness)
                composite.step(0.018f, 0.018f * input.width / input.height)
                composite.draw()
            } else {
                copy(input, outputMatrix)
            }
            EGLExt.eglPresentationTimeANDROID(display, window, input.texture.timestamp)
            if (!eglSwapBuffers(display, window)) {
                val error = eglGetError()
                // A closing window can disappear before its CameraX close event is dispatched.
                check(error == EGL_BAD_SURFACE || error == EGL_BAD_NATIVE_WINDOW) {
                    "Camera output swap failed (EGL 0x${error.toString(16)})"
                }
            }
        }
    }

    private fun copy(input: Input, matrix: FloatArray) {
        oes.begin(matrix)
        oes.bind("image", input.textureId, 0, GL_TEXTURE_EXTERNAL_OES)
        oes.draw()
    }

    private fun drawBlur(input: Input, amount: Float) {
        if (input.frame == null) {
            input.frame = Target(input.width, input.height)
            val scale = minOf(1f, 480f / max(input.width, input.height))
            val width = max(1, (input.width * scale).toInt())
            val height = max(1, (input.height * scale).toInt())
            input.blurIn = Target(width, height)
            input.blurOut = Target(width, height)
        }
        val frame = input.frame!!
        frame.focus()
        copy(input, rawMatrix)
        input.blurIn!!.focus()
        horizontal.begin(identity)
        horizontal.bind("image", frame.id, 0)
        horizontal.bind("subject", input.mask, 1)
        // Use the same radius relative to the picture at HD, Full HD and UHD.
        val step = (1.2f + amount * 4.8f) * minOf(input.width, input.height) / 1080f
        horizontal.step(step / input.width, 0f)
        horizontal.draw()
        input.blurOut!!.focus()
        vertical.begin(identity)
        vertical.bind("image", input.blurIn!!.id, 0)
        vertical.step(0f, step / input.height)
        vertical.draw()
    }

    private fun runInference(input: Input, now: Long) {
        if (input.analysis == null) {
            val scale = 288f / max(input.width, input.height)
            input.analysis = Target(max(1, (input.width * scale).toInt()), max(1, (input.height * scale).toInt()))
        }
        val target = input.analysis!!
        target.focus()
        copy(input, rawMatrix)
        val w = target.width
        val h = target.height
        val rotation = input.rotation
        val rotatedWidth = if (rotation == 90 || rotation == 270) h else w
        val rotatedHeight = if (rotation == 90 || rotation == 270) w else h
        val pixels = input.readback ?: ByteBuffer.allocateDirect(w * h * 4).also { input.readback = it }
        glReadPixels(0, 0, w, h, GL_RGBA, GL_UNSIGNED_BYTE, pixels)
        val colors = input.bitmapColors ?: IntArray(w * h).also { input.bitmapColors = it }
        for (y in 0 until h) {
            for (x in 0 until w) {
                val base = ((h - 1 - y) * w + x) * 4
                val r = pixels[base].toInt() and 255
                val g = pixels[base + 1].toInt() and 255
                val b = pixels[base + 2].toInt() and 255
                colors[rotatedIndex(x, y, w, h, rotation)] = (255 shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        val bitmap = Bitmap.createBitmap(colors, rotatedWidth, rotatedHeight, Bitmap.Config.ARGB_8888)
        pendingMask = true
        segmenter.process(InputImage.fromBitmap(bitmap, 0)).addOnCompleteListener(worker) { result ->
            bitmap.recycle()
            pendingMask = false
            if (closed) {
                finishIfIdle()
                return@addOnCompleteListener
            }
            if (!result.isSuccessful || active !== input || rotation != input.rotation) return@addOnCompleteListener
            guard {
                val resultMask = result.result
                check(resultMask.width == rotatedWidth && resultMask.height == rotatedHeight)
                val confidence = resultMask.buffer.order(ByteOrder.nativeOrder()).asFloatBuffer()
                val maskPixels = input.maskPixels ?: ByteBuffer.allocateDirect(w * h).also { input.maskPixels = it }
                val subject = input.subject ?: SubjectMask(w, h).also { input.subject = it }
                val samples = input.confidence ?: FloatArray(w * h).also { input.confidence = it }
                for (y in h - 1 downTo 0) {
                    for (x in 0 until w) {
                        samples[(h - 1 - y) * w + x] = confidence[rotatedIndex(x, y, w, h, rotation)]
                    }
                }
                val completed = SystemClock.elapsedRealtime()
                if (completed - now >= 700) return@guard
                if (completed - maskAt >= 700) subject.clear()
                if (!subject.update(samples, maskPixels)) return@guard
                // Keep the RGB reference paired with the mask until the next successful
                // inference. Both use bottom-up GL rows, even for a rotated ML input.
                for (i in 0 until w * h) pixels.put(i * 4 + 3, maskPixels[i])
                current(pbuffer)
                if (input.mask == 0) input.mask = texture(GL_TEXTURE_2D)
                glBindTexture(GL_TEXTURE_2D, input.mask)
                glPixelStorei(GL_UNPACK_ALIGNMENT, 1)
                glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, w, h, 0, GL_RGBA, GL_UNSIGNED_BYTE, pixels)
                glPixelStorei(GL_UNPACK_ALIGNMENT, 4)
                maskAt = now
            }
        }
    }

    private fun publishMaskState(ready: Boolean) {
        if (maskReady == ready) return
        maskReady = ready
        onMaskReady(ready)
    }
}

internal fun rotatedIndex(x: Int, y: Int, w: Int, h: Int, rotation: Int): Int =
    when (rotation) {
        90 -> x * h + h - 1 - y
        180 -> (h - 1 - y) * w + w - 1 - x
        270 -> (w - 1 - x) * h + y
        else -> y * w + x
    }

private fun texture(target: Int): Int {
    val id = IntArray(1)
    glGenTextures(1, id, 0)
    glBindTexture(target, id[0])
    glTexParameteri(target, GL_TEXTURE_MIN_FILTER, GL_LINEAR)
    glTexParameteri(target, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
    glTexParameteri(target, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
    glTexParameteri(target, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
    return id[0]
}

private class Target(val width: Int, val height: Int) {
    val id = texture(GL_TEXTURE_2D)
    private val buffer = IntArray(1)

    init {
        glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, width, height, 0, GL_RGBA, GL_UNSIGNED_BYTE, null)
        glGenFramebuffers(1, buffer, 0)
        focus()
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, id, 0)
        check(glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE)
    }

    fun focus() {
        glBindFramebuffer(GL_FRAMEBUFFER, buffer[0])
        glViewport(0, 0, width, height)
    }

    fun release() {
        glDeleteFramebuffers(1, buffer, 0)
        glDeleteTextures(1, intArrayOf(id), 0)
    }
}

private class Quad(fragment: String) {
    private val vertices = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        .apply { put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)); position(0) }
    private val program = glCreateProgram()
    private val position: Int
    private val matrix: Int
    private val uniforms = mutableMapOf<String, Int>()

    init {
        val vertex = compile(GL_VERTEX_SHADER, VERTEX)
        val pixel = compile(GL_FRAGMENT_SHADER, fragment)
        glAttachShader(program, vertex)
        glAttachShader(program, pixel)
        glLinkProgram(program)
        glDeleteShader(vertex)
        glDeleteShader(pixel)
        val status = IntArray(1)
        glGetProgramiv(program, GL_LINK_STATUS, status, 0)
        check(status[0] != 0) { glGetProgramInfoLog(program) }
        position = glGetAttribLocation(program, "position")
        matrix = uniform("sampleMatrix")
    }

    fun begin(transform: FloatArray) {
        glUseProgram(program)
        glUniformMatrix4fv(matrix, 1, false, transform, 0)
    }

    fun bind(name: String, texture: Int, unit: Int, target: Int = GL_TEXTURE_2D) {
        glActiveTexture(GL_TEXTURE0 + unit)
        glBindTexture(target, texture)
        glUniform1i(uniform(name), unit)
    }

    fun step(x: Float, y: Float) = glUniform2f(uniform("offset"), x, y)

    fun draw() {
        glEnableVertexAttribArray(position)
        glVertexAttribPointer(position, 2, GL_FLOAT, false, 0, vertices)
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4)
        glDisableVertexAttribArray(position)
    }

    fun release() = glDeleteProgram(program)

    fun scalar(name: String, value: Float) = glUniform1f(uniform(name), value)

    private fun uniform(name: String): Int = uniforms.getOrPut(name) { glGetUniformLocation(program, name) }

    private fun compile(type: Int, source: String): Int {
        val shader = glCreateShader(type)
        glShaderSource(shader, source)
        glCompileShader(shader)
        val status = IntArray(1)
        glGetShaderiv(shader, GL_COMPILE_STATUS, status, 0)
        check(status[0] != 0) { glGetShaderInfoLog(shader) }
        return shader
    }
}

private const val VERTEX = """
    attribute vec2 position;
    uniform mat4 sampleMatrix;
    varying vec2 uv;
    void main() {
        gl_Position = vec4(position, 0.0, 1.0);
        uv = (sampleMatrix * vec4(position * 0.5 + 0.5, 0.0, 1.0)).xy;
    }
"""
private const val OES_COPY = """
    #extension GL_OES_EGL_image_external : require
    precision highp float;
    uniform samplerExternalOES image;
    varying vec2 uv;
    void main() { gl_FragColor = texture2D(image, uv); }
"""
private const val HORIZONTAL = """
    precision highp float;
    uniform sampler2D image;
    uniform sampler2D subject;
    uniform vec2 offset;
    varying vec2 uv;
    void main() {
        vec4 sum = vec4(0.0);
        for (int i = -7; i <= 7; i++) {
            vec2 p = uv + float(i) * offset;
            float weight = (1.0 - smoothstep(0.12, 0.58, texture2D(subject, p).a)) * exp(-float(i * i) / 18.0);
            sum += vec4(texture2D(image, p).rgb, 1.0) * weight;
        }
        gl_FragColor = sum / 7.43;
    }
"""
private const val VERTICAL = """
    precision highp float;
    uniform sampler2D image;
    uniform vec2 offset;
    varying vec2 uv;
    void main() {
        vec4 sum = vec4(0.0);
        for (int i = -7; i <= 7; i++) {
            sum += texture2D(image, uv + float(i) * offset) * exp(-float(i * i) / 18.0);
        }
        gl_FragColor = sum / 7.43;
    }
"""
private const val COMPOSITE = """
    precision highp float;
    uniform sampler2D image;
    uniform sampler2D soft;
    uniform float freshness;
    uniform vec2 offset;
    uniform sampler2D subject;
    varying vec2 uv;
    void main() {
        vec3 sharp = texture2D(image, uv).rgb;
        vec4 background = texture2D(soft, uv);
        vec4 reference = texture2D(subject, uv);
        float foreground = smoothstep(0.12, 0.60, reference.a);
        // A moving hand can enter the background between segmentation results.
        // Protect changed pixels only near the tracked outline, so unrelated
        // movement in the room does not bring the entire background into focus.
        float nearby = max(max(texture2D(subject, uv + vec2(offset.x, 0.0)).a,
                               texture2D(subject, uv - vec2(offset.x, 0.0)).a),
                           max(texture2D(subject, uv + vec2(0.0, offset.y)).a,
                               texture2D(subject, uv - vec2(0.0, offset.y)).a));
        float motion = smoothstep(0.11, 0.32, length(sharp - reference.rgb));
        foreground = max(foreground, motion * smoothstep(0.25, 0.75, nearby));
        float blend = freshness * (1.0 - foreground) * smoothstep(0.04, 0.26, background.a);
        gl_FragColor = vec4(mix(sharp, background.rgb / max(background.a, 0.001), blend), 1.0);
    }
"""
