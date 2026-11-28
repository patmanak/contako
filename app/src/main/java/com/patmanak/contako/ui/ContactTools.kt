package com.patmanak.contako.ui

import com.patmanak.contako.data.transfer.ContactFileVCard
import com.patmanak.contako.domain.duplicates.DuplicateMergePreview
import com.patmanak.contako.domain.model.CanonicalContact
import com.patmanak.contako.domain.repository.ContactRepository
import com.patmanak.contako.domain.transfer.ContactImportItem
import com.patmanak.contako.domain.transfer.previewImport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile

internal class ContactTools(
    private val accountId: String,
    private val generation: Long,
    private val admission: ContactMutationAdmission,
    private val repository: ContactRepository,
    private val scheduleSync: () -> Unit,
) {
    val pendingMerges = combine(repository.observeDuplicateMerges(accountId), admission.access) { jobs, _ ->
        if (admission.accepts(generation)) jobs else emptyList()
    }

    private suspend fun <T> withOwner(action: suspend () -> T): T {
        var result: Result<T>? = null
        check(admission.run(generation) { result = Result.success(action()) })
        return checkNotNull(result).getOrThrow()
    }

    private suspend fun load(id: String): CanonicalContact =
        checkNotNull(repository.getContact(accountId, id)?.takeIf { it.accountId == accountId && !it.isDeleted })

    suspend fun contact(id: String) = withOwner { load(id) }

    suspend fun preview(open: () -> InputStream?): List<ContactImportItem> = withContext(Dispatchers.IO) {
        check(admission.accepts(generation))
        val parsed = checkNotNull(open()).use { ContactFileVCard.read(it, accountId) }
        withOwner { previewImport(parsed, repository.observeContacts(accountId).first().filter { !it.isDeleted }) }
    }

    suspend fun import(selected: List<ContactImportItem>) = withOwner {
        repository.importContacts(accountId, selected).also { if (it.imported > 0) scheduleSync() }
    }

    suspend fun export(ids: List<String>, cache: File, open: () -> OutputStream?) = withContext(Dispatchers.IO) {
        require(ids.isNotEmpty())
        withOwner {
            // An unlinked temporary file keeps the working copy private, even after process death.
            val path = File.createTempFile("vcf-", ".tmp", cache)
            try {
                RandomAccessFile(path, "rw").use { spool ->
                    check(path.delete())
                    for (id in ids.distinct()) {
                        currentCoroutineContext().ensureActive()
                        spool.write(ContactFileVCard.encode(load(id)).toByteArray(Charsets.UTF_8))
                    }
                    spool.seek(0)
                    checkNotNull(open()).use { destination ->
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val count = spool.read(buffer)
                            if (count < 0) break
                            destination.write(buffer, 0, count)
                        }
                    }
                }
            } finally {
                if (path.exists()) path.delete()
            }
        }
    }

    suspend fun previewMerge(first: String, second: String) = withOwner {
        repository.previewDuplicateMerge(accountId, first, second)
    }

    suspend fun confirmMerge(preview: DuplicateMergePreview) = withOwner {
        check(preview.survivor.accountId == accountId && preview.other.accountId == accountId)
        repository.confirmDuplicateMerge(preview).also { if (it) scheduleSync() }
    }

    suspend fun keepBoth(id: String) = withOwner { repository.keepBothAfterMerge(accountId, id) }
}
