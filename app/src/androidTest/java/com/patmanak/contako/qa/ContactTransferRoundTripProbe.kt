package com.patmanak.contako.qa

import android.accounts.Account
import android.content.ContentProviderOperation
import android.content.ContentUris
import android.content.Intent
import android.content.OperationApplicationException
import android.content.pm.ShortcutManager
import android.os.Bundle
import android.provider.ContactsContract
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
import com.patmanak.contako.data.android.RoomAndroidProjectionLedger
import com.patmanak.contako.data.android.mapping.AndroidRowKind
import com.patmanak.contako.data.android.mapping.AndroidSemanticType
import com.patmanak.contako.data.gateway.ContactInventoryPage
import com.patmanak.contako.data.gateway.GatewayFailureCategory
import com.patmanak.contako.data.gateway.GatewayOutcome
import com.patmanak.contako.data.gateway.InventoryCursor
import com.patmanak.contako.data.gateway.RemoteContactId
import com.patmanak.contako.data.gateway.RemoteContactPresence
import com.patmanak.contako.data.gateway.ValidatedCompleteInventory
import com.patmanak.contako.data.local.AndroidProviderAccountMutationLocks
import com.patmanak.contako.data.local.ContakoDatabase
import com.patmanak.contako.data.local.DurableMutationState
import com.patmanak.contako.data.local.MutationOperation
import com.patmanak.contako.data.local.RoomContactRepository
import com.patmanak.contako.data.local.RoomDuplicateContactMerges
import com.patmanak.contako.data.proton.ProtonContactVCardCodec
import com.patmanak.contako.data.proton.ProtonPlainContactCard
import com.patmanak.contako.data.proton.comparableContactCards
import com.patmanak.contako.data.proton.parseSingleCompleteVCard
import com.patmanak.contako.data.proton.unfoldBoundedVCard
import com.patmanak.contako.data.sync.mergeCardDigest
import com.patmanak.contako.data.sync.mergeGroupDigest
import com.patmanak.contako.data.sync.verifiedMergeGroupDigest
import com.patmanak.contako.domain.duplicates.DuplicateMergePreview
import com.patmanak.contako.domain.duplicates.DuplicateMergeState
import com.patmanak.contako.domain.duplicates.duplicateCandidates
import com.patmanak.contako.domain.model.CanonicalContact
import com.patmanak.contako.domain.model.ContactValueKind
import com.patmanak.contako.domain.repository.ContactEditBaseline
import com.patmanak.contako.domain.repository.SaveResult
import com.patmanak.contako.domain.sync.AccountSyncRunner
import com.patmanak.contako.domain.sync.SyncRequestDisposition
import com.patmanak.contako.domain.sync.SyncTrigger
import com.patmanak.contako.ui.ContactTools
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import me.proton.core.contact.domain.entity.ContactCardType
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
                    val concurrentPhone = InstrumentationRegistry.getArguments().getString("transferProbeConcurrentPhone") == "verify"
                    withTimeout(if (concurrentPhone) 360_000L else 240_000L) { journey.exercise(concurrentPhone) }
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
    private val submittedUids = mutableMapOf<String, String>()
    private val verifiedUids = mutableMapOf<String, String>()
    private val materializedRoomUids = mutableSetOf<String>()
    private val rawIds = mutableMapOf<String, Long>()
    private var importAttempted = false

    suspend fun exercise(concurrentPhone: Boolean) {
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
                val outgoing = ProtonContactVCardCodec().encode(contact).signed
                val submitted = parseSingleCompleteVCard(outgoing).uid?.value
                check(submitted != null && submitted == contact.id) { "TRANSFER_NEW_CARD_SIGNED_UID_NOT_GENERATED" }
                submittedUids[contact.id] = submitted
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
        check(verifiedUids.values.toSet().size == 2) { "TRANSFER_DISTINCT_CREATED_UIDS_REQUIRED" }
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
        settle("TRANSFER_MERGE_NOT_SYNCHRONIZED", onExhausted = { diagnoseMerge(merge) }) {
            val other = repo.getContact(scope.value, localIds[1])
            repo.observeDuplicateMerges(scope.value).first().none { it.survivorId == localIds[0] } &&
                (other == null || other.isDeleted && other.pendingMutationRevision == null) &&
                androidRows(localIds[1]).isEmpty()
        }
        verifyPeers(localIds[0], listOf(0, 1))
        verifyAbsent(localIds[1])
        report("MERGED_VERIFIED_ON_THREE_PEERS")
        if (concurrentPhone) exerciseConcurrentPhoneEdit()
    }

    private suspend fun exerciseConcurrentPhoneEdit() = coroutineScope {
        val id = localIds.first()
        val source = remoteIds.getValue(id)
        val rawId = rawIds.getValue(id)
        val original = tools.contact(id)
        val target = original.valuesOf(ContactValueKind.PHONE).single { it.value == phone(0) }
        val nextNumber = phone(2)
        val armed = CompletableDeferred<Unit>()
        // Observe one committed SQLite snapshot of both the combined content and its durable intent.
        // The reader never holds a transaction while waiting for the engine or for the network.
        val mergedIntent = async(Dispatchers.IO) {
            val sql = """SELECT o.revision FROM outbox_mutations o
                JOIN contacts c ON c.account_id=o.account_id AND c.id=o.aggregate_id
                JOIN contact_values v ON v.account_id=c.account_id AND v.contact_id=c.id
                WHERE o.account_id=? AND o.aggregate_type='CONTACT' AND o.aggregate_id=?
                AND o.operation='UPSERT' AND o.state IN ('PENDING','IN_FLIGHT')
                AND o.remote_identity=? AND o.revision=c.revision AND o.revision=c.pending_mutation_revision
                AND o.revision>? AND v.kind='PHONE' AND v.id=? AND v.value=? AND upper(v.label)='WORK'"""
            val args = arrayOf<Any>(scope.value, id, source, original.revision + 1L, target.id, nextNumber)
            var revision: Long? = null
            withTimeoutOrNull(90_000) {
                while (revision == null) {
                    revision = db.openHelper.readableDatabase.query(sql, args).use { cursor ->
                        if (cursor.moveToFirst()) cursor.getLong(0) else null
                    }
                    armed.complete(Unit)
                    if (revision == null) delay(30)
                }
            }
            requireNotNull(revision) { "TRANSFER_CONCURRENT_MERGED_INTENT_NOT_OBSERVED" }
        }
        armed.await()
        check(admission.run(generation) {
            checkOwner()
            // Only the two local edits and readbacks run under the provider's existing account lock.
            // No sync request, idle wait or remote call is made until this lock has been released.
            AndroidProviderAccountMutationLocks.withAccountLock(scope.value) {
                val ownerRow = androidRows(id).singleOrNull() ?: error("TRANSFER_CONCURRENT_RAW_MISSING")
                check(ownerRow.id == rawId && ownerRow.source == source && ownerRow.claim == id && !ownerRow.dirty) {
                    "TRANSFER_CONCURRENT_OWNERSHIP_REQUIRED"
                }
                val oldPhone = phoneRows(rawId).single { it.number == phone(0) }
                val originalBaseline = RoomAndroidProjectionLedger(db).loadBaseline(scope, id)
                    ?: error("TRANSFER_CONCURRENT_BASELINE_ABSENT")
                val baselinePhone = originalBaseline.rows.single { it.kind == AndroidRowKind.PHONE && it.identity.canonicalValueId == target.id }
                val ledger = requireNotNull(db.androidProjectionLedgerDao().get(scope.value, id))
                val bindings = db.androidProviderIdentityDao().getAttachedBindingGroup(scope.value, id, ledger.providerEpoch,
                    rawId, oldPhone.id)
                check(ledger.sourceIdentity == source && ledger.rawContactLocator == rawId &&
                    bindings.any { it.canonicalValueId == target.id && it.androidAccountName == account.name } &&
                    baselinePhone.value == oldPhone.number && oldPhone.type != Phone.TYPE_WORK &&
                    baselinePhone.semanticType != AndroidSemanticType.WORK) { "TRANSFER_CONCURRENT_BASELINE_MISMATCH" }

                val saved = repo.saveContactWithGroupAssignments(original.copy(values = original.values.map {
                    if (it.id == target.id) it.copy(value = nextNumber) else it
                }), emptySet(), emptySet(), ContactEditBaseline(original, emptySet()))
                check(saved is SaveResult.Saved && saved.value.revision == original.revision + 1L) {
                    "TRANSFER_CONCURRENT_CANONICAL_EDIT_REJECTED"
                }
                val intent = db.outboxDao().get(scope.value, "CONTACT", id)
                check(intent != null && intent.operation == "UPSERT" && intent.remoteIdentity == source &&
                    intent.revision == saved.value.pendingMutationRevision && intent.revision == saved.value.revision) {
                    "TRANSFER_CONCURRENT_CANONICAL_INTENT_ABSENT"
                }
                val assertOwner = ContentProviderOperation.newAssertQuery(ContentUris.withAppendedId(RawContacts.CONTENT_URI, rawId))
                    .withSelection("${RawContacts.ACCOUNT_NAME}=? AND ${RawContacts.ACCOUNT_TYPE}=? AND ${RawContacts.DATA_SET} IS NULL " +
                        "AND ${RawContacts.SYNC1}=? AND ${RawContacts.SOURCE_ID}=? AND ${RawContacts.VERSION}=? AND " +
                        "${RawContacts.DELETED}=0 AND ${RawContacts.DIRTY}=0",
                        arrayOf(account.name, account.type, id, source, ownerRow.version.toString()))
                    .withExpectedCount(1).build()
                val editTypeOnly = ContentProviderOperation.newUpdate(ContentUris.withAppendedId(Data.CONTENT_URI, oldPhone.id))
                    .withSelection("${Data.RAW_CONTACT_ID}=? AND ${Data.MIMETYPE}=? AND ${Phone.NUMBER}=? AND ${Data.DATA_VERSION}=?",
                        arrayOf(rawId.toString(), Phone.CONTENT_ITEM_TYPE, oldPhone.number, oldPhone.version.toString()))
                    .withValue(Phone.TYPE, Phone.TYPE_WORK).withExpectedCount(1).build()
                try {
                    app.contentResolver.applyBatch(ContactsContract.AUTHORITY, arrayListOf(assertOwner, editTypeOnly))
                } catch (_: OperationApplicationException) {
                    error("TRANSFER_CONCURRENT_PROVIDER_PRECONDITION_LOST")
                }
                val native = phoneRows(rawId).single { it.id == oldPhone.id }
                check(native.number == oldPhone.number && native.type == Phone.TYPE_WORK &&
                    RoomAndroidProjectionLedger(db).loadBaseline(scope, id) == originalBaseline) {
                    "TRANSFER_CONCURRENT_NATIVE_EDIT_NOT_ON_OLD_BASELINE"
                }
            }
        }) { "TRANSFER_CONCURRENT_OWNER_CHANGED" }
        settle("TRANSFER_CONCURRENT_EDITS_NOT_CONVERGED") {
            val local = repo.getContact(scope.value, id)
            local != null && local.pendingMutationRevision == null && local.valuesOf(ContactValueKind.PHONE).any {
                it.value == nextNumber && it.label.equals("WORK", ignoreCase = true)
            } && phoneRows(rawId).any { it.number == nextNumber && it.type == Phone.TYPE_WORK }
        }
        check(mergedIntent.await() > original.revision + 1L) { "TRANSFER_CONCURRENT_MERGED_INTENT_ABSENT" }
        verifyPeers(id, listOf(0, 1), changedPhone = true)
        verifyAbsent(localIds[1])
        report("CONCURRENT_PHONE_INTENT_AND_THREE_PEERS_VERIFIED")
    }

    private class PhoneRow(val id: Long, val version: Long, val number: String, val type: Int)
    private fun phoneRows(rawId: Long): List<PhoneRow> =
        app.contentResolver.query(Data.CONTENT_URI, arrayOf(Data._ID, Data.DATA_VERSION, Phone.NUMBER, Phone.TYPE),
            "${Data.RAW_CONTACT_ID}=? AND ${Data.MIMETYPE}=?", arrayOf(rawId.toString(), Phone.CONTENT_ITEM_TYPE), null)?.use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(PhoneRow(cursor.getLong(0), cursor.getLong(1), cursor.getString(2), cursor.getInt(3)))
            }
        } ?: error("TRANSFER_ANDROID_PHONES_UNREADABLE")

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

    private suspend fun settle(errorCode: String, onExhausted: suspend () -> Unit = {}, ready: suspend () -> Boolean) {
        repeat(6) { attempt ->
            if (attempt > 0) delay(5_200)
            sync()
            if (ready()) return
        }
        onExhausted()
        error(errorCode)
    }

    /** Read-only evidence before fixture cleanup. Only closed categories enter instrumentation output. */
    private suspend fun diagnoseMerge(preview: DuplicateMergePreview) {
        checkOwner()
        val job = db.duplicateContactMergeDao().get(scope.value, localIds[0])
        val state = DuplicateMergeState.entries.firstOrNull { it.name == job?.state }?.name ?: "ABSENT_OR_UNKNOWN"
        report("MERGE_JOB_$state")
        if (job != null) report(if (job.nextProbeAt > System.currentTimeMillis()) "MERGE_PROBE_DEFERRED" else "MERGE_PROBE_DUE")
        val store = RoomDuplicateContactMerges(db, RoomContactRepository(db))
        for ((slot, role) in listOf("SURVIVOR", "SOURCE").withIndex()) {
            val codes = linkedSetOf<String>()
            val expected = if (slot == 0) preview.merged else preview.other
            val original = if (slot == 0) preview.survivor else preview.other
            val id = localIds[slot]
            val frozenCard = if (slot == 0) job?.survivorCardDigest else job?.otherCardDigest
            val frozenGroups = if (slot == 0) job?.survivorGroupsDigest else job?.otherGroupsDigest
            val card = mergeCardDigest(expected)
            // This probe creates two new cards with no group membership.
            val groups = mergeGroupDigest(expected) { emptySet() }
            if (job != null && card != frozenCard) codes += "PREVIEW_INTENT_CARD_DIFF"
            if (job != null && groups != frozenGroups) codes += "PREVIEW_INTENT_GROUPS_DIFF"
            val wantedCard = frozenCard ?: card
            val wantedGroups = frozenGroups ?: groups
            fun digest(label: String, actual: String?, wanted: String?) {
                codes += label + when { actual == null -> "_UNAVAILABLE"; actual == wanted -> "_MATCH"; else -> "_DIFF" }
            }
            val outbox = db.outboxDao().get(scope.value, "CONTACT", id)
            if (outbox == null) codes += "OUTBOX_ABSENT" else {
                val operation = MutationOperation.entries.firstOrNull { it.name == outbox.operation }?.name ?: "UNKNOWN"
                val status = DurableMutationState.entries.firstOrNull { it.name == outbox.state }?.name ?: "UNKNOWN"
                codes += "OUTBOX_${operation}_$status"
                GatewayFailureCategory.entries.firstOrNull { it.name == outbox.errorCategory }?.let { codes += "ERROR_${it.name}" }
                if (outbox.blockedReason != null) codes += "OUTBOX_BLOCK_REASON_PRESENT"
                if (outbox.requiresReconciliation) codes += "OUTBOX_RECONCILIATION_REQUIRED"
            }
            val remoteId = remoteIds.getValue(id)
            val local = store.readContact(scope.value, id)
            val expectedWire = encodedMergeWire(expected)
            if (local == null) codes += "ROOM_ABSENT" else {
                codes += if (local.isDeleted) "ROOM_DELETED" else "ROOM_PRESENT"
                if (local.conflictState != null) codes += "ROOM_CONFLICT"
                if (local.pendingMutationRevision != null) codes += "ROOM_PENDING"
                if (local.remoteContactId != remoteId) codes += "ROOM_REMOTE_ID_DIFF"
                val revision = if (slot == 0) job?.survivorRevision ?: (original.revision + 1) else job?.otherRevision ?: original.revision
                codes += when { local.revision == revision -> "ROOM_REVISION_MATCH"; local.revision > revision -> "ROOM_REVISION_ADVANCED"; else -> "ROOM_REVISION_BEHIND" }
                codes += if (local.remoteVersion == original.remoteVersion) "ROOM_PREVIEW_VERSION_MATCH" else "ROOM_PREVIEW_VERSION_DIFF"
                digest("ROOM_CARD", mergeCardDigest(local), wantedCard)
                digest("ROOM_GROUPS", store.groupsDigest(local), wantedGroups)
                addWireDifferences(codes, "ROOM", expectedWire, encodedMergeWire(local))
            }
            val android = androidRows(id)
            codes += when {
                android.isEmpty() -> "ANDROID_ABSENT"
                android.size != 1 -> "ANDROID_AMBIGUOUS"
                android.single().claim != id || android.single().source != remoteId -> "ANDROID_ID_DIFF"
                android.single().dirty -> "ANDROID_DIRTY"
                else -> "ANDROID_OWNED"
            }
            report("MERGE_${role}_" + codes.joinToString("|"))
            codes.clear()
            when (val fetched = runtime.gateD.verifiedCards.fetch(scope, RemoteContactId(remoteId))) {
                is GatewayOutcome.Failure -> {
                    codes += "PROTON_READ_${fetched.category.name}"
                    when (val presence = runtime.gateD.existence.check(scope, RemoteContactId(remoteId))) {
                        is GatewayOutcome.Success -> codes += "PROTON_${presence.value.name}"
                        is GatewayOutcome.Failure -> codes += "PROTON_PRESENCE_${presence.category.name}"
                    }
                }
                is GatewayOutcome.Success -> {
                    val remote = fetched.value.contact
                    codes += "PROTON_PRESENT"
                    if (fetched.value.id.value != remoteId || remote.remoteContactId != remoteId || remote.accountId != scope.value)
                        codes += "PROTON_ID_DIFF"
                    if (remote.remoteVCardUid != (local?.remoteVCardUid ?: id)) codes += "PROTON_UID_DIFF"
                    codes += when {
                        local?.remoteVersion == null -> "PROTON_ROOM_VERSION_UNAVAILABLE"
                        fetched.value.version?.value == local.remoteVersion -> "PROTON_ROOM_VERSION_MATCH"
                        fetched.value.compatibleVersions.any { it.value == local.remoteVersion } -> "PROTON_ROOM_VERSION_COMPATIBLE"
                        else -> "PROTON_ROOM_VERSION_DIFF"
                    }
                    digest("PROTON_CARD", mergeCardDigest(remote), wantedCard)
                    digest("PROTON_GROUPS", verifiedMergeGroupDigest(remote), wantedGroups)
                    val stored = remote.preservationEnvelope?.rawProperties.orEmpty().mapNotNull { (key, content) ->
                        val kind = when {
                            key.startsWith("proton-card-2-") -> ContactCardType.Signed
                            key.startsWith("proton-card-3-") -> ContactCardType.EncryptedAndSigned
                            key.startsWith("proton-card-0-") -> ContactCardType.ClearText
                            else -> return@mapNotNull null
                        }
                        ProtonPlainContactCard(kind, content)
                    }
                    addWireDifferences(codes, "STORED_WIRE", expectedWire, comparableContactCards(stored))
                    addWireDifferences(codes, "REENCODED", expectedWire, encodedMergeWire(remote))
                }
            }
            report("MERGE_${role}_" + codes.joinToString("|"))
        }
    }

    private fun encodedMergeWire(contact: CanonicalContact): List<ProtonPlainContactCard> {
        val sorted = contact.copy(values = contact.values.sortedWith(compareBy({ it.kind.ordinal }, { it.order })))
        val wire = ProtonContactVCardCodec().encode(sorted)
        return comparableContactCards(listOf(ProtonPlainContactCard(ContactCardType.Signed, wire.signed),
            ProtonPlainContactCard(ContactCardType.EncryptedAndSigned, wire.encryptedPrivate),
            ProtonPlainContactCard(ContactCardType.ClearText, wire.clear)))
    }

    private fun addWireDifferences(codes: MutableSet<String>, boundary: String,
        expected: List<ProtonPlainContactCard>, actual: List<ProtonPlainContactCard>) {
        if (expected == actual) { codes += "${boundary}_MATCH"; return }
        fun family(line: String) = when (val property = line.substringBefore(':').substringBefore(';').substringAfterLast('.').uppercase()) {
            "UID", "FN", "N", "EMAIL", "TEL", "NOTE", "CATEGORIES", "BEGIN", "END", "VERSION" -> property
            "X-CONTAKO-FAVORITE" -> "FAVORITE"
            "X-ABLABEL" -> "LABEL"
            else -> "OTHER"
        }
        for ((type, section) in listOf(ContactCardType.Signed to "SIGNED", ContactCardType.EncryptedAndSigned to "PRIVATE",
                ContactCardType.ClearText to "CLEAR")) {
            val leftCards = expected.filter { it.type == type }
            val rightCards = actual.filter { it.type == type }
            if (leftCards == rightCards) continue
            val prefix = "${boundary}_${section}_"
            if (leftCards.size != rightCards.size) codes += prefix + "CARD_COUNT"
            val left = leftCards.flatMap { unfoldBoundedVCard(it.vCard).lines }
            val right = rightCards.flatMap { unfoldBoundedVCard(it.vCard).lines }
            if (left == right) codes += prefix + "FORMATTING"
            if (left.map(::family) != right.map(::family)) codes += prefix + "PROPERTY_SEQUENCE"
            for (kind in (left + right).map(::family).distinct()) {
                val before = left.filter { family(it) == kind }
                val after = right.filter { family(it) == kind }
                if (before == after) continue
                val where = prefix + kind + "_"
                if (before.size != after.size) codes += where + "OCCURRENCES"
                if (before.map { it.substringAfter(':') } != after.map { it.substringAfter(':') }) codes += where + "VALUE_OR_ORDER"
                if (before.map { it.substringBefore(':').substringBefore(';') } != after.map { it.substringBefore(':').substringBefore(';') })
                    codes += where + "GROUP_OR_PROPERTY"
                fun params(rows: List<String>, name: String) = rows.map { row ->
                    row.substringBefore(':').split(';').drop(1).filter { arg -> when (name) {
                        "OTHER" -> arg.substringBefore('=').uppercase() !in setOf("TYPE", "PREF", "VALUE")
                        else -> arg.substringBefore('=').equals(name, true)
                    } }
                }
                for (param in listOf("TYPE", "PREF", "VALUE", "OTHER")) {
                    if (params(before, param) != params(after, param)) codes += where + "PARAM_" + param
                }
            }
        }
    }

    private fun expectedPhones(slots: List<Int>, changed: Boolean) = slots.map { phone(if (changed && it == 0) 2 else it) }.sorted()

    private fun verifyFields(contact: CanonicalContact, slots: List<Int>, phase: String, changedPhone: Boolean = false) {
        fun values(kind: ContactValueKind) = contact.valuesOf(kind).map { it.value }.sorted()
        check(!contact.isDeleted && contact.displayName == name && contact.isFavorite == (1 in slots) &&
            values(ContactValueKind.EMAIL) == slots.map(::email).sorted() &&
            values(ContactValueKind.PHONE) == expectedPhones(slots, changedPhone) &&
            values(ContactValueKind.NOTE) == if (1 in slots) listOf(note) else emptyList()) { "TRANSFER_${phase}_FIELDS" }
        if (changedPhone) check(contact.valuesOf(ContactValueKind.PHONE).all {
            it.label.equals("WORK", true) == (it.value == phone(2))
        }) { "TRANSFER_${phase}_PHONE_TYPE" }
    }

    private suspend fun verifyPeers(id: String, slots: List<Int>, changedPhone: Boolean = false) {
        checkOwner()
        val local = repo.getContact(scope.value, id) ?: error("TRANSFER_LOCAL_CONTACT_MISSING")
        check(local.id == id && local.accountId == scope.value) { "TRANSFER_LOCAL_IDENTITY_MISMATCH" }
        val remoteId = local.remoteContactId ?: error("TRANSFER_REMOTE_ID_MISSING")
        check(remoteIds.getOrPut(id) { remoteId } == remoteId) { "TRANSFER_REMOTE_ID_CHANGED" }
        verifyFields(local, slots, "ROOM", changedPhone)
        val verified = runtime.gateD.verifiedCards.fetch(scope, RemoteContactId(remoteId)).checked("TRANSFER_REMOTE_UNREADABLE")
        check(verified.id.value == remoteId) { "TRANSFER_PROTON_RESPONSE_ID_MISMATCH" }
        check(verified.contact.remoteContactId == remoteId && verified.contact.accountId == scope.value) {
            "TRANSFER_PROTON_CARD_OWNER_OR_ID_MISMATCH"
        }
        // The create receipt persists Proton's service ID. Room may learn the vCard UID on later hydration.
        val uid = verified.contact.remoteVCardUid?.takeIf { it.isNotBlank() } ?: error("TRANSFER_PROTON_VCARD_UID_MISSING")
        val firstRead = id !in verifiedUids
        check(verifiedUids.getOrPut(id) { uid } == uid) { "TRANSFER_PROTON_VCARD_UID_CHANGED" }
        check(uid == submittedUids.getValue(id)) { "TRANSFER_SUBMITTED_SIGNED_UID_READBACK_MISMATCH" }
        val roomUid = local.remoteVCardUid
        if (roomUid != null) {
            check(roomUid == uid) { "TRANSFER_ROOM_PROTON_VCARD_UID_DISAGREEMENT" }
            materializedRoomUids += id
        } else {
            check(id !in materializedRoomUids) { "TRANSFER_ROOM_VCARD_UID_LOST" }
            if (firstRead) report("ROOM_UID_PENDING_MATCHES_CREATE_FALLBACK")
        }
        verifyFields(verified.contact, slots, "PROTON", changedPhone)
        val row = androidRows(id).singleOrNull() ?: error("TRANSFER_OWNED_ANDROID_CARD_MISSING_OR_DUPLICATED")
        val ledger = db.androidProjectionLedgerDao().get(scope.value, id)
        check(row.id == ledger?.rawContactLocator && row.source == remoteId && row.claim == id &&
            row.starred == (1 in slots)) { "TRANSFER_ANDROID_OWNERSHIP_OR_FAVORITE" }
        check(rawIds.getOrPut(id) { row.id } == row.id) { "TRANSFER_ANDROID_ID_CHANGED" }
        val data = mutableMapOf<String, MutableList<String>>()
        app.contentResolver.query(Data.CONTENT_URI, arrayOf(Data.MIMETYPE, Data.DATA1),
            "${Data.RAW_CONTACT_ID}=?", arrayOf(row.id.toString()), null)?.use { cursor ->
            while (cursor.moveToNext()) data.getOrPut(cursor.getString(0)) { mutableListOf() }.add(cursor.getString(1).orEmpty())
        } ?: error("TRANSFER_ANDROID_DATA_UNREADABLE")
        check(data[StructuredName.CONTENT_ITEM_TYPE] == listOf(name) &&
            data[Email.CONTENT_ITEM_TYPE].orEmpty().sorted() == slots.map(::email).sorted() &&
            data[Phone.CONTENT_ITEM_TYPE].orEmpty().sorted() == expectedPhones(slots, changedPhone) &&
            data[Note.CONTENT_ITEM_TYPE].orEmpty() == if (1 in slots) listOf(note) else emptyList()) { "TRANSFER_ANDROID_FIELDS" }
        if (changedPhone) check(phoneRows(row.id).all { (it.type == Phone.TYPE_WORK) == (it.number == phone(2)) }) {
            "TRANSFER_ANDROID_PHONE_TYPE"
        }
    }

    private class Row(val id: Long, val claim: String?, val source: String?, val starred: Boolean, val version: Long, val dirty: Boolean)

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
            RawContacts.SOURCE_ID, RawContacts.STARRED, RawContacts.VERSION, RawContacts.DIRTY), selection, args.toTypedArray(), null)?.use { cursor ->
            buildList { while (cursor.moveToNext()) add(Row(cursor.getLong(0), cursor.getString(1), cursor.getString(2),
                cursor.getInt(3) != 0, cursor.getLong(4), cursor.getInt(5) != 0)) }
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
