package com.patmanak.contako.ui

import android.content.Intent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.google.zxing.common.BitMatrix
import com.patmanak.contako.R
import com.patmanak.contako.data.transfer.ContactFileVCard
import com.patmanak.contako.data.transfer.ContactShareFiles
import com.patmanak.contako.data.transfer.ContactShareQr
import com.patmanak.contako.data.transfer.defaultShareValueIds
import com.patmanak.contako.domain.model.CanonicalContact
import com.patmanak.contako.domain.model.ContactValue
import com.patmanak.contako.domain.model.ContactValueKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun ContactShareDialog(contact: CanonicalContact, onDismiss: () -> Unit) {
    key(contact.accountId, contact.id, contact.revision) {
        ContactShareContent(contact, onDismiss)
    }
}

@Composable
private fun ContactShareContent(contact: CanonicalContact, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val generation = remember { ContactShareFiles.currentGeneration() }
    val values = remember(contact) { ContactFileVCard.selectableValues(contact) }
    val occurrences = remember(values) {
        values.groupBy(ContactValue::kind).values.filter { it.size > 1 }.flatMap { occurrences ->
            occurrences.mapIndexed { index, value -> value.id to (index + 1 to occurrences.size) }
        }.toMap()
    }
    val name = contact.displayName.ifBlank { contact.fullName }
    val hasName = name.isNotBlank() || contact.values.any { it.kind == ContactValueKind.STRUCTURED_NAME }
    var includeName by remember { mutableStateOf(hasName) }
    var selected by remember { mutableStateOf(defaultShareValueIds(values)) }
    var qr by remember { mutableStateOf<BitMatrix?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<Int?>(null) }
    val qrVisible = qr != null
    val chooserTitle = stringResource(R.string.contact_share_title)
    val canShare = !busy && (includeName || selected.isNotEmpty())

    fun prepare(asQr: Boolean) {
        if (!canShare) return
        busy = true
        error = null
        val ids = selected
        val shareName = includeName
        scope.launch {
            try {
                val vcard = withContext(Dispatchers.Default) { ContactFileVCard.encode(contact, ids, shareName) }
                if (asQr) {
                    val matrix = withContext(Dispatchers.Default) { ContactShareQr.encode(vcard) }
                    if (generation != ContactShareFiles.currentGeneration()) {
                        onDismiss()
                    } else if (matrix == null) {
                        error = R.string.contact_share_too_large
                    } else {
                        qr = matrix
                    }
                } else {
                    val uri = withContext(Dispatchers.IO) { ContactShareFiles.create(context, generation, vcard) }
                    if (generation == ContactShareFiles.currentGeneration()) {
                        context.startActivity(Intent.createChooser(ContactShareFiles.intent(uri), chooserTitle))
                    }
                    onDismiss()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                error = R.string.contact_share_unavailable
            } finally {
                busy = false
            }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (qrVisible) stringResource(R.string.contact_share_qr) else chooserTitle) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val matrix = qr
                if (matrix != null) ContactQrImage(matrix) else {
                    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 360.dp)) {
                        if (hasName) item {
                            ShareField(stringResource(R.string.contact_share_name), name, includeName, !busy) {
                                includeName = it
                                error = null
                            }
                        }
                        items(values, key = ContactValue::id) { value ->
                            val field = stringResource(conflictValueLabel(value.kind))
                            val ordinal = occurrences[value.id]
                            val title = if (ordinal == null) field else
                                stringResource(R.string.field_value_occurrence, field, ordinal.first, ordinal.second)
                            val label = value.label?.takeIf { it.isNotBlank() }
                            ShareField(if (label == null) title else "$title · $label",
                                value.sharePreview(), value.id in selected, !busy) { checked ->
                                selected = if (checked) selected + value.id else selected - value.id
                                error = null
                            }
                        }
                    }
                    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    error?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
                }
            }
        },
        confirmButton = {
            if (qrVisible) {
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_close)) }
            } else {
                TextButton(onClick = { prepare(false) }, enabled = canShare) { Text(stringResource(R.string.contact_share_file)) }
            }
        },
        dismissButton = {
            if (qrVisible) {
                TextButton(onClick = { qr = null }) { Text(stringResource(R.string.action_back)) }
            } else Row {
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
                TextButton(onClick = { prepare(true) }, enabled = canShare) { Text(stringResource(R.string.contact_share_qr)) }
            }
        },
    )
}

private fun ContactValue.sharePreview(): String = when (kind) {
    ContactValueKind.PHOTO, ContactValueKind.LOGO, ContactValueKind.PUBLIC_KEY,
    ContactValueKind.UNKNOWN_VCARD_PROPERTY -> ""
    else -> value.ifBlank { components.values.filter(String::isNotBlank).joinToString(" · ") }.take(160)
}

@Composable
private fun ShareField(title: String, preview: String, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().toggleable(checked, enabled, Role.Checkbox, onValueChange = onChange).padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Checkbox(checked, onCheckedChange = null, enabled = enabled)
        Column {
            Text(title, style = MaterialTheme.typography.labelLarge)
            if (preview.isNotBlank()) Text(preview, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun ContactQrImage(matrix: BitMatrix) {
    val description = stringResource(R.string.contact_share_qr)
    Canvas(Modifier.fillMaxWidth().aspectRatio(1f).semantics { contentDescription = description }) {
        drawRect(Color.White)
        // Integer pixel cells preserve the quiet zone and the sharp edges of the symbol.
        val cell = (size.minDimension / matrix.width).toInt()
        if (cell == 0) return@Canvas
        val left = ((size.width - cell * matrix.width) / 2).toInt()
        val top = ((size.height - cell * matrix.height) / 2).toInt()
        for (y in 0 until matrix.height) {
            var x = 0
            while (x < matrix.width) {
                val start = x
                while (x < matrix.width && matrix[x, y]) x++
                if (x > start) drawRect(Color.Black,
                    Offset((left + start * cell).toFloat(), (top + y * cell).toFloat()),
                    Size(((x - start) * cell).toFloat(), cell.toFloat()))
                x++
            }
        }
    }
}
