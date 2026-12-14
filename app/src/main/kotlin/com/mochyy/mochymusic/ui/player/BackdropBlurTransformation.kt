// BackdropBlurTransformation.kt

package com.mochyy.mochymusic.ui.player

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.core.graphics.createBitmap
import coil3.request.ImageRequest
import coil3.request.allowHardware
import coil3.request.transformations
import coil3.size.Size
import coil3.transform.Transformation
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

class BackdropBlurTransformation(private val radiusPx: Int) : Transformation() {

    override val cacheKey: String = "${this::class.qualifiedName}-$radiusPx"

    override suspend fun transform(input: Bitmap, size: Size): Bitmap {
        if (radiusPx <= 0) return input
        val width = input.width
        val height = input.height
        if (width <= 1 || height <= 1) return input

        val pixels = IntArray(width * height)
        input.getPixels(pixels, 0, width, 0, 0, width, height)
        boxBlurPixels(pixels, width, height, radiusPx)

        val output = createBitmap(width, height, input.config ?: Bitmap.Config.ARGB_8888)
        output.setPixels(pixels, 0, width, 0, 0, width, height)
        return output
    }
}

private const val FixedShift = 12
private const val FixedHalf = 1 shl (FixedShift - 1)

// three sliding-window box passes give a gaussian blur in o(w*h) regardless of radius, preserving sub-pixel precision across passes
internal fun boxBlurPixels(pixels: IntArray, width: Int, height: Int, radius: Int) {
    if (radius <= 0 || width <= 0 || height <= 0 || (width <= 1 && height <= 1) || pixels.size < width * height) return
    val count = width * height
    val radii = boxRadiiForGaussian(radius)
    val channel = IntArray(count)
    val scratch = IntArray(max(width, height))
    val shifts = intArrayOf(24, 16, 8, 0)
    for (shift in shifts) {
        val first = (pixels[0] ushr shift) and 0xFF
        var uniform = true
        for (i in 0 until count) {
            val v = (pixels[i] ushr shift) and 0xFF
            if (v != first) uniform = false
            channel[i] = v shl FixedShift
        }
        if (uniform) continue
        for (r in radii) {
            boxBlurLinePass(channel, lineCount = height, lineLength = width, lineStep = width, elemStride = 1, radius = r.coerceAtMost(width - 1), scratch = scratch)
            boxBlurLinePass(channel, lineCount = width, lineLength = height, lineStep = 1, elemStride = width, radius = r.coerceAtMost(height - 1), scratch = scratch)
        }
        val maskInv = (0xFF shl shift).inv()
        for (i in 0 until count) {
            val out = ((channel[i] + FixedHalf) ushr FixedShift).coerceIn(0, 255)
            pixels[i] = (pixels[i] and maskInv) or (out shl shift)
        }
    }
}

private fun boxRadiiForGaussian(radius: Int): IntArray {
    // Kovesi 3-box Gaussian approximation with sigma ≈ 0.65 * radius so blur spread matches standard radius semantics
    val sigma = (radius * 0.65).coerceAtLeast(1.0)
    val wIdeal = sqrt(12.0 * sigma * sigma / 3.0 + 1.0)
    var wl = floor(wIdeal).toInt()
    if (wl % 2 == 0) wl--
    if (wl < 3) wl = 3
    val wu = wl + 2
    val mIdeal = (12.0 * sigma * sigma - 3.0 * wl * wl - 12.0 * wl - 9.0) / (-4.0 * wl - 4.0)
    val m = mIdeal.roundToInt().coerceIn(0, 3)
    val rLower = (wl - 1) / 2
    val rUpper = (wu - 1) / 2
    return IntArray(3) { i -> if (i < m) rLower else rUpper }
}

private fun boxBlurLinePass(
    channel: IntArray,
    lineCount: Int,
    lineLength: Int,
    lineStep: Int,
    elemStride: Int,
    radius: Int,
    scratch: IntArray,
) {
    if (radius <= 0 || lineLength <= 1) return
    val win = radius * 2 + 1
    val half = win.toLong() ushr 1
    val last = lineLength - 1
    for (line in 0 until lineCount) {
        val base = line * lineStep
        if (elemStride == 1) {
            System.arraycopy(channel, base, scratch, 0, lineLength)
        } else {
            var idx = base
            for (i in 0 until lineLength) {
                scratch[i] = channel[idx]
                idx += elemStride
            }
        }
        var sum = scratch[0].toLong() * (radius + 1)
        for (i in 1..radius) {
            sum += scratch[if (i <= last) i else last]
        }
        var outIdx = base
        for (i in 0 until lineLength) {
            channel[outIdx] = ((sum + half) / win).toInt()
            outIdx += elemStride
            val addIdx = i + radius + 1
            val subIdx = i - radius
            val add = scratch[if (addIdx <= last) addIdx else last]
            val sub = scratch[if (subIdx >= 0) subIdx else 0]
            sum += add - sub
        }
    }
}

// builds a small coil-cached blurred image request so static backdrops blur once off the main thread without a full-screen gpu target
@Composable
internal fun rememberFallbackBlurredImage(model: Any?, blurDp: Float, targetPx: Int = 192): Any? {
    val context = LocalContext.current
    val scale = targetPx / 192f
    val radiusPx = (blurDp * 0.45f * scale).roundToInt().coerceIn(2, (24 * scale).roundToInt())
    return remember(context, model, radiusPx, targetPx) {
        if (model == null) null else buildFallbackBlurredRequest(context, model, radiusPx, targetPx)
    }
}

internal fun buildFallbackBlurredRequest(context: Context, model: Any, radiusPx: Int, targetPx: Int = 192): ImageRequest =
    ImageRequest.Builder(context)
        .data(model)
        .allowHardware(false)
        .transformations(BackdropBlurTransformation(radiusPx))
        .size(Size(targetPx, targetPx))
        .build()
