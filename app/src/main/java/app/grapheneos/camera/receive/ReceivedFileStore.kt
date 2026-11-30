package app.grapheneos.camera.receive

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import app.grapheneos.camera.R
import java.io.IOException
import java.util.Locale

data class SavedFile(val uri: Uri, val name: String, val mimeType: String)

object ReceivedFileStore {
    private const val DOCUMENTS_UI = "com.android.documentsui"
    private const val OPEN_RECEIVED_FILE = "$DOCUMENTS_UI.action.OPEN_RECEIVED_FILE"
    private const val SHARE_RECEIVED_FILE = "$DOCUMENTS_UI.action.SHARE_RECEIVED_FILE"

    fun save(context: Context, fileName: String, bytes: ByteArray): SavedFile {
        val name = ReceiveSession.sanitize(fileName).ifEmpty {
            context.getString(R.string.receive_default_file_name)
        }
        val extension = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
            ?: "application/octet-stream"
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, mime)
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = resolver.insert(collection, values) ?: throw IOException("Insert failed")
        try {
            resolver.openOutputStream(uri, "w")?.use { it.write(bytes) }
                ?: throw IOException("Open failed")
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            if (resolver.update(uri, values, null, null) != 1) throw IOException("Publish failed")
            val actualName = resolver.query(
                uri, arrayOf(MediaStore.Downloads.DISPLAY_NAME), null, null, null
            )?.use { cursor ->
                if (!cursor.moveToFirst()) throw IOException("Missing file")
                cursor.getString(0)
            } ?: throw IOException("Query failed")
            return SavedFile(uri, actualName, mime)
        } catch (failure: Throwable) {
            try {
                resolver.delete(uri, null, null)
            } catch (cleanup: Exception) {
                failure.addSuppressed(cleanup)
            }
            throw failure
        }
    }

    fun documentsUiIntent(saved: SavedFile, share: Boolean): Intent =
        Intent(if (share) SHARE_RECEIVED_FILE else OPEN_RECEIVED_FILE).apply {
            setClassName(DOCUMENTS_UI, "$DOCUMENTS_UI.received.ReceivedFileActivity")
            setDataAndType(saved.uri, saved.mimeType)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }

    fun openIntent(saved: SavedFile): Intent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(saved.uri, saved.mimeType)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    fun shareIntent(saved: SavedFile): Intent = Intent(Intent.ACTION_SEND).apply {
        type = saved.mimeType
        putExtra(Intent.EXTRA_STREAM, saved.uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
}
