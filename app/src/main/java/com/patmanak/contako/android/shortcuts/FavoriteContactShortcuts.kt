package com.patmanak.contako.android.shortcuts

import androidx.room.withTransaction
import com.patmanak.contako.data.local.ContakoDatabase
import com.patmanak.contako.ui.ContactMutationAdmission
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Publishes a bounded favorite directory. The private token index is updated before exposing any shortcut. */
internal class FavoriteContactShortcuts(
    private val database: ContakoDatabase,
    private val accountId: String,
    private val admission: ContactMutationAdmission,
    private val readyOwner: suspend () -> String?,
    private val bindings: FavoriteShortcutBindings,
    private val launcher: FavoriteShortcutPublisher,
    private val fallbackLabel: String,
    private val invalidateSharedFiles: () -> Unit,
) {
    private val lock = Mutex()
    private val foreground = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    private var closed = false

    fun start(scope: CoroutineScope, sessionRevision: Flow<Long>) {
        scope.launch(Dispatchers.IO) {
            merge(database.invalidationTracker.createFlow("contacts").map { Unit }, sessionRevision.map { Unit },
                admission.access.map { Unit }, foreground).collectLatest {
                // A new foreground, ownership or database event retries immediately, including after rate limiting.
                while (!tryRefresh()) delay(60_000)
            }
        }
    }

    fun onForeground() { foreground.tryEmit(Unit) }

    private suspend fun tryRefresh(): Boolean = try {
        refresh()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }

    suspend fun refresh(): Boolean {
        val generation = admission.access.value.generation
        var result: Boolean? = null
        admission.run(generation) {
            val owner = readyOwner()
            if (owner != null) lock.withLock { result = publish(owner) }
        }
        result?.let { return it }
        return lock.withLock {
            if (generation != admission.access.value.generation) return@withLock false
            retireBindings()
            retirePublished(launcher.snapshot().published)
        }
    }

    /** Called under the account cleanup guard before its durable Proton owner is released. */
    suspend fun releaseOwner() = withContext(Dispatchers.IO) {
        lock.withLock {
            retireBindings()
            // Token revocation is durable even if the launcher is locked or temporarily unavailable.
            try { if (!retirePublished(launcher.snapshot().published)) onForeground() }
            catch (_: RuntimeException) { onForeground() }
        }
    }

    private fun retireBindings() {
        if (bindings.owner() != null || !closed) {
            invalidateSharedFiles()
            bindings.save(null, emptyMap())
            closed = true
        }
    }

    private fun retirePublished(stale: List<PublishedFavorite>): Boolean {
        val active = stale.filter { it.enabled }.map { it.token }
        if (active.isNotEmpty()) launcher.disable(active)
        // A launcher can keep a disabled pin visible. Remove its old label even if that update must retry.
        val pins = stale.filter { it.pinned && it.label != fallbackLabel }
            .map { DesiredFavorite(it.token, fallbackLabel, 0) }
        return pins.isEmpty() || launcher.updatePinned(pins)
    }

    /** Resolve under the same generation and owner guard as cleanup, even for old pinned launcher intents. */
    suspend fun open(token: String, generation: Long, show: (String) -> Unit): Boolean {
        if (!FavoriteShortcutIntent.isToken(token)) return false
        var opened = false
        admission.run(generation) {
            val id = try { withContext(Dispatchers.IO) {
                lock.withLock {
                    val owner = readyOwner() ?: return@withLock null
                    bindings.forOwner(owner)[token]?.takeIf { database.contactDao().isShortcutFavorite(accountId, it) }
                }
            } } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { null }
            if (id != null && admission.accepts(generation)) {
                show(id)
                opened = true
            }
        }
        return opened
    }

    private suspend fun publish(owner: String): Boolean {
        val previousOwner = bindings.owner()
        if (previousOwner != owner) {
            if (previousOwner != null) invalidateSharedFiles()
            // Establish the scope even when Android cannot currently accept launcher updates.
            bindings.save(owner, emptyMap())
        }
        closed = false
        val previous = bindings.forOwner(owner)
        val tokensById = previous.entries.associate { (token, id) -> id to token }
        val state = launcher.snapshot()
        val publishedByToken = state.published.associateBy { it.token }
        val pinnedIds = state.published.filter { it.pinned }.mapNotNull { previous[it.token] }
        val (top, pinned) = database.withTransaction {
            val dao = database.contactDao()
            dao.favoriteShortcuts(accountId, state.capacity) to pinnedIds.chunked(500).flatMap {
                dao.pinnedFavoriteShortcuts(accountId, it)
            }
        }
        val contacts = (top + pinned).distinctBy { it.id }
        val ranks = top.mapIndexed { index, row -> row.id to index }.toMap()
        val next = mutableMapOf<String, String>()
        val dynamic = mutableListOf<DesiredFavorite>()
        val retainedPins = mutableListOf<DesiredFavorite>()
        for (contact in contacts) {
            val token = tokensById[contact.id] ?: FavoriteShortcutIntent.newToken()
            val label = contact.label.filterNot(Char::isISOControl).trim().ifEmpty { fallbackLabel }
            next[token] = contact.id
            val rank = ranks[contact.id]
            if (rank == null) retainedPins += DesiredFavorite(token, label, 0)
            else dynamic += DesiredFavorite(token, label, rank)
        }
        if (previous != next) bindings.save(owner, next)
        if (!retirePublished(state.published.filter { it.token !in next })) return false
        val pinnedOnly = retainedPins.filter { publishedByToken[it.token]?.dynamic == true }.map { it.token }
        if (pinnedOnly.isNotEmpty()) launcher.unpublish(pinnedOnly)
        val disabled = state.published.filter { !it.enabled && it.token in next }.map { it.token }
        if (disabled.isNotEmpty()) launcher.enable(disabled)
        val changedPins = retainedPins.filter { publishedByToken[it.token]?.label != it.label }
        if (changedPins.isNotEmpty() && !launcher.updatePinned(changedPins)) return false
        if (dynamic.none { desired ->
                val existing = publishedByToken[desired.token]
                existing == null || !existing.dynamic || existing.label != desired.label || existing.rank != desired.rank
            }) return true
        return launcher.publish(dynamic)
    }
}
