package io.github.hosani69.gameslibrary

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider

/** Items of the library (not drafts) that have no image yet. The tab only shows while there are some. */
fun missingImages(library: List<Item>, hasPhoto: (Item) -> Boolean): List<Item> = library.filterNot(hasPhoto)

fun sortForPhotos(items: List<Item>, sort: PhotoSort, s: Settings): List<Item> {
    val byTitle = compareBy<Item> { it.title.lowercase() }
    return when (sort) {
        PhotoSort.LIST_NO -> items.sortedWith(compareBy<Item> { it.listNo ?: Int.MAX_VALUE }.then(byTitle))
        PhotoSort.TITLE_AZ -> items.sortedWith(byTitle)
        PhotoSort.TITLE_ZA -> items.sortedWith(byTitle.reversed())
        PhotoSort.NEWEST -> items.sortedWith(compareByDescending<Item> { it.logDate }.then(byTitle))
        PhotoSort.OLDEST -> items.sortedWith(compareBy<Item> { it.logDate }.then(byTitle))
        PhotoSort.PLATFORM -> items.sortedWith(compareBy<Item> { it.platform.ifBlank { "~" }.lowercase() }.then(byTitle))
        PhotoSort.TYPE -> items.sortedWith(compareBy<Item> { it.kind.ordinal }.then(byTitle))
        PhotoSort.PAID_HIGH -> items.sortedWith(compareByDescending<Item> { s.convert(it.total, it.currency) }.then(byTitle))
        PhotoSort.RELEASE_NEW -> items.sortedWith(compareByDescending<Item> { it.released.ifBlank { "0" } }.then(byTitle))
    }
}

/**
 * One item at a time: its name is shown, the user takes its picture and confirms it,
 * and the next item without a picture comes up.
 */
@Composable
fun PhotosTab(vm: LibraryViewModel, missing: List<Item>, s: Settings, modifier: Modifier) {
    val context = LocalContext.current
    val shot by vm.shot.collectAsState()
    val working by vm.shotWorking.collectAsState()
    var onlyCollection by rememberSaveable { mutableStateOf(true) }
    var skipped by rememberSaveable { mutableStateOf(listOf<String>()) }
    var chosen by rememberSaveable { mutableStateOf<String?>(null) }
    var sortMenu by remember { mutableStateOf(false) }
    var cropping by remember { mutableStateOf(false) }

    val pool = if (onlyCollection) missing.filter { it.status.inCollection } else missing
    // Skipped items go to the end of the queue, in the order they were skipped.
    val queue = remember(pool, s.photoSort, skipped) {
        val sorted = sortForPhotos(pool, s.photoSort, s)
        sorted.filterNot { it.id in skipped } + skipped.mapNotNull { id -> sorted.firstOrNull { it.id == id } }
    }
    val current = queue.firstOrNull { it.id == chosen } ?: queue.firstOrNull()
    val pending = shot?.takeIf { it.itemId == current?.id }

    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { taken ->
        val id = chosen
        if (taken && id != null) vm.readShot(id, vm.newCaptureFile())
    }
    val gallery = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri: Uri? ->
        val id = chosen
        if (uri != null && id != null) vm.readShot(id, uri)
    }
    fun takePicture(item: Item) {
        chosen = item.id
        camera.launch(FileProvider.getUriForFile(context, "${context.packageName}.files", vm.newCaptureFile()))
    }

    val sh = pending
    if (cropping && sh != null) {
        CropScreen(sh.full, onRotate = vm::rotateShot, onCancel = { cropping = false }) { l, t, side ->
            vm.cropShot(l, t, side); cropping = false
        }
        return
    }

    LazyColumn(modifier, contentPadding = PaddingValues(16.dp, 0.dp, 16.dp, 32.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "${queue.size} item${if (queue.size == 1) "" else "s"} without a picture",
                    Modifier.weight(1f),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Box {
                    TextButton(onClick = { sortMenu = true }) { Text("Sort: ${s.photoSort.label}") }
                    DropdownMenu(expanded = sortMenu, onDismissRequest = { sortMenu = false }) {
                        PhotoSort.entries.forEach { o ->
                            DropdownMenuItem(
                                text = { Text(o.label, fontWeight = if (o == s.photoSort) FontWeight.SemiBold else FontWeight.Normal) },
                                onClick = { sortMenu = false; chosen = null; vm.setPhotoSort(o) },
                            )
                        }
                    }
                }
            }
            if (missing.any { !it.status.inCollection }) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Chip("In collection", onlyCollection) { onlyCollection = true; chosen = null }
                    Chip("All statuses", !onlyCollection) { onlyCollection = false; chosen = null }
                }
            }
        }

        if (current == null) {
            item {
                Text(
                    "Every item in your collection has a picture. Pick \"All statuses\" to see wishlist, sold and other items.",
                    Modifier.fillMaxWidth().padding(vertical = 32.dp),
                    textAlign = TextAlign.Center,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            item {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(current.title.ifBlank { "Untitled" }, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
                        details(current).takeIf { it.isNotBlank() }?.let {
                            Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (current.notes.isNotBlank()) {
                            Text(current.notes, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (pending != null) {
                            Image(
                                pending.square.asImageBitmap(), contentDescription = current.title, contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(10.dp)).background(MaterialTheme.colorScheme.surface),
                            )
                        }
                        if (working) LinearProgressIndicator(Modifier.fillMaxWidth())
                        if (pending != null) {
                            Button(onClick = { vm.confirmShot(); chosen = null }, enabled = !working, modifier = Modifier.fillMaxWidth()) {
                                Text("Use this picture")
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                OutlinedButton(onClick = { cropping = true }, enabled = !working, modifier = Modifier.weight(1f)) { Text("Adjust") }
                                OutlinedButton(onClick = { vm.discardShot(); takePicture(current) }, enabled = !working, modifier = Modifier.weight(1f)) { Text("Retake") }
                            }
                        } else {
                            Button(onClick = { takePicture(current) }, enabled = !working, modifier = Modifier.fillMaxWidth().height(56.dp)) {
                                Text("Take picture")
                            }
                            Row {
                                TextButton(onClick = {
                                    chosen = current.id
                                    gallery.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                                }, enabled = !working) { Text("From gallery") }
                                Spacer(Modifier.weight(1f))
                                TextButton(onClick = {
                                    skipped = skipped.filter { it != current.id } + current.id
                                    chosen = null
                                }, enabled = !working && queue.size > 1) { Text("Skip") }
                            }
                        }
                    }
                }
            }
            val next = queue.filter { it.id != current.id }
            if (next.isNotEmpty()) {
                item {
                    Spacer(Modifier.height(4.dp))
                    Text("Up next · tap one to do it now", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                items(next, key = { it.id }) { i ->
                    Column(Modifier.fillMaxWidth().clickable(enabled = pending == null && !working) { chosen = i.id }) {
                        Row(Modifier.padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(i.title.ifBlank { "Untitled" }, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Spacer(Modifier.width(8.dp))
                            Text(i.platform.ifBlank { i.kind.label }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    }
                }
            }
        }
    }
}

private fun details(i: Item): String = buildList {
    i.listNo?.let { add("No. $it") }
    add(i.kind.label)
    if (i.platform.isNotBlank() && i.platform != MISC_PLATFORM) add(i.platform)
    add(i.condition.label)
    if (i.status != Status.OWNED) add(i.status.label)
    if (i.quantity > 1) add("×${i.quantity}")
    if (i.source.isNotBlank()) add("from ${i.source}")
}.joinToString(" · ")
