package com.patmanak.contako.android.shortcuts

import android.content.SharedPreferences

/** Private launcher-token to canonical-ID index. No label, address or contact value is persisted here. */
internal class FavoriteShortcutBindings(private val preferences: SharedPreferences) {
    private val ownerKey = "scope"
    fun owner(): String? = preferences.getString(ownerKey, null)

    fun forOwner(owner: String): Map<String, String> = if (owner() != owner) emptyMap() else
        preferences.all.mapNotNull { (key, value) ->
            if (FavoriteShortcutIntent.isToken(key) && value is String) key to value else null
        }.toMap()

    fun save(owner: String?, bindings: Map<String, String>) {
        val editor = preferences.edit().clear()
        if (owner != null) editor.putString(ownerKey, owner)
        bindings.forEach { (token, localId) -> editor.putString(token, localId) }
        check(editor.commit())
    }
}
