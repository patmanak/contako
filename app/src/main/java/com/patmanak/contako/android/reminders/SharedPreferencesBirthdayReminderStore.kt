package com.patmanak.contako.android.reminders

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import com.patmanak.contako.domain.policy.BirthdayReminderRule
import com.patmanak.contako.domain.policy.BirthdayReminderRuleCodec
import java.time.DateTimeException
import java.time.LocalDate
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** SharedPreferences-backed store. Run bookkeeping is written synchronously so a crash does not repeat a notification. */
internal class SharedPreferencesBirthdayReminderStore(context: Context) : BirthdayReminderStore,
    SharedPreferences.OnSharedPreferenceChangeListener {
    private val preferences = context.applicationContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
    private val mutableRules = MutableStateFlow(readRules())
    private val mutableFailure = MutableStateFlow(readFailure())
    override val rules: StateFlow<List<BirthdayReminderRule>> = mutableRules
    override val failure: StateFlow<BirthdayReminderFailure?> = mutableFailure

    init { preferences.registerOnSharedPreferenceChangeListener(this) }

    override fun setRules(rules: List<BirthdayReminderRule>, nowEpochMillis: Long) {
        preferences.edit(commit = true) {
            putString(KEY_RULES, BirthdayReminderRuleCodec.encode(rules))
            putString(KEY_DELIVERED, "")
            putLong(KEY_LAST_CHECK, nowEpochMillis)
            remove(KEY_FAILURE)
        }
    }

    override fun deliveredKeys(): Set<String> = preferences.getString(KEY_DELIVERED, null).orEmpty()
        .split(DELIMITER).filter(String::isNotEmpty).toSet()

    override fun lastCheckEpochMillis(): Long? = if (preferences.contains(KEY_LAST_CHECK)) {
        preferences.getLong(KEY_LAST_CHECK, 0L)
    } else null

    override fun recordRun(nowEpochMillis: Long, delivered: Collection<String>, minTargetEpochDay: Long) {
        val retained = (deliveredKeys() + delivered).filter { key -> key.targetEpochDay()?.let { it >= minTargetEpochDay } == true }
        preferences.edit(commit = true) {
            putString(KEY_DELIVERED, retained.sorted().joinToString(DELIMITER.toString()))
            putLong(KEY_LAST_CHECK, nowEpochMillis)
        }
    }

    override fun recordFailure(failure: BirthdayReminderFailure?) {
        preferences.edit {
            remove(KEY_FAILURE)
            failure?.let { putString(KEY_FAILURE, it.name) }
        }
    }

    override fun resetDelivery(nowEpochMillis: Long) {
        preferences.edit { putString(KEY_DELIVERED, ""); putLong(KEY_LAST_CHECK, nowEpochMillis); remove(KEY_FAILURE) }
    }

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences, key: String?) {
        when (key) {
            KEY_RULES -> mutableRules.value = readRules()
            KEY_FAILURE -> mutableFailure.value = readFailure()
        }
    }

    private fun readRules() = BirthdayReminderRuleCodec.decode(preferences.getString(KEY_RULES, null))

    private fun readFailure(): BirthdayReminderFailure? = preferences.getString(KEY_FAILURE, null)
        ?.let { stored -> BirthdayReminderFailure.entries.firstOrNull { it.name == stored } }

    /** Delivery keys end with the ISO target date, see [BirthdayReminderRule.deliveryKey]. */
    private fun String.targetEpochDay(): Long? = try {
        LocalDate.parse(substringAfterLast('|', "")).toEpochDay()
    } catch (_: DateTimeException) {
        null
    }

    companion object {
        internal const val PREFERENCES = "birthday_reminders"
        private const val KEY_RULES = "rules"
        private const val KEY_DELIVERED = "delivered"
        private const val KEY_LAST_CHECK = "last_check"
        private const val KEY_FAILURE = "failure"
        private const val DELIMITER = ','
    }
}
