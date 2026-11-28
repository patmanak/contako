package com.patmanak.contako.android.shortcuts

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import com.patmanak.contako.MainActivity
import com.patmanak.contako.R
import java.util.UUID

internal object FavoriteShortcutIntent {
    private const val ACTION = "com.patmanak.contako.OPEN_FAVORITE"
    private const val EXTRA_TOKEN = "shortcut_token"
    private const val PREFIX = "favorite-"
    private val valid = Regex("favorite-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

    fun newToken() = PREFIX + UUID.randomUUID()
    fun isToken(value: String) = value.length == 45 && valid.matches(value)
    fun create(context: Context, token: String) = Intent(context, MainActivity::class.java).setAction(ACTION)
        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        .putExtra(EXTRA_TOKEN, token)
    fun read(intent: Intent?): String? {
        if (intent?.action != ACTION) return null
        return try {
            intent.getStringExtra(EXTRA_TOKEN)?.takeIf(::isToken)
        } catch (_: android.os.BadParcelableException) { null }
    }
}

internal data class PublishedFavorite(
    val token: String, val label: String, val rank: Int,
    val dynamic: Boolean, val pinned: Boolean, val enabled: Boolean,
) {
    override fun toString() = "PublishedFavorite(REDACTED)"
}
internal class FavoriteLauncherState(val capacity: Int, val published: List<PublishedFavorite>)
internal class DesiredFavorite(val token: String, val label: String, val rank: Int)

internal interface FavoriteShortcutPublisher {
    fun snapshot(): FavoriteLauncherState
    fun disable(tokens: List<String>)
    fun unpublish(tokens: List<String>)
    fun enable(tokens: List<String>)
    fun updatePinned(items: List<DesiredFavorite>): Boolean
    fun publish(items: List<DesiredFavorite>): Boolean
}

internal class FrameworkFavoriteShortcuts(private val context: Context) : FavoriteShortcutPublisher {
    private val manager get() = requireNotNull(context.getSystemService(ShortcutManager::class.java))
    private val activity = ComponentName(context, MainActivity::class.java)

    override fun snapshot(): FavoriteLauncherState {
        val shortcuts = manager.getShortcuts(ShortcutManager.FLAG_MATCH_DYNAMIC or ShortcutManager.FLAG_MATCH_PINNED or
            ShortcutManager.FLAG_MATCH_MANIFEST).filter { it.activity == activity }
        val others = shortcuts.count { it.isDeclaredInManifest || (it.isDynamic && !FavoriteShortcutIntent.isToken(it.id)) }
        val published = shortcuts.filter { !it.isImmutable && FavoriteShortcutIntent.isToken(it.id) }.map {
            PublishedFavorite(it.id, it.shortLabel?.toString().orEmpty(), it.rank, it.isDynamic, it.isPinned, it.isEnabled)
        }
        return FavoriteLauncherState((manager.maxShortcutCountPerActivity - others).coerceAtLeast(0), published)
    }

    override fun disable(tokens: List<String>) = manager.disableShortcuts(tokens)
    override fun unpublish(tokens: List<String>) = manager.removeDynamicShortcuts(tokens)
    override fun enable(tokens: List<String>) = manager.enableShortcuts(tokens)
    override fun updatePinned(items: List<DesiredFavorite>) = manager.updateShortcuts(items.map(::shortcut))
    override fun publish(items: List<DesiredFavorite>) = manager.addDynamicShortcuts(items.map(::shortcut))

    private fun shortcut(value: DesiredFavorite) = ShortcutInfo.Builder(context, value.token).setActivity(activity)
        .setShortLabel(value.label).setRank(value.rank).setIcon(Icon.createWithResource(context, R.mipmap.ic_launcher))
        .setIntent(FavoriteShortcutIntent.create(context, value.token)).build()
}
