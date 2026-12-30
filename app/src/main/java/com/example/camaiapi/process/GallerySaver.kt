package com.example.camaiapi.process

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import com.example.camaiapi.capture.RawBurstCaptureManager.RawFrame
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream

/** Сохраняет Bitmap как JPEG в Pictures/CamAIAPI. Вызывать НЕ на главном потоке. */
object GallerySaver {

    /**
     * [exifOrientation] — одна из констант ExifInterface.ORIENTATION_* (например
     * ORIENTATION_ROTATE_90), чтобы галерея показывала фото повёрнутым правильно.
     */
    fun saveJpeg(context: Context, bitmap: Bitmap, displayName: String, exifOrientation: Int): Uri? {
        val uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            saveViaMediaStoreQPlus(context, bitmap, displayName)
        } else {
            saveLegacy(context, bitmap, displayName)
        } ?: return null
        writeExifOrientation(context, uri, exifOrientation)
        return uri
    }

    private fun writeExifOrientation(context: Context, uri: Uri, orientation: Int) {
        try {
            context.contentResolver.openFileDescriptor(uri, "rw")?.use { pfd ->
                val exif = ExifInterface(pfd.fileDescriptor)
                exif.setAttribute(ExifInterface.TAG_ORIENTATION, orientation.toString())
                exif.saveAttributes()
            }
        } catch (e: Exception) {
            // Не критично: сам файл уже сохранён, просто останется без тега поворота.
        }
    }

    private fun saveViaMediaStoreQPlus(context: Context, bitmap: Bitmap, displayName: String): Uri? {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/CamAIAPI")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        val ok = try {
            resolver.openOutputStream(uri)?.use { out -> bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out) }
                ?: false
        } catch (e: Exception) {
            false
        }
        if (!ok) {
            resolver.delete(uri, null, null)
            return null
        }
        values.clear()
        values.put(MediaStore.Images.Media.IS_PENDING, 0)
        resolver.update(uri, values, null, null)
        return uri
    }

    // API 26-28: до scoped storage. Пишем файл напрямую, затем регистрируем в MediaStore,
    // чтобы он сразу появился в галерее, а не ждал следующего сканирования системой.
    private fun saveLegacy(context: Context, bitmap: Bitmap, displayName: String): Uri? {
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "CamAIAPI")
        if (!dir.exists() && !dir.mkdirs()) return null
        val file = File(dir, "$displayName.jpg")
        try {
            FileOutputStream(file).use { out -> bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out) }
        } catch (e: Exception) {
            return null
        }
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "$displayName.jpg")
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            @Suppress("DEPRECATION")
            put(MediaStore.Images.Media.DATA, file.absolutePath)
        }
        return context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
    }

    /** Готовый JPEG от камеры сохраняется байт в байт. */
    fun saveJpegBytes(context: Context, bytes: ByteArray, displayName: String): Uri? =
        saveStream(context, displayName, "image/jpeg", "jpg") { out -> out.write(bytes) }

    /** Сохраняет RAW-кадр как .dng: кадрирует под зум [zoom] и поворачивает пиксели на [rotation] градусов. */
    fun saveDng(context: Context, frame: RawFrame, displayName: String, rotation: Int, zoom: Float): Uri? =
        saveStream(context, displayName, "image/x-adobe-dng", "dng") { out ->
            DngWriter.write(out, frame, zoom, rotation)
        }

    /** Общая запись произвольного файла в Pictures/CamAIAPI (MediaStore на API 29+, прямая запись ниже). */
    private fun saveStream(
        context: Context,
        displayName: String,
        mimeType: String,
        extension: String,
        write: (OutputStream) -> Unit
    ): Uri? {
        val resolver = context.contentResolver
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, "$displayName.$extension")
                put(MediaStore.Images.Media.MIME_TYPE, mimeType)
                put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/CamAIAPI")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
            val ok = try {
                resolver.openOutputStream(uri)?.use { write(it) } != null
            } catch (e: Exception) {
                false
            }
            if (!ok) {
                resolver.delete(uri, null, null)
                return null
            }
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            return uri
        }
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "CamAIAPI")
        if (!dir.exists() && !dir.mkdirs()) return null
        val file = File(dir, "$displayName.$extension")
        try {
            FileOutputStream(file).use { write(it) }
        } catch (e: Exception) {
            return null
        }
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "$displayName.$extension")
            put(MediaStore.Images.Media.MIME_TYPE, mimeType)
            @Suppress("DEPRECATION")
            put(MediaStore.Images.Media.DATA, file.absolutePath)
        }
        return resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
    }
}
