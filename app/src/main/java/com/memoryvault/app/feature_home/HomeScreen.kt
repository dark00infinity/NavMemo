package com.memoryvault.app.feature_home

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import kotlinx.coroutines.launch
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridItemSpanScope
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import com.memoryvault.app.core.common.ui.Bento
import com.memoryvault.app.core.common.ui.BrutalButton
import com.memoryvault.app.core.common.ui.BrutalSurface
import com.memoryvault.app.core.common.ui.MemoryPicture
import com.memoryvault.app.core.common.ui.Sticker
import com.memoryvault.app.core.common.ui.accentFor
import com.memoryvault.app.core.common.ui.MemoryTile
import com.memoryvault.app.feature_viewer.memoryKindLabel
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavController
import com.memoryvault.app.R
import androidx.compose.ui.res.painterResource
import androidx.compose.foundation.Image
import com.memoryvault.app.core.common.navigation.Route
import com.memoryvault.app.core.common.text.Highlighter
import com.memoryvault.app.core.common.ui.EmptyState
import com.memoryvault.app.core.common.ui.PlatformFormats
import com.memoryvault.app.core.common.ui.memoryTypeIcon
import com.memoryvault.app.core.common.util.TempFiles
import com.memoryvault.app.core.common.ui.rememberWithNotificationPermission
import com.memoryvault.app.core.domain.model.MemoryItem
import com.memoryvault.app.core.domain.model.MemoryOrigin
import com.memoryvault.app.core.domain.model.MemoryType
import com.memoryvault.app.core.domain.model.Source
import com.memoryvault.app.feature_upload.UploadViewModel
import com.memoryvault.app.ml.model.AiModelState
import java.io.File

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(navController: NavController) {
    val viewModel: HomeViewModel = hiltViewModel()
    val uploadViewModel: UploadViewModel = hiltViewModel()
    val searchViewModel: SearchViewModel = hiltViewModel()
    
    val recentMemories by viewModel.recentMemories.collectAsStateWithLifecycle()
    val memoryCount by viewModel.memoryCount.collectAsStateWithLifecycle()
    val upcomingFacts by viewModel.upcomingFacts.collectAsStateWithLifecycle()
    val factDocTypes by viewModel.factDocTypes.collectAsStateWithLifecycle()
    val uploadState by uploadViewModel.uiState.collectAsStateWithLifecycle()
    val searchUiState by searchViewModel.uiState.collectAsStateWithLifecycle()
    val aiState by viewModel.aiModelState.collectAsStateWithLifecycle()
    val downloadAi = rememberWithNotificationPermission(viewModel::downloadAiModel)
    val aiOptions by viewModel.aiModelOptions.collectAsStateWithLifecycle()
    val useGeneralFile = rememberWithNotificationPermission(viewModel::useGeneralModelFile)
    if (aiOptions.needsFallbackChoice) {
        GpuFallbackDialog(
            generalFilePresent = aiOptions.generalFilePresent,
            onGeneralFile = useGeneralFile,
            onSearchOnly = viewModel::useSearchOnly,
        )
    }
    
    val snackbarHost = remember { SnackbarHostState() }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    // The camera writes a plaintext original into the app's private cache before it is copied into the encrypted vault.
    // Its path is kept across the activity being recreated or the process being stopped while the camera app is in front
    // (common on phones with little memory), so the photo is still imported and its plaintext copy always deleted.
    var pendingCameraPath by rememberSaveable { mutableStateOf<String?>(null) }
    fun discardCameraFile() {
        pendingCameraPath?.let { File(it).delete() }
        pendingCameraPath = null
    }

    val filePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent(),
    ) { uri: Uri? ->
        uri?.let { uploadViewModel.uploadFile(it) }
    }

    val cameraLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.TakePicture(),
    ) { success ->
        val photo = pendingCameraPath?.let(::File)
        if (success && photo != null && photo.length() > 0) {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", photo)
            uploadViewModel.uploadFile(uri, photo.name, "image/jpeg")
        } else {
            // Cancelled, or the camera wrote nothing: nothing to import, and no plaintext file may stay behind.
            discardCameraFile()
        }
    }

    val scanDocument = com.memoryvault.app.feature_upload.rememberDocumentScanner { pdf ->
        val stamp = java.text.SimpleDateFormat("d MMM yyyy HH.mm", java.util.Locale.getDefault()).format(java.util.Date())
        uploadViewModel.uploadFile(pdf, "Scan $stamp.pdf", "application/pdf")
    }

    fun takePhoto() {
        val photoFile = TempFiles.newCameraFile(context)
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", photoFile)
        pendingCameraPath = photoFile.absolutePath
        cameraLauncher.launch(uri)
    }

    // A failed import must not leave the plaintext photo behind either.
    LaunchedEffect(uploadState.error) {
        if (uploadState.error != null) discardCameraFile()
    }

    // A saved item is announced in a bar at the bottom, with a way to add a note; nobody is sent to a form they did not ask for.
    val savedMessage = stringResource(R.string.upload_saved)
    val addDetails = stringResource(R.string.upload_add_details)
    LaunchedEffect(uploadState.uploadedMemoryId) {
        uploadState.uploadedMemoryId?.let { memoryId ->
            // The encrypted vault copy now exists; the plaintext original of an in-app photo is no longer needed.
            discardCameraFile()
            uploadViewModel.resetState()
            // Its own scope: the bar must stay up after the state above is cleared, which restarts this effect.
            scope.launch {
                val result = snackbarHost.showSnackbar(savedMessage, actionLabel = addDetails, duration = SnackbarDuration.Long)
                if (result == SnackbarResult.ActionPerformed) navController.navigate(Route.AddNote.createRoute(memoryId))
            }
        }
    }

    var confirmNewVault by remember { mutableStateOf(false) }
    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHost) },
        containerColor = MaterialTheme.colorScheme.background,
    ) { paddingValues ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues),
        ) {
            HomeHeader(onSettings = { navController.navigate(Route.Settings.route) })
            SearchBox(
                query = searchUiState.query,
                onChange = searchViewModel::onQueryChange,
                onDone = { focusManager.clearFocus() },
            )

            if (viewModel.canStartNewVault) {
                NoticeCard(
                    title = stringResource(R.string.vault_lost_title),
                    text = stringResource(R.string.vault_lost_text),
                    action = stringResource(R.string.vault_lost_action),
                    onAction = { confirmNewVault = true },
                )
            } else if (viewModel.databaseProblem) {
                NoticeCard(
                    title = stringResource(R.string.database_problem_title),
                    text = stringResource(R.string.database_problem_text),
                )
            }

            if (confirmNewVault) {
                AlertDialog(
                    onDismissRequest = { confirmNewVault = false },
                    title = { Text(stringResource(R.string.vault_lost_confirm_title)) },
                    text = { Text(stringResource(R.string.vault_lost_confirm_text)) },
                    confirmButton = {
                        TextButton(onClick = { confirmNewVault = false; viewModel.startNewVault() }) { Text(stringResource(R.string.vault_lost_action)) }
                    },
                    dismissButton = { TextButton(onClick = { confirmNewVault = false }) { Text(stringResource(R.string.action_cancel)) } },
                )
            }

            if (searchUiState.query.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp)
                        .padding(bottom = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    BrutalButton(
                        onClick = { focusManager.clearFocus(); searchViewModel.askCurrentQuestion() },
                        enabled = !searchUiState.isAnswering,
                    ) {
                        Icon(Icons.Filled.AutoAwesome, contentDescription = null, modifier = Modifier.size(18.dp))
                        Text(stringResource(if (searchUiState.isAnswering) R.string.action_answering else R.string.action_ask), fontWeight = FontWeight.ExtraBold)
                    }
                    if (searchUiState.quickAnswer.isNotBlank() || searchUiState.answerError != null || searchUiState.isAnswering) {
                        TextButton(onClick = searchViewModel::clearAnswer) {
                            Text(stringResource(R.string.action_clear_answer))
                        }
                    }
                }

                LazyColumn(
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 32.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (searchUiState.quickAnswer.isNotBlank() || searchUiState.answerError != null || searchUiState.isAnswering) {
                        item {
                            QuickAnswerCard(
                                uiState = searchUiState,
                                navController = navController,
                                onReport = searchViewModel::reportAnswer,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                    if (searchUiState.isSearching) {
                        item { LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.outline) }
                    } else if (searchUiState.searchFailed) {
                        item {
                            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth().padding(24.dp)) {
                                Text(stringResource(R.string.search_failed))
                                TextButton(onClick = { searchViewModel.search(searchUiState.query) }) {
                                    Text(stringResource(R.string.action_try_again))
                                }
                            }
                        }
                    } else if (searchUiState.results.isEmpty() && searchUiState.query.length >= 2) {
                        item {
                            EmptyState(
                                title = stringResource(R.string.no_matching_memories),
                                subtitle = stringResource(R.string.no_matching_memories_hint),
                            )
                        }
                    } else {
                        if (searchUiState.results.isNotEmpty() && (searchUiState.quickAnswer.isNotBlank() || searchUiState.isAnswering)) {
                            item { Sticker(stringResource(R.string.answer_matches), modifier = Modifier.padding(top = 8.dp), color = Bento.Mint) }
                        }
                        items(searchUiState.results) { result ->
                            SearchResultCard(
                                result = result,
                                onClick = { navController.navigate(Route.Viewer.createRoute(result.memoryItem.id)) },
                            )
                        }
                    }
                }
            } else {
                val aiBanner: (@Composable () -> Unit)? =
                    if (aiState !is AiModelState.Ready && aiState !is AiModelState.SearchOnly) {
                        {
                            AiModelBanner(
                                state = aiState,
                                sizeBytes = viewModel.aiModelSizeBytes,
                                onDownload = downloadAi,
                                onCancel = viewModel::cancelAiDownload,
                                onUseMobileData = viewModel::useMobileDataNow,
                            )
                        }
                    } else {
                        null
                    }
                HomeGrid(
                    memories = recentMemories,
                    count = memoryCount,
                    upcomingFacts = upcomingFacts,
                    factDocTypes = factDocTypes,
                    uploading = uploadState.isUploading,
                    aiBanner = aiBanner,
                    onPhoto = ::takePhoto,
                    onScan = scanDocument,
                    onFile = { filePicker.launch("*/*") },
                    onNote = { navController.navigate(Route.NewNote.route) },
                    onOpen = { navController.navigate(Route.Viewer.createRoute(it.id)) },
                    onOpenUpcoming = { item -> navController.navigate(Route.Viewer.createRoute(item.memoryId, item.valueText)) },
                    onPrompt = { prompt -> focusManager.clearFocus(); searchViewModel.askQuestion(prompt) },
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }

    if (uploadState.error != null) {
        AlertDialog(
            onDismissRequest = { uploadViewModel.resetState() },
            title = { Text(stringResource(R.string.upload_failed_title)) },
            text = { Text(stringResource(uploadState.error!!.res, "")) },
            confirmButton = {
                TextButton(onClick = { uploadViewModel.resetState() }) { Text(stringResource(R.string.action_ok)) }
            },
        )
    }
}

@Composable
private fun HomeHeader(onSettings: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 12.dp, top = 8.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BrutalSurface(modifier = Modifier.size(52.dp), color = Bento.Yellow, shape = RoundedCornerShape(14.dp)) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Image(painterResource(R.drawable.ic_launcher_foreground), contentDescription = null, modifier = Modifier.size(52.dp))
            }
        }
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(stringResource(R.string.app_name), style = MaterialTheme.typography.headlineMedium)
            Text(stringResource(R.string.home_tagline), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
        }
        BrutalSurface(modifier = Modifier.size(52.dp), shape = RoundedCornerShape(14.dp), onClick = onSettings) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Icon(Icons.Filled.Settings, contentDescription = stringResource(R.string.settings), modifier = Modifier.size(24.dp))
            }
        }
    }
}

