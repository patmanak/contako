package com.patmanak.contako.data.transfer

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal object ContactShareFiles {
    const val MIME_TYPE = "text/x-vcard"
    const val LIFETIME_MILLIS = 10 * 60 * 1_000L
    private const val DIRECTORY = "contact-share"
    private const val DISPLAY_NAME = "contact.vcf"
    private val fileName = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.vcf")
    private val cleanup = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var generation = 0L

    fun currentGeneration(): Long = generation

    @Synchronized
    fun create(context: Context, expectedGeneration: Long, vcard: String): Uri {
        check(expectedGeneration == generation)
        val app = context.applicationContext
        val directory = File(app.cacheDir, DIRECTORY)
        if (!directory.isDirectory && !directory.mkdir()) throw IOException("Share unavailable")
        pruneExpired(app)
        val file = File(directory, "${UUID.randomUUID()}.vcf")
        if (!file.createNewFile()) throw IOException("Share unavailable")
        var complete = false
        try {
            file.bufferedWriter(Charsets.UTF_8).use { it.write(vcard) }
            val uri = uriFor(app, file)
            // Capture only the random cache entry for delayed deletion.
            cleanup.launch {
                delay(LIFETIME_MILLIS)
                synchronized(this@ContactShareFiles) { if (file.exists()) discard(app, file) }
            }
            complete = true
            return uri
        } finally {
            if (!complete) file.delete()
        }
    }

    fun intent(uri: Uri): Intent = Intent(Intent.ACTION_SEND).apply {
        type = MIME_TYPE
        putExtra(Intent.EXTRA_STREAM, uri)
        clipData = ClipData.newRawUri(DISPLAY_NAME, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    @Synchronized
    fun clear(context: Context) {
        generation++
        entries(context).forEach { discard(context, it) }
    }

    @Synchronized
    fun pruneExpired(context: Context) {
        entries(context).filterNot(::isFresh).forEach { discard(context, it) }
    }

    @Synchronized
    fun <T> withAvailableFile(context: Context, uri: Uri, read: () -> T): T {
        val segments = uri.pathSegments
        if (uri.authority != authority(context) || segments.size != 2 ||
            segments.first() != "cards" || !fileName.matches(segments.last())) throw missing()
        val file = File(File(context.cacheDir, DIRECTORY), segments.last())
        if (!file.isFile || !isFresh(file)) {
            if (file.exists()) discard(context, file)
            throw missing()
        }
        return read()
    }

    private fun authority(context: Context) = "${context.packageName}.contact-share"
    private fun uriFor(context: Context, file: File) = FileProvider.getUriForFile(context, authority(context), file, DISPLAY_NAME)
    private fun entries(context: Context) = File(context.cacheDir, DIRECTORY).listFiles().orEmpty()
        .filter { it.isFile && fileName.matches(it.name) }
    private fun isFresh(file: File): Boolean = System.currentTimeMillis() - file.lastModified() in 0 until LIFETIME_MILLIS
    private fun missing() = FileNotFoundException("Share unavailable")

    private fun discard(context: Context, file: File) {
        try {
            context.revokeUriPermission(uriFor(context, file), Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: SecurityException) {
            // A revoked or unavailable grant must not keep this or any subsequent contact on disk.
        } finally {
            if (!file.delete() && file.exists()) file.setLastModified(0L)
        }
    }
}

/** Only the selected recipient gets a temporary read grant for one opaque cache entry. */
class ContactShareProvider : FileProvider() {
    override fun onCreate(): Boolean {
        val ready = super.onCreate()
        ContactShareFiles.pruneExpired(requireNotNull(context))
        return ready
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("Read-only share")
        return ContactShareFiles.withAvailableFile(requireNotNull(context), uri) {
            super.openFile(uri, mode) ?: throw FileNotFoundException("Share unavailable")
        }
    }

    override fun query(
        uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?,
    ): Cursor = ContactShareFiles.withAvailableFile(requireNotNull(context), uri) {
        super.query(uri, projection, selection, selectionArgs, sortOrder)
    }

    override fun getType(uri: Uri): String = ContactShareFiles.MIME_TYPE

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException("Read-only share")
}
