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

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Archive
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.KeyboardVoice
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material3.Button
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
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
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import de.teamknowledge.myboard.asr.AsrBundleSpec
import de.teamknowledge.myboard.asr.AsrServiceStatus
import de.teamknowledge.myboard.asr.MyboardAsrEngine
import de.teamknowledge.myboard.diagnostics.DiagnosticLevel
import de.teamknowledge.myboard.ml.MlResidencyPolicy
import de.teamknowledge.myboard.ml.ModelImportProgress
import de.teamknowledge.myboard.ml.ModelImportStage
import de.teamknowledge.myboard.nlp.MyboardModelRepository
import de.teamknowledge.myboard.voice.MyboardAsrModelRepository
import de.teamknowledge.myboard.voice.MyboardMicPermissionActivity
import dev.patrickgold.florisboard.app.components.FlorisScreenNg
import dev.patrickgold.florisboard.app.components.ScrollableScreenColumn
import dev.patrickgold.florisboard.app.components.SegmentedListColumn
import dev.patrickgold.florisboard.app.components.SegmentedListTitle
import dev.patrickgold.florisboard.nlpManager
import dev.patrickgold.jetpref.datastore.model.collectAsState
import dev.patrickgold.jetpref.datastore.ui.DialogSliderPreference
import dev.patrickgold.jetpref.datastore.ui.ExperimentalJetPrefDatastoreUi
import dev.patrickgold.jetpref.datastore.ui.Preference
import dev.patrickgold.jetpref.datastore.ui.SwitchPreference
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.florisboard.lib.compose.FlorisWarningCard

