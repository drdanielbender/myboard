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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material3.Button
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.unit.dp
import de.teamknowledge.myboard.llm.MlServiceStatus
import de.teamknowledge.myboard.ml.MlResidencyPolicy
import de.teamknowledge.myboard.ml.ModelImportProgress
import de.teamknowledge.myboard.ml.ModelImportStage
import de.teamknowledge.myboard.nlp.MyboardModelRepository
import androidx.compose.material.icons.filled.School
import dev.patrickgold.florisboard.app.LocalNavController
import dev.patrickgold.florisboard.app.Routes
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
fun MyboardAiSettingsScreen() {
    val context = LocalContext.current
    val navController = LocalNavController.current
    val uriHandler = LocalUriHandler.current
    val scope = rememberCoroutineScope()
    val aiPrefs by MyboardAiPreferenceStore
    val nlpManager by context.nlpManager()
    val llmClient = nlpManager.myboardLlmClient
    val residencyCoordinator = nlpManager.myboardMlResidencyCoordinator
    val personalLexiconStore = nlpManager.myboardPersonalLexiconStore
    val personalSnapshot by personalLexiconStore.snapshotFlow.collectAsState()
    val repository = remember(context) { MyboardModelRepository(context) }

    LaunchedEffect(personalLexiconStore) {
        personalLexiconStore.ensureLoaded()
    }

    val aiEnabled by aiPrefs.enabled.collectAsState()
    val activeModelName by aiPrefs.activeModelFileName.collectAsState()
    val residencyPolicyPref by aiPrefs.mlResidencyPolicy.collectAsState()
    val threads by aiPrefs.threads.collectAsState()
    val nCtx by aiPrefs.contextTokens.collectAsState()

    val mlStatus by llmClient.statusFlow.collectAsState()
    val modelInfo by llmClient.modelInfoFlow.collectAsState()

    LaunchedEffect(llmClient) {
        llmClient.refreshStatus()
    }

    var importedModels by remember { mutableStateOf(repository.listModels()) }
    val integrationStateFlow = remember {
        MutableStateFlow<ModelIntegrationUiState>(ModelIntegrationUiState.Idle)
    }
    val integrationState by integrationStateFlow.collectAsState()
    var newlyIntegratedModelName by remember { mutableStateOf<String?>(null) }
    val isImporting = integrationState is ModelIntegrationUiState.InProgress

    val openDocumentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            integrationStateFlow.value = ModelIntegrationUiState.InProgress(
                progress = ModelImportProgress(
                    stage = ModelImportStage.PREPARING,
                    sourceName = "GGUF model file",
                ),
                transferVerb = "Copying",
            )
            val result = repository.importFromUri(context, uri) { progress ->
                integrationStateFlow.value = ModelIntegrationUiState.InProgress(
                    progress = progress,
                    transferVerb = "Copying",
                )
            }
            when (result) {
                is MyboardModelRepository.ImportResult.Success -> {
                    importedModels = repository.listModels()
                    aiPrefs.activeModelFileName.set(result.model.fileName)
                    newlyIntegratedModelName = result.model.fileName
                    integrationStateFlow.value = buildGgufCompletedState(result.model)
                }
                is MyboardModelRepository.ImportResult.Error -> {
                    integrationStateFlow.value = ModelIntegrationUiState.Failed(
                        title = "GGUF model import failed",
                        message = result.message,
                    )
                }
            }
        }
    }

    val activeModel = importedModels.firstOrNull { it.fileName == activeModelName }
    val currentResidencyPolicy = MlResidencyPolicy.fromPref(residencyPolicyPref)
    val llmRuntimeVisualState = when (mlStatus) {
        MlServiceStatus.CONNECTING, MlServiceStatus.LOADING -> ModelRuntimeVisualState.LOADING
        MlServiceStatus.READY -> ModelRuntimeVisualState.READY
        MlServiceStatus.ERROR -> ModelRuntimeVisualState.ERROR
        MlServiceStatus.DISCONNECTED, MlServiceStatus.IDLE_UNLOADED -> ModelRuntimeVisualState.IDLE
    }

    val loadModelIntoRuntime: (MyboardModelRepository.ImportedGgufModel) -> Unit = { model ->
        scope.launch {
            if (residencyCoordinator.prepareForLlmLoad()) {
                llmClient.ensureModelLoaded(
                    modelPath = model.filePath,
                    nCtx = nCtx,
                    nThreads = threads,
                    useMmap = true,
                )
            }
        }
    }

    FlorisScreenNg(
        title = "Word Predictions",
        previewFieldVisible = true,
    ) { contentPadding ->
        ScrollableScreenColumn(contentPadding) {
            if (activeModel != null && activeModel.exceedsBaselineRamWarning) {
                FlorisWarningCard(
                    text = "Selected GGUF model is ${MyboardModelRepository.formatByteSize(activeModel.sizeBytes)}. " +
                        "On 4 GB devices, models around 170–220 MB (e.g. Gemma-3-270M Q4_K_M) are recommended.",
                )
            }

            SegmentedListColumn(title = "Bilingual Engine & Runtime") {
                val count = 6
                SwitchPreference(
                    aiPrefs.enabled,
                    shapes = ListItemDefaults.segmentedShapes(0, count),
                    icon = Icons.Default.AutoAwesome,
                    title = "Enable Myboard DE+EN predictions",
                    summary = "Simultaneous German + English dictionary with optional on-device GGUF transformer",
                )
                SwitchPreference(
                    aiPrefs.autoCommitEnabled,
                    shapes = ListItemDefaults.segmentedShapes(1, count),
                    title = "Auto-accept on Space & punctuation",
                    summary = "Commits the highlighted prediction on Space, punctuation, or Enter; press Backspace immediately to revert",
                    enabledIf = { aiPrefs.enabled isEqualTo true },
                )
                SwitchPreference(
                    aiPrefs.autoAcceptMostLikelyWord,
                    shapes = ListItemDefaults.segmentedShapes(2, count),
                    title = "Auto-accept most likely word",
                    summary = "Auto-accept the top predicted word or completion (not only high-confidence typo fixes) when typed text isn't a valid DE/EN word",
                    enabledIf = { (aiPrefs.enabled isEqualTo true) and (aiPrefs.autoCommitEnabled isEqualTo true) },
                )
                SwitchPreference(
                    aiPrefs.personalLearningEnabled,
                    shapes = ListItemDefaults.segmentedShapes(3, count),
                    icon = Icons.Default.School,
                    title = "Learn personal words",
                    summary = "Saves words you tap 'keep' on or type deliberately across 2+ sessions (never records passwords or incognito)",
                    enabledIf = { aiPrefs.enabled isEqualTo true },
                )
                Preference(
                    shapes = ListItemDefaults.segmentedShapes(4, count),
                    title = "Manage Learned Words",
                    summary = "${personalSnapshot.confirmedWords.size} learned, ${personalSnapshot.blockedWords.size} blocked — inspect, add, delete, or import/export TSV",
                    onClick = { navController.navigate(Routes.Settings.MyboardLearnedWords) },
                )
                Preference(
                    shapes = ListItemDefaults.segmentedShapes(5, count),
                    icon = Icons.Default.Memory,
                    title = "LLM Process (:ml) Status",
                    summary = buildStatusSummary(mlStatus, modelInfo.description, modelInfo.nCtx, modelInfo.nThreads),
                    onClick = {},
                )
            }

            if (aiEnabled && activeModel != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(
                        onClick = { loadModelIntoRuntime(activeModel) },
                        enabled = llmRuntimeVisualState != ModelRuntimeVisualState.LOADING,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(if (llmRuntimeVisualState == ModelRuntimeVisualState.LOADING) "Loading..." else "Load LLM")
                    }
                    OutlinedButton(
                        onClick = { llmClient.unloadModel() },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Unload LLM")
                    }
                }
            }

            SegmentedListColumn(title = "Download & Import GGUF Model") {
                val totalRows = 4
                Preference(
                    shapes = ListItemDefaults.segmentedShapes(0, totalRows),
                    icon = Icons.Default.Download,
                    title = "Download Gemma-3-270M Q4_K_M (Hugging Face)",
                    summary = "Opens browser to download gemma-3-270m-it-Q4_K_M.gguf (~253 MB). Then tap Import below.",
                    onClick = {
                        runCatching { uriHandler.openUri(GEMMA3_270M_Q4_K_M_URL) }
                    },
                )
                Preference(
                    shapes = ListItemDefaults.segmentedShapes(1, totalRows),
                    icon = Icons.Default.Download,
                    title = "Download Gemma-3-270M Base QAT Q4_0 (Hugging Face)",
                    summary = "Official ggml-org base model (~241 MB, QAT Q4_0 — optimal for next-word prediction). Then import below.",
                    onClick = {
                        runCatching { uriHandler.openUri(GEMMA3_270M_BASE_QAT_Q4_0_URL) }
                    },
                )
                Preference(
                    shapes = ListItemDefaults.segmentedShapes(2, totalRows),
                    icon = Icons.Default.FolderOpen,
                    title = if (isImporting) "Integrating GGUF model..." else "Import .gguf model (offline)",
                    summary = if (isImporting) {
                        "Copy & GGUF verification in progress below."
                    } else {
                        "Pick a downloaded .gguf file from device storage. Verified and copied into private storage."
                    },
                    onClick = {
                        if (!isImporting) {
                            openDocumentLauncher.launch(arrayOf("*/*"))
                        }
                    },
                )
                Preference(
                    shapes = ListItemDefaults.segmentedShapes(3, totalRows),
                    icon = if (activeModelName.isBlank()) Icons.Default.CheckCircle else Icons.Default.RadioButtonUnchecked,
                    title = "Dictionary-only mode (no LLM)",
                    summary = "Fast <2 ms DE+EN dictionary, umlaut/case folding, and typo correction only",
                    onClick = {
                        scope.launch {
                            aiPrefs.activeModelFileName.set("")
                            llmClient.unloadModel()
                        }
                    },
                )
            }

            ModelIntegrationStatusCard(
                state = integrationState,
                runtimeState = llmRuntimeVisualState,
                canLoadModel = activeModel != null,
                onLoadNow = {
                    val target = activeModel ?: return@ModelIntegrationStatusCard
                    loadModelIntoRuntime(target)
                },
                onDismiss = {
                    integrationStateFlow.value = ModelIntegrationUiState.Idle
                },
            )

            SegmentedListTitle(title = "Installed GGUF Models (${importedModels.size})")
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (importedModels.isEmpty()) {
                    EmptyModelsGuideCard(
                        title = "No offline GGUF model integrated yet",
                        step1 = "Download a quantized Gemma-3-270M .gguf file above in your browser.",
                        step2 = "Tap \"Import .gguf model\" to verify and activate it strictly offline.",
                    )
                } else {
                    importedModels.forEach { model ->
                        val isSelected = model.fileName == activeModelName
                        InstalledModelCard(
                            title = model.fileName,
                            subtitle = "Private offline storage · llama.cpp mmap ready",
                            badges = buildGgufModelBadges(model),
                            isActive = isSelected,
                            isNewlyIntegrated = model.fileName == newlyIntegratedModelName,
                            runtimeState = if (isSelected) llmRuntimeVisualState else ModelRuntimeVisualState.IDLE,
                            onSelect = {
                                scope.launch {
                                    aiPrefs.activeModelFileName.set(model.fileName)
                                    if (aiEnabled && residencyCoordinator.prepareForLlmLoad()) {
                                        llmClient.triggerLazyWarmup(
                                            modelPath = model.filePath,
                                            nCtx = nCtx,
                                            nThreads = threads,
                                        )
                                    }
                                }
                            },
                            onDelete = {
                                scope.launch {
                                    if (isSelected) {
                                        aiPrefs.activeModelFileName.set("")
                                        llmClient.unloadModel()
                                    }
                                    if (newlyIntegratedModelName == model.fileName) {
                                        newlyIntegratedModelName = null
                                        if ((integrationState as? ModelIntegrationUiState.Completed)?.modelId == model.fileName) {
                                            integrationStateFlow.value = ModelIntegrationUiState.Idle
                                        }
                                    }
                                    repository.deleteModel(model.fileName)
                                    importedModels = repository.listModels()
                                }
                            },
                        )
                    }
                }
            }

            SegmentedListColumn(title = "Performance & E Ink Tuning") {
                val count = 5
                DialogSliderPreference(
                    aiPrefs.threads,
                    shapes = ListItemDefaults.segmentedShapes(0, count),
                    icon = Icons.Default.Speed,
                    title = "LLM CPU inference threads",
                    valueLabel = { "$it threads" },
                    min = 1,
                    max = 6,
                    stepIncrement = 1,
                )
                DialogSliderPreference(
                    aiPrefs.idleUnloadSeconds,
                    shapes = ListItemDefaults.segmentedShapes(1, count),
                    title = "LLM idle unload timeout",
                    valueLabel = { "${it}s" },
                    min = 15,
                    max = 300,
                    stepIncrement = 15,
                )
                DialogSliderPreference(
                    aiPrefs.debounceMs,
                    shapes = ListItemDefaults.segmentedShapes(2, count),
                    title = "E Ink prediction debounce",
                    valueLabel = { "${it} ms" },
                    min = 50,
                    max = 250,
                    stepIncrement = 5,
                )
                DialogSliderPreference(
                    aiPrefs.contextTokens,
                    shapes = ListItemDefaults.segmentedShapes(3, count),
                    title = "Context window (n_ctx)",
                    valueLabel = { "$it tokens" },
                    min = 128,
                    max = 512,
                    stepIncrement = 64,
                )
                Preference(
                    shapes = ListItemDefaults.segmentedShapes(4, count),
                    title = "Shared :ml RAM residency",
                    summary = "${currentResidencyPolicy.label} · " +
                        if (residencyCoordinator.isMutualExclusionActive()) {
                            "Mutually exclusive with Voice ASR"
                        } else {
                            "Co-resident with Voice ASR"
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

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                horizontalAlignment = Alignment.Start,
            ) {
                Text(
                    text = "Privacy guarantee: Strictly offline (no INTERNET permission). " +
                        "Password fields and incognito mode suppress suggestions and flush the KV cache immediately.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

private const val GEMMA3_270M_Q4_K_M_URL =
    "https://huggingface.co/unsloth/gemma-3-270m-it-GGUF/resolve/main/gemma-3-270m-it-Q4_K_M.gguf?download=true"

private const val GEMMA3_270M_BASE_QAT_Q4_0_URL =
    "https://huggingface.co/ggml-org/gemma-3-270m-qat-GGUF/resolve/main/gemma-3-270m-qat-Q4_0.gguf?download=true"

private fun buildGgufModelBadges(
    model: MyboardModelRepository.ImportedGgufModel,
): List<ModelBadge> = listOf(
    ModelBadge(
        label = "GGUF v${model.ggufVersion}",
        style = ModelBadgeStyle.PRIMARY,
    ),
    ModelBadge(
        label = MyboardModelRepository.formatByteSize(model.sizeBytes),
        style = ModelBadgeStyle.NEUTRAL,
    ),
)

private fun buildGgufCompletedState(
    model: MyboardModelRepository.ImportedGgufModel,
): ModelIntegrationUiState.Completed = ModelIntegrationUiState.Completed(
    modelId = model.fileName,
    displayName = model.fileName,
    badges = buildGgufModelBadges(model) + ModelBadge(
        label = "Offline Verified",
        style = ModelBadgeStyle.TERTIARY,
        icon = Icons.Default.VerifiedUser,
    ),
    verifiedComponents = listOf("GGUF v${model.ggufVersion} Header", "Private Offline Storage"),
    summaryLine = "Activated as your default on-device language model. Verified:",
)

private fun buildStatusSummary(
    status: MlServiceStatus,
    desc: String,
    nCtx: Int,
    nThreads: Int,
): String = when (status) {
    MlServiceStatus.DISCONNECTED -> "Idle (service not started)"
    MlServiceStatus.CONNECTING -> "Connecting to :ml service..."
    MlServiceStatus.IDLE_UNLOADED -> "Connected · model unloaded (saves RAM)"
    MlServiceStatus.LOADING -> "Loading GGUF model in :ml..."
    MlServiceStatus.READY -> {
        val label = desc.ifBlank { "GGUF loaded" }
        "Ready · $label (n_ctx=$nCtx, threads=$nThreads)"
    }
    MlServiceStatus.ERROR -> "Error loading model (dictionary fallback active)"
}
