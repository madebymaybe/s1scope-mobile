package com.s1scope.mobile.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.NotFoundException
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import java.io.File

/**
 * Decodes a QR code from a full-resolution photo taken with the system camera.
 * Uses ZXing core only, so no camera permission or in-app camera stack is
 * needed: the user takes a photo of the node's pairing QR.
 */
object QrPhotoDecoder {
    private const val MAX_DIMENSION = 1800

    fun decode(file: File): String? {
        if (!file.exists() || file.length() == 0L) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sampleSize = 1
        while (
            bounds.outWidth / sampleSize > MAX_DIMENSION ||
            bounds.outHeight / sampleSize > MAX_DIMENSION
        ) {
            sampleSize *= 2
        }
        val bitmap = BitmapFactory.decodeFile(
            file.absolutePath,
            BitmapFactory.Options().apply { inSampleSize = sampleSize },
        ) ?: return null
        try {
            var current = bitmap
            for (rotation in 0 until 360 step 90) {
                if (rotation > 0) {
                    val rotated = Bitmap.createBitmap(
                        current,
                        0,
                        0,
                        current.width,
                        current.height,
                        Matrix().apply { postRotate(rotation.toFloat()) },
                        true,
                    )
                    if (current !== bitmap) current.recycle()
                    current = rotated
                }
                decodeBitmap(current)?.let { return it }
            }
            if (current !== bitmap) current.recycle()
            return null
        } finally {
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    private fun decodeBitmap(bitmap: Bitmap): String? {
        val width = bitmap.width
        val height = bitmap.height
        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        val source = RGBLuminanceSource(width, height, pixels)
        val binary = BinaryBitmap(HybridBinarizer(source))
        val reader = MultiFormatReader().apply {
            setHints(
                mapOf(
                    DecodeHintType.TRY_HARDER to true,
                    DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
                ),
            )
        }
        return try {
            reader.decodeWithState(binary).text
        } catch (_: NotFoundException) {
            null
        } catch (_: Exception) {
            null
        } finally {
            reader.reset()
        }
    }
}
