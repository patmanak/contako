package com.patmanak.contako.qa

import android.accounts.Account
import android.content.Intent
import android.content.pm.ShortcutManager
import android.os.Bundle
import android.provider.ContactsContract.CommonDataKinds.Email
import android.provider.ContactsContract.CommonDataKinds.Note
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.CommonDataKinds.StructuredName
import android.provider.ContactsContract.Data
import android.provider.ContactsContract.RawContacts
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.patmanak.contako.ContakoApplication
import com.patmanak.contako.MainActivity
import com.patmanak.contako.R
import com.patmanak.contako.android.account.ContakoAndroidAccountContract
import com.patmanak.contako.android.shortcuts.FavoriteShortcutIntent
import com.patmanak.contako.data.gateway.ContactInventoryPage
import com.patmanak.contako.data.gateway.GatewayOutcome
import com.patmanak.contako.data.gateway.InventoryCursor
import com.patmanak.contako.data.gateway.RemoteContactId
import com.patmanak.contako.data.gateway.RemoteContactPresence
import com.patmanak.contako.data.gateway.ValidatedCompleteInventory
import com.patmanak.contako.data.local.ContakoDatabase
import com.patmanak.contako.domain.duplicates.DuplicateMergeState
import com.patmanak.contako.domain.duplicates.duplicateCandidates
import com.patmanak.contako.domain.model.CanonicalContact
import com.patmanak.contako.domain.model.ContactValueKind
import com.patmanak.contako.domain.sync.AccountSyncRunner
import com.patmanak.contako.domain.sync.SyncRequestDisposition
import com.patmanak.contako.domain.sync.SyncTrigger
import com.patmanak.contako.ui.ContactTools
import java.io.File
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Opt-in only. The two local identifiers come exclusively from this run's import preview. */
@RunWith(AndroidJUnit4::class)
class ContactTransferRoundTripProbe {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun importedCardsMergeAcrossRoomProtonAndOwnedAndroidRows() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("transferProbeScope") == "authorized_test_roundtrip")
        val context = instrumentation.targetContext
        check(context.packageName.endsWith(".auditqa")) { "TRANSFER_ISOLATED_PACKAGE_REQUIRED" }
        val app = context.applicationContext as ContakoApplication
        val db = ContakoDatabase.create(context)
        try {
            runBlocking {
                val runtime = app.protonGateCRuntime
                val owner = runtime.readyOwnerUserId()?.id ?: error("TRANSFER_TEST_SESSION_REQUIRED")
                check(owner == runtime.localOwnerIdentity()) { "TRANSFER_OWNER_MISMATCH" }
                val binding = db.androidProjectionLedgerDao().getAccount(runtime.accountScope.value)
                    ?: error("TRANSFER_ANDROID_BINDING_ABSENT")
                val account = Account(binding.androidAccountName ?: error("TRANSFER_ANDROID_ACCOUNT_ABSENT"),
                    ContakoAndroidAccountContract.ACCOUNT_TYPE)
                val runner = app.androidAccountSyncRunnerResolver.resolve(account) ?: error("TRANSFER_RUNNER_ABSENT")
                val exerciseLauncher = InstrumentationRegistry.getArguments().getString("transferProbeLauncher") == "verify"
                val journey = TransferJourney(app, db, account, owner, runner, onFavorite = { name ->
                    if (exerciseLauncher) {
                        check(app.favoriteShortcuts.refresh()) { "TRANSFER_LAUNCHER_RATE_LIMITED" }
                        val system = app.getSystemService(ShortcutManager::class.java) ?: error("TRANSFER_LAUNCHER_UNAVAILABLE")
                        val record = system.dynamicShortcuts.singleOrNull { it.shortLabel?.toString() == name.take(48) }
                            ?: error("TRANSFER_FIXTURE_NOT_IN_LAUNCHER_QUOTA")
                        val intent = requireNotNull(record.intent) { "TRANSFER_SHORTCUT_INTENT_ABSENT" }
                        check(FavoriteShortcutIntent.read(intent) == record.id) { "TRANSFER_SHORTCUT_TOKEN_MISMATCH" }
                        launchTwice(app, name, intent)
                        instrumentation.sendStatus(0, Bundle().apply { putString("transfer_probe", "COLD_AND_WARM_SHORTCUT_VERIFIED") })
                    }
                }) { phase ->
                    instrumentation.sendStatus(0, Bundle().apply { putString("transfer_probe", phase) })
                }
                var failure: Throwable? = null
                try {
                    withTimeout(240_000) { journey.exercise() }
                } catch (e: Throwable) {
                    failure = e
                    throw e
                } finally {
                    try {
                        withTimeout(180_000) { journey.cleanup() }
                    } catch (e: Throwable) {
                        if (failure == null) throw e else failure.addSuppressed(e)
                    }
                }
            }
        } finally {
            db.close()
        }
    }

    private fun launchTwice(app: ContakoApplication, name: String, intent: Intent) {
        fun isDetail() = compose.onAllNodesWithContentDescription(app.getString(R.string.contact_edit_action))
            .fetchSemanticsNodes().isNotEmpty()
        fun verifyFavoriteDetail() {
            compose.waitUntil(20_000) {
                isDetail() && compose.onAllNodesWithText(name, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() &&
                    compose.onAllNodesWithContentDescription(app.getString(R.string.contact_favorite)).fetchSemanticsNodes().isNotEmpty()
            }
        }
        ActivityScenario.launch<MainActivity>(Intent(intent)).use { scenario ->
            verifyFavoriteDetail()
            lateinit var original: MainActivity
            scenario.onActivity {
                original = it
                it.onBackPressedDispatcher.onBackPressed()
            }
            compose.waitUntil(8_000) { !isDetail() }
            scenario.onActivity { it.startActivity(Intent(intent)) }
            verifyFavoriteDetail()
            scenario.onActivity { check(it === original) { "TRANSFER_SHORTCUT_ACTIVITY_RECREATED" } }
        }
    }
}

