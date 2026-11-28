package com.patmanak.contako.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.room.Room
import com.patmanak.contako.R
import com.patmanak.contako.data.local.ContakoDatabase
import com.patmanak.contako.data.local.RoomContactRepository
import com.patmanak.contako.domain.model.CanonicalContact
import com.patmanak.contako.domain.policy.DirectoryFilter
import com.patmanak.contako.domain.repository.SaveResult
import com.patmanak.contako.qa.saveSyntheticUiEvidence
import com.patmanak.contako.ui.theme.ContakoTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Synthetic UI fixtures; the editor journey uses an isolated, in-memory Room database. */
class DirectoryFilterUiDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun savedFavoriteAppearsInTheFilteredDirectoryAndCanBeRemoved() {
        val target = CanonicalContact("synthetic-favorites", "target", displayName = "Amber Fixture")
        val other = CanonicalContact(target.accountId, "other", displayName = "Birch Fixture")
        val owner = ViewModelStore()
        val database = Room.inMemoryDatabaseBuilder(compose.activity.applicationContext, ContakoDatabase::class.java).build()
        try {
            val repository = RoomContactRepository(database)
            runBlocking {
                listOf(target, other).forEach { assertTrue(repository.saveContact(it) is SaveResult.Saved) }
            }
            val model = ViewModelProvider(owner, ContactsViewModel.factory(repository, accountId = target.accountId,
                navigationState = SavedStateHandle()))[ContactsViewModel::class.java]
            val favorite = text(R.string.contact_favorite)
            val edit = text(R.string.contact_edit_action)
            fun waitForCount(count: Int) {
                val label = compose.activity.getString(R.string.directory_result_count, count)
                compose.waitUntil(10_000) {
                    compose.onAllNodes(hasTestTag("directory_result_count") and hasText(label)).fetchSemanticsNodes().isNotEmpty()
                }
            }
            fun toggleFavorite(expected: Boolean) {
                compose.onNodeWithText(target.displayName).performClick()
                compose.onNodeWithContentDescription(edit).performClick()
                val checkbox = compose.onNodeWithText(favorite)
                checkbox.performScrollTo()
                if (expected) checkbox.assertIsOff() else checkbox.assertIsOn()
                checkbox.performClick()
                if (expected) checkbox.assertIsOn() else checkbox.assertIsOff()
                compose.onNodeWithTag(CONTACT_EDITOR_TOP_SAVE_TAG).performClick()
                compose.waitUntil(10_000) {
                    compose.onAllNodes(hasContentDescription(edit)).fetchSemanticsNodes().isNotEmpty() &&
                        compose.onAllNodes(hasContentDescription(favorite)).fetchSemanticsNodes().isNotEmpty() == expected
                }
                assertEquals(expected, runBlocking { repository.getContact(target.accountId, target.id)!!.isFavorite })
                compose.onNodeWithContentDescription(text(R.string.action_back)).performClick()
            }
            compose.setContent { ContakoTheme { Box(Modifier.widthIn(max = 420.dp)) { ContakoApp(model) } } }
            waitForCount(2)
            compose.onNodeWithText(other.displayName).assertIsDisplayed()
            toggleFavorite(true)
            compose.onNodeWithContentDescription(text(R.string.directory_filter)).performClick()
            compose.onNodeWithText(text(R.string.directory_favorites)).assertIsOff().performClick().assertIsOn()
            compose.onNodeWithText(text(R.string.directory_apply_filters)).performClick()
            waitForCount(1)
            compose.onNodeWithText(target.displayName).assertIsDisplayed()
            compose.onNodeWithText(other.displayName).assertDoesNotExist()
            toggleFavorite(false)
            waitForCount(0)
            compose.onNodeWithText(text(R.string.directory_filtered_empty)).assertIsDisplayed()
            compose.onNodeWithContentDescription(compose.activity.getString(R.string.directory_remove_filter,
                text(R.string.directory_favorites))).performClick()
            waitForCount(2)
            compose.onNodeWithTag("directory_active_filters").assertDoesNotExist()
            compose.onNodeWithText(target.displayName).assertIsDisplayed()
            compose.onNodeWithText(other.displayName).assertIsDisplayed()
        } finally {
            try { compose.runOnIdle { owner.clear() } } finally { database.close() }
        }
    }

    @Test fun draftIsSeparateUntilApplyAndCancelDoesNotApply() {
        var draft by mutableStateOf(DirectoryFilter())
        var applied = DirectoryFilter()
        var visible by mutableStateOf(true)
        compose.setContent {
            ContakoTheme {
                if (visible) DirectoryFilterSheet(draft,
                    onDraftChange = { draft = it },
                    onApply = { applied = draft; visible = false },
                    onDismiss = { visible = false })
            }
        }
        compose.onNodeWithText(text(R.string.directory_without_phone)).performClick()
        compose.runOnIdle {
            assertTrue(draft.withoutPhone)
            assertEquals(DirectoryFilter(), applied)
        }
        compose.onNodeWithText(text(R.string.directory_recent_changes)).performClick()
        compose.onNodeWithTag("directory_recent_days").performScrollTo().performTextReplacement("30")
        compose.onNodeWithText(text(R.string.action_cancel)).performClick()
        compose.onNodeWithTag("directory_filter_sheet").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(DirectoryFilter(), applied)
            draft = applied
            visible = true
        }
        compose.onNodeWithText(text(R.string.directory_recent_changes)).performClick()
        compose.onNodeWithTag("directory_recent_days").assertTextContains("7")
        compose.onNodeWithText(text(R.string.directory_recent_changes)).performClick()
        compose.onNodeWithText(text(R.string.directory_without_email)).performClick()
        compose.onNodeWithText(text(R.string.directory_apply_filters)).performClick()
        compose.runOnIdle { assertEquals(DirectoryFilter(withoutEmail = true), applied) }
    }

    @Test fun recentDayCountIsConfigurableAndRejectsInvalidValuesBeforeApply() {
        var draft by mutableStateOf(DirectoryFilter())
        var applied = DirectoryFilter()
        compose.setContent {
            ContakoTheme {
                DirectoryFilterSheet(draft, onDraftChange = { draft = it },
                    onApply = { applied = draft }, onDismiss = {})
            }
        }
        assertEquals(6, compose.onAllNodesWithTag("directory_filter_option").fetchSemanticsNodes().size)
        compose.onNodeWithTag("directory_recent_days").assertDoesNotExist()
        compose.onNodeWithText(text(R.string.directory_recent_changes)).performClick()
        listOf("", "0", "2147483648").forEach { invalid ->
            compose.onNodeWithTag("directory_recent_days").performScrollTo().performTextReplacement(invalid)
            compose.onNodeWithText(text(R.string.directory_apply_filters)).assertIsNotEnabled()
            compose.runOnIdle { assertEquals(DirectoryFilter(), applied) }
        }
        compose.onNodeWithTag("directory_recent_days").performTextReplacement("30")
        compose.onNodeWithText(text(R.string.directory_apply_filters)).assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(DirectoryFilter(recentChanges = true, recentDays = 30), applied) }
    }

    @Test fun draggingToTheTopAndEditingDaysKeepsTheSheetAndActionsReachable() {
        var draft by mutableStateOf(DirectoryFilter(recentChanges = true, recentDays = 30))
        var applied = DirectoryFilter()
        compose.setContent { ContakoTheme {
            DirectoryFilterSheet(draft, onDraftChange = { draft = it }, onApply = { applied = draft }, onDismiss = {})
        } }
        compose.waitForIdle()
        val before = compose.onNodeWithTag("directory_filter_sheet").fetchSemanticsNode().boundsInRoot
        repeat(3) {
            compose.onNodeWithTag("directory_filter_handle", useUnmergedTree = true).performTouchInput {
                swipe(start = center, end = Offset(center.x, center.y - 300f), durationMillis = 400)
            }
        }
        compose.waitForIdle()
        val after = compose.onNodeWithTag("directory_filter_sheet").fetchSemanticsNode().boundsInRoot
        assertEquals(before.top, after.top, 2f)
        assertEquals(before.bottom, after.bottom, 2f)
        compose.onNodeWithText(text(R.string.directory_filter)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.directory_apply_filters)).assertIsDisplayed()
        saveSyntheticUiEvidence("filters-expanded")
        compose.onNodeWithTag("directory_recent_days").performScrollTo().performClick().performTextReplacement("14")
        compose.onNodeWithText(text(R.string.directory_apply_filters)).assertIsDisplayed()
        saveSyntheticUiEvidence("filters-keyboard")
        compose.onNodeWithTag("directory_recent_days").performImeAction()
        compose.onNodeWithText(text(R.string.directory_apply_filters)).performClick()
        compose.runOnIdle { assertEquals(14, applied.recentDays) }
    }

    @Test fun removingOneChipAndClearingSearchKeepOtherCriteriaSeparate() {
        var filter by mutableStateOf(DirectoryFilter(withoutPhone = true, withoutEmail = true))
        var clearFilters = 0
        var clearSearch = 0
        compose.setContent {
            ContakoTheme {
                Column {
                    DirectoryFilterSummary(filter, resultCount = 0, onFilterChange = { filter = it })
                    FilteredDirectoryEmpty(true, true, onClearFilters = { clearFilters++ },
                        onClearQuery = { clearSearch++ })
                }
            }
        }
        compose.onNodeWithTag("directory_result_count").assertIsDisplayed()
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.directory_remove_filter,
            text(R.string.directory_without_phone))).performClick()
        compose.runOnIdle { assertEquals(DirectoryFilter(withoutEmail = true), filter) }
        compose.onNodeWithText(text(R.string.directory_search_clear)).performClick()
        compose.runOnIdle { assertEquals(1, clearSearch); assertEquals(0, clearFilters) }
        compose.onNodeWithText(text(R.string.directory_clear_filters)).performClick()
        compose.runOnIdle { assertEquals(1, clearFilters); assertEquals(1, clearSearch) }
    }

    @Test fun localReadFailureOffersRetryWithoutShowingAnEmptyResult() {
        var retries = 0
        compose.setContent { ContakoTheme { DirectoryReadStatus(failed = true, onRetry = { retries++ }) } }
        compose.onNodeWithText(text(R.string.directory_read_failed)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.directory_filtered_empty)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.directory_retry_read)).performClick()
        compose.runOnIdle { assertEquals(1, retries) }
    }

    @Test fun recentChipDisplaysTheChosenDurationAndCanBeRemoved() {
        var filter by mutableStateOf(DirectoryFilter(recentChanges = true, recentDays = 30))
        compose.setContent { ContakoTheme {
            DirectoryFilterSummary(filter, resultCount = 2, onFilterChange = { filter = it })
        } }
        val label = compose.activity.resources.getQuantityString(R.plurals.directory_recent_window, 30, 30)
        compose.onNodeWithText(label).assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(DirectoryFilter(recentDays = 30), filter) }
        compose.onNodeWithTag("directory_active_filters").assertDoesNotExist()
    }

    private fun text(id: Int) = compose.activity.getString(id)

    @Test fun aliasOnlyOptionAppliesAndItsChipCanBeRemovedIndependently() {
        var draft by mutableStateOf(DirectoryFilter(withoutPhone = true))
        var applied by mutableStateOf(DirectoryFilter(withoutPhone = true))
        var open by mutableStateOf(true)
        compose.setContent { ContakoTheme {
            if (open) DirectoryFilterSheet(draft, onDraftChange = { draft = it },
                onApply = { applied = draft; open = false }, onDismiss = { open = false })
            else DirectoryFilterSummary(applied, 1, onFilterChange = { applied = it })
        } }
        compose.onNodeWithText(text(R.string.directory_hide_alias_only)).performScrollTo().performClick()
        compose.runOnIdle { assertTrue(draft.hideAliasOnly); assertFalse(applied.hideAliasOnly) }
        compose.onNodeWithText(text(R.string.directory_apply_filters)).performClick()
        compose.runOnIdle { assertEquals(DirectoryFilter(withoutPhone = true, hideAliasOnly = true), applied) }
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.directory_remove_filter,
            text(R.string.directory_hide_alias_only))).performScrollTo().performClick()
        compose.runOnIdle { assertEquals(DirectoryFilter(withoutPhone = true), applied) }
    }
}
