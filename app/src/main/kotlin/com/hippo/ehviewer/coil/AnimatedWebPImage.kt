package com.hippo.ehviewer.coil

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorSpace
import android.graphics.Paint
import android.hardware.HardwareBuffer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.neverEqualPolicy
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.core.graphics.createBitmap
import coil3.Image
import com.ehviewer.core.util.isAtLeastQ
import java.nio.ByteBuffer
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.runningReduce
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

private const val USAGE = HardwareBuffer.USAGE_CPU_WRITE_OFTEN or HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE

data class Timing(
    val timestamp: Duration = Duration.ZERO,
    val duration: Duration = Duration.ZERO,
)

class Frame(val bitmap: Bitmap, val ahb: HardwareBuffer?, var timing: Timing = Timing()) : AutoCloseable {
    override fun close() {
        bitmap.recycle()
        ahb?.close()
    }

    fun decode(decoder: Long, reset: Boolean = false) {
        val timestamp = if (ahb == null) {
            nativeDecodeNextFrame(decoder, reset, bitmap)
        } else {
            nativeDecodeNextFrameZeroCopy(decoder, reset, ahb)
        }
        check(timestamp != 0) { "Failed to decode frame" }
        timing = timing.copy(timestamp = timestamp.milliseconds)
        bitmap.prepareToDraw()
    }
}

private fun allocFrame(w: Int, h: Int): Frame {
    return if (isAtLeastQ) {
        val ahb = HardwareBuffer.create(w, h, HardwareBuffer.RGBA_8888, 1, USAGE)
        val bitmap = Bitmap.wrapHardwareBuffer(ahb, ColorSpace.get(ColorSpace.Named.SRGB))
        if (bitmap == null) {
            ahb.close()
            return Frame(createBitmap(w, h), null)
        }
        Frame(bitmap, ahb)
    } else {
        Frame(createBitmap(w, h), null)
    }
}

class SwapChain(w: Int, h: Int) : AutoCloseable {
    private val a = allocFrame(w, h)
    private val b = allocFrame(w, h)
    private var flipped = false

    fun decode(decoder: Long, reset: Boolean = false): Frame {
        val target = if (flipped) a else b
        target.decode(decoder, reset)
        flipped = !flipped
        return target
    }

    override fun close() {
        a.close()
        b.close()
    }
}

@Suppress("CanBeParameter")
class AnimatedWebPImage(private val source: ByteBuffer) : Image, AutoCloseable {
    private val dispatcher = Dispatchers.IO.limitedParallelism(1)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val decoder = nativeCreateDecoder(source).also { check(it != 0L) { "Failed to create decoder" } }
    private val packed = nativeGetImageInfo(decoder)
    override val width = (packed shr 40).toInt()
    override val height = (packed shr 16 and 0xFFFFFF).toInt()
    override val size = (width * height * 12).toLong()
    override val shareable = false
    private val loopCount = (packed and 0xFFFF).toInt()
    private val swapChain = SwapChain(width, height)

    var current by mutableStateOf(swapChain.decode(decoder), neverEqualPolicy()).apply {
        val timestamp = value.timing.timestamp
        check(timestamp != Duration.ZERO) {
            nativeDestroyDecoder(decoder)
            "Failed to decode first frame"
        }
        value.timing = value.timing.copy(duration = timestamp)
    }
    var visible by mutableStateOf(false)

    private val scope = CoroutineScope(dispatcher).apply {
        fun decode(reset: Boolean = false) = async(dispatcher) { swapChain.decode(decoder, reset) }
        flow {
            coroutineScope {
                var frame = current
                var lastTimestamp = Duration.ZERO
                var loops = 0
                while (true) {
                    val timestamp = frame.timing.timestamp
                    if (timestamp <= lastTimestamp) {
                        loops++
                        if (loopCount != 0 && loops >= loopCount) break
                    }
                    lastTimestamp = timestamp
                    val next = decode()
                    emit(frame)
                    frame = next.await()
                }
            }
        }.runningReduce { curr, next ->
            val ts = next.timing.timestamp
            val currTs = curr.timing.timestamp
            next.apply { timing = timing.copy(duration = if (ts <= currTs) ts else ts - currTs) }
        }.onEach { frame ->
            current = frame
            if (!visible) snapshotFlow { visible }.first { it }
            delay(frame.timing.duration)
        }.apply {
            launch { collect() }
        }
    }

    override fun draw(canvas: Canvas) = canvas.drawBitmap(current.bitmap, 0f, 0f, paint)

    override fun close() {
        runBlocking { scope.coroutineContext.job.cancelAndJoin() }
        nativeDestroyDecoder(decoder)
        swapChain.close()
    }
}

private external fun nativeCreateDecoder(source: ByteBuffer): Long
private external fun nativeGetImageInfo(decoder: Long): Long
private external fun nativeDecodeNextFrame(decoder: Long, reset: Boolean, bitmap: Bitmap): Int
private external fun nativeDecodeNextFrameZeroCopy(decoder: Long, reset: Boolean, ahb: HardwareBuffer): Int
private external fun nativeDestroyDecoder(decoder: Long)
