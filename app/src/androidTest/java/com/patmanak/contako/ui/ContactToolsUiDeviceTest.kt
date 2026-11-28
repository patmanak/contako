package com.patmanak.contako.ui

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.patmanak.contako.R
import com.patmanak.contako.data.local.ContakoDatabase
import com.patmanak.contako.data.local.RoomContactRepository
import com.patmanak.contako.domain.model.CanonicalContact
import com.patmanak.contako.domain.model.ContactValue
import com.patmanak.contako.domain.model.ContactValueKind
import com.patmanak.contako.ui.theme.ContakoTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ContactToolsUiDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun directoryOpensFileSelectionAndSelectiveShareWithQrAndOversizeFallback() {
        val database = Room.inMemoryDatabaseBuilder(compose.activity, ContakoDatabase::class.java).build()
        val repository = RoomContactRepository(database)
        val owner = object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }
        val firstEmail = "one@example.invalid"
        val secondEmail = "two@example.invalid"
        val first = CanonicalContact("fixture-owner", "first", displayName = "Alpha fixture", values = listOf(
            ContactValue("email-1", ContactValueKind.EMAIL, firstEmail, order = 0),
            ContactValue("email-2", ContactValueKind.EMAIL, secondEmail, order = 1),
            ContactValue("long-note", ContactValueKind.NOTE, "a".repeat(3500), order = 0),
        ))
        val second = CanonicalContact("fixture-owner", "second", displayName = "Beta fixture")
        val toggleable = SemanticsMatcher.keyIsDefined(SemanticsProperties.ToggleableState)
        fun toggle(label: String) = compose.onNode(hasText(label) and toggleable)
        fun label(resource: Int, vararg args: Any) = compose.activity.getString(resource, *args)
        fun waitFor(matcher: SemanticsMatcher) = compose.waitUntil(10_000) {
            compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()
        }
        var mounted by mutableStateOf(true)
        try {
            runBlocking {
                repository.saveContact(first)
                repository.saveContact(second)
            }
            val model = ViewModelProvider(owner, ContactsViewModel.factory(repository, accountId = first.accountId,
                navigationState = SavedStateHandle()))[ContactsViewModel::class.java]
            compose.setContent { if (mounted) ContakoTheme { ContakoApp(model) } }
            waitFor(hasText(first.displayName) and hasClickAction())
            compose.onNodeWithContentDescription(label(R.string.contact_tools)).performClick()
            compose.onNodeWithText(label(R.string.contact_files_title)).performClick()
            compose.onNodeWithText(label(R.string.contact_files_import)).assertIsDisplayed()
            val export = hasText(label(R.string.contact_files_export)) and isEnabled()
            waitFor(export)
            compose.onNode(export).performClick()
            toggle(second.displayName).assertIsOn().performClick().assertIsOff()
            compose.onNodeWithText(label(R.string.contact_files_confirm_export, 1)).assertIsEnabled()
            compose.onNodeWithText(label(R.string.action_cancel)).performClick()
            compose.onNodeWithContentDescription(label(R.string.action_back)).performClick()

            compose.onNode(hasText(first.displayName) and hasClickAction()).performClick()
            compose.onNodeWithContentDescription(label(R.string.contact_more_actions)).performClick()
            compose.onNodeWithText(label(R.string.contact_share_title)).performClick()
            waitFor(hasText(firstEmail) and toggleable)
            toggle(firstEmail).assertIsOn().performClick().assertIsOff()
            toggle(secondEmail).assertIsOn()
            val qr = label(R.string.contact_share_qr)
            compose.onNodeWithText(qr).performClick()
            val image = androidx.compose.ui.test.hasContentDescription(qr)
            waitFor(image)
            compose.onNode(image).assertIsDisplayed()
            compose.onNodeWithText(label(R.string.action_back)).performClick()
            toggle(firstEmail).assertIsOff()
            toggle(label(R.string.field_note)).assertIsOff().performClick()
            compose.onNodeWithText(qr).performClick()
            waitFor(hasText(label(R.string.contact_share_too_large)))
            compose.onNodeWithText(label(R.string.contact_share_file)).assertIsEnabled()
            val stored = runBlocking { requireNotNull(repository.getContact(first.accountId, first.id)) }
            assertEquals(listOf(firstEmail, secondEmail), stored.valuesOf(ContactValueKind.EMAIL).map(ContactValue::value))
            assertEquals(3500, stored.valuesOf(ContactValueKind.NOTE).single().value.length)
        } finally {
            compose.runOnUiThread {
                mounted = false
                owner.viewModelStore.clear()
            }
            compose.waitForIdle()
            database.close()
        }
    }
}
