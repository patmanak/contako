package com.patmanak.contako.ui

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import com.patmanak.contako.R
import com.patmanak.contako.domain.policy.BirthdayReminderRule
import com.patmanak.contako.ui.theme.ContakoTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** Presentation only: no repository, Android account, provider or Proton access. */
class BirthdayReminderSettingsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun aRuleCanBeAddedAndRemoved() {
        var rules by mutableStateOf(listOf(BirthdayReminderRule(3, 18, 30)))
        compose.setContent {
            ContakoTheme { BirthdayReminderSettings(host(rules) { rules = it }) }
        }
        compose.onNodeWithText(daysBefore(3), substring = true).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.birthday_reminders_empty_title)).assertDoesNotExist()

        compose.onNodeWithText(text(R.string.birthday_reminder_add)).performClick()
        // The clock is always 24-hour: two rings instead of an AM/PM selector.
        compose.onNodeWithText("AM").assertDoesNotExist()
        compose.onNodeWithText("PM").assertDoesNotExist()
        compose.onNodeWithText("13").assertIsDisplayed()
        compose.onNodeWithTag("birthday_reminder_days").assertTextContains("0")
        compose.onNodeWithText(text(R.string.action_save)).performClick()
        compose.runOnIdle {
            assertEquals(listOf(BirthdayReminderRule(3, 18, 30), BirthdayReminderRule(0, 9, 0)), rules)
        }

        compose.onAllNodesWithContentDescription(text(R.string.birthday_reminder_remove))[0].performClick()
        compose.runOnIdle { assertEquals(listOf(BirthdayReminderRule(0, 9, 0)), rules) }
    }

    @Test fun invalidOrDuplicateDraftsCannotBeSaved() {
        compose.setContent {
            ContakoTheme { BirthdayReminderSettings(host(listOf(BirthdayReminderRule(0, 9, 0))) {}) }
        }
        compose.onNodeWithText(text(R.string.birthday_reminder_add)).performClick()
        compose.onNodeWithText(text(R.string.birthday_reminder_duplicate)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.action_save)).assertIsNotEnabled()

        compose.onNodeWithTag("birthday_reminder_days").performScrollTo().performTextReplacement("400")
        compose.onNodeWithText(text(R.string.birthday_reminder_days_before_invalid)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.action_save)).assertIsNotEnabled()

        compose.onNodeWithTag("birthday_reminder_days").performTextReplacement("2")
        compose.onNodeWithText(text(R.string.birthday_reminder_days_before_invalid)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.action_save)).assertIsEnabled()
    }

    @Test fun missingAccessIsExplainedWithAnActionAndAnEmptyListWithAHint() {
        var exactRequests = 0
        compose.setContent {
            ContakoTheme {
                BirthdayReminderSettings(BirthdayReminderHost(emptyList(), null,
                    notificationsAllowed = false, exactAlarmsAllowed = false,
                    onRulesChange = {}, onRequestNotifications = {}, onOpenNotificationSettings = {},
                    onRequestExactAlarms = { exactRequests++ }))
            }
        }
        compose.onNodeWithText(text(R.string.birthday_reminder_notifications_off)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.birthday_reminder_notifications_on)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.birthday_reminder_exact_off)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.birthday_reminders_empty_title)).assertIsDisplayed()

        compose.onNodeWithText(text(R.string.birthday_reminder_allow_exact)).performScrollTo().performClick()
        compose.runOnIdle { assertEquals(1, exactRequests) }
    }

    private fun host(rules: List<BirthdayReminderRule>, onChange: (List<BirthdayReminderRule>) -> Unit) =
        BirthdayReminderHost(rules, null, notificationsAllowed = true, exactAlarmsAllowed = true,
            onRulesChange = onChange, onRequestNotifications = {}, onOpenNotificationSettings = {}, onRequestExactAlarms = {})

    private fun daysBefore(days: Int) =
        compose.activity.resources.getQuantityString(R.plurals.birthday_reminder_days_before, days, days)

    private fun text(id: Int) = compose.activity.getString(id)
}
