package com.cardboard.skybox

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.provider.MediaStore

data class VideoItem(
    val title: String,
    val uri: Uri,
    val folder: String,
    val durationMs: Long
)

data class VideoFolder(
    val name: String,
    val videos: List<VideoItem>
)

object VideoLibrary {

    fun scanFolders(context: Context): List<VideoFolder> {
        val byFolder = LinkedHashMap<String, MutableList<VideoItem>>()
        val projection = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.BUCKET_DISPLAY_NAME,
            MediaStore.Video.Media.DURATION
        )
        val sortOrder = "${MediaStore.Video.Media.DATE_MODIFIED} DESC"

        try {
            context.contentResolver.query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                projection,
                null,
                null,
                sortOrder
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
                val bucketCol = cursor.getColumnIndex(MediaStore.Video.Media.BUCKET_DISPLAY_NAME)
                val durCol = cursor.getColumnIndex(MediaStore.Video.Media.DURATION)

                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idCol)
                    val title = cursor.getString(nameCol) ?: "Video $id"
                    val folder = if (bucketCol >= 0) cursor.getString(bucketCol) ?: "Phone" else "Phone"
                    val dur = if (durCol >= 0) cursor.getLong(durCol) else 0L
                    val uri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id)

                    byFolder.getOrPut(folder) { mutableListOf() }
                        .add(VideoItem(title, uri, folder, dur))
                }
            }
        } catch (_: Exception) {
        }

        return byFolder.entries.map { (name, list) -> VideoFolder(name, list) }
    }
}
