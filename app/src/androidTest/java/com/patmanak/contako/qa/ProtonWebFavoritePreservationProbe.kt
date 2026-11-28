package com.patmanak.contako.qa

import android.accounts.Account
import android.content.ContentUris
import android.content.ContentValues
import android.os.Bundle
import android.provider.ContactsContract.RawContacts
import android.util.AtomicFile
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.patmanak.contako.ContakoApplication
import com.patmanak.contako.android.account.ContakoAndroidAccountContract
import com.patmanak.contako.data.gateway.ContactInventoryPage
import com.patmanak.contako.data.gateway.GatewayContactHydrationCategory
import com.patmanak.contako.data.gateway.GatewayOutcome
import com.patmanak.contako.data.gateway.InventoryCursor
import com.patmanak.contako.data.gateway.RemoteContactId
import com.patmanak.contako.data.gateway.ValidatedCompleteInventory
import com.patmanak.contako.data.local.ContakoDatabase
import com.patmanak.contako.data.proton.ProtonGateCRuntime
import com.patmanak.contako.data.proton.parseSingleCompleteVCard
import com.patmanak.contako.data.proton.unfoldBoundedVCard
import com.patmanak.contako.domain.model.CanonicalContact
import com.patmanak.contako.domain.model.ContactValueKind
import com.patmanak.contako.domain.repository.ContactEditBaseline
import com.patmanak.contako.domain.repository.SaveResult
import com.patmanak.contako.domain.sync.SyncTrigger
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Explicitly opted-in journeys on a dedicated account and a single synthetic Web contact. */
@RunWith(AndroidJUnit4::class)
class ProtonWebFavoritePreservationProbe {
    @Test fun favoriteRoundTripOnOwnedAndroidRawContact() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("favoriteProbeScope") == "authorized_test_roundtrip")
        val context = instrumentation.targetContext
        check(context.packageName.endsWith(".auditqa")) { "FAVORITE_ISOLATED_PACKAGE_REQUIRED" }
        val app = context.applicationContext as ContakoApplication
        val db = ContakoDatabase.create(context)
        try {
            runBlocking {
                withTimeout(240_000) {
                    val runtime = app.protonGateCRuntime
                    val owner = runtime.accountScope
                    requireProbe(runtime.readyOwnerUserId() != null, "FAVORITE_TEST_SESSION_REQUIRED")
                    val repository = app.contactRepository
                    requireProbe(repository.observePendingMutationCount(owner.value).first() == 0, "FAVORITE_PENDING_INTENT")
                    val account = db.androidProjectionLedgerDao().getAccount(owner.value)?.androidAccountName
                        ?: throw AssertionError("FAVORITE_ANDROID_BINDING_ABSENT")
                    val type = ContakoAndroidAccountContract.ACCOUNT_TYPE
                    val runner = app.androidAccountSyncRunnerResolver.resolve(Account(account, type))
                        ?: throw AssertionError("FAVORITE_ANDROID_RUNNER_UNAVAILABLE")
                    suspend fun sync(trigger: SyncTrigger) {
                        runner.request(trigger)
                        runner.awaitIdle()
                    }
                    sync(SyncTrigger.MANUAL)
                    val initial = repository.observeContacts(owner.value).first().singleOrNull { it.displayName == NAME }
                        ?: throw AssertionError("FAVORITE_FIXTURE_MISSING_OR_AMBIGUOUS")
                    val id = initial.remoteContactId ?: throw AssertionError("FAVORITE_IDENTITY_MISMATCH")
                    val uid = initial.remoteVCardUid ?: throw AssertionError("FAVORITE_IDENTITY_MISMATCH")
                    fun verifyFields(contact: CanonicalContact, expected: Boolean, boundary: String) {
                        requireProbe(contact.displayName == NAME && contact.remoteVCardUid == uid &&
                            contact.valuesOf(ContactValueKind.NOTE).map { it.value } == listOf("Contako QA after"), "FAVORITE_FIXTURE_GUARD")
                        requireProbe(contact.isFavorite == expected, boundary)
                    }
                    val ledger = db.androidProjectionLedgerDao().get(owner.value, initial.id)
                        ?: throw AssertionError("FAVORITE_ANDROID_LEDGER_ABSENT")
                    val rawId = ledger.rawContactLocator ?: throw AssertionError("FAVORITE_ANDROID_COPY_ABSENT")
                    val source = ledger.sourceIdentity ?: throw AssertionError("FAVORITE_ANDROID_SOURCE_ABSENT")
                    val target = ContentUris.withAppendedId(RawContacts.CONTENT_URI, rawId)
                    val filter = "${RawContacts.ACCOUNT_TYPE}=? AND ${RawContacts.ACCOUNT_NAME}=? AND ${RawContacts.DATA_SET} IS NULL " +
                        "AND ${RawContacts.SYNC1}=? AND ${RawContacts.SOURCE_ID}=? AND ${RawContacts.DELETED}=0"
                    val args = arrayOf(type, account, initial.id, source)
                    fun androidStar(): Boolean = context.contentResolver.query(target, arrayOf(RawContacts.STARRED), filter, args, null)
                        ?.use { cursor ->
                            requireProbe(cursor.count == 1 && cursor.moveToFirst(), "FAVORITE_ANDROID_OWNERSHIP_MISMATCH")
                            cursor.getInt(0) != 0
                        } ?: throw AssertionError("FAVORITE_ANDROID_UNREADABLE")
                    suspend fun verifyPeers(expected: Boolean) {
                        val local = repository.getContact(owner.value, initial.id)
                            ?: throw AssertionError("FAVORITE_LOCAL_CONTACT_ABSENT")
                        verifyFields(local, expected, "FAVORITE_LOCAL_MISMATCH")
                        val remote = runtime.gateD.verifiedCards.fetch(owner, RemoteContactId(id)).verified().contact
                        verifyFields(remote, expected, "FAVORITE_REMOTE_MISMATCH")
                        val markers = markerLocations(remote.preservationEnvelope?.rawProperties.orEmpty())
                        requireProbe(markers == if (expected) listOf(3 to "1") else emptyList(),
                            "FAVORITE_MARKER_PARTITION_OR_COUNT")
                        requireProbe(androidStar() == expected, "FAVORITE_ANDROID_MISMATCH")
                    }
                    verifyPeers(true)
                    val original = repository.getContact(owner.value, initial.id)
                        ?: throw AssertionError("FAVORITE_LOCAL_CONTACT_ABSENT")
                    verifyFields(original, true, "FAVORITE_LOCAL_MISMATCH")
                    val saved = repository.saveContactWithGroupAssignments(original.copy(isFavorite = false),
                        assignments = emptySet(), managedGroupIds = emptySet(), baseline = ContactEditBaseline(original, emptySet()))
                    requireProbe(saved is SaveResult.Saved, "FAVORITE_LOCAL_SAVE_REJECTED")
                    sync(SyncTrigger.MUTATION_COMMITTED)
                    verifyPeers(false)
                    // Regular editor-style update, restricted to the raw contact whose ledger we verified.
                    val updated = context.contentResolver.update(target, ContentValues().apply { put(RawContacts.STARRED, 1) }, filter, args)
                    requireProbe(updated == 1 && androidStar(), "FAVORITE_ANDROID_CHANGE_REJECTED")
                    sync(SyncTrigger.ANDROID_UPLOAD)
                    verifyPeers(true)
                    sync(SyncTrigger.MANUAL)
                    verifyPeers(true)
                    requireProbe(repository.observePendingMutationCount(owner.value).first() == 0, "FAVORITE_PENDING_INTENT")
                }
            }
            instrumentation.sendStatus(0, Bundle().apply { putString("favorite_probe", "ROUND_TRIP_VERIFIED") })
        } finally {
            db.close()
        }
    }

    @Test fun compareVerifiedPrivateCard() {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue(arguments.getString("favoriteProbeScope") == "authorized_test_account")
        val phase = arguments.getString("favoriteProbePhase")
        check(phase == "before" || phase == "after") { "FAVORITE_PHASE_REQUIRED" }
        val before = phase == "before"
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as ContakoApplication
        val checkpoint = AtomicFile(File(app.noBackupFilesDir, "qa-favorite-probe.identity"))
        if (before) checkpoint.delete()
        val result = try {
            runBlocking { observe(app.protonGateCRuntime, checkpoint, before) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            throw AssertionError("FAVORITE_PROBE_UNAVAILABLE")
        }
        instrumentation.sendStatus(0, Bundle().apply { putString("favorite_probe", result) })
    }

    private suspend fun observe(runtime: ProtonGateCRuntime, checkpoint: AtomicFile, before: Boolean): String {
        val owner = runtime.readyOwnerUserId() ?: throw AssertionError("FAVORITE_TEST_SESSION_REQUIRED")
        val pages = mutableListOf<ContactInventoryPage>()
        val cursors = mutableSetOf<InventoryCursor?>()
        var cursor: InventoryCursor? = null
        do {
            requireProbe(cursors.add(cursor) && pages.size < 64, "FAVORITE_INVENTORY_INCOMPLETE")
            val page = runtime.gateD.inventory.page(runtime.accountScope, cursor).verified()
            pages += page
            cursor = page.nextCursor
        } while (cursor != null)
        val match = ValidatedCompleteInventory.fromPages(pages).contacts.singleOrNull { it.displayName == NAME }
            ?: throw AssertionError("FAVORITE_FIXTURE_MISSING_OR_AMBIGUOUS")
        val verified = runtime.gateD.verifiedCards.fetch(runtime.accountScope, match.id).verified()
        requireProbe(verified.id == match.id, "FAVORITE_IDENTITY_MISMATCH")
        val source = verified.contact.preservationEnvelope?.rawProperties.orEmpty()
        val cards = source.map { (key, raw) -> cardType(key) to parseSingleCompleteVCard(raw) }
        val signed = cards.singleOrNull { it.first == 2 }?.second ?: throw AssertionError("FAVORITE_SIGNED_IDENTITY_ABSENT")
        requireProbe(signed.formattedNames.any { it.value == NAME }, "FAVORITE_SIGNED_NAME_MISMATCH")
        val uid = signed.uid?.value?.takeIf { it.isNotBlank() } ?: throw AssertionError("FAVORITE_SIGNED_UID_ABSENT")
        val identity = MessageDigest.getInstance("SHA-256").digest(
            listOf(owner.id, match.id.value, uid).joinToString("\u0000").toByteArray(Charsets.UTF_8),
        )
        if (!before) {
            requireProbe(checkpoint.baseFile.isFile && checkpoint.baseFile.length() == identity.size.toLong(),
                "FAVORITE_VERIFIED_BASELINE_REQUIRED")
            requireProbe(MessageDigest.isEqual(checkpoint.readFully(), identity), "FAVORITE_IDENTITY_MISMATCH")
        }
        val notes = cards.flatMap { (type, card) -> card.notes.map { type to it.value } }
        requireProbe(notes == listOf(3 to if (before) "Contako QA before" else "Contako QA after"),
            "FAVORITE_WEB_NOTE_NOT_VERIFIED")
        val markers = markerLocations(source)
        requireProbe(markers.isNotEmpty(), "FAVORITE_MARKER_ABSENT")
        requireProbe(markers.none { it.first == 0 || it.first == 2 }, "FAVORITE_MARKER_PUBLIC")
        requireProbe(markers.none { it.first == 1 }, "FAVORITE_MARKER_UNSIGNED")
        requireProbe(markers == listOf(3 to "1"), "FAVORITE_MARKER_VALUE_OR_COUNT")
        if (before) {
            val output = checkpoint.startWrite()
            try {
                output.write(identity)
                checkpoint.finishWrite(output)
            } catch (failure: Exception) {
                checkpoint.failWrite(output)
                throw failure
            }
        } else checkpoint.delete()
        return if (before) "BEFORE_PRIVATE_SIGNED" else "AFTER_PRIVATE_SIGNED"
    }

    private fun cardType(key: String): Int = CARD_KEY.matchEntire(key)?.groupValues?.get(1)?.toInt()
        ?: throw AssertionError("FAVORITE_CARD_TYPE_UNKNOWN")

    /** Inspect the verified wire lines independently of the favorite value decoded by the app. */
    private fun markerLocations(cards: Map<String, String>): List<Pair<Int, String>> = cards.flatMap { (key, raw) ->
        val type = cardType(key)
        unfoldBoundedVCard(raw).lines.mapNotNull { line ->
            val property = line.takeWhile { it != ';' && it != ':' }.substringAfterLast('.')
            if (!property.equals(MARKER, ignoreCase = true)) return@mapNotNull null
            requireProbe(line.startsWith("$MARKER:", ignoreCase = true), "FAVORITE_MARKER_SHAPE")
            type to line.substringAfter(':')
        }
    }

    private fun <T> GatewayOutcome<T>.verified(): T = when (this) {
        is GatewayOutcome.Success -> value
        is GatewayOutcome.Failure -> throw AssertionError(when (contactHydrationCategory) {
            GatewayContactHydrationCategory.SIGNATURE_VERIFICATION -> "FAVORITE_SIGNATURE_REJECTED"
            GatewayContactHydrationCategory.AUTHENTICITY_REQUIREMENT -> "FAVORITE_AUTHENTICITY_REJECTED"
            GatewayContactHydrationCategory.DECRYPT_OPERATION -> "FAVORITE_DECRYPTION_FAILED"
            else -> "FAVORITE_REMOTE_READ_UNAVAILABLE"
        })
    }

    private fun requireProbe(value: Boolean, code: String) {
        if (!value) throw AssertionError(code)
    }

    private companion object {
        const val NAME = "Contako QA Favorite Probe"
        const val MARKER = "X-CONTAKO-FAVORITE"
        val CARD_KEY = Regex("proton-card-([0-3])-[0-9]+")
    }
}
