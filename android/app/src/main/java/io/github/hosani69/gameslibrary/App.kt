@file:OptIn(ExperimentalMaterial3Api::class)

package io.github.hosani69.gameslibrary

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.AccountBox
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.viewmodel.compose.viewModel
import java.time.LocalDate

private enum class Tab(val label: String, val short: String = label) {
    LIBRARY("Library"), PHOTOS("Missing images", "No image"), ANALYTICS("Analytics"), SETTINGS("Settings"),
}

@Composable
fun App(vm: LibraryViewModel = viewModel()) {
    val settings by vm.settings.collectAsState()
    MinimalTheme(settings.theme) { Content(vm) }
}

@Composable
private fun Content(vm: LibraryViewModel) {
    val context = LocalContext.current
    val items by vm.items.collectAsState()
    val settings by vm.settings.collectAsState()
    val capture by vm.capture.collectAsState()
    val editor by vm.editor.collectAsState()
    val crop by vm.crop.collectAsState()
    val message by vm.message.collectAsState()
    val showDrafts by vm.showDrafts.collectAsState()
    val draftStatus by vm.draftStatus.collectAsState()
    val library = remember(items) { items.filterNot { it.draft } }
    val collection = remember(library) { library.filter { it.status.inCollection } }
    val drafts = remember(items) { items.filter { it.draft } }
    val missing = remember(library) { missingImages(library, vm::hasPhoto) }
    var importing by remember { mutableStateOf(false) }
    var uploadMenu by remember { mutableStateOf(false) }
    val snackbar = remember { SnackbarHostState() }
    var tab by rememberSaveable { mutableStateOf(Tab.LIBRARY) }
    var query by rememberSaveable { mutableStateOf("") }
    var filters by remember { mutableStateOf(Filters()) }

    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { taken ->
        if (taken) vm.process(vm.newCaptureFile())
    }
    // Pick one picture to check it right away, or several to add them all at once (one item per picture).
    val gallery = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) { uris: List<Uri> ->
        if (uris.isNotEmpty()) vm.processBatch(uris)
    }
    val takePhoto = {
        camera.launch(FileProvider.getUriForFile(context, "${context.packageName}.files", vm.newCaptureFile()))
    }
    val pickPhoto = { gallery.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }
    val backupLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri: Uri? ->
        if (uri != null) vm.backup(uri)
    }
    val restoreLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) vm.restore(uri)
    }
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) vm.importFile(uri)
    }
    val reportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri: Uri? ->
        if (uri != null) vm.exportReport(uri)
    }

    // The Missing images tab is there only while some items have no picture.
    LaunchedEffect(missing.isEmpty(), tab) {
        if (tab == Tab.PHOTOS && missing.isEmpty()) {
            tab = Tab.LIBRARY
            snackbar.showSnackbar("Every item has a picture now.")
        }
    }

    LaunchedEffect(message) {
        message?.let { snackbar.showSnackbar(it); vm.messageShown() }
    }

    val e = editor
    val cropping = crop
    if (cropping != null) {
        CropScreen(cropping, onRotate = vm::rotateCrop, onCancel = vm::cancelCrop, onDone = vm::applyCrop)
        return
    }
    if (importing) {
        ImportDialog(
            onDismiss = { importing = false },
            onFile = { importing = false; importLauncher.launch(arrayOf("text/*", "application/csv", "application/vnd.ms-excel", "*/*")) },
            onText = { importing = false; vm.importList(it) },
        )
    }
    when (val c = capture) {
        is Capture.Working -> WorkingScreen(c.message)
        is Capture.Failed -> FailedScreen(c.message, onRetry = { vm.dismissFailure(); takePhoto() }, onClose = vm::dismissFailure)
        Capture.Idle -> if (e != null) {
            Box {
                EditorScreen(vm, e, settings)
                SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).padding(16.dp))
            }
        } else if (showDrafts) {
            DraftsScreen(
                vm, drafts, draftStatus, snackbar,
                onImport = { importing = true }, onPictures = pickPhoto, onClose = { vm.setShowDrafts(false) },
            )
        } else {
            Scaffold(
                snackbarHost = { SnackbarHost(snackbar) },
                topBar = {
                    TopAppBar(
                        title = {
                            Column {
                                Text(tab.label, fontWeight = FontWeight.SemiBold)
                                if (tab == Tab.LIBRARY && collection.isNotEmpty()) {
                                    Text(
                                        "${collection.sumOf { it.quantity }} items · ${money(collection.sumOf { settings.convert(it.total, it.currency) }, settings.currency)}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        },
                        colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
                    )
                },
                bottomBar = {
                    NavigationBar(containerColor = MaterialTheme.colorScheme.background) {
                        Tab.entries.filter { it != Tab.PHOTOS || missing.isNotEmpty() }.forEach { t ->
                            NavigationBarItem(
                                selected = tab == t,
                                onClick = { tab = t },
                                icon = {
                                    BadgedBox(badge = { if (t == Tab.PHOTOS) Badge { Text(missingCount(missing)) } }) {
                                        Icon(
                                            when (t) {
                                                Tab.LIBRARY -> Icons.Filled.Home
                                                Tab.PHOTOS -> Icons.Filled.AccountBox
                                                Tab.ANALYTICS -> Icons.AutoMirrored.Filled.List
                                                Tab.SETTINGS -> Icons.Filled.Settings
                                            },
                                            contentDescription = null,
                                        )
                                    }
                                },
                                label = { Text(t.short, maxLines = 1) },
                                colors = NavigationBarItemDefaults.colors(indicatorColor = MaterialTheme.colorScheme.secondaryContainer),
                            )
                        }
                    }
                },
                floatingActionButton = {
                    if (tab == Tab.LIBRARY) {
                        Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Box {
                                ExtendedFloatingActionButton(
                                    onClick = { uploadMenu = true },
                                    containerColor = MaterialTheme.colorScheme.secondaryContainer,
                                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                                    text = { Text("Upload") },
                                    icon = { Icon(Icons.Filled.Add, null) },
                                )
                                DropdownMenu(expanded = uploadMenu, onDismissRequest = { uploadMenu = false }) {
                                    DropdownMenuItem(text = { Text("Pictures") }, onClick = { uploadMenu = false; pickPhoto() })
                                    DropdownMenuItem(text = { Text("List of items") }, onClick = { uploadMenu = false; importing = true })
                                }
                            }
                            ExtendedFloatingActionButton(
                                onClick = takePhoto,
                                containerColor = MaterialTheme.colorScheme.primary,
                                contentColor = MaterialTheme.colorScheme.onPrimary,
                                text = { Text("Camera") },
                                icon = { Icon(Icons.Filled.Add, null) },
                            )
                        }
                    }
                },
            ) { pad ->
                val m = Modifier.padding(pad).fillMaxSize()
                when (tab) {
                    Tab.LIBRARY -> LibraryTab(
                        vm, library, settings, query, filters, m, drafts = drafts.size,
                        onQuery = { query = it }, onFilters = { filters = it }, onOpen = vm::open,
                        onDrafts = { vm.setShowDrafts(true) },
                    )
                    Tab.PHOTOS -> PhotosTab(vm, missing, settings, m)
                    Tab.ANALYTICS -> AnalyticsTab(collection, settings, m, onExport = { reportLauncher.launch("collector-inventory-report-${LocalDate.now()}.csv") })
                    Tab.SETTINGS -> SettingsTab(
                        vm, settings, m,
                        onBackup = { backupLauncher.launch("collector-inventory-backup-${LocalDate.now()}.zip") },
                        onRestore = { restoreLauncher.launch(arrayOf("application/zip", "application/octet-stream", "*/*")) },
                    )
                }
            }
        }
    }
}

@Composable
private fun WorkingScreen(message: String) {
    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(message, style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(16.dp))
            LinearProgressIndicator(Modifier.width(180.dp))
        }
    }
}

@Composable
private fun FailedScreen(message: String, onRetry: () -> Unit, onClose: () -> Unit) {
    BackHandler(onBack = onClose)
    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).padding(32.dp), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(message, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
            Spacer(Modifier.height(16.dp))
            Button(onClick = onRetry) { Text("Take another photo") }
            TextButton(onClick = onClose) { Text("Cancel") }
        }
    }
}

/** The badge on the Missing images tab: items in the collection without a picture, or all of them if none. */
private fun missingCount(missing: List<Item>): String {
    val n = missing.count { it.status.inCollection }.takeIf { it > 0 } ?: missing.size
    return if (n > 999) "999+" else n.toString()
}
