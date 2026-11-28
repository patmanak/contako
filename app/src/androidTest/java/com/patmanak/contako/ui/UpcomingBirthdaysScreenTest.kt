package com.patmanak.contako.ui

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.patmanak.contako.R
import com.patmanak.contako.domain.policy.BirthdayDate
import com.patmanak.contako.domain.policy.UpcomingBirthday
import com.patmanak.contako.ui.theme.ContakoTheme
import java.time.LocalDate
import java.time.MonthDay
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** Presentation only: no repository, Android account, provider or Proton access. */
class UpcomingBirthdaysScreenTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun listsBirthdaysByRemainingDaysAndOpensTheChosenContact() {
        var opened: String? = null
        compose.setContent {
            ContakoTheme {
                UpcomingBirthdaysContent(
                    upcoming = listOf(birthday("later", "Example Later", 3, null), birthday("today", "Example Today", 0, 26)),
                    loading = false,
                    readFailed = false,
                    onOpen = { opened = it },
                    onRetry = {},
                )
            }
        }

        compose.onNodeWithText("Example Today").assertIsDisplayed()
        compose.onNodeWithText(text(R.string.birthday_today)).assertIsDisplayed()
        compose.onNodeWithText("Example Later").assertIsDisplayed()
        // Only the entry with a stored year shows an age.
        compose.onAllNodesWithText(compose.activity.getString(R.string.birthday_turns_age, 26), useUnmergedTree = true).assertCountEquals(1)

        compose.onNodeWithText("Example Today").performClick()
        compose.runOnIdle { assertEquals("today", opened) }
    }

    @Test fun emptyLoadingAndFailedReadsAreDistinctStates() {
        var state by mutableIntStateOf(0)
        var retries = 0
        compose.setContent {
            ContakoTheme {
                when (state) {
                    0 -> UpcomingBirthdaysContent(emptyList(), loading = false, readFailed = false, onOpen = {}, onRetry = {})
                    1 -> UpcomingBirthdaysContent(emptyList(), loading = true, readFailed = false, onOpen = {}, onRetry = {})
                    else -> UpcomingBirthdaysContent(emptyList(), loading = false, readFailed = true, onOpen = {}, onRetry = { retries++ })
                }
            }
        }

        compose.onNodeWithText(text(R.string.birthdays_empty_title)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.directory_read_failed)).assertDoesNotExist()
        compose.runOnIdle { state = 1 }
        compose.onNodeWithContentDescription(text(R.string.directory_loading)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.birthdays_empty_title)).assertDoesNotExist()
        compose.runOnIdle { state = 2 }
        compose.onNodeWithText(text(R.string.directory_read_failed)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.birthdays_empty_title)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.directory_retry_read)).performClick()
        compose.runOnIdle { assertEquals(1, retries) }
    }

    private fun birthday(id: String, name: String, daysUntil: Long, age: Int?) = UpcomingBirthday(
        contactId = id,
        displayName = name,
        birthday = BirthdayDate(MonthDay.of(1, 2), age?.let { 2000 }),
        occurrence = LocalDate.of(2026, 1, 2).plusDays(daysUntil),
        daysUntil = daysUntil.toInt(),
        age = age,
    )

    private fun text(id: Int) = compose.activity.getString(id)
}
