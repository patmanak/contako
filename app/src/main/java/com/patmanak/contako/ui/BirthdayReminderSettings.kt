package com.patmanak.contako.ui

import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.annotation.StringRes
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.patmanak.contako.R
import com.patmanak.contako.android.reminders.BirthdayReminderAccess
import com.patmanak.contako.android.reminders.BirthdayReminderFailure
import com.patmanak.contako.android.reminders.BirthdayReminderStore
import com.patmanak.contako.domain.policy.BirthdayReminderRule
import com.patmanak.contako.ui.components.InfoCard
import com.patmanak.contako.ui.components.PrimaryButton
import com.patmanak.contako.ui.components.StatusLabel

/** What the settings page shows and may do. The Activity supplies the Android facts and permission flows. */
class BirthdayReminderHost(
    val rules: List<BirthdayReminderRule>,
    val failure: BirthdayReminderFailure?,
    val notificationsAllowed: Boolean,
    val exactAlarmsAllowed: Boolean,
    val onRulesChange: (List<BirthdayReminderRule>) -> Unit,
    val onRequestNotifications: () -> Unit,
    val onOpenNotificationSettings: () -> Unit,
    val onRequestExactAlarms: () -> Unit,
)

/** Collects the store and re-reads the Android access facts whenever [activity] resumes. */
@Composable
internal fun rememberBirthdayReminderHost(
    activity: ComponentActivity,
    store: BirthdayReminderStore,
    setRules: (List<BirthdayReminderRule>) -> Unit,
): BirthdayReminderHost {
    val rules by store.rules.collectAsState()
    val failure by store.failure.collectAsState()
    var accessRevision by remember { mutableIntStateOf(0) }
    DisposableEffect(activity) {
        // A permission dialog or a system settings page changes the facts while this composition is paused.
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) accessRevision++ }
        activity.lifecycle.addObserver(observer)
        onDispose { activity.lifecycle.removeObserver(observer) }
    }
    val access = remember(accessRevision) { BirthdayReminderAccess.read(activity) }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        accessRevision++
    }
    return BirthdayReminderHost(
        rules = rules,
        failure = failure,
        notificationsAllowed = access.notificationsAllowed,
        exactAlarmsAllowed = access.exactAlarmsAllowed,
        onRulesChange = setRules,
        onRequestNotifications = { BirthdayReminderAccess.requestNotifications(activity, permissionLauncher::launch) },
        onOpenNotificationSettings = { BirthdayReminderAccess.notificationSettings(activity) },
        onRequestExactAlarms = { BirthdayReminderAccess.requestExactAlarms(activity) },
    )
}

/** Entry on the Settings screen that opens the reminder rules page. */
@Composable
internal fun BirthdayReminderSettingsEntry(onOpen: () -> Unit) {
    ListItem(
        headlineContent = { Text(stringResource(R.string.settings_birthday_reminders)) },
        leadingContent = { Icon(Icons.Default.Notifications, contentDescription = null) },
        trailingContent = { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null) },
        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).testTag("birthday_reminder_settings_entry")
            .clickable(role = Role.Button, onClick = onOpen),
    )
}

@Composable
internal fun BirthdayReminderSettings(host: BirthdayReminderHost) {
    var showAdd by rememberSaveable { mutableStateOf(false) }
    LazyColumn(
        modifier = Modifier.fillMaxSize().testTag("birthday_reminder_settings"),
        contentPadding = PaddingValues(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            ReminderAccessRow(
                allowed = host.notificationsAllowed,
                allowedText = R.string.birthday_reminder_notifications_on,
                problemText = R.string.birthday_reminder_notifications_off,
                actionText = R.string.birthday_reminder_allow_notifications,
                onAction = host.onRequestNotifications,
            )
        }
        item {
            ReminderAccessRow(
                allowed = host.exactAlarmsAllowed,
                allowedText = R.string.birthday_reminder_exact_on,
                problemText = R.string.birthday_reminder_exact_off,
                actionText = R.string.birthday_reminder_allow_exact,
                onAction = host.onRequestExactAlarms,
            )
        }
        if (host.failure != null) {
            item {
                InfoCard(stringResource(R.string.birthday_reminder_failed)) {
                    TextButton(onClick = host.onOpenNotificationSettings) {
                        Text(stringResource(R.string.birthday_reminder_notification_settings))
                    }
                }
            }
        }
        if (host.rules.isEmpty()) {
            item {
                InfoCard(stringResource(R.string.birthday_reminders_empty_title)) {
                    Text(stringResource(R.string.birthday_reminders_empty_body))
                }
            }
        }
        items(host.rules, key = BirthdayReminderRule::identity) { rule ->
            ReminderRuleRow(rule, onRemove = { host.onRulesChange(host.rules - rule) })
        }
        item {
            PrimaryButton(stringResource(R.string.birthday_reminder_add), onClick = { showAdd = true },
                modifier = Modifier.fillMaxWidth())
        }
    }
    if (showAdd) {
        BirthdayReminderDialog(
            existing = host.rules,
            onDismiss = { showAdd = false },
            onSave = { rule ->
                host.onRulesChange(host.rules + rule)
                showAdd = false
            },
        )
    }
}