@Composable
private fun SearchBox(query: String, onChange: (String) -> Unit, onDone: () -> Unit) {
    BrutalSurface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        shape = RoundedCornerShape(14.dp),
    ) {
        TextField(
            value = query,
            onValueChange = onChange,
            // A hardware keyboard's Enter is a key press, not the keyboard's Done action: without this, Compose moves focus
            // to the next control (Settings) and the key's release clicks it. Both halves are taken, and Enter acts as Done.
            modifier = Modifier.fillMaxWidth().onPreviewKeyEvent { event ->
                val enter = event.key == Key.Enter || event.key == Key.NumPadEnter
                if (enter && event.type == KeyEventType.KeyUp) onDone()
                enter
            },
            placeholder = { Text(stringResource(R.string.search_placeholder)) },
            leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
            trailingIcon = {
                if (query.isNotEmpty()) {
                    IconButton(onClick = { onChange("") }) {
                        Icon(Icons.Filled.Clear, contentDescription = stringResource(R.string.action_clear))
                    }
                }
            },
            colors = TextFieldDefaults.colors(
                focusedContainerColor = androidx.compose.ui.graphics.Color.Transparent,
                unfocusedContainerColor = androidx.compose.ui.graphics.Color.Transparent,
                focusedIndicatorColor = androidx.compose.ui.graphics.Color.Transparent,
                unfocusedIndicatorColor = androidx.compose.ui.graphics.Color.Transparent,
                cursorColor = MaterialTheme.colorScheme.outline,
            ),
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { onDone() }),
        )
    }
}

