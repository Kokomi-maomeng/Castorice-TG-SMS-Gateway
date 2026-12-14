package local.s20.smsdispatch

import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource as str
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp

private val Template.title: Int get() = when (this) {
    Template.INCOMING -> R.string.in_template
    Template.OUTGOING -> R.string.out_template
    Template.RECEIPT -> R.string.reply_template
}

@Composable
private fun Preview(type: Template, pattern: String, language: ReplyLanguage) {
    val at = remember { System.currentTimeMillis() }
    val context = androidx.compose.ui.platform.LocalContext.current
    val sample = type.render(pattern, if (type == Template.RECEIPT) language.context(context).getString(R.string.reply_submitted)
        else str(R.string.example_message), str(R.string.example_sender), "SIM 1", at, subscription = 1)
    Surface(Modifier.fillMaxWidth().animateContentSize(), shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Text(sample, Modifier.padding(14.dp), style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
internal fun TemplatePanel(screen: Screen, type: Template, stored: String, editable: Boolean) {
    Panel {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(str(type.title), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            TextButton({ screen.edit(type) }, Modifier.testTag("edit_${type.name}"), enabled = editable) {
                Icon(Icons.Outlined.Edit, null, Modifier.size(17.dp))
                Spacer(Modifier.width(6.dp))
                Text(str(R.string.edit))
            }
        }
        Preview(type, stored, screen.plan.replyLanguage)
        if (type == Template.OUTGOING && !editable) Caption(str(R.string.pause_before_edit))
    }
}

@Composable
internal fun TemplateEditor(screen: Screen, type: Template, close: () -> Unit) {
    val stored = when (type) {
        Template.INCOMING -> screen.plan.receive.template
        Template.OUTGOING -> screen.plan.outgoing
        Template.RECEIPT -> screen.plan.receipt
    }
    var value by rememberSaveable(stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue(stored)) }
    var discard by rememberSaveable { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    val field = remember { FocusRequester() }
    val valid = type.valid(value.text)
    val dirty = value.text != stored
    fun exit() {
        focus.clearFocus()
        if (dirty) discard = true else close()
    }
    BackHandler { if (screen.ready) exit() }
    val result = screen.operation.feedback
    LaunchedEffect(result) {
        if (result?.message == R.string.template_saved) {
            focus.clearFocus()
            close()
        }
    }
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.safeDrawingPadding().imePadding()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically) {
                IconButton(::exit, enabled = screen.ready) {
                    Icon(Icons.AutoMirrored.Outlined.ArrowBack, str(R.string.back))
                }
                Text(str(type.title), Modifier.weight(1f).padding(horizontal = 6.dp),
                    style = MaterialTheme.typography.titleMedium)
                Button({ focus.clearFocus(); screen.model.template(type, value.text) },
                    Modifier.testTag("save_template"), enabled = valid && dirty && screen.ready) {
                    Text(str(R.string.save))
                }
            }
            Column(Modifier.align(Alignment.CenterHorizontally).widthIn(max = 680.dp).fillMaxWidth()
                .verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Panel {
                    OutlinedTextField(value, { if (it.text.length <= 500) value = it },
                        Modifier.fillMaxWidth().focusRequester(field).testTag("pattern_input"),
                        textStyle = MaterialTheme.typography.bodyLarge,
                        shape = MaterialTheme.shapes.medium, isError = !valid, minLines = 4, maxLines = 9,
                        label = { Text(str(R.string.pattern)) })
                    if (!valid) Caption(str(R.string.invalid_template), error = true)
                    if (result?.error == true) Caption(str(result.message), error = true)
                    Caption(str(if (type == Template.RECEIPT) R.string.result_fields else R.string.body_fields))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                        type.fields.forEach { token ->
                            SuggestionChip(onClick = {
                                val start = value.selection.min
                                val inserted = value.text.replaceRange(start, value.selection.max, token)
                                if (inserted.length <= 500) {
                                    value = TextFieldValue(inserted, TextRange(start + token.length))
                                    field.requestFocus()
                                }
                            }, label = { Text(token) }, shape = MaterialTheme.shapes.small)
                        }
                    }
                    if (type == Template.INCOMING) Caption(str(R.string.part_hint))
                    HorizontalDivider()
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        TextButton({ value = TextFieldValue(type.initial) }) { Text(str(R.string.reset)) }
                        if (type == Template.INCOMING) TextButton({
                            value = TextFieldValue(DETAILED_SMS)
                            field.requestFocus()
                        }, Modifier.testTag("detail_preset")) { Text(str(R.string.detailed)) }
                    }
                }
                if (valid) Panel(str(R.string.preview)) { Preview(type, value.text, screen.plan.replyLanguage) }
            }
        }
    }
    if (discard) Confirm(str(R.string.discard), str(R.string.discard_note), { discard = false }, close)
}