@Composable
private fun ReminderAccessRow(
    allowed: Boolean,
    @StringRes allowedText: Int,
    @StringRes problemText: Int,
    @StringRes actionText: Int,
    onAction: () -> Unit,
) {
    if (allowed) {
        StatusLabel(Icons.Default.Check, stringResource(allowedText), Modifier.heightIn(min = 48.dp))
    } else {
        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Default.Warning, contentDescription = null, tint = MaterialTheme.colorScheme.error)
            Text(stringResource(problemText), modifier = Modifier.weight(1f).padding(start = 16.dp),
                style = MaterialTheme.typography.bodyMedium)
            TextButton(onClick = onAction) { Text(stringResource(actionText)) }
        }
    }
}

@Composable
private fun ReminderRuleRow(rule: BirthdayReminderRule, onRemove: () -> Unit) {
    val days = if (rule.daysBefore == 0) stringResource(R.string.birthday_reminder_on_the_day)
        else pluralStringResource(R.plurals.birthday_reminder_days_before, rule.daysBefore, rule.daysBefore)
    // Shown in 24-hour form to match the clock in the dialog.
    val time = remember(rule) { "%02d:%02d".format(rule.hour, rule.minute) }
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("$days, $time", modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
        IconButton(onClick = onRemove) {
            Icon(Icons.Default.Delete, contentDescription = stringResource(R.string.birthday_reminder_remove))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BirthdayReminderDialog(
    existing: List<BirthdayReminderRule>,
    onDismiss: () -> Unit,
    onSave: (BirthdayReminderRule) -> Unit,
) {
    var daysText by rememberSaveable { mutableStateOf("0") }
    // Always 24-hour: the dial then offers the inner 1-12 and outer 13-00 rings instead of AM/PM,
    // so a time such as 23:55 can be picked as such whatever the device's hour format is.
    val time = rememberTimePickerState(initialHour = 9, initialMinute = 0, is24Hour = true)
    val candidate = daysText.toIntOrNull()?.let { reminderRule(it, time.hour, time.minute) }
    val problem = when {
        candidate == null -> R.string.birthday_reminder_days_before_invalid
        candidate in existing -> R.string.birthday_reminder_duplicate
        else -> null
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.birthday_reminder_add)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = daysText,
                    onValueChange = { daysText = it.filter(Char::isDigit).take(3) },
                    label = { Text(stringResource(R.string.birthday_reminder_days_before_label)) },
                    supportingText = { problem?.let { Text(stringResource(it)) } },
                    isError = problem != null,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth().testTag("birthday_reminder_days"),
                )
                Text(stringResource(R.string.birthday_reminder_time_label), style = MaterialTheme.typography.labelLarge)
                TimePicker(state = time)
            }
        },
        confirmButton = {
            TextButton(onClick = { candidate?.let(onSave) }, enabled = problem == null) {
                Text(stringResource(R.string.action_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}

private val BirthdayReminderRule.identity: String
    get() = "$daysBefore:$hour:$minute"

/** The dialog's draft; null while the entered number is out of range. */
private fun reminderRule(daysBefore: Int, hour: Int, minute: Int): BirthdayReminderRule? = try {
    BirthdayReminderRule(daysBefore, hour, minute)
} catch (_: IllegalArgumentException) {
    null
}
