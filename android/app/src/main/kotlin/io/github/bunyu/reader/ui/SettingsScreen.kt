package io.github.bunyu.reader.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.bunyu.reader.R
import io.github.bunyu.reader.data.AppTheme
import io.github.bunyu.reader.ReaderApp
import io.github.bunyu.reader.summary.Provider
import io.github.bunyu.reader.text.Dialect
import io.github.bunyu.reader.vieneu.ReleaseFile
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(modifier: Modifier) {
    val app = ReaderApp.get(LocalContext.current)
    val settings by app.settings.flow.collectAsState()
    var words by remember { mutableStateOf(settings.pronunciations) }
    Scaffold(modifier = modifier, topBar = { TopAppBar(title = { Text(stringResource(R.string.tab_settings)) }) }) { padding ->
        LazyColumn(Modifier.padding(padding), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item {
                val activity = LocalContext.current as? android.app.Activity
                Text(stringResource(R.string.interface_title), style = MaterialTheme.typography.titleMedium)
                Text(stringResource(R.string.language), style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for ((tag, label) in listOf("" to stringResource(R.string.language_phone), "vi" to "Tiếng Việt", "en" to "English"))
                        androidx.compose.material3.FilterChip(selected = settings.language == tag, label = { Text(label) }, onClick = {
                            if (settings.language != tag) {
                                app.settings.update { it.copy(language = tag) }
                                // The screen is rebuilt so every word is read again in the new language.
                                activity?.recreate()
                            }
                        })
                }
                Text(stringResource(R.string.app_theme), style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for ((theme, label) in listOf(AppTheme.AUTO to R.string.theme_auto, AppTheme.LIGHT to R.string.theme_light, AppTheme.DARK to R.string.theme_dark))
                        androidx.compose.material3.FilterChip(selected = settings.appTheme == theme, label = { Text(stringResource(label)) }, onClick = { app.settings.update { it.copy(appTheme = theme) } })
                }
            }
            item { SummaryCard() }
            item { Text(stringResource(R.string.engines), style = MaterialTheme.typography.titleMedium) }
            item { EngineCard() }
            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.fast_mode))
                        Text(stringResource(R.string.fast_mode_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(settings.fast, { on -> app.settings.update { it.copy(fast = on) } })
                }
            }
            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.ready_while_reading))
                        Text(stringResource(R.string.ready_while_reading_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(settings.readyWhileReading, { on -> app.settings.update { it.copy(readyWhileReading = on) } })
                }
            }
            item {
                var pauses by remember { mutableStateOf(false) }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.pause_title))
                        Text(stringResource(R.string.pause_summary, settings.pauses.custom.size), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    TextButton({ pauses = true }) { Text(stringResource(R.string.pause_open)) }
                }
                if (pauses) PauseDialog(settings.pauses, { p -> app.settings.update { it.copy(pauses = p) } }) { pauses = false }
            }
            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.mobile_data), Modifier.weight(1f))
                    Switch(settings.allowMobileData, { on -> app.settings.update { it.copy(allowMobileData = on) } })
                }
            }
            item {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp)) {
                        Text(stringResource(R.string.vietnamese_reading), style = MaterialTheme.typography.titleMedium)
                        Text(stringResource(R.string.dialect), style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 8.dp))
                        for ((dialect, label) in listOf(Dialect.NORTH to R.string.dialect_north, Dialect.SOUTH to R.string.dialect_south)) {
                            Row(Modifier.fillMaxWidth().clickable { app.settings.update { it.copy(dialect = dialect) } }, verticalAlignment = Alignment.CenterVertically) {
                                RadioButton(settings.dialect == dialect, { app.settings.update { it.copy(dialect = dialect) } })
                                Text(stringResource(label))
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                        Text(stringResource(R.string.pronunciations), style = MaterialTheme.typography.labelLarge)
                        Text(stringResource(R.string.pronunciations_hint), style = MaterialTheme.typography.bodySmall)
                        OutlinedTextField(words, { words = it }, minLines = 4, maxLines = 10, modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                            placeholder = { Text("Lâm Phong = Lâm Phông\nAI = ây ai") })
                        TextButton(onClick = { app.settings.update { it.copy(pronunciations = words) } }, enabled = words != settings.pronunciations) { Text(stringResource(R.string.save)) }
                    }
                }
            }
            item {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp)) {
                        Text(stringResource(R.string.prepare_ahead, settings.prepareAhead), style = MaterialTheme.typography.titleSmall)
                        Slider(settings.prepareAhead.toFloat(), { v -> app.settings.update { it.copy(prepareAhead = v.toInt()) } }, valueRange = 10f..200f)
                        Text(stringResource(R.string.prepare_ahead_hint), style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            item { Text(stringResource(R.string.privacy), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
    }
}

@Composable
private fun EngineCard() {
    val app = ReaderApp.get(LocalContext.current)
    val vieneu = app.vieneu
    val settings by app.settings.flow.collectAsState()
    val state by vieneu.assets.state.collectAsState()
    var job by remember { mutableStateOf<Job?>(null) }
    var confirmDelete by remember { mutableStateOf(false) }
    val installed = remember(state.running, state.received) { vieneu.ready }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Text(vieneu.release.model, style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.engine_about), style = MaterialTheme.typography.bodyMedium)
            Text(stringResource(R.string.engine_licence, vieneu.release.licence, vieneu.release.credit), style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 4.dp))
            Spacer(Modifier.height(8.dp))
            when {
                state.running -> {
                    LinearProgressIndicator(progress = { if (state.total > 0) state.received.toFloat() / state.total else 0f }, modifier = Modifier.fillMaxWidth())
                    Text(stringResource(R.string.engine_downloading, state.received / 1_000_000, state.total / 1_000_000), style = MaterialTheme.typography.labelSmall)
                    TextButton({ job?.cancel() }) { Text(stringResource(R.string.cancel)) }
                }
                installed -> Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.engine_ready), Modifier.weight(1f), color = MaterialTheme.colorScheme.primary)
                    OutlinedButton({ confirmDelete = true }) { Text(stringResource(R.string.delete)) }
                }
                else -> {
                    Button(onClick = {
                        job = app.scope.launch { runCatching { vieneu.assets.download(ReleaseFile.SPEECH, settings.allowMobileData) } }
                    }) { Text(stringResource(R.string.engine_download_size, vieneu.release.bytes(ReleaseFile.SPEECH) / 1_000_000)) }
                    state.error?.let {
                        Text(stringResource(when (it) { "wifi" -> R.string.engine_wifi; "storage" -> R.string.engine_storage; else -> R.string.engine_failed }),
                            color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
    if (confirmDelete) AlertDialog(onDismissRequest = { confirmDelete = false },
        text = { Text(stringResource(R.string.engine_delete_confirm)) },
        confirmButton = { TextButton({ confirmDelete = false; app.scope.launch { app.narration.stop(); vieneu.unload(delete = true) } }) { Text(stringResource(R.string.delete)) } },
        dismissButton = { TextButton({ confirmDelete = false }) { Text(stringResource(R.string.cancel)) } })
}

/** Which service writes chapter summaries, with the reader's own key for it. */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun SummaryCard() {
    val app = ReaderApp.get(LocalContext.current)
    val settings by app.settings.flow.collectAsState()
    val provider = settings.summaryProvider
    val saved = if (provider == Provider.CLAUDE) settings.claudeKey else settings.geminiKey
    var key by remember(provider, saved) { mutableStateOf(saved) }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Text(stringResource(R.string.summary_settings), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.summary_settings_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(stringResource(R.string.summary_provider), style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (choice in Provider.entries)
                    androidx.compose.material3.FilterChip(selected = provider == choice, label = { Text(choice.label) }, onClick = { app.settings.update { it.copy(summaryProvider = choice) } })
            }
            OutlinedTextField(key, { key = it.trim() }, singleLine = true, modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                label = { Text(stringResource(R.string.summary_key)) },
                visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                supportingText = { Text(stringResource(if (provider == Provider.CLAUDE) R.string.summary_key_claude_hint else R.string.summary_key_gemini_hint)) })
            TextButton(onClick = { app.settings.update { if (provider == Provider.CLAUDE) it.copy(claudeKey = key) else it.copy(geminiKey = key) } }, enabled = key != saved) {
                Text(stringResource(R.string.save))
            }
            if (saved.isNotEmpty() && key == saved) Text(stringResource(R.string.summary_key_saved), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
            Text(stringResource(R.string.summary_model), style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 8.dp))
            val model = settings.summaryModel()
            androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (choice in provider.models)
                    androidx.compose.material3.FilterChip(selected = model == choice, label = { Text(choice) }, onClick = {
                        app.settings.update { if (provider == Provider.CLAUDE) it.copy(claudeModel = choice) else it.copy(geminiModel = choice) }
                    })
            }
        }
    }
}
