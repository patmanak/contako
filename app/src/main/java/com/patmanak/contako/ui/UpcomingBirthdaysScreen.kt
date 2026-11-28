package com.patmanak.contako.ui

import android.text.format.DateFormat
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.patmanak.contako.R
import com.patmanak.contako.domain.policy.UpcomingBirthday
import com.patmanak.contako.ui.components.InfoCard
import com.patmanak.contako.ui.components.SecondaryButton
import java.text.Collator
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Account-menu page listing contacts by their next birthday. It is read-only and never starts sync or provider work. */
@Composable
internal fun UpcomingBirthdaysScreen(
    viewModel: ContactsViewModel,
    state: ContactsUiState,
    onOpenReminders: (() -> Unit)? = null,
) {
    val upcoming by viewModel.upcomingBirthdays.collectAsState()
    UpcomingBirthdaysContent(
        upcoming = upcoming,
        loading = state.directoryLoading,
        readFailed = state.directoryReadFailed,
        onOpen = viewModel::openUpcomingBirthday,
        onRetry = viewModel::retryDirectoryRead,
        onOpenReminders = onOpenReminders,
    )
}

@Composable
internal fun UpcomingBirthdaysContent(
    upcoming: List<UpcomingBirthday>,
    loading: Boolean,
    readFailed: Boolean,
    onOpen: (String) -> Unit,
    onRetry: () -> Unit,
    onOpenReminders: (() -> Unit)? = null,
) {
    if (loading || readFailed) {
        DirectoryReadStatus(failed = readFailed, onRetry = onRetry)
        return
    }
    val locale = LocalConfiguration.current.locales[0]
    val entries = remember(upcoming, locale) {
        // The policy has already ordered by day. Only same-day ties need the device locale.
        val collator = Collator.getInstance(locale)
        upcoming.sortedWith(compareBy<UpcomingBirthday> { it.daysUntil }.thenBy(collator) { it.displayName })
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize().testTag("upcoming_birthdays"),
        contentPadding = PaddingValues(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (onOpenReminders != null) {
            item {
                SecondaryButton(stringResource(R.string.settings_birthday_reminders), onOpenReminders,
                    modifier = Modifier.fillMaxWidth())
            }
        }
        if (entries.isEmpty()) {
            item {
                InfoCard(stringResource(R.string.birthdays_empty_title)) {
                    Text(stringResource(R.string.birthdays_empty_body))
                }
            }
        } else {
            items(entries, key = UpcomingBirthday::contactId) { birthday ->
                UpcomingBirthdayRow(birthday, locale, onOpen)
            }
        }
    }
}

@Composable
private fun UpcomingBirthdayRow(birthday: UpcomingBirthday, locale: Locale, onOpen: (String) -> Unit) {
    // Weekday and day without a year, matching how the contact detail presents a birthday.
    val date = remember(birthday.occurrence, locale) {
        birthday.occurrence.format(
            DateTimeFormatter.ofPattern(DateFormat.getBestDateTimePattern(locale, "EEEE MMMMd"), locale),
        )
    }
    val remaining = when (birthday.daysUntil) {
        0 -> stringResource(R.string.birthday_today)
        1 -> stringResource(R.string.birthday_tomorrow)
        else -> pluralStringResource(R.plurals.birthday_in_days, birthday.daysUntil, birthday.daysUntil)
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .clickable(role = Role.Button) { onOpen(birthday.contactId) }
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Default.DateRange, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
        Column(Modifier.weight(1f).padding(start = 16.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(birthday.displayName, style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(remaining, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
            Text(date, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            birthday.age?.let { age ->
                Text(stringResource(R.string.birthday_turns_age, age), style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