/** A message about the state of the saved items, with one action if there is one. */
@Composable
private fun NoticeCard(title: String, text: String, action: String? = null, onAction: () -> Unit = {}) {
    BrutalSurface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
        color = Bento.Coral,
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(text, style = MaterialTheme.typography.bodySmall)
            if (action != null) BrutalButton(onClick = onAction, color = Bento.Yellow) { Text(action, fontWeight = FontWeight.ExtraBold) }
        }
    }
}

/** The bento grid of the home screen: a count, four ways to add, then the latest items. */
@Composable
private fun HomeGrid(
    memories: List<MemoryItem>,
    count: Int?,
    upcomingFacts: List<UpcomingFactItem>,
    factDocTypes: Set<String>,
    uploading: Boolean,
    aiBanner: (@Composable () -> Unit)?,
    onPhoto: () -> Unit,
    onScan: () -> Unit,
    onFile: () -> Unit,
    onNote: () -> Unit,
    onOpen: (MemoryItem) -> Unit,
    onOpenUpcoming: (UpcomingFactItem) -> Unit,
    onPrompt: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val full: LazyGridItemSpanScope.() -> GridItemSpan = { GridItemSpan(maxLineSpan) }
    LazyVerticalGrid(
        columns = GridCells.Fixed(2),
        modifier = modifier,
        contentPadding = PaddingValues(start = 16.dp, end = 12.dp, top = 8.dp, bottom = 32.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (count != null) item(span = full) {
            BrutalSurface(modifier = Modifier.fillMaxWidth(), color = Bento.Beige) {
                if (count > 0) {
                    Row(modifier = Modifier.padding(18.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(count.toString(), style = MaterialTheme.typography.displayLarge)
                        Spacer(Modifier.width(16.dp))
                        Column {
                            Text(stringResource(R.string.home_stat_label), style = MaterialTheme.typography.titleMedium)
                            Text(stringResource(R.string.home_stat_hint), style = MaterialTheme.typography.labelMedium)
                        }
                    }
                } else {
                    Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Sticker(stringResource(R.string.home_library_label), color = Bento.Yellow)
                        Text(stringResource(R.string.welcome_title), style = MaterialTheme.typography.headlineMedium)
                        Text(stringResource(R.string.welcome_description), style = MaterialTheme.typography.bodyLarge)
                        Text(stringResource(R.string.welcome_search_hint), style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }
        if (uploading) {
            item(span = full) {
                BrutalSurface(modifier = Modifier.fillMaxWidth(), color = Bento.Yellow) {
                    Row(modifier = Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(modifier = Modifier.size(22.dp), strokeWidth = 3.dp, color = Bento.Ink)
                        Spacer(Modifier.width(12.dp))
                        Text(stringResource(R.string.uploading), style = MaterialTheme.typography.titleMedium)
                    }
                }
            }
        }
        aiBanner?.let { banner -> item(span = full) { banner() } }
        if (upcomingFacts.isNotEmpty()) {
            item(span = full) {
                UpcomingFactsCard(items = upcomingFacts, onOpen = onOpenUpcoming)
            }
        }
        if ((count ?: 0) > 0 && factDocTypes.isNotEmpty()) {
            item(span = full) {
                StarterPromptsRow(factDocTypes = factDocTypes, onPrompt = onPrompt)
            }
        }
        item { QuickTile(stringResource(R.string.quick_photo), Icons.Filled.PhotoCamera, Bento.Yellow, onPhoto) }
        item { QuickTile(stringResource(R.string.quick_scan), Icons.Filled.DocumentScanner, Bento.Mint, onScan) }
        item { QuickTile(stringResource(R.string.quick_file), Icons.Filled.AttachFile, Bento.Sky, onFile) }
        item { QuickTile(stringResource(R.string.quick_note), Icons.Filled.EditNote, Bento.Coral, onNote) }
        if (memories.isNotEmpty()) {
            item(span = full) {
                Row(Modifier.padding(top = 10.dp)) { Sticker(stringResource(R.string.home_recent_label), color = Bento.Mint) }
            }
            itemsIndexed(memories, key = { _, memory -> memory.id }, span = { index, _ -> GridItemSpan(if (index == 0) maxLineSpan else 1) }) { index, memory ->
                RecentTile(memory, wide = index == 0, onClick = { onOpen(memory) })
            }
        }
    }
}

@Composable
private fun QuickTile(label: String, icon: androidx.compose.ui.graphics.vector.ImageVector, color: androidx.compose.ui.graphics.Color, onClick: () -> Unit) {
    BrutalSurface(modifier = Modifier.fillMaxWidth(), color = color, onClick = onClick) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(30.dp))
            Text(label, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Black)
        }
    }
}

@Composable
private fun RecentTile(memory: MemoryItem, wide: Boolean, onClick: () -> Unit) {
    val context = LocalContext.current
    BrutalSurface(modifier = Modifier.fillMaxWidth(), onClick = onClick) {
        Column {
            MemoryPicture(memory, Modifier.fillMaxWidth().aspectRatio(if (wide) 2.2f else 1.1f), iconSize = 44.dp)
            HorizontalDivider(thickness = 2.dp, color = MaterialTheme.colorScheme.outline)
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = memory.title.ifBlank { memory.filename },
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = if (wide) 1 else 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Sticker(memoryKindLabel(memory), color = accentFor(memory.type, memory.origin == MemoryOrigin.NOTE))
                    if (memory.status == com.memoryvault.app.core.domain.model.MemoryStatus.PROCESSING) {
                        Sticker(stringResource(R.string.status_reading), color = Bento.Yellow)
                    }
                }
                Text(
                    text = PlatformFormats.date(context, memory.capturedDate.takeIf { it > 0 } ?: memory.uploadDate),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/** The GPU-only model file could not start on this phone. There is no way out but a choice, and it is remembered. */
@Composable
private fun GpuFallbackDialog(generalFilePresent: Boolean, onGeneralFile: () -> Unit, onSearchOnly: () -> Unit) {
    androidx.compose.material3.AlertDialog(
        onDismissRequest = {},
        title = { Text(stringResource(R.string.gpu_fallback_title)) },
        text = { Text(stringResource(R.string.gpu_fallback_text)) },
        confirmButton = {
            androidx.compose.material3.TextButton(onClick = onGeneralFile) {
                Text(stringResource(if (generalFilePresent) R.string.gpu_fallback_use_general else R.string.gpu_fallback_download_general))
            }
        },
        dismissButton = {
            androidx.compose.material3.TextButton(onClick = onSearchOnly) { Text(stringResource(R.string.gpu_fallback_search_only)) }
        },
    )
}

@Composable
private fun AiModelBanner(
    state: AiModelState,
    sizeBytes: Long,
    onDownload: () -> Unit,
    onCancel: () -> Unit,
    onUseMobileData: () -> Unit,
    modifier: Modifier = Modifier,
) {
    BrutalSurface(modifier = modifier.fillMaxWidth(), color = Bento.Yellow) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.AutoAwesome, contentDescription = null)
                Spacer(modifier = Modifier.width(12.dp))
                Text(stringResource(R.string.ai_banner_title), style = MaterialTheme.typography.titleMedium)
            }
            when (state) {
                is AiModelState.Downloading -> {
                    LinearProgressIndicator(progress = { state.progress / 100f }, modifier = Modifier.fillMaxWidth(), color = Bento.Ink, trackColor = androidx.compose.ui.graphics.Color.White)
                    Text(stringResource(R.string.ai_downloading, state.progress), style = MaterialTheme.typography.bodySmall)
                    TextButton(onClick = onCancel) { Text(stringResource(R.string.action_cancel), color = Bento.Ink) }
                }
                is AiModelState.WaitingForNetwork -> {
                    LinearProgressIndicator(progress = { state.progress / 100f }, modifier = Modifier.fillMaxWidth(), color = Bento.Ink, trackColor = androidx.compose.ui.graphics.Color.White)
                    Text(stringResource(R.string.ai_waiting_network, state.progress), style = MaterialTheme.typography.bodySmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        BrutalButton(onClick = onUseMobileData, color = androidx.compose.ui.graphics.Color.White) { Text(stringResource(R.string.action_use_mobile_data), fontWeight = FontWeight.ExtraBold) }
                        TextButton(onClick = onCancel) { Text(stringResource(R.string.action_cancel), color = Bento.Ink) }
                    }
                }
                else -> {
                    Text(
                        if (state is AiModelState.Failed) stringResource(state.error.res, state.detail.orEmpty())
                        else stringResource(R.string.ai_banner_offer, PlatformFormats.gigabytes(sizeBytes)),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    BrutalButton(onClick = onDownload, color = androidx.compose.ui.graphics.Color.White) {
                        Text(stringResource(if (state is AiModelState.Failed) R.string.action_try_again else R.string.action_download), fontWeight = FontWeight.ExtraBold)
                    }
                }
            }
        }
    }
}

@Composable
private fun QuickAnswerCard(
    uiState: SearchUiState,
    navController: NavController,
    onReport: (com.memoryvault.app.core.data.ReportReason, String) -> Unit,
    modifier: Modifier = Modifier,
) {
    var reporting by remember { mutableStateOf(false) }
    var showExcerpts by remember { mutableStateOf(false) }
    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
    val context = LocalContext.current
    if (reporting) {
        ReportAnswerDialog(onDismiss = { reporting = false }, onSend = { reason, note -> reporting = false; onReport(reason, note) })
    }
    BrutalSurface(modifier = modifier, color = Bento.Sky) {
        Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            // The answer is what was asked for, so it comes first. The items it is based on follow at once, because a
            // written answer can be wrong and the person must be able to check it.
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(Icons.Filled.AutoAwesome, contentDescription = null, modifier = Modifier.size(18.dp))
                Text(
                    stringResource(R.string.answer_title),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                val badgeRes = when {
                    uiState.inspectedPhotoDirectly -> R.string.answer_inspected_photo_badge
                    uiState.quickAnswer.isNotBlank() && !uiState.isAnswering && uiState.answerSources.isNotEmpty() && uiState.answerLevel != com.memoryvault.app.ml.rag.AnswerLevel.CHECK -> R.string.answer_verified_badge
                    else -> null
                }
                if (badgeRes != null) {
                    Sticker(stringResource(badgeRes), color = Bento.Mint)
                }
            }
            val answered = uiState.quickAnswer.isNotBlank() && uiState.answerError == null && !uiState.isRetrievingAnswer
            when {
                uiState.answerError != null -> {
                    Text(
                        text = stringResource(uiState.answerError.res, ""),
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Bold,
                    )
                }
                uiState.isRetrievingAnswer -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(stringResource(R.string.answer_searching), style = MaterialTheme.typography.bodyLarge)
                    }
                }
                uiState.isInspectingPhoto -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(stringResource(R.string.answer_inspecting_photo), style = MaterialTheme.typography.bodyLarge)
                    }
                }
                uiState.quickAnswer.isBlank() && uiState.isAnswering -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(stringResource(R.string.answer_writing), style = MaterialTheme.typography.bodyLarge)
                    }
                }
                else -> {
                    Text(text = uiState.quickAnswer, style = MaterialTheme.typography.titleMedium)
                    if (uiState.answerSources.isNotEmpty() && answered && uiState.answerWrittenByModel) {
                        Text(
                            text = stringResource(R.string.answer_disclaimer),
                            style = MaterialTheme.typography.labelSmall,
                            color = Bento.Ink.copy(alpha = 0.75f),
                        )
                    }
                    when (uiState.answerLevel) {
                        com.memoryvault.app.ml.rag.AnswerLevel.FOUND ->
                            Text(stringResource(R.string.answer_level_found), style = MaterialTheme.typography.labelSmall)
                        com.memoryvault.app.ml.rag.AnswerLevel.CHECK ->
                            Text(stringResource(R.string.answer_level_check), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Black)
                        else -> Unit
                    }
                    if (uiState.answerActions.isNotEmpty() && !uiState.isAnswering) {
                        AnswerActionChipsRow(actions = uiState.answerActions)
                    }
                    if (answered && !uiState.isAnswering) {
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            TextButton(onClick = {
                                clipboard.setText(AnnotatedString(uiState.quickAnswer))
                                android.widget.Toast.makeText(context, R.string.answer_copied, android.widget.Toast.LENGTH_SHORT).show()
                            }) {
                                Icon(Icons.Filled.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.answer_copy))
                            }
                            TextButton(onClick = { reporting = true }) { Text(stringResource(R.string.report_answer)) }
                        }
                    }
                }
            }

            if (uiState.answerSources.isNotEmpty()) {
                HorizontalDivider(color = Bento.Ink)
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = stringResource(R.string.answer_sources),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = { showExcerpts = !showExcerpts }) {
                            Text(stringResource(if (showExcerpts) R.string.answer_excerpts_hide else R.string.answer_excerpts_show))
                        }
                    }
                    uiState.answerSources.forEach { source ->
                        SourceRow(
                            source = source,
                            highlightWords = uiState.highlightWords,
                            showExcerpt = showExcerpts,
                            onClick = { navController.navigate(Route.Viewer.createRoute(source.fileId, uiState.proofQuery)) },
                        )
                    }
                    // Nothing the person added themselves stands behind this answer: say so, because a file that arrived on its
                    // own (a downloaded PDF, a screenshot of a message) can contain anything.
                    if (uiState.answerSources.all { it.origin == MemoryOrigin.AUTO_IMPORTED }) {
                        Text(
                            text = stringResource(R.string.answer_only_automatic),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.tertiary,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SourceRow(source: Source, highlightWords: List<String>, showExcerpt: Boolean, onClick: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 2.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = memoryTypeIcon(MemoryType.fromMime(source.mimeType)),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(16.dp),
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = source.filename,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (source.origin == MemoryOrigin.AUTO_IMPORTED) {
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = stringResource(R.string.source_added_automatically),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.tertiary,
                    maxLines = 1,
                )
            }
        }
        if (showExcerpt && source.snippet.isNotBlank()) {
            Text(
                text = highlighted(source.snippet, highlightWords),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 4,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 24.dp),
            )
        }
    }
}

