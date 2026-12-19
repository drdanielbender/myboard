/*
 * Copyright (C) 2026 Myboard Contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package de.teamknowledge.myboard.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.FileDownload
import androidx.compose.material.icons.filled.FileUpload
import androidx.compose.material.icons.filled.School
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import de.teamknowledge.myboard.nlp.PersonalLexiconOverlay
import dev.patrickgold.florisboard.app.components.FlorisScreenNg
import dev.patrickgold.florisboard.app.components.ScrollableScreenColumn
import dev.patrickgold.florisboard.app.components.SegmentedListColumn
import dev.patrickgold.florisboard.nlpManager
import dev.patrickgold.jetpref.datastore.ui.ExperimentalJetPrefDatastoreUi
import dev.patrickgold.jetpref.datastore.ui.SwitchPreference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class LearnedWordsTab {
    LEARNED,
    BLOCKED,
}

@OptIn(ExperimentalJetPrefDatastoreUi::class)
@Composable
fun MyboardLearnedWordsScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val aiPrefs by MyboardAiPreferenceStore
    val nlpManager by context.nlpManager()
    val store = nlpManager.myboardPersonalLexiconStore

    val snapshot by store.snapshotFlow.collectAsState()
    var activeTab by remember { mutableStateOf(LearnedWordsTab.LEARNED) }
    var searchQuery by remember { mutableStateOf("") }
    var showAddDialog by remember { mutableStateOf(false) }
    var showClearDialog by remember { mutableStateOf(false) }
    var statusMessage by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(store) {
        store.ensureLoaded()
        store.refreshExternalUserDictionariesAsync()
    }

    val exportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/tab-separated-values"),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val tsv = store.exportTsv()
                    context.contentResolver.openOutputStream(uri)?.use { out ->
                        out.write(tsv.toByteArray(Charsets.UTF_8))
                    } ?: error("Could not open output file")
                }
            }
            statusMessage = result.fold(
                onSuccess = { "Exported ${snapshot.confirmedWords.size} learned & ${snapshot.blockedWords.size} blocked words." },
                onFailure = { "Export failed: ${it.localizedMessage ?: "unknown error"}" },
            )
        }
    }

    val importLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val text = context.contentResolver.openInputStream(uri)?.use { input ->
                        input.bufferedReader(Charsets.UTF_8).readText()
                    } ?: error("Could not read input file")
                    store.importTsv(text)
                }
            }
            statusMessage = result.fold(
                onSuccess = { count -> "Imported $count entries into Myboard personal dictionary." },
                onFailure = { "Import failed: ${it.localizedMessage ?: "unknown error"}" },
            )
        }
    }

    val filteredLearned = remember(snapshot.confirmedWords, searchQuery) {
        val q = searchQuery.trim().lowercase()
        if (q.isEmpty()) snapshot.confirmedWords
        else snapshot.confirmedWords.filter { it.word.lowercase().contains(q) || it.stripped.contains(q) }
    }
    val filteredBlocked = remember(snapshot.blockedWords, searchQuery) {
        val q = searchQuery.trim().lowercase()
        if (q.isEmpty()) snapshot.blockedWords
        else snapshot.blockedWords.filter { it.word.lowercase().contains(q) || it.stripped.contains(q) }
    }

    FlorisScreenNg(
        title = "Learned Words",
        previewFieldVisible = true,
    ) { contentPadding ->
        ScrollableScreenColumn(contentPadding) {
            SegmentedListColumn(title = "Personal Learning") {
                SwitchPreference(
                    aiPrefs.personalLearningEnabled,
                    shapes = ListItemDefaults.segmentedShapes(0, 1),
                    icon = Icons.Default.School,
                    title = "Learn personal words",
                    summary = "Saves words you tap 'keep' on immediately, or unknown words typed deliberately across 2+ sessions. Never records passwords or incognito input.",
                )
            }

            if (snapshot.externalUserDictCount > 0) {
                Text(
                    text = "Also reading ${snapshot.externalUserDictCount} entries from FlorisBoard / Android User Dictionary.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                )
            }

            if (statusMessage != null) {
                Text(
                    text = statusMessage!!,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                )
            }

            // Action buttons: Add, Import, Export, Clear
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = { showAddDialog = true },
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.Default.Add, contentDescription = null)
                    Spacer(Modifier.width(4.dp))
                    Text("Add word")
                }
                OutlinedButton(
                    onClick = { importLauncher.launch(arrayOf("text/*", "*/*")) },
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.Default.FileUpload, contentDescription = null)
                    Spacer(Modifier.width(4.dp))
                    Text("Import")
                }
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = { exportLauncher.launch("myboard_learned_words.tsv") },
                    enabled = snapshot.confirmedWords.isNotEmpty() || snapshot.blockedWords.isNotEmpty(),
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.Default.FileDownload, contentDescription = null)
                    Spacer(Modifier.width(4.dp))
                    Text("Export TSV")
                }
                OutlinedButton(
                    onClick = { showClearDialog = true },
                    enabled = snapshot.confirmedWords.isNotEmpty() || snapshot.blockedWords.isNotEmpty(),
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.Default.DeleteSweep, contentDescription = null)
                    Spacer(Modifier.width(4.dp))
                    Text("Clear all")
                }
            }

            Spacer(Modifier.height(8.dp))

            // Filter chips: Learned vs Blocked
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilterChip(
                    selected = activeTab == LearnedWordsTab.LEARNED,
                    onClick = { activeTab = LearnedWordsTab.LEARNED },
                    label = { Text("Learned (${snapshot.confirmedWords.size})") },
                    leadingIcon = { Icon(Icons.Default.School, contentDescription = null) },
                )
                FilterChip(
                    selected = activeTab == LearnedWordsTab.BLOCKED,
                    onClick = { activeTab = LearnedWordsTab.BLOCKED },
                    label = { Text("Blocked (${snapshot.blockedWords.size})") },
                    leadingIcon = { Icon(Icons.Default.Block, contentDescription = null) },
                )
            }

            // Search box
            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                singleLine = true,
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                placeholder = { Text("Filter words...") },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp),
            )

            // Word list
            val visibleEntries = if (activeTab == LearnedWordsTab.LEARNED) filteredLearned else filteredBlocked
            if (visibleEntries.isEmpty()) {
                Text(
                    text = if (activeTab == LearnedWordsTab.LEARNED) {
                        "No learned words yet. Enable learning above, tap 'keep' in the Smartbar, or tap 'Add word'."
                    } else {
                        "No blocked words. Long-press any unwanted suggestion in the Smartbar to hide it."
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                )
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                ) {
                    visibleEntries.forEachIndexed { idx, entry ->
                        if (idx > 0) HorizontalDivider()
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = entry.word,
                                    style = MaterialTheme.typography.bodyLarge,
                                    fontWeight = FontWeight.Medium,
                                )
                                Text(
                                    text = if (activeTab == LearnedWordsTab.LEARNED) {
                                        "Used ${entry.count}×"
                                    } else {
                                        "Hidden from suggestions"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            IconButton(
                                onClick = {
                                    if (activeTab == LearnedWordsTab.LEARNED) {
                                        store.deleteWord(entry.word)
                                    } else {
                                        store.unblockWord(entry.word)
                                    }
                                },
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Delete,
                                    contentDescription = if (activeTab == LearnedWordsTab.LEARNED) "Delete word" else "Unblock word",
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (showAddDialog) {
        var newWord by remember { mutableStateOf("") }
        var errorText by remember { mutableStateOf<String?>(null) }
        AlertDialog(
            onDismissRequest = { showAddDialog = false },
            title = { Text("Add Personal Word") },
            text = {
                Column {
                    OutlinedTextField(
                        value = newWord,
                        onValueChange = {
                            newWord = it
                            errorText = null
                        },
                        singleLine = true,
                        label = { Text("Word (exact capitalization)") },
                        supportingText = errorText?.let { err -> { Text(err) } },
                        isError = errorText != null,
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val trimmed = newWord.trim()
                        if (!PersonalLexiconOverlay.isValidWordShape(trimmed)) {
                            errorText = "Enter a valid word (2–32 letters, no digits/spaces/ALL-CAPS)."
                        } else {
                            store.addManualWord(trimmed)
                            statusMessage = "Added \"$trimmed\"."
                            showAddDialog = false
                        }
                    },
                ) {
                    Text("Add")
                }
            },
            dismissButton = {
                TextButton(onClick = { showAddDialog = false }) {
                    Text("Cancel")
                }
            },
        )
    }

    if (showClearDialog) {
        AlertDialog(
            onDismissRequest = { showClearDialog = false },
            title = { Text("Clear all learned & blocked words?") },
            text = { Text("This deletes all locally learned words and blocked suggestions. This cannot be undone.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        store.clearAll()
                        statusMessage = "Cleared personal dictionary."
                        showClearDialog = false
                    },
                ) {
                    Text("Clear all")
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearDialog = false }) {
                    Text("Cancel")
                }
            },
        )
    }
}