@OptIn(ExperimentalJetPrefDatastoreUi::class)
@Composable
fun MyboardVoiceSettingsScreen() {
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    val scope = rememberCoroutineScope()
    val aiPrefs by MyboardAiPreferenceStore
    val nlpManager by context.nlpManager()
    val asrClient = nlpManager.myboardAsrClient
    val diagnosticLog = nlpManager.myboardDiagnosticLog
    val residencyCoordinator = nlpManager.myboardMlResidencyCoordinator
    val asrRepository = remember(context) { MyboardAsrModelRepository(context) }

    val voiceEnabled by aiPrefs.voiceEnabled.collectAsState()
    val activeAsrId by aiPrefs.activeAsrModelId.collectAsState()
    val residencyPolicyPref by aiPrefs.mlResidencyPolicy.collectAsState()
    val voiceThreads by aiPrefs.voiceThreads.collectAsState()
    val voiceVadMinSilenceMs by aiPrefs.voiceVadMinSilenceMs.collectAsState()
    val voiceLanguageHint by aiPrefs.voiceLanguageHint.collectAsState()

    val asrStatus by asrClient.statusFlow.collectAsState()
    val asrModelInfo by asrClient.modelInfoFlow.collectAsState()
    val diagnosticEntries by diagnosticLog.entries.collectAsState()
    var showDiagnosticLog by remember { mutableStateOf(false) }

    LaunchedEffect(asrClient) {
        asrClient.refreshStatus()
    }

    var importedAsrModels by remember { mutableStateOf(asrRepository.listModels()) }
    val integrationStateFlow = remember {
        MutableStateFlow<ModelIntegrationUiState>(ModelIntegrationUiState.Idle)
    }
    val integrationState by integrationStateFlow.collectAsState()
    var newlyIntegratedModelId by remember { mutableStateOf<String?>(null) }
    val isImportingAsr = integrationState is ModelIntegrationUiState.InProgress
    var hasMicPermission by remember { mutableStateOf(MyboardMicPermissionActivity.hasMicPermission(context)) }

    val micPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        hasMicPermission = granted
    }

    val openAsrArchiveLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            integrationStateFlow.value = ModelIntegrationUiState.InProgress(
                progress = ModelImportProgress(
                    stage = ModelImportStage.PREPARING,
                    sourceName = "ASR package archive",
                ),
                transferVerb = "Extracting",
            )
            val result = asrRepository.importArchiveFromUri(context, uri) { progress ->
                integrationStateFlow.value = ModelIntegrationUiState.InProgress(
                    progress = progress,
                    transferVerb = "Extracting",
                )
            }
            when (result) {
                is MyboardAsrModelRepository.ImportResult.Success -> {
                    importedAsrModels = asrRepository.listModels()
                    aiPrefs.activeAsrModelId.set(result.model.id)
                    newlyIntegratedModelId = result.model.id
                    integrationStateFlow.value = buildAsrCompletedState(result.model)
                }
                is MyboardAsrModelRepository.ImportResult.Error -> {
                    integrationStateFlow.value = ModelIntegrationUiState.Failed(
                        title = "ASR package import failed",
                        message = result.message,
                    )
                }
            }
        }
    }

    val openAsrFolderLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree(),
    ) { treeUri ->
        if (treeUri == null) return@rememberLauncherForActivityResult
        scope.launch {
            integrationStateFlow.value = ModelIntegrationUiState.InProgress(
                progress = ModelImportProgress(
                    stage = ModelImportStage.PREPARING,
                    sourceName = "ASR model folder",
                ),
                transferVerb = "Copying",
            )
            val result = asrRepository.importDirectoryFromTreeUri(context, treeUri) { progress ->
                integrationStateFlow.value = ModelIntegrationUiState.InProgress(
                    progress = progress,
                    transferVerb = "Copying",
                )
            }
            when (result) {
                is MyboardAsrModelRepository.ImportResult.Success -> {
                    importedAsrModels = asrRepository.listModels()
                    aiPrefs.activeAsrModelId.set(result.model.id)
                    newlyIntegratedModelId = result.model.id
                    integrationStateFlow.value = buildAsrCompletedState(result.model)
                }
                is MyboardAsrModelRepository.ImportResult.Error -> {
                    integrationStateFlow.value = ModelIntegrationUiState.Failed(
                        title = "ASR folder import failed",
                        message = result.message,
                    )
                }
            }
        }
    }

    val activeAsrModel = importedAsrModels.firstOrNull { it.id == activeAsrId }
        ?: importedAsrModels.firstOrNull()
    val currentResidencyPolicy = MlResidencyPolicy.fromPref(residencyPolicyPref)
    val asrRuntimeVisualState = when (asrStatus) {
        AsrServiceStatus.CONNECTING, AsrServiceStatus.LOADING -> ModelRuntimeVisualState.LOADING
        AsrServiceStatus.READY -> ModelRuntimeVisualState.READY
        AsrServiceStatus.ERROR -> ModelRuntimeVisualState.ERROR
        AsrServiceStatus.DISCONNECTED, AsrServiceStatus.IDLE_UNLOADED -> ModelRuntimeVisualState.IDLE
    }

    val loadModelIntoRuntime: (MyboardAsrModelRepository.ImportedAsrModel) -> Unit = { model ->
        scope.launch {
            residencyCoordinator.prepareForAsrLoad()
            asrClient.ensureModelLoaded(
                bundleDir = model.spec.bundleDir,
                numThreads = voiceThreads,
                vadThreshold = MyboardAsrEngine.DEFAULT_VAD_THRESHOLD,
                vadMinSilenceSec = (voiceVadMinSilenceMs / 1000.0f).coerceIn(0.2f, 2.5f),
                vadMaxSpeechSec = MyboardAsrEngine.DEFAULT_VAD_MAX_SPEECH_SEC,
                languageHint = voiceLanguageHint,
            )
        }
    }

    FlorisScreenNg(
        title = "Voice Transcription",
        previewFieldVisible = true,
    ) { contentPadding ->
        ScrollableScreenColumn(contentPadding) {
            if (activeAsrModel != null && activeAsrModel.exceedsBaselineRamWarning) {
                FlorisWarningCard(
                    text = "Selected ASR bundle is ${MyboardModelRepository.formatByteSize(activeAsrModel.spec.totalSizeBytes)}. " +
                        "On 4 GB devices, the 4-bit Parakeet Ultra package with RAM-adaptive mutual exclusion is recommended.",
                )
            }

            SegmentedListColumn(title = "On-Device ASR Engine") {
                val count = 4
                SwitchPreference(
                    aiPrefs.voiceEnabled,
                    shapes = ListItemDefaults.segmentedShapes(0, count),
                    icon = Icons.Default.KeyboardVoice,
                    title = "Enable on-device voice (sherpa-onnx)",
                    summary = "Tap Smartbar mic for local DE+EN dictation; disable to fall back to Android's external voice IME",
                )
                Preference(
                    shapes = ListItemDefaults.segmentedShapes(1, count),
                    icon = if (hasMicPermission) Icons.Default.CheckCircle else Icons.Default.KeyboardVoice,
                    title = "Microphone permission",
                    summary = if (hasMicPermission) {
                        "Granted (strictly local capture; zero network access)"
                    } else {
                        "Not granted — tap to allow local microphone capture"
                    },
                    onClick = {
                        if (!hasMicPermission) {
                            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                        }
                    },
                )
                Preference(
                    shapes = ListItemDefaults.segmentedShapes(2, count),
                    icon = Icons.Default.Memory,
                    title = "ASR Process (:ml) Status",
                    summary = buildAsrStatusSummary(
                        status = asrStatus,
                        desc = asrModelInfo.description,
                        nThreads = asrModelInfo.numThreads,
                        lastError = asrClient.lastError,
                    ),
                    onClick = {},
                )
                Preference(
                    shapes = ListItemDefaults.segmentedShapes(3, count),
                    title = "Shared :ml RAM residency",
                    summary = "${currentResidencyPolicy.label} · " +
                        if (residencyCoordinator.isMutualExclusionActive()) {
                            "Mutually exclusive active (unloads LLM before ASR)"
                        } else {
                            "Co-resident active (LLM & ASR may stay loaded)"
                        },
                    onClick = {
                        scope.launch {
                            val entries = MlResidencyPolicy.entries
                            val next = entries[(entries.indexOf(currentResidencyPolicy) + 1) % entries.size]
                            aiPrefs.mlResidencyPolicy.set(next.prefValue)
                        }
                    },
                )
            }

            if (voiceEnabled && activeAsrModel != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(
                        onClick = { loadModelIntoRuntime(activeAsrModel) },
                        enabled = asrRuntimeVisualState != ModelRuntimeVisualState.LOADING,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(if (asrRuntimeVisualState == ModelRuntimeVisualState.LOADING) "Loading..." else "Load ASR")
                    }
                    OutlinedButton(
                        onClick = { asrClient.unloadModel() },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Unload ASR")
                    }
                }
            }

            SegmentedListColumn(title = "Download & Import ASR Package") {
                val totalRows = 6
                Preference(
                    shapes = ListItemDefaults.segmentedShapes(0, totalRows),
                    icon = Icons.Default.Download,
                    title = "Download Parakeet Ultra 4-bit .tar.bz2 (Recommended)",
                    summary = "Single package on Hugging Face (~353 MB, DE+EN + 23 EU languages, auto punctuation). Best accuracy & RAM balance — then tap Import archive below.",
                    onClick = {
                        runCatching { uriHandler.openUri(PARAKEET_ULTRA_INT4_ARCHIVE_HF_URL) }
                    },
                )
                Preference(
                    shapes = ListItemDefaults.segmentedShapes(1, totalRows),
                    icon = Icons.Default.Download,
                    title = "Download Parakeet Redux INT8 .tar.bz2 (Official)",
                    summary = "Lightweight single archive (~313 MB, DE+EN + 23 EU languages, auto punctuation). Compact alternative for 4 GB devices.",
                    onClick = {
                        runCatching { uriHandler.openUri(PARAKEET_REDUX_INT8_ARCHIVE_URL) }
                    },
                )
                Preference(
                    shapes = ListItemDefaults.segmentedShapes(2, totalRows),
                    icon = Icons.Default.Download,
                    title = "Download Parakeet Ultra INT8 .tar.bz2 (Hugging Face)",
                    summary = "Direct single-archive download (~464 MB, highest DE+EN accuracy, auto punctuation). Then tap Import archive below.",
                    onClick = {
                        runCatching { uriHandler.openUri(PARAKEET_ULTRA_INT8_ARCHIVE_HF_URL) }
                    },
                )
                Preference(
                    shapes = ListItemDefaults.segmentedShapes(3, totalRows),
                    icon = Icons.Default.Download,
                    title = "Download Parakeet Ultra INT8 .tar.bz2 (Official GitHub)",
                    summary = "Official k2-fsa/sherpa-onnx single archive (~465 MB, DE+EN + 23 EU languages). Then tap Import archive below.",
                    onClick = {
                        runCatching { uriHandler.openUri(PARAKEET_ULTRA_INT8_ARCHIVE_GH_URL) }
                    },
                )
                Preference(
                    shapes = ListItemDefaults.segmentedShapes(4, totalRows),
                    icon = Icons.Default.Archive,
                    title = if (isImportingAsr) "Integrating ASR package..." else "Import ASR archive (.tar.bz2 / .zip)",
                    summary = if (isImportingAsr) {
                        "Extraction & verification in progress below."
                    } else {
                        "Pick a downloaded sherpa-onnx package archive (e.g. parakeet-ultra-4bit .tar.bz2). Extracted & verified offline."
                    },
                    onClick = {
                        if (!isImportingAsr) {
                            openAsrArchiveLauncher.launch(arrayOf("*/*"))
                        }
                    },
                )
                Preference(
                    shapes = ListItemDefaults.segmentedShapes(5, totalRows),
                    icon = Icons.Default.FolderOpen,
                    title = "Import extracted ASR folder",
                    summary = "Pick an already-extracted package folder containing encoder/decoder/joiner .onnx & tokens.txt.",
                    onClick = {
                        if (!isImportingAsr) {
                            openAsrFolderLauncher.launch(null)
                        }
                    },
                )
            }

            ModelIntegrationStatusCard(
                state = integrationState,
                runtimeState = asrRuntimeVisualState,
                canLoadModel = activeAsrModel != null,
                onLoadNow = {
                    val targetModel = activeAsrModel ?: return@ModelIntegrationStatusCard
                    loadModelIntoRuntime(targetModel)
                },
                onDismiss = {
                    integrationStateFlow.value = ModelIntegrationUiState.Idle
                },
            )

            SegmentedListTitle(title = "Installed ASR Models (${importedAsrModels.size})")
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (importedAsrModels.isEmpty()) {
                    EmptyModelsGuideCard(
                        title = "No offline voice model integrated yet",
                        step1 = "Download the Parakeet Ultra 4-bit .tar.bz2 package above in your browser.",
                        step2 = "Tap \"Import ASR archive\" to extract, verify, and activate it strictly offline.",
                    )
                } else {
                    importedAsrModels.forEach { model ->
                        val isSelected = model.id == activeAsrModel?.id
                        InstalledModelCard(
                            title = model.id,
                            subtitle = buildAsrVerifiedComponents(model.spec).joinToString(" · "),
                            badges = buildAsrModelBadges(model.spec),
                            isActive = isSelected,
                            isNewlyIntegrated = model.id == newlyIntegratedModelId,
                            runtimeState = if (isSelected) asrRuntimeVisualState else ModelRuntimeVisualState.IDLE,
                            onSelect = {
                                scope.launch {
                                    aiPrefs.activeAsrModelId.set(model.id)
                                }
                            },
                            onDelete = {
                                scope.launch {
                                    if (isSelected) {
                                        aiPrefs.activeAsrModelId.set("")
                                        asrClient.unloadModel()
                                    }
                                    if (newlyIntegratedModelId == model.id) {
                                        newlyIntegratedModelId = null
                                        if ((integrationState as? ModelIntegrationUiState.Completed)?.modelId == model.id) {
                                            integrationStateFlow.value = ModelIntegrationUiState.Idle
                                        }
                                    }
                                    asrRepository.deleteModel(model.id)
                                    importedAsrModels = asrRepository.listModels()
                                }
                            },
                        )
                    }
                }
            }

            SegmentedListColumn(title = "Voice Tuning") {
                val count = 5
                DialogSliderPreference(
                    aiPrefs.voiceThreads,
                    shapes = ListItemDefaults.segmentedShapes(0, count),
                    icon = Icons.Default.Speed,
                    title = "ASR CPU threads",
                    valueLabel = { "$it threads" },
                    min = 1,
                    max = 6,
                    stepIncrement = 1,
                )
                DialogSliderPreference(
                    aiPrefs.voiceVadMinSilenceMs,
                    shapes = ListItemDefaults.segmentedShapes(1, count),
                    title = "VAD utterance pause",
                    valueLabel = { "$it ms" },
                    min = 200,
                    max = 1500,
                    stepIncrement = 50,
                )
                DialogSliderPreference(
                    aiPrefs.voiceAutoStopSilenceSeconds,
                    shapes = ListItemDefaults.segmentedShapes(2, count),
                    title = "Auto-stop after silence",
                    valueLabel = { if (it == 0) "Off" else "${it}s" },
                    min = 0,
                    max = 20,
                    stepIncrement = 2,
                )
                DialogSliderPreference(
                    aiPrefs.voiceIdleUnloadSeconds,
                    shapes = ListItemDefaults.segmentedShapes(3, count),
                    title = "ASR idle unload timeout",
                    valueLabel = { "${it}s" },
                    min = 10,
                    max = 180,
                    stepIncrement = 10,
                )
                Preference(
                    shapes = ListItemDefaults.segmentedShapes(4, count),
                    title = "Language hint (Whisper / SenseVoice)",
                    summary = when (voiceLanguageHint) {
                        "de" -> "German (de) · Parakeet auto-detects DE+EN regardless"
                        "en" -> "English (en) · Parakeet auto-detects DE+EN regardless"
                        else -> "Auto (DE + EN bilingual)"
                    },
                    onClick = {
                        scope.launch {
                            val next = when (voiceLanguageHint) {
                                "auto" -> "de"
                                "de" -> "en"
                                else -> "auto"
                            }
                            aiPrefs.voiceLanguageHint.set(next)
                        }
                    },
                )
            }

            val latestError = diagnosticEntries.lastOrNull { it.level == DiagnosticLevel.ERROR }
            SegmentedListColumn(title = "Diagnostics") {
                Preference(
                    shapes = ListItemDefaults.segmentedShapes(0, 1),
                    icon = Icons.Default.BugReport,
                    title = "Voice & ML diagnostic log (${diagnosticEntries.size})",
                    summary = when {
                        latestError != null ->
                            "Latest error: ${latestError.message} · Tap to ${if (showDiagnosticLog) "hide" else "inspect"}"
                        diagnosticEntries.isEmpty() ->
                            "No events yet. Metadata only (timings, audio RMS, VAD, IPC — never text or audio)."
                        else ->
                            "Metadata only (no transcripts or audio). Tap to ${if (showDiagnosticLog) "hide" else "inspect"}."
                    },
                    onClick = { showDiagnosticLog = !showDiagnosticLog },
                )
            }

            if (showDiagnosticLog) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            onClick = {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                cm?.setPrimaryClip(
                                    ClipData.newPlainText("Myboard Diagnostics", diagnosticLog.exportAsText()),
                                )
                                Toast.makeText(context, "Diagnostic log copied", Toast.LENGTH_SHORT).show()
                            },
                            enabled = diagnosticEntries.isNotEmpty(),
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("Copy log")
                        }
                        OutlinedButton(
                            onClick = { diagnosticLog.clear() },
                            enabled = diagnosticEntries.isNotEmpty(),
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("Clear")
                        }
                    }
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 96.dp, max = 260.dp),
                    ) {
                        val vScroll = rememberScrollState()
                        val hScroll = rememberScrollState()
                        val displayText = if (diagnosticEntries.isEmpty()) {
                            "(No diagnostic events recorded yet)"
                        } else {
                            diagnosticEntries.asReversed().joinToString("\n") { it.formatLine() }
                        }
                        Text(
                            text = displayText,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            lineHeight = 15.sp,
                            softWrap = false,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier
                                .verticalScroll(vScroll)
                                .horizontalScroll(hScroll)
                                .padding(12.dp),
                        )
                    }
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                horizontalAlignment = Alignment.Start,
            ) {
                Text(
                    text = "Privacy guarantee: Strictly offline (no INTERNET permission). " +
                        "Microphone capture starts immediately while sherpa-onnx loads in :ml. " +
                        "Password fields hard-block dictation, incognito mode zeroes audio buffers immediately, " +
                        "and diagnostics record technical metadata only (never transcripts or audio).",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

private const val PARAKEET_ULTRA_INT4_ARCHIVE_HF_URL =
    "https://huggingface.co/drdanielbender/sherpa-onnx-nemo-parakeet-ultra-4bit/resolve/main/sherpa-onnx-nemo-parakeet-ultra-4bit.tar.bz2?download=true"

private const val PARAKEET_REDUX_INT8_ARCHIVE_URL =
    "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-nemo-parakeet-tdt-0.6b-redux-int8.tar.bz2"

private const val PARAKEET_ULTRA_INT8_ARCHIVE_HF_URL =
    "https://huggingface.co/dmk500/parakeet-ultra-sherpa-onnx-int8/resolve/main/sherpa-onnx-parakeet-ultra-int8.tar.bz2?download=true"

private const val PARAKEET_ULTRA_INT8_ARCHIVE_GH_URL =
    "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-nemo-parakeet-tdt-0.6b-ultra-int8.tar.bz2"

private fun buildAsrModelBadges(spec: AsrBundleSpec): List<ModelBadge> = buildList {
    if (spec.quantizationTag.isNotBlank()) {
        add(
            ModelBadge(
                label = spec.quantizationTag,
                style = ModelBadgeStyle.PRIMARY,
            ),
        )
    }
    add(
        ModelBadge(
            label = spec.family.displayName,
            style = ModelBadgeStyle.SECONDARY,
        ),
    )
    add(
        ModelBadge(
            label = MyboardModelRepository.formatByteSize(spec.totalSizeBytes),
            style = ModelBadgeStyle.NEUTRAL,
        ),
    )
}

private fun buildAsrVerifiedComponents(spec: AsrBundleSpec): List<String> = buildList {
    if (spec.encoderPath.isNotBlank()) add("Encoder")
    if (spec.decoderPath.isNotBlank()) add("Decoder")
    if (spec.joinerPath.isNotBlank()) add("Joiner")
    if (spec.singleModelPath.isNotBlank()) add("Model")
    if (spec.mergedDecoderPath.isNotBlank()) add("Merged Decoder")
    if (spec.preprocessorPath.isNotBlank()) add("Preprocessor")
    if (spec.hasExternalDataFiles) add("External Weights")
    if (spec.tokensPath.isNotBlank()) add("Tokens")
}

private fun buildAsrCompletedState(
    model: MyboardAsrModelRepository.ImportedAsrModel,
): ModelIntegrationUiState.Completed = ModelIntegrationUiState.Completed(
    modelId = model.id,
    displayName = model.id,
    badges = buildAsrModelBadges(model.spec) + ModelBadge(
        label = "Offline Verified",
        style = ModelBadgeStyle.TERTIARY,
        icon = Icons.Default.VerifiedUser,
    ),
    verifiedComponents = buildAsrVerifiedComponents(model.spec),
    summaryLine = "Activated as your default offline ASR bundle. Verified components:",
)

private fun buildAsrStatusSummary(
    status: AsrServiceStatus,
    desc: String,
    nThreads: Int,
    lastError: String?,
): String = when (status) {
    AsrServiceStatus.DISCONNECTED -> "Idle (service not started)"
    AsrServiceStatus.CONNECTING -> "Connecting to :ml ASR service..."
    AsrServiceStatus.IDLE_UNLOADED -> "Connected · ASR unloaded (saves RAM)"
    AsrServiceStatus.LOADING -> "Loading sherpa-onnx model in :ml..."
    AsrServiceStatus.READY -> {
        val label = desc.ifBlank { "ASR loaded" }
        "Ready · $label (threads=$nThreads)"
    }
    AsrServiceStatus.ERROR -> {
        val detail = lastError?.takeIf { it.isNotBlank() }
        if (detail != null) "Error · $detail" else "Error loading ASR model"
    }
}
