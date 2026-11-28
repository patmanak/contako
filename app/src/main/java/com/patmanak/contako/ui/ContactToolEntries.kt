package com.patmanak.contako.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.patmanak.contako.R
import com.patmanak.contako.domain.duplicates.DuplicateMergePreview
import com.patmanak.contako.domain.model.CanonicalContact
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun ContactToolsMenu(open: (SecondaryDestination) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { expanded = true }) {
            Icon(Icons.Default.MoreVert, contentDescription = stringResource(R.string.contact_tools))
        }
        DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(text = { Text(stringResource(R.string.contact_files_title)) },
                onClick = { expanded = false; open(SecondaryDestination.CONTACT_FILES) })
            DropdownMenuItem(text = { Text(stringResource(R.string.duplicates_title)) },
                onClick = { expanded = false; open(SecondaryDestination.DUPLICATES) })
        }
    }
}

@Composable
internal fun ContactShareEntry(id: String, tools: ContactTools, dismiss: () -> Unit) {
    var source by remember(id, tools) { mutableStateOf<CanonicalContact?>(null) }
    var failed by remember(id, tools) { mutableStateOf(false) }
    LaunchedEffect(id, tools) {
        try { source = tools.contact(id) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { failed = true }
    }
    source?.let { ContactShareDialog(it, dismiss) }
    if (failed) AlertDialog(onDismissRequest = dismiss, text = { Text(stringResource(R.string.contact_share_unavailable)) },
        confirmButton = { TextButton(onClick = dismiss) { Text(stringResource(android.R.string.ok)) } })
}

@Composable
internal fun DuplicateContactsEntry(viewModel: ContactsViewModel) {
    val tools = viewModel.contactTools
    val contacts by viewModel.toolDirectory.collectAsState(null)
    val pending by tools.pendingMerges.collectAsState(emptyList())
    var preview by remember(tools) { mutableStateOf<DuplicateMergePreview?>(null) }
    var failed by remember(tools) { mutableStateOf(false) }
    var busy by remember(tools) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    fun runAction(action: suspend () -> Boolean) {
        if (busy) return
        busy = true
        failed = false
        scope.launch {
            try { failed = !action() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { failed = true }
            finally { busy = false }
        }
    }
    Column(Modifier.fillMaxSize()) {
        if (busy || contacts == null) LinearProgressIndicator()
        if (failed) Text(stringResource(R.string.contact_tools_changed))
        contacts?.let { list ->
            DuplicateContactsScreen(list, preview,
                onPreview = { first, second -> runAction { preview = tools.previewMerge(first, second); preview != null } },
                onConfirm = { reviewed -> runAction { tools.confirmMerge(reviewed).also { preview = null } } },
                onDismissPreview = { if (!busy) preview = null },
                pending = pending, onKeepBoth = { id -> runAction { tools.keepBoth(id) } })
        }
    }
}
