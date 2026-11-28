package com.patmanak.contako.ui

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.patmanak.contako.R
import com.patmanak.contako.data.local.buildDuplicateMergePreview
import com.patmanak.contako.domain.duplicates.DuplicateMergePreview
import com.patmanak.contako.domain.model.CanonicalContact
import com.patmanak.contako.domain.model.ContactValue
import com.patmanak.contako.domain.model.ContactValueKind
import com.patmanak.contako.ui.theme.ContakoTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class DuplicateContactsScreenDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun choosingTwoContactsShowsTheMergedFieldsBeforeAnyConfirmation() {
        val shared = ContactValue("email", ContactValueKind.EMAIL, "fixture@example.test", order = 0)
        val left = CanonicalContact("scope", "keep", displayName = "Alpha Fixture", values = listOf(shared))
        val right = CanonicalContact("scope", "other", displayName = "Beta Fixture", values = listOf(shared,
            ContactValue("note", ContactValueKind.NOTE, "Synthetic note", order = 0)), isFavorite = true)
        val contacts = listOf(left, right)
        var confirmed = 0
        val mergeText = compose.activity.getString(R.string.duplicates_merge)
        compose.setContent {
            var preview by remember { mutableStateOf<DuplicateMergePreview?>(null) }
            ContakoTheme {
                DuplicateContactsScreen(contacts, preview, onPreview = { keep, source ->
                    preview = buildDuplicateMergePreview(contacts.single { it.id == keep }, contacts.single { it.id == source },
                        emptySet(), emptySet(), emptyMap())
                }, onConfirm = { confirmed++ }, onDismissPreview = { preview = null })
            }
        }
        compose.waitUntil(10_000) { compose.onAllNodesWithText("Alpha Fixture").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Alpha Fixture").performClick()
        compose.onNodeWithText("Beta Fixture").performClick()
        compose.onNodeWithText(compose.activity.getString(R.string.duplicates_preview)).assertIsDisplayed()
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("Synthetic note"))
        compose.onNodeWithText("Synthetic note").assertIsDisplayed()
        compose.runOnIdle { assertEquals(0, confirmed) }
        compose.onNode(hasScrollAction()).performScrollToNode(hasText(mergeText))
        compose.onNodeWithText(mergeText).performClick()
        compose.runOnIdle { assertEquals(1, confirmed) }
    }
}
