package com.patmanak.contako.android.shortcuts

import android.content.Context
import android.content.pm.ShortcutManager
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.patmanak.contako.android.account.AccountLifecycleAdmission
import com.patmanak.contako.data.local.ContakoDatabase
import com.patmanak.contako.data.local.toEntity
import com.patmanak.contako.domain.model.CanonicalContact
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FavoriteShortcutDeviceTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test fun quotaRenamePinnedOverflowReopenAndRevocationUseTheCurrentFavoriteAndOwner() = runBlocking {
        val name = "favorite-shortcut-test.db"
        val prefName = "favorite-shortcut-test"
        val preferences = context.getSharedPreferences(prefName, Context.MODE_PRIVATE)
        var db = ContakoDatabase.create(context, name)
        var owner: String? = "synthetic-owner"
        var shareInvalidations = 0
        val access = AccountLifecycleAdmission(isAuthenticated = { owner != null })
        val launcher = TestLauncher()
        fun service() = FavoriteContactShortcuts(db, "primary", access, { owner },
            FavoriteShortcutBindings(preferences), launcher, "Contact") { shareInvalidations++ }
        val first = CanonicalContact("primary", "one", displayName = "Alpha", isFavorite = true)
        val second = first.copy(id = "two", displayName = "Bravo")
        val third = first.copy(id = "three", displayName = "Charlie")
        val foreign = first.copy(accountId = "foreign", displayName = "Another account")
        val plain = first.copy(id = "ordinary", isFavorite = false)
        try {
            for (contact in listOf(first, second, third, foreign, plain)) db.contactDao().upsert(contact.toEntity())
            var runtime = service()
            launcher.throttled = true
            assertFalse(runtime.refresh())
            val assigned = FavoriteShortcutBindings(preferences).forOwner(owner!!).entries.single { it.value == first.id }.key
            launcher.throttled = false
            assertTrue(runtime.refresh())
            assertEquals(setOf("Alpha", "Bravo"), launcher.rows.values.map { it.label }.toSet())
            val firstPin = launcher.rows.getValue(assigned)
            launcher.rows[assigned] = firstPin.copy(pinned = true)
            val secondToken = launcher.rows.values.single { it.label == "Bravo" }.token
            val warm = mutableListOf<String>()
            assertTrue(runtime.open(assigned, access.access.value.generation, warm::add))
            assertEquals(listOf(first.id), warm)
            assertFalse(runtime.open(first.id, access.access.value.generation, warm::add))

            db.close()
            db = ContakoDatabase.create(context, name)
            runtime = service()
            assertTrue(runtime.open(assigned, access.access.value.generation, warm::add))
            db.contactDao().upsert(first.copy(displayName = "Zed").toEntity())
            assertTrue(runtime.refresh())
            assertEquals("Zed", launcher.rows.getValue(assigned).label)
            assertFalse(launcher.rows.getValue(assigned).dynamic)
            assertTrue(launcher.rows.getValue(assigned).enabled)
            assertEquals(setOf("Bravo", "Charlie"), launcher.rows.values.filter { it.dynamic }.map { it.label }.toSet())
            val writes = launcher.writes
            assertTrue(runtime.refresh())
            assertEquals(writes, launcher.writes)
            db.contactDao().upsert(first.copy(isDeleted = true).toEntity())
            assertFalse(runtime.open(assigned, access.access.value.generation, warm::add))
            assertTrue(runtime.refresh())
            assertEquals("Contact", launcher.rows.getValue(assigned).label)
            assertFalse(launcher.rows.getValue(assigned).enabled)
            db.contactDao().upsert(second.copy(isFavorite = false).toEntity())
            assertFalse(runtime.open(secondToken, access.access.value.generation, warm::add))

            val thirdToken = launcher.rows.values.single { it.label == "Charlie" }.token
            launcher.rows[thirdToken] = launcher.rows.getValue(thirdToken).copy(pinned = true)
            val oldGeneration = access.access.value.generation
            access.cleanup { owner = null; runtime.releaseOwner() }
            assertFalse(runtime.open(thirdToken, oldGeneration, warm::add))
            assertFalse(launcher.rows.getValue(thirdToken).enabled)
            owner = "synthetic-owner" // Same owner signs in to a new partition lifetime.
            assertTrue(runtime.refresh())
            val current = launcher.rows.values.single { it.enabled && it.label == "Charlie" }.token
            assertNotEquals(thirdToken, current)
            assertFalse(runtime.open(thirdToken, access.access.value.generation, warm::add))
            assertFalse(runtime.open(current, oldGeneration, warm::add))
            owner = "next-owner"
            assertFalse(runtime.open(current, access.access.value.generation, warm::add))
            assertTrue(runtime.refresh())
            assertTrue(shareInvalidations >= 2)
            assertEquals(listOf(first.id, first.id), warm)
        } finally {
            preferences.edit().clear().commit()
            db.close()
            context.deleteDatabase(name)
        }
    }

    @Test fun frameworkPublishesAndRenamesAnOpaqueExplicitLauncherIntent() {
        val publisher = FrameworkFavoriteShortcuts(context)
        val system = context.getSystemService(ShortcutManager::class.java)!!
        val initial = publisher.snapshot()
        // Do not displace or mutate an existing launcher shortcut on the physical test target.
        assumeTrue(initial.published.count { it.dynamic } < initial.capacity && !system.isRateLimitingActive)
        val token = FavoriteShortcutIntent.newToken()
        try {
            assertTrue(publisher.publish(listOf(DesiredFavorite(token, "Synthetic favorite", system.dynamicShortcuts.size))))
            val record = system.dynamicShortcuts.single { it.id == token }
            assertEquals("Synthetic favorite", record.shortLabel.toString())
            val intent = requireNotNull(record.intent)
            assertEquals(context.packageName, intent.component?.packageName)
            assertEquals("com.patmanak.contako.MainActivity", intent.component?.className)
            assertEquals(token, FavoriteShortcutIntent.read(intent))
            assertNull(intent.data)
            assertEquals(1, intent.extras!!.size())
            assertTrue(publisher.updatePinned(listOf(DesiredFavorite(token, "Synthetic rename", record.rank))))
            assertEquals("Synthetic rename", system.dynamicShortcuts.single { it.id == token }.shortLabel.toString())
        } finally {
            publisher.disable(listOf(token))
        }
        assertTrue(system.dynamicShortcuts.none { it.id == token })
    }

    private class TestLauncher : FavoriteShortcutPublisher {
        val rows = linkedMapOf<String, PublishedFavorite>()
        var writes = 0
        var throttled = false
        override fun snapshot() = FavoriteLauncherState(2, rows.values.toList())
        override fun disable(tokens: List<String>) {
            writes++
            tokens.forEach { token ->
                val old = rows.getValue(token)
                if (old.pinned) rows[token] = old.copy(enabled = false, dynamic = false) else rows.remove(token)
            }
        }
        override fun unpublish(tokens: List<String>) {
            writes++
            tokens.forEach { token -> rows[token] = rows.getValue(token).copy(dynamic = false) }
        }
        override fun enable(tokens: List<String>) {
            writes++
            tokens.forEach { token -> rows[token] = rows.getValue(token).copy(enabled = true) }
        }
        override fun updatePinned(items: List<DesiredFavorite>): Boolean {
            writes++
            if (throttled) return false
            items.forEach { rows[it.token] = rows.getValue(it.token).copy(label = it.label) }
            return true
        }
        override fun publish(items: List<DesiredFavorite>): Boolean {
            writes++
            if (throttled) return false
            items.forEach {
                rows[it.token] = PublishedFavorite(it.token, it.label, it.rank, dynamic = true,
                    pinned = rows[it.token]?.pinned == true, enabled = true)
            }
            return true
        }
    }
}
