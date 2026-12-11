/* Copyright 2022 Tusky contributors
 *
 * This file is a part of Tusky.
 *
 * This program is free software; you can redistribute it and/or modify it under the terms of the
 * GNU General Public License as published by the Free Software Foundation; either version 3 of the
 * License, or (at your option) any later version.
 *
 * Tusky is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even
 * the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU General
 * Public License for more details.
 *
 * You should have received a copy of the GNU General Public License along with Tusky; if not,
 * see <http://www.gnu.org/licenses>. */

package com.keylesspalace.tusky.components.compose

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.Bitmap.CompressFormat
import android.graphics.BitmapFactory
import android.net.Uri
import com.keylesspalace.tusky.util.calculateBoundedInSampleSize
import com.keylesspalace.tusky.util.closeQuietly
import com.keylesspalace.tusky.util.getImageOrientation
import com.keylesspalace.tusky.util.reorientBitmap
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream

/**
 * @param uri             the uri pointing to the input file
 * @param sizeLimit       the maximum number of bytes the output image is allowed to have
 * @param contentResolver to resolve the specified input uri
 * @param tempFile        the file where the result will be stored
 * @return true when the image was successfully resized, false otherwise
 */
fun downsizeImage(
    uri: Uri,
    sizeLimit: Int,
    contentResolver: ContentResolver,
    tempFile: File
): Boolean {
    val decodeBoundsInputStream = try {
        contentResolver.openInputStream(uri) ?: return false
    } catch (e: FileNotFoundException) {
        return false
    }

    val boundsOptions = BitmapFactory.Options().apply {
        inJustDecodeBounds = true
    }
    BitmapFactory.decodeStream(decodeBoundsInputStream, null, boundsOptions)
    decodeBoundsInputStream.closeQuietly()

    val originalWidth = boundsOptions.outWidth
    val originalHeight = boundsOptions.outHeight
    if (originalWidth <= 0 || originalHeight <= 0) {
        return false
    }

    val orientation = getImageOrientation(uri, contentResolver)

    /* Compression ratios vary by image content, so verify the output size and decode at a
     * smaller bound when necessary. The bounded sample size keeps one decoded bitmap small
     * enough that processing four images one at a time stays well below the memory budget. */
    var maxDecodedDimension = MAX_DECODED_DIMENSION
    do {
        val outputStream = try {
            FileOutputStream(tempFile)
        } catch (e: FileNotFoundException) {
            return false
        }

        val decodeBitmapInputStream = try {
            contentResolver.openInputStream(uri) ?: run {
                outputStream.closeQuietly()
                return false
            }
        } catch (e: FileNotFoundException) {
            outputStream.closeQuietly()
            return false
        }

        val decodeOptions = BitmapFactory.Options().apply {
            inSampleSize = calculateBoundedInSampleSize(
                originalWidth,
                originalHeight,
                maxDecodedDimension
            )
            inJustDecodeBounds = false
        }

        val scaledBitmap: Bitmap? = try {
            BitmapFactory.decodeStream(decodeBitmapInputStream, null, decodeOptions)
        } catch (error: OutOfMemoryError) {
            outputStream.closeQuietly()
            return false
        } finally {
            decodeBitmapInputStream.closeQuietly()
        }

        if (scaledBitmap == null) {
            outputStream.closeQuietly()
            return false
        }

        val reorientedBitmap = reorientBitmap(scaledBitmap, orientation)
        if (reorientedBitmap == null) {
            scaledBitmap.recycle()
            outputStream.closeQuietly()
            return false
        }

        // Retain transparency if there is any by encoding as PNG.
        val format: CompressFormat = if (!reorientedBitmap.hasAlpha()) {
            CompressFormat.JPEG
        } else {
            CompressFormat.PNG
        }

        val compressed = outputStream.use { output ->
            reorientedBitmap.compress(format, COMPRESSION_QUALITY, output)
        }
        reorientedBitmap.recycle()

        if (!compressed) {
            return false
        }

        maxDecodedDimension /= 2
    } while (tempFile.length() > sizeLimit && maxDecodedDimension >= MIN_DECODED_DIMENSION)

    return true
}

private const val MAX_DECODED_DIMENSION = 1600
private const val MIN_DECODED_DIMENSION = 256
private const val COMPRESSION_QUALITY = 85