/** [text] with the words that matched the question in bold on a tinted background. */
@Composable
private fun highlighted(text: String, words: List<String>): AnnotatedString {
    val marker = SpanStyle(
        fontWeight = FontWeight.Bold,
        background = MaterialTheme.colorScheme.primaryContainer,
        color = MaterialTheme.colorScheme.onPrimaryContainer,
    )
    return buildAnnotatedString {
        append(text)
        for (range in Highlighter.ranges(text, words)) {
            addStyle(marker, range.first, range.last + 1)
        }
    }
}

@Composable
private fun SearchResultCard(
    result: com.memoryvault.app.core.domain.model.SearchResult,
    onClick: () -> Unit,
) {
    val memory = result.memoryItem
    BrutalSurface(modifier = Modifier.fillMaxWidth(), onClick = onClick) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            MemoryTile(memory, size = 60.dp)
            Spacer(modifier = Modifier.width(14.dp))
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = memory.title.ifBlank { memory.filename },
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (result.matchedSnippet.isNotBlank()) {
                    Text(
                        text = result.matchedSnippet,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    text = memoryKindLabel(memory) + "  ·  " + PlatformFormats.date(LocalContext.current, memory.capturedDate.takeIf { it > 0 } ?: memory.uploadDate),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun StarterPromptsRow(factDocTypes: Set<String>, onPrompt: (String) -> Unit) {
    // Only questions about the kinds of item the person has saved, so a suggestion never opens on "not found".
    val prompts = buildList {
        if ("ticket" in factDocTypes) add(stringResource(R.string.prompt_chip_train))
        if ("bill" in factDocTypes) {
            add(stringResource(R.string.prompt_chip_bill_total))
            add(stringResource(R.string.prompt_chip_latest_bill))
        }
        if (isEmpty()) add(stringResource(R.string.prompt_chip_due_soon))
    }
    LazyRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        items(prompts) { prompt ->
            SuggestionChip(
                onClick = { onPrompt(prompt) },
                icon = { Icon(Icons.Filled.AutoAwesome, contentDescription = null, modifier = Modifier.size(16.dp)) },
                label = { Text(prompt, maxLines = 1) },
            )
        }
    }
}

@Composable
private fun UpcomingFactsCard(
    items: List<UpcomingFactItem>,
    onOpen: (UpcomingFactItem) -> Unit,
) {
    val context = LocalContext.current
    BrutalSurface(modifier = Modifier.fillMaxWidth(), color = Bento.Beige) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Sticker(stringResource(R.string.home_upcoming_label), color = Bento.Yellow)
            }
            items.forEach { item ->
                val roleLabel = when (item.role) {
                    "due_date" -> stringResource(R.string.fact_due)
                    "expiry_date" -> stringResource(R.string.fact_expires)
                    else -> stringResource(R.string.fact_scheduled)
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onOpen(item) }
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(Icons.Filled.Event, contentDescription = null, modifier = Modifier.size(16.dp))
                    Text(
                        text = "$roleLabel ${PlatformFormats.date(context, item.dateMillis)} · ${item.title}",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Icon(Icons.Filled.ChevronRight, contentDescription = null, modifier = Modifier.size(16.dp))
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AnswerActionChipsRow(actions: List<AnswerAction>) {
    val context = LocalContext.current
    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        actions.forEach { action ->
            when (action) {
                is AnswerAction.CopyCode -> {
                    val codeLabel = stringResource(action.labelRes)
                    val copiedMsg = stringResource(R.string.action_copied_toast, action.value)
                    SuggestionChip(
                        onClick = {
                            clipboard.setText(AnnotatedString(action.value))
                            android.widget.Toast.makeText(context, copiedMsg, android.widget.Toast.LENGTH_SHORT).show()
                        },
                        icon = { Icon(Icons.Filled.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp)) },
                        label = { Text("$codeLabel: ${action.value}", maxLines = 1) },
                    )
                }
                is AnswerAction.DialPhone -> SuggestionChip(
                    onClick = {
                        val dial = android.content.Intent(
                            android.content.Intent.ACTION_DIAL,
                            Uri.parse("tel:${action.phone}"),
                        )
                        runCatching { context.startActivity(dial) }
                    },
                    icon = { Icon(Icons.Filled.Call, contentDescription = null, modifier = Modifier.size(16.dp)) },
                    label = { Text(stringResource(R.string.action_dial_label, action.phone), maxLines = 1) },
                )
                is AnswerAction.AddCalendarEvent -> {
                    val eventTitle = action.title.ifBlank { stringResource(action.fallbackTitleRes) }
                    SuggestionChip(
                        onClick = {
                            val cal = android.content.Intent(android.content.Intent.ACTION_INSERT)
                                .setData(android.provider.CalendarContract.Events.CONTENT_URI)
                                .putExtra(android.provider.CalendarContract.Events.TITLE, eventTitle)
                                .putExtra(android.provider.CalendarContract.EXTRA_EVENT_BEGIN_TIME, action.dateMillis)
                                .putExtra(android.provider.CalendarContract.EXTRA_EVENT_ALL_DAY, true)
                            runCatching { context.startActivity(cal) }
                        },
                        icon = { Icon(Icons.Filled.Event, contentDescription = null, modifier = Modifier.size(16.dp)) },
                        label = { Text(stringResource(R.string.action_add_to_calendar), maxLines = 1) },
                    )
                }
            }
        }
    }
}
