package com.patmanak.contako.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.patmanak.contako.R
import com.patmanak.contako.domain.model.CanonicalContact
import com.patmanak.contako.domain.transfer.ContactImportItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private enum class FileAction { CHOOSE, IMPORT, EXPORT }
private class FileMessage(@StringRes val resourceId: Int, vararg val arguments: Any)

@Composable
internal fun ContactFilesScreen(viewModel: ContactsViewModel) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val directory by viewModel.toolDirectory.collectAsState(null)
    var action by remember(viewModel) { mutableStateOf(FileAction.CHOOSE) }
    var drafts by remember(viewModel) { mutableStateOf(emptyList<ContactImportItem>()) }
    var selected by remember(viewModel) { mutableStateOf(emptySet<String>()) }
    var busy by remember(viewModel) { mutableStateOf(false) }
    var message by remember(viewModel) { mutableStateOf<FileMessage?>(null) }
    val tools = viewModel.contactTools

    fun reset() {
        action = FileAction.CHOOSE
        selected = emptySet()
        drafts = emptyList()
    }
    fun runFileAction(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        message = null
        scope.launch {
            try { block() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { message = FileMessage(R.string.contact_files_failed) }
            finally { busy = false }
        }
    }
    val openFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) runFileAction {
            drafts = tools.preview { context.contentResolver.openInputStream(uri) }
            selected = drafts.filterNot { it.possibleDuplicate }.mapTo(mutableSetOf()) { it.contact.id }
            action = FileAction.IMPORT
        }
    }
    val createFile = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/vcard")) { uri ->
        val ids = viewModel.takeExportSelection()
        if (uri != null && ids == null) message = FileMessage(R.string.contact_files_failed)
        if (uri != null && ids != null) runFileAction {
            tools.export(ids, context.cacheDir) { context.contentResolver.openOutputStream(uri, "wt") }
            reset()
            message = FileMessage(R.string.contact_files_exported, ids.size)
        }
    }

    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        message?.let { Text(stringResource(it.resourceId, *it.arguments)) }
        when (action) {
            FileAction.CHOOSE -> {
                Button(enabled = !busy, onClick = {
                    openFile.launch(arrayOf("text/vcard", "text/x-vcard", "text/directory", "application/vcard", "application/octet-stream"))
                }) { Text(stringResource(R.string.contact_files_import)) }
                TextButton(enabled = !busy && !directory.isNullOrEmpty(), onClick = {
                    selected = directory.orEmpty().mapTo(mutableSetOf()) { it.id }
                    message = null
                    action = FileAction.EXPORT
                }) { Text(stringResource(R.string.contact_files_export)) }
            }
            FileAction.EXPORT, FileAction.IMPORT -> {
                val importing = action == FileAction.IMPORT
                val rows = if (importing) drafts.map { it.contact } else directory.orEmpty()
                val possibleDuplicates = remember(drafts) {
                    drafts.filter { it.possibleDuplicate }.mapTo(hashSetOf()) { it.contact.id }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(enabled = !busy && selected.isNotEmpty(), onClick = {
                        if (importing) runFileAction {
                            val result = tools.import(drafts.filter { it.contact.id in selected })
                            reset()
                            message = FileMessage(R.string.contact_files_imported, result.imported, result.skipped)
                        } else {
                            viewModel.requestExport(rows.filter { it.id in selected }.map { it.id })
                            createFile.launch("contacts.vcf")
                        }
                    }) { Text(stringResource(if (importing) R.string.contact_files_confirm_import
                        else R.string.contact_files_confirm_export, selected.size)) }
                    TextButton(enabled = !busy, onClick = { reset(); message = null }) { Text(stringResource(R.string.action_cancel)) }
                }
                TextButton(enabled = !busy, onClick = {
                    selected = if (rows.all { it.id in selected }) emptySet() else rows.mapTo(mutableSetOf()) { it.id }
                }) { Text(stringResource(if (rows.all { it.id in selected }) R.string.contact_files_deselect_all
                    else R.string.contact_files_select_all)) }
                LazyColumn {
                    items(rows, key = CanonicalContact::id) { contact ->
                        Row(Modifier.fillMaxWidth().toggleable(contact.id in selected, enabled = !busy, role = Role.Checkbox) {
                            selected = if (it) selected + contact.id else selected - contact.id
                        }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(contact.id in selected, onCheckedChange = null, modifier = Modifier.padding(end = 12.dp))
                            Column {
                                Text(contact.resolvedDisplayName)
                                if (contact.id in possibleDuplicates) Text(stringResource(R.string.contact_files_possible_duplicate),
                                    style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            }
        }
    }
}
