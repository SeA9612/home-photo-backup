package com.homephotobackup.app.data

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class MediaItem(
    val id: Long,
    val uri: Uri,
    val name: String,
    val size: Long,
    /** 촬영 시각(밀리초). 촬영 정보가 없으면 파일 수정 시각. */
    val takenAt: Long,
    /** 파일 수정 시각(밀리초). */
    val modifiedAt: Long,
    val isVideo: Boolean,
    val durationMs: Long,
    /** 파일 내용이 바뀔 때마다 커지는 번호. 수정 시각이 초 단위라 놓치는 변경도 알아본다. */
    val generation: Long = 0,
    /** 들어 있는 폴더(갤러리 앨범). 같은 폴더면 같은 번호. */
    val bucketId: Long = 0,
    val bucketName: String = "",
    /** 휴대폰 저장소 안의 폴더 경로(예: DCIM/Camera/). 폴더 설정 화면에 보여 준다. */
    val folderPath: String = "",
)

/**
 * 휴대폰에 실제로 있는 사진과 동영상. 갤러리에 보이는 모든 폴더가 대상이다.
 * 휴지통, 저장 중인 파일, 클라우드에만 있는 파일, 보안 폴더는 목록에 나오지 않는다.
 */
object MediaRepository {

    /** 2200-01-01. 이보다 뒤의 촬영 시각은 잘못 기록된 값으로 본다. */
    private const val MAX_REASONABLE_MS = 7_258_118_400_000L

    suspend fun loadAll(context: Context): List<MediaItem> = withContext(Dispatchers.IO) {
        val collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL)
        val projection = arrayOf(
            MediaStore.Files.FileColumns._ID,
            MediaStore.Files.FileColumns.DISPLAY_NAME,
            MediaStore.Files.FileColumns.SIZE,
            MediaStore.Files.FileColumns.DATE_TAKEN,
            MediaStore.Files.FileColumns.DATE_MODIFIED,
            MediaStore.Files.FileColumns.MEDIA_TYPE,
            MediaStore.Files.FileColumns.DURATION,
            MediaStore.Files.FileColumns.GENERATION_MODIFIED,
            MediaStore.MediaColumns.BUCKET_ID,
            MediaStore.MediaColumns.BUCKET_DISPLAY_NAME,
            MediaStore.MediaColumns.RELATIVE_PATH,
        )
        val selection = "${MediaStore.Files.FileColumns.MEDIA_TYPE} IN (?, ?)"
        val args = arrayOf(
            MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE.toString(),
            MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO.toString(),
        )
        val sort = "${MediaStore.Files.FileColumns.DATE_MODIFIED} DESC"

        val items = ArrayList<MediaItem>()
        context.contentResolver.query(collection, projection, selection, args, sort)?.use { c ->
            val idCol = c.getColumnIndexOrThrow(MediaStore.Files.FileColumns._ID)
            val nameCol = c.getColumnIndexOrThrow(MediaStore.Files.FileColumns.DISPLAY_NAME)
            val sizeCol = c.getColumnIndexOrThrow(MediaStore.Files.FileColumns.SIZE)
            val takenCol = c.getColumnIndexOrThrow(MediaStore.Files.FileColumns.DATE_TAKEN)
            val modifiedCol = c.getColumnIndexOrThrow(MediaStore.Files.FileColumns.DATE_MODIFIED)
            val typeCol = c.getColumnIndexOrThrow(MediaStore.Files.FileColumns.MEDIA_TYPE)
            val durationCol = c.getColumnIndexOrThrow(MediaStore.Files.FileColumns.DURATION)
            val genCol = c.getColumnIndexOrThrow(MediaStore.Files.FileColumns.GENERATION_MODIFIED)
            val bucketCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.BUCKET_ID)
            val bucketNameCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.BUCKET_DISPLAY_NAME)
            val pathCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.RELATIVE_PATH)

            while (c.moveToNext()) {
                val id = c.getLong(idCol)
                val isVideo = c.getInt(typeCol) == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO
                val modifiedMs = c.getLong(modifiedCol) * 1000
                val takenMs = if (c.isNull(takenCol)) 0L else c.getLong(takenCol)
                items += MediaItem(
                    id = id,
                    uri = ContentUris.withAppendedId(
                        if (isVideo) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                        id,
                    ),
                    name = c.getString(nameCol) ?: "file_$id",
                    size = c.getLong(sizeCol),
                    // 촬영 시각이 없거나 말이 안 되는 값(예: 단위가 잘못 기록됨)이면 수정 시각을 쓴다.
                    takenAt = if (takenMs in 1..MAX_REASONABLE_MS) takenMs else modifiedMs,
                    modifiedAt = modifiedMs,
                    isVideo = isVideo,
                    durationMs = if (c.isNull(durationCol)) 0L else c.getLong(durationCol),
                    generation = if (c.isNull(genCol)) 0L else c.getLong(genCol),
                    bucketId = if (c.isNull(bucketCol)) 0L else c.getLong(bucketCol),
                    bucketName = c.getString(bucketNameCol) ?: "",
                    folderPath = c.getString(pathCol) ?: "",
                )
            }
        }
        items.sortByDescending { it.takenAt }
        items
    }
}