private class TransferJourney(
    private val app: ContakoApplication, private val db: ContakoDatabase, private val account: Account,
    private val owner: String, private val runner: AccountSyncRunner,
    private val onFavorite: suspend (String) -> Unit, private val report: (String) -> Unit,
) {
    private val runtime = app.protonGateCRuntime
    private val scope = runtime.accountScope
    private val repo = app.contactRepository
    private val admission = app.contactMutationAdmission
    private val generation = admission.access.value.generation
    private val tools = ContactTools(scope.value, generation, admission, repo, app.syncSchedulingPolicy::onMutationCommitted)
    private val tag = UUID.randomUUID().toString()
    private val name = "00 Contako Transfer $tag"
    private val note = "Transferred note $tag"
    private fun email(slot: Int) = "transfer-$slot-$tag@example.invalid"
    private fun phone(slot: Int) = "+999" + tag.filter(Char::isDigit).padEnd(10, '0').take(10) + slot
    private val localIds = mutableListOf<String>()
    private val remoteIds = mutableMapOf<String, String>()
    private val rawIds = mutableMapOf<String, Long>()
    private var importAttempted = false

    suspend fun exercise() {
        checkOwner()
        sync()
        check(repo.observePendingMutationCount(scope.value).first() == 0 &&
            repo.observeDuplicateMerges(scope.value).first().isEmpty()) { "TRANSFER_EXISTING_PENDING_OPERATIONS" }
        val file = File.createTempFile("qa-transfer-", ".vcf", app.cacheDir)
        try {
            file.writeText(buildString {
                for (slot in 0..1) {
                    append("BEGIN:VCARD\r\nVERSION:4.0\r\nUID:urn:uuid:${UUID.randomUUID()}\r\nFN:$name\r\n")
                    append("EMAIL:${email(slot)}\r\nTEL;VALUE=text:${phone(slot)}\r\n")
                    if (slot == 1) append("NOTE:$note\r\nX-CONTAKO-FAVORITE:1\r\n")
                    append("END:VCARD\r\n")
                }
            })
            val preview = tools.preview { file.inputStream() }
            check(preview.map { it.possibleDuplicate } == listOf(false, true)) { "TRANSFER_IMPORT_PREVIEW_MISMATCH" }
            for ((slot, item) in preview.withIndex()) {
                val contact = item.contact
                check(contact.accountId == scope.value && contact.remoteContactId == null && contact.remoteVCardUid == null &&
                    contact.id !in localIds && repo.getContact(scope.value, contact.id) == null) { "TRANSFER_NEW_ID_REQUIRED" }
                verifyFields(contact, listOf(slot), "IMPORT_PREVIEW")
                localIds += contact.id
            }
            importAttempted = true
            val imported = tools.import(preview)
            check(imported.imported == 2 && imported.skipped == 0) { "TRANSFER_EXPLICIT_IMPORT_REJECTED" }
        } finally {
            check(file.delete()) { "TRANSFER_TEMP_FILE_CLEANUP_FAILED" }
        }

        settle("TRANSFER_IMPORT_NOT_SYNCHRONIZED") {
            localIds.all { id ->
                val local = repo.getContact(scope.value, id)
                local != null && local.pendingMutationRevision == null && local.remoteContactId != null &&
                    db.androidProjectionLedgerDao().get(scope.value, id)?.sourceIdentity == local.remoteContactId &&
                    androidRows(id).singleOrNull()?.source == local.remoteContactId
            }
        }
        for (slot in 0..1) verifyPeers(localIds[slot], listOf(slot))
        check(remoteIds.values.toSet().size == 2 && rawIds.values.toSet().size == 2) { "TRANSFER_IDENTITIES_COLLAPSED" }
        report("IMPORTED_VERIFIED_ON_THREE_PEERS")
        onFavorite(name)

        val cards = localIds.map { tools.contact(it) }
        check(duplicateCandidates(cards).any { it.contacts.map(CanonicalContact::id).toSet() == localIds.toSet() }) {
            "TRANSFER_DUPLICATE_NOT_SUGGESTED"
        }
        val merge = tools.previewMerge(localIds[0], localIds[1]) ?: error("TRANSFER_MERGE_PREVIEW_UNAVAILABLE")
        check(merge.survivor.id == localIds[0] && merge.other.id == localIds[1]) { "TRANSFER_MERGE_WRONG_IDENTITIES" }
        verifyFields(merge.merged, listOf(0, 1), "MERGE_PREVIEW")
        check(tools.confirmMerge(merge)) { "TRANSFER_MERGE_CONFIRMATION_REJECTED" }
        settle("TRANSFER_MERGE_NOT_SYNCHRONIZED") {
            val other = repo.getContact(scope.value, localIds[1])
            repo.observeDuplicateMerges(scope.value).first().none { it.survivorId == localIds[0] } &&
                (other == null || other.isDeleted && other.pendingMutationRevision == null) &&
                androidRows(localIds[1]).isEmpty()
        }
        verifyPeers(localIds[0], listOf(0, 1))
        verifyAbsent(localIds[1])
        report("MERGED_VERIFIED_ON_THREE_PEERS")
    }

    private suspend fun checkOwner() {
        check(admission.accepts(generation) && runtime.readyOwnerUserId()?.id == owner && runtime.localOwnerIdentity() == owner) {
            "TRANSFER_ACCOUNT_CHANGED"
        }
    }

    private suspend fun sync() {
        checkOwner()
        check(runner.request(SyncTrigger.MANUAL) != SyncRequestDisposition.ACCOUNT_INVALIDATED) { "TRANSFER_RUNNER_INVALIDATED" }
        runner.awaitIdle()
    }

    private suspend fun settle(errorCode: String, ready: suspend () -> Boolean) {
        repeat(6) { attempt ->
            if (attempt > 0) delay(5_200)
            sync()
            if (ready()) return
        }
        error(errorCode)
    }

    private fun verifyFields(contact: CanonicalContact, slots: List<Int>, phase: String) {
        fun values(kind: ContactValueKind) = contact.valuesOf(kind).map { it.value }.sorted()
        check(!contact.isDeleted && contact.displayName == name && contact.isFavorite == (1 in slots) &&
            values(ContactValueKind.EMAIL) == slots.map(::email).sorted() &&
            values(ContactValueKind.PHONE) == slots.map(::phone).sorted() &&
            values(ContactValueKind.NOTE) == if (1 in slots) listOf(note) else emptyList()) { "TRANSFER_${phase}_FIELDS" }
    }

    private suspend fun verifyPeers(id: String, slots: List<Int>) {
        checkOwner()
        val local = repo.getContact(scope.value, id) ?: error("TRANSFER_LOCAL_CONTACT_MISSING")
        val remoteId = local.remoteContactId ?: error("TRANSFER_REMOTE_ID_MISSING")
        check(remoteIds.put(id, remoteId).let { it == null || it == remoteId }) { "TRANSFER_REMOTE_ID_CHANGED" }
        verifyFields(local, slots, "ROOM")
        val verified = runtime.gateD.verifiedCards.fetch(scope, RemoteContactId(remoteId)).checked("TRANSFER_REMOTE_UNREADABLE")
        check(verified.id.value == remoteId && verified.contact.remoteVCardUid == id &&
            local.remoteVCardUid == id) { "TRANSFER_VERIFIED_IDENTITY_MISMATCH" }
        verifyFields(verified.contact, slots, "PROTON")
        val row = androidRows(id).singleOrNull() ?: error("TRANSFER_OWNED_ANDROID_CARD_MISSING_OR_DUPLICATED")
        val ledger = db.androidProjectionLedgerDao().get(scope.value, id)
        check(row.id == ledger?.rawContactLocator && row.source == remoteId && row.claim == id &&
            row.starred == (1 in slots)) { "TRANSFER_ANDROID_OWNERSHIP_OR_FAVORITE" }
        check(rawIds.put(id, row.id).let { it == null || it == row.id }) { "TRANSFER_ANDROID_ID_CHANGED" }
        val data = mutableMapOf<String, MutableList<String>>()
        app.contentResolver.query(Data.CONTENT_URI, arrayOf(Data.MIMETYPE, Data.DATA1),
            "${Data.RAW_CONTACT_ID}=?", arrayOf(row.id.toString()), null)?.use { cursor ->
            while (cursor.moveToNext()) data.getOrPut(cursor.getString(0)) { mutableListOf() }.add(cursor.getString(1).orEmpty())
        } ?: error("TRANSFER_ANDROID_DATA_UNREADABLE")
        check(data[StructuredName.CONTENT_ITEM_TYPE] == listOf(name) &&
            data[Email.CONTENT_ITEM_TYPE].orEmpty().sorted() == slots.map(::email).sorted() &&
            data[Phone.CONTENT_ITEM_TYPE].orEmpty().sorted() == slots.map(::phone).sorted() &&
            data[Note.CONTENT_ITEM_TYPE].orEmpty() == if (1 in slots) listOf(note) else emptyList()) { "TRANSFER_ANDROID_FIELDS" }
    }

    private data class Row(val id: Long, val claim: String?, val source: String?, val starred: Boolean)

    private fun androidRows(id: String): List<Row> {
        val selectors = mutableListOf("${RawContacts.SYNC1}=?")
        val args = mutableListOf(account.name, account.type, id)
        remoteIds[id]?.let {
            selectors += "${RawContacts.SOURCE_ID}=?"
            args += it
        }
        rawIds[id]?.let {
            selectors += "${RawContacts._ID}=?"
            args += it.toString()
        }
        val selection = "${RawContacts.ACCOUNT_NAME}=? AND ${RawContacts.ACCOUNT_TYPE}=? AND ${RawContacts.DATA_SET} IS NULL " +
            "AND ${RawContacts.DELETED}=0 AND (${selectors.joinToString(" OR ")})"
        return app.contentResolver.query(RawContacts.CONTENT_URI, arrayOf(RawContacts._ID, RawContacts.SYNC1,
            RawContacts.SOURCE_ID, RawContacts.STARRED), selection, args.toTypedArray(), null)?.use { cursor ->
            buildList { while (cursor.moveToNext()) add(Row(cursor.getLong(0), cursor.getString(1), cursor.getString(2), cursor.getInt(3) != 0)) }
        } ?: error("TRANSFER_ANDROID_RAW_UNREADABLE")
    }

    private suspend fun verifyAbsent(id: String) {
        val local = repo.getContact(scope.value, id)
        check((local == null || local.isDeleted && local.pendingMutationRevision == null) && androidRows(id).isEmpty()) {
            "TRANSFER_LOCAL_OR_ANDROID_RESIDUE"
        }
        val remote = requireNotNull(remoteIds[id]) { "TRANSFER_REMOTE_ABSENCE_ID_UNAVAILABLE" }
        check(runtime.gateD.existence.check(scope, RemoteContactId(remote)).checked("TRANSFER_REMOTE_ABSENCE_UNAVAILABLE")
            == RemoteContactPresence.CONFIRMED_ABSENT) { "TRANSFER_REMOTE_RESIDUE" }
    }

    suspend fun cleanup() {
        if (!importAttempted) return
        checkOwner()
        runner.awaitIdle()
        val job = repo.observeDuplicateMerges(scope.value).first().singleOrNull {
            it.survivorId == localIds[0] && it.otherId == localIds[1]
        }
        if (job != null && (job.state == DuplicateMergeState.RETIRING || !tools.keepBoth(job.survivorId))) {
            // The source DELETE is already authorized against the survivor's verified content.
            // Let it finish before deleting that survivor during fixture cleanup.
            settle("TRANSFER_CLEANUP_AWAITING_SOURCE_RETIREMENT") {
                repo.observeDuplicateMerges(scope.value).first().none { it.survivorId == localIds[0] }
            }
        }
        for ((slot, id) in localIds.withIndex().reversed()) {
            check(admission.run(generation) {
                checkOwner()
                val local = repo.getContact(scope.value, id) ?: return@run
                check(local.displayName == name && local.accountId == scope.value && local.id == id) { "TRANSFER_CLEANUP_IDENTITY_CHANGED" }
                local.remoteContactId?.let { remote ->
                    check(remoteIds[id] == null || remoteIds[id] == remote) { "TRANSFER_CLEANUP_REMOTE_ID_CHANGED" }
                    remoteIds[id] = remote
                }
                if (!local.isDeleted) {
                    check(local.valuesOf(ContactValueKind.EMAIL).any { it.value == email(slot) }) { "TRANSFER_CLEANUP_GUARD" }
                    repo.deleteContact(scope.value, id)
                }
            }) { "TRANSFER_CLEANUP_OWNER_CHANGED" }
        }
        settle("TRANSFER_CLEANUP_NOT_SYNCHRONIZED") {
            localIds.all { id ->
                val local = repo.getContact(scope.value, id)
                (local == null || local.isDeleted && local.pendingMutationRevision == null) && androidRows(id).isEmpty()
            } && repo.observeDuplicateMerges(scope.value).first().none { it.survivorId in localIds }
        }
        localIds.filter(remoteIds::containsKey).forEach { verifyAbsent(it) }
        if (localIds.any { it !in remoteIds }) {
            // The import might have been interrupted before the first upload was acknowledged.
            // Only in that case use a complete lightweight inventory to exclude an orphan.
            val pages = mutableListOf<ContactInventoryPage>()
            val seen = mutableSetOf<InventoryCursor?>()
            var cursor: InventoryCursor? = null
            do {
                check(seen.add(cursor) && pages.size < 128) { "TRANSFER_CLEANUP_INVENTORY_INCOMPLETE" }
                val page = runtime.gateD.inventory.page(scope, cursor).checked("TRANSFER_CLEANUP_INVENTORY_FAILED")
                pages += page
                cursor = page.nextCursor
            } while (cursor != null)
            check(ValidatedCompleteInventory.fromPages(pages).contacts.none { it.displayName == name }) {
                "TRANSFER_CLEANUP_REMOTE_RESIDUE"
            }
        }
        report("FIXTURE_CLEANUP_VERIFIED")
    }

    private fun <T> GatewayOutcome<T>.checked(code: String): T = when (this) {
        is GatewayOutcome.Success -> value
        is GatewayOutcome.Failure -> error("${code}_${category.name}")
    }
}
