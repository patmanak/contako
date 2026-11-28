package com.patmanak.contako.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.patmanak.contako.R
import com.patmanak.contako.domain.duplicates.*
import com.patmanak.contako.domain.model.CanonicalContact
import com.patmanak.contako.domain.model.ContactValueKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun DuplicateContactsScreen(
    contacts: List<CanonicalContact>,
    preview: DuplicateMergePreview?,
    onPreview: (String, String) -> Unit,
    onConfirm: (DuplicateMergePreview) -> Unit,
    onDismissPreview: () -> Unit,
    modifier: Modifier = Modifier,
    pending: List<PendingDuplicateMerge> = emptyList(),
    onKeepBoth: (String) -> Unit = {},
) {
    var selected by remember(contacts) { mutableStateOf<Pair<Int, String>?>(null) }
    val groups by produceState<List<DuplicateCandidateGroup>?>(null, contacts, pending) {
        value = withContext(Dispatchers.Default) {
            val held = pending.flatMapTo(hashSetOf()) { listOf(it.survivorId, it.otherId) }
            duplicateCandidates(contacts.filterNot { it.id in held })
        }
    }
    val names = remember(contacts) { contacts.associate { it.id to it.resolvedDisplayName } }
    if (preview != null) {
        val result = preview.merged
        val groupsByEmail = remember(preview) { preview.assignments.groupBy({ it.emailValueId }, { preview.groupNames[it.groupId] }) }
        LazyColumn(modifier, contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item {
                Text(stringResource(R.string.duplicates_preview), style = MaterialTheme.typography.titleLarge)
                Text(stringResource(R.string.duplicates_survives, preview.survivor.resolvedDisplayName))
                Text(stringResource(R.string.duplicates_removed, preview.other.resolvedDisplayName))
            }
            item {
                listOf(R.string.field_first_name to result.firstName, R.string.field_last_name to result.lastName,
                    R.string.field_display_name to result.displayName).filter { it.second.isNotBlank() }.forEach { (label, name) ->
                    Text(stringResource(label), style = MaterialTheme.typography.labelLarge)
                    Text(name)
                }
                if (result.isFavorite) Text(stringResource(R.string.contact_favorite))
            }
            items(result.values, key = { it.id }) { value ->
                Column {
                    Text(listOfNotNull(stringResource(conflictValueLabel(value.kind)), value.label).distinct().joinToString(" · "),
                        style = MaterialTheme.typography.labelLarge)
                    when (value.kind) {
                        ContactValueKind.PHOTO, ContactValueKind.LOGO, ContactValueKind.PUBLIC_KEY ->
                            Text(stringResource(R.string.duplicates_included))
                        else -> Text(value.value.ifBlank { value.components.values.joinToString(" · ") },
                            maxLines = 5, overflow = TextOverflow.Ellipsis)
                    }
                    groupsByEmail[value.id]?.filterNotNull()?.sorted()?.joinToString(" · ")?.let { Text(it) }
                }
            }
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = onDismissPreview) { Text(stringResource(android.R.string.cancel)) }
                    Button(onClick = { onConfirm(preview) }) { Text(stringResource(R.string.duplicates_merge)) }
                }
            }
        }
        return
    }
    LazyColumn(modifier, contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        items(pending, key = { "pending-" + it.survivorId }) { intent ->
            Column(Modifier.padding(vertical = 6.dp)) {
                Text(names[intent.survivorId].orEmpty(), style = MaterialTheme.typography.titleMedium)
                Text(stringResource(if (intent.state == DuplicateMergeState.REVIEW_REQUIRED) R.string.duplicates_review
                    else R.string.duplicates_verifying))
                if (intent.state != DuplicateMergeState.RETIRING)
                    TextButton(onClick = { onKeepBoth(intent.survivorId) }) { Text(stringResource(R.string.duplicates_keep_both)) }
            }
        }
        if (groups?.isEmpty() == true && pending.isEmpty()) item { Text(stringResource(R.string.duplicates_none)) }
        groups.orEmpty().forEachIndexed { index, group ->
            item {
                HorizontalDivider()
                Text(stringResource(if (selected?.first == index) R.string.duplicates_choose_other else R.string.duplicates_choose_survivor),
                    Modifier.padding(top = 8.dp), style = MaterialTheme.typography.labelLarge)
            }
            items(group.contacts) { contact ->
                val first = selected?.takeIf { it.first == index }?.second
                TextButton(modifier = Modifier.fillMaxWidth(), onClick = {
                    when (first) {
                        null -> selected = index to contact.id
                        contact.id -> selected = null
                        else -> onPreview(first, contact.id)
                    }
                }) {
                    Column(Modifier.fillMaxWidth()) {
                        Text(if (first == contact.id) stringResource(R.string.duplicates_survives, contact.resolvedDisplayName)
                            else contact.resolvedDisplayName)
                        (contact.valuesOf(ContactValueKind.EMAIL).firstOrNull()?.value ?:
                            contact.valuesOf(ContactValueKind.PHONE).firstOrNull()?.value)?.let {
                            Text(it, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }
    }
}
