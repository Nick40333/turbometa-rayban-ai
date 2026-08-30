package com.smartview.glassai.alaya

import android.graphics.Bitmap
import android.util.Base64
import com.smartview.glassai.services.VisionAPIService
import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt

class TurboMetaFallbackVisionAdapter(
    private val service: VisionAPIService,
) : FallbackVisionPort<Bitmap> {
    override suspend fun analyze(image: Bitmap, language: String): String =
        service.quickVision(image, language).getOrThrow()
}

class AndroidBitmapImageEncoder : ImageEncoder<Bitmap> {
    override fun encode(image: Bitmap): String {
        val longest = maxOf(image.width, image.height)
        val encodedBitmap = if (longest > MAX_EDGE) {
            val scale = MAX_EDGE.toFloat() / longest
            Bitmap.createScaledBitmap(
                image,
                (image.width * scale).roundToInt(),
                (image.height * scale).roundToInt(),
                true,
            )
        } else image
        return try {
            val output = ByteArrayOutputStream()
            check(encodedBitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, output))
            Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP)
        } finally {
            if (encodedBitmap !== image) encodedBitmap.recycle()
        }
    }

    private companion object {
        const val MAX_EDGE = 1080
        const val JPEG_QUALITY = 80
    }
}
