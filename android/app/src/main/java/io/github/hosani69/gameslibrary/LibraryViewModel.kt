package io.github.hosani69.gameslibrary

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.time.LocalDate
import java.util.UUID

/** The item being added or edited, with the internet matches the user can pick from. */
data class Editor(
    val item: Item,
    val isNew: Boolean,
    val matches: List<Match> = emptyList(),
    val searching: Boolean = false,
    val startPhoto: String = item.photo, // the photo when the editor opened, to tidy up after cropping
    val asking: Boolean = false,         // Claude is looking up details and the price
    val version: Int = 0,                // bumped when the item changes outside the editor's fields
)

sealed interface Capture {
    data object Idle : Capture
    data class Working(val message: String) : Capture
    data class Failed(val message: String) : Capture
}

/** A picture taken on the Missing images tab, waiting to be confirmed. */
data class PhotoShot(val itemId: String, val full: Bitmap, val square: Bitmap)

class LibraryViewModel(app: Application) : AndroidViewModel(app) {
    private val library = Library(app)
    private val saveLock = Mutex()

    private val _items = MutableStateFlow(library.load())
    val items: StateFlow<List<Item>> = _items

    private val _settings = MutableStateFlow(library.loadSettings())
    val settings: StateFlow<Settings> = _settings

    private val _capture = MutableStateFlow<Capture>(Capture.Idle)
    val capture: StateFlow<Capture> = _capture

    private val _editor = MutableStateFlow<Editor?>(null)
    val editor: StateFlow<Editor?> = _editor

    /** The picture being cropped, shown on the crop screen. */
    private val _crop = MutableStateFlow<Bitmap?>(null)
    val crop: StateFlow<Bitmap?> = _crop

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message

    private var searchJob: kotlinx.coroutines.Job? = null

    private val _aiKey = MutableStateFlow(library.loadAiKey())
    val aiKey: StateFlow<String> = _aiKey

    init {
        // Refresh exchange rates once a day when online.
        if (_settings.value.ratesDate != Rates.today()) updateRates(quiet = true)
    }

    fun photoOf(item: Item) = library.photoFile(item)

    fun hasPhoto(item: Item) = library.hasPhoto(item)

    fun newCaptureFile(): File =
        File(getApplication<Application>().cacheDir, "captures").apply { mkdirs() }.let { File(it, "capture.jpg") }

    fun messageShown() { _message.value = null }

    /* ---------- Adding from a picture ---------- */

    /** Copies a picture chosen from the gallery, then reads it like a camera photo. */
    fun processPicked(uri: Uri) {
        val target = newCaptureFile()
        _capture.value = Capture.Working("Reading the picture…")
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) { copy(uri, target) }
            if (ok) process(target) else _capture.value = Capture.Failed("Couldn't open that picture.")
        }
    }

    /** Reads a picture (one item per picture) and opens it in the editor for checking. */
    fun process(photoFile: File) {
        _capture.value = Capture.Working("Reading the picture…")
        viewModelScope.launch {
            try {
                val (item, matches) = recognize(photoFile) { _capture.value = Capture.Working(it) }
                _editor.value = Editor(item, isNew = true, matches = matches)
                _capture.value = Capture.Idle
                if (item.title.isBlank()) _message.value = "Couldn't read a title. Type it and tap Search."
                else if (aiKey.value.isNotBlank()) askClaude(overwrite = false)
                else if (matches.isEmpty()) _message.value = "No match online. Check the title and tap Search."
            } catch (e: Exception) {
                _capture.value = Capture.Failed("Couldn't read that picture. Try again with more light.")
            }
        }
    }

    /** Batch upload: one item per picture, all going to Drafts to check and add. */
    fun processBatch(uris: List<Uri>) {
        if (uris.size == 1) return processPicked(uris[0])
        viewModelScope.launch {
            var added = 0
            var failed = 0
            val newIds = mutableListOf<String>()
            uris.forEachIndexed { i, uri ->
                val step = "Picture ${i + 1} of ${uris.size}"
                _capture.value = Capture.Working("$step…")
                val file = File(newCaptureFile().parentFile, "batch-$i.jpg")
                runCatching {
                    if (!withContext(Dispatchers.IO) { copy(uri, file) }) error("unreadable")
                    val (item, _) = recognize(file) { _capture.value = Capture.Working("$step · $it") }
                    val draft = item.asDraft()
                    save(_items.value + draft)
                    if (draft.title != "Untitled") newIds += draft.id
                    added++
                }.onFailure { failed++ }
                file.delete()
            }
            _capture.value = Capture.Idle
            if (added > 0) _showDrafts.value = true
            // With Claude, details and prices are filled in afterwards, one item at a time.
            if (aiKey.value.isNotBlank() && newIds.isNotEmpty()) enqueue(newIds.map { FillJob(it, null, wiki = false, claude = true) })
            _message.value = "Added $added item${if (added == 1) "" else "s"} to Drafts" +
                (if (failed > 0) ", $failed picture${if (failed == 1) "" else "s"} couldn't be read" else "") + "."
        }
    }

    private fun Item.asDraft() = copy(title = title.ifBlank { "Untitled" }, draft = true)

    private fun copy(uri: Uri, target: File): Boolean = runCatching {
        getApplication<Application>().contentResolver.openInputStream(uri)!!.use { input ->
            target.outputStream().use { input.copyTo(it) }
        }
    }.isSuccess

    /**
     * Reads the picture and fills in the details from free public sources. With a Claude key,
     * Claude names the item and finds where it is in the picture; otherwise, or if that fails,
     * the picture is read on the phone.
     */
    private suspend fun recognize(photoFile: File, progress: (String) -> Unit): Pair<Item, List<Match>> {
        val photo = withContext(Dispatchers.Default) { Recognizer.loadUpright(photoFile) }
        photoFile.delete()
        val key = aiKey.value
        if (key.isNotBlank()) {
            progress("Claude is looking at the picture…")
            try {
                return fromClaude(photo, key)
            } catch (e: AiException) {
                _message.value = "${e.message} Read on the phone instead."
            }
        }
        return onPhone(photo, progress)
    }

    /** An item Claude named: the square image is cut around it, then the details come from the internet. */
    private suspend fun fromClaude(photo: Bitmap, key: String): Pair<Item, List<Match>> {
        val sent = Recognizer.fit(photo, 1568)
        val jpeg = withContext(Dispatchers.Default) {
            java.io.ByteArrayOutputStream().also { sent.compress(Bitmap.CompressFormat.JPEG, 85, it) }.toByteArray()
        }
        val s = Claude.identify(jpeg, sent.width, sent.height, key)
        val id = UUID.randomUUID().toString()
        val name = "$id.jpg"
        val original = "${id}_orig.jpg"
        withContext(Dispatchers.Default) {
            val square = s.box?.let { (l, t, r, b) ->
                // The box is in the pixels of the picture Claude saw; scale it to the full picture.
                val f = photo.width.toFloat() / sent.width
                val side = maxOf(r - l, b - t) * f * 1.08f
                Recognizer.cropSquare(photo, (l + r) * f / 2 - side / 2, (t + b) * f / 2 - side / 2, side)
            } ?: Recognizer.square(photo)
            savePhoto(square, File(library.photos, name))
            savePhoto(Recognizer.fit(photo, 1600), File(library.photos, original))
        }
        var item = newItem(id, name, original).copy(
            title = s.title, kind = s.kind ?: Kind.GAME, platform = normalizePlatform(s.platform), released = s.year,
        )
        val matches = runCatching { Lookup.search(s.title, s.kind) }.getOrDefault(emptyList())
        // Claude's title is kept; the first match only fills the details when it is about the same thing.
        matches.firstOrNull { related(it.title, s.title) }?.let {
            item = fill(item, Lookup.details(it), keepKind = s.kind != null).copy(title = s.title)
        }
        return item to matches
    }

    /** The original way: text and labels read on the phone (Google ML Kit), one item per picture. */
    private suspend fun onPhone(photo: Bitmap, progress: (String) -> Unit): Pair<Item, List<Match>> {
        val id = UUID.randomUUID().toString()
        val name = "$id.jpg"
        val original = "${id}_orig.jpg"
        val clues = withContext(Dispatchers.Default) {
            savePhoto(Recognizer.square(photo), File(library.photos, name))
            savePhoto(Recognizer.fit(photo, 1600), File(library.photos, original))
            val (lines, labels) = Recognizer.read(photo)
            Extractor.clues(lines, labels)
        }
        var item = newItem(id, name, original).copy(
            title = clues.title, kind = clues.kind ?: Kind.GAME, platform = normalizePlatform(clues.platform), released = clues.year,
        )
        progress("Searching the internet…")
        val matches = if (clues.title.isNotBlank()) runCatching { Lookup.search(clues.title, clues.kind) }.getOrDefault(emptyList()) else emptyList()
        matches.firstOrNull()?.let { item = fill(item, Lookup.details(it), keepKind = clues.kind != null) }
        return item to matches
    }

    private fun newItem(id: String, photo: String, original: String) = Item(
        id = id, photo = photo, title = "", kind = Kind.GAME,
        condition = Condition.NEW, cost = null, shipping = null, currency = _settings.value.currency,
        market = null, logDate = LocalDate.now().toString(), progress = Progress.NOT_STARTED, info = "",
        platform = MISC_PLATFORM, original = original,
    )

    private fun related(a: String, b: String): Boolean {
        fun norm(s: String) = s.lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()
        val x = norm(a)
        val y = norm(b)
        return x.isNotEmpty() && y.isNotEmpty() && (x in y || y in x)
    }

    /* ---------- Drafts and list import ---------- */

    private val _showDrafts = MutableStateFlow(false)
    val showDrafts: StateFlow<Boolean> = _showDrafts
    fun setShowDrafts(v: Boolean) { _showDrafts.value = v }

    /** "Looking up 3 of 20" while an imported list is being filled in from the internet. */
    private val _draftStatus = MutableStateFlow<String?>(null)
    val draftStatus: StateFlow<String?> = _draftStatus
    private var lookupJob: kotlinx.coroutines.Job? = null

    fun importFile(uri: Uri) = viewModelScope.launch {
        val text = withContext(Dispatchers.IO) {
            runCatching { getApplication<Application>().contentResolver.openInputStream(uri)!!.use { it.readBytes().decodeToString() } }.getOrNull()
        }
        if (text == null) _message.value = "Couldn't open that file" else importList(text)
    }

    /** Adds every line of a list to Drafts, then fills in details and covers from the internet. */
    fun importList(text: String) {
        val entries = ListImport.parse(text)
        if (entries.isEmpty()) {
            _message.value = "No items found. Put one title per line, or save the spreadsheet as CSV."
            return
        }
        val s = _settings.value
        val today = LocalDate.now().toString()
        val drafts = entries.map { e ->
            Item(
                id = UUID.randomUUID().toString(), photo = "", title = e.title, kind = e.kind ?: Kind.GAME,
                condition = e.condition ?: Condition.NEW, cost = e.cost, shipping = e.shipping,
                currency = e.currency.takeIf { it in s.rates } ?: s.currency, market = null,
                logDate = e.date.ifBlank { today }, progress = e.progress ?: Progress.NOT_STARTED, info = "",
                platform = e.platform.ifBlank { MISC_PLATFORM }, draft = true,
            )
        }
        save(_items.value + drafts)
        _showDrafts.value = true
        _message.value = "Imported ${drafts.size} item${if (drafts.size == 1) "" else "s"} to Drafts"
        enqueue(drafts.zip(entries) { d, e -> FillJob(d.id, e.kind, wiki = true, claude = false) })
    }

    /** One item to fill in: from Wikipedia/Wikidata ([wiki]) and/or Claude's web search ([claude]). */
    private data class FillJob(val id: String, val kind: Kind?, val wiki: Boolean, val claude: Boolean)

    private val queue = ArrayDeque<FillJob>()
    private var queued = 0
    private var done = 0

    /** Fills in drafts one at a time in the background, so the free sources aren't flooded. */
    private fun enqueue(jobs: List<FillJob>) {
        queue.addAll(jobs)
        queued += jobs.size
        if (lookupJob?.isActive == true) { status(); return }
        lookupJob = viewModelScope.launch {
            while (true) {
                val job = queue.removeFirstOrNull() ?: break
                status()
                runCatching { fillIn(job) }
                done++
            }
            queued = 0
            done = 0
            _draftStatus.value = null
        }
    }

    private fun status() {
        _draftStatus.value = "Filling in details · ${minOf(done + 1, queued)} of $queued…"
    }

    private suspend fun fillIn(job: FillJob) {
        val id = job.id
        if (job.wiki) {
            val item = _items.value.firstOrNull { it.id == id } ?: return
            val match = runCatching { Lookup.search(item.title, job.kind).firstOrNull() }.getOrNull()
            if (match != null) {
                val full = runCatching { Lookup.details(match) }.getOrDefault(match)
                val photo = if (full.image.isNotBlank()) cover(full.image, id) else ""
                val current = _items.value.firstOrNull { it.id == id } ?: return
                if (_editor.value?.item?.id != id) { // being edited by hand; leave it
                    update(fill(current, full, keepKind = job.kind != null).let { if (photo.isNotBlank() && it.photo.isBlank()) it.copy(photo = photo, original = photo) else it })
                }
            }
        }
        if (job.claude && aiKey.value.isNotBlank()) {
            val item = _items.value.firstOrNull { it.id == id } ?: return
            val d = try {
                Claude.details(item, _settings.value.currency, aiKey.value)
            } catch (e: AiException) {
                _message.value = e.message
                return
            }
            val current = _items.value.firstOrNull { it.id == id } ?: return
            if (_editor.value?.item?.id != id) update(applyAi(current, d, overwrite = false))
        }
    }

    /** Claude's details and price, filling the gaps (or replacing them when [overwrite]). */
    private fun applyAi(item: Item, d: AiDetails, overwrite: Boolean): Item {
        fun pick(old: String, new: String) = if (new.isNotBlank() && (overwrite || old.isBlank())) new else old
        val price = d.market != null && (overwrite || item.market == null)
        return item.copy(
            title = if (overwrite || item.title.isBlank()) d.title.ifBlank { item.title } else item.title,
            info = pick(item.info, d.info),
            creator = pick(item.creator, d.creator),
            publisher = pick(item.publisher, d.publisher),
            released = pick(item.released, d.released),
            genre = pick(item.genre, d.genre),
            criticScore = pick(item.criticScore, d.criticScore),
            criticSource = if (d.criticScore.isNotBlank() && (overwrite || item.criticScore.isBlank())) d.criticSource else item.criticSource,
            ageRating = pick(item.ageRating, d.ageRating),
            market = if (price) d.market else item.market,
            marketNote = if (price) "Estimate by Claude" + d.marketNote.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty() else item.marketNote,
        )
    }

    /** In the editor: asks Claude for the item's details and current price. */
    fun askClaude(overwrite: Boolean = true) {
        val e = _editor.value ?: return
        val key = aiKey.value
        if (key.isBlank()) { _message.value = "Add your Claude API key in Settings first"; return }
        if (e.item.title.isBlank()) { _message.value = "Type a title first"; return }
        _editor.value = e.copy(asking = true)
        viewModelScope.launch {
            try {
                val d = Claude.details(e.item, _settings.value.currency, key)
                _editor.update { cur ->
                    if (cur == null || cur.item.id != e.item.id) cur
                    else cur.copy(item = applyAi(cur.item, d, overwrite), asking = false, version = cur.version + 1)
                }
                _message.value = d.market?.let { "Claude estimates ${money(it, _settings.value.currency)}" } ?: "Details filled in by Claude"
            } catch (x: AiException) {
                _editor.update { it?.copy(asking = false) }
                _message.value = x.message
            }
        }
    }

    /** In Drafts: asks Claude for details and prices of every draft. */
    fun askClaudeForDrafts() {
        if (aiKey.value.isBlank()) { _message.value = "Add your Claude API key in Settings first"; return }
        val waiting = queue.map { it.id }.toSet()
        val ids = _items.value.filter { it.draft && it.id !in waiting }.map { it.id }
        enqueue(ids.map { FillJob(it, null, wiki = false, claude = true) })
    }

    /** Downloads a cover and saves it as the item's square picture; returns the file name or "". */
    private suspend fun cover(url: String, id: String): String {
        val bytes = Lookup.download(url) ?: return ""
        return withContext(Dispatchers.Default) {
            runCatching {
                val bmp = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)!!
                val side = maxOf(bmp.width, bmp.height).toFloat()
                val name = "$id.jpg"
                savePhoto(Recognizer.cropSquare(bmp, (bmp.width - side) / 2, (bmp.height - side) / 2, side), File(library.photos, name))
                name
            }.getOrDefault("")
        }
    }

    /** Moves a draft into the library. */
    fun approve(item: Item) {
        update(item.copy(draft = false))
        _message.value = "Added “${item.title}” to your library"
    }

    fun approveAll() {
        val n = _items.value.count { it.draft }
        save(_items.value.map { if (it.draft) it.copy(draft = false) else it })
        _showDrafts.value = false
        _message.value = "Added $n item${if (n == 1) "" else "s"} to your library"
    }

    fun deleteAllDrafts() {
        _items.value.filter { it.draft }.forEach { deleteFiles(it) }
        save(_items.value.filterNot { it.draft })
    }

    /* ---------- Claude ---------- */

    fun setAiKey(key: String) {
        _aiKey.value = key.trim()
        viewModelScope.launch(Dispatchers.IO) { library.saveAiKey(key) }
        _message.value = if (key.isBlank()) "Claude turned off. Pictures are read on the phone." else "Claude API key saved"
    }

    fun dismissFailure() { _capture.value = Capture.Idle }

    /* ---------- Editor ---------- */

    fun open(item: Item) { _editor.value = Editor(item, isNew = false) }

    fun edit(change: (Item) -> Item) = _editor.update { e -> e?.copy(item = change(e.item)) }

    /** Searches again with the title as it is now (after the user fixed it, for example). */
    fun searchAgain() {
        val e = _editor.value ?: return
        searchJob?.cancel()
        _editor.value = e.copy(searching = true)
        searchJob = viewModelScope.launch {
            val matches = runCatching { Lookup.search(e.item.title, e.item.kind) }.getOrDefault(emptyList())
            _editor.update { it?.copy(matches = matches, searching = false) }
            if (matches.isEmpty()) _message.value = "No matches found online"
        }
    }

    /** Uses a match the user picked: replaces the details, keeps what they paid and their notes. */
    fun pick(m: Match) {
        _editor.update { it?.copy(searching = true) }
        viewModelScope.launch {
            val full = Lookup.details(m)
            _editor.update { e -> e?.copy(item = fill(e.item, full, keepKind = false, overwrite = true), searching = false) }
        }
    }

    /** Saves the editor. [toLibrary] also moves a draft into the library. */
    fun saveEditor(toLibrary: Boolean = false) {
        val e = _editor.value ?: return
        val item = e.item.copy(title = e.item.title.trim().ifBlank { "Untitled" }, draft = e.item.draft && !toLibrary)
        if (e.item.draft && toLibrary) _message.value = "Added “${item.title}” to your library"
        if (!e.isNew && item.photo != e.startPhoto) File(library.photos, e.startPhoto).delete()
        if (e.isNew) {
            save(_items.value + item)
            _message.value = "Added “${item.title}”"
        } else {
            update(item)
        }
        _editor.value = null
    }

    fun closeEditor() {
        val e = _editor.value ?: return
        if (e.isNew) {
            deleteFiles(e.item)
        } else if (e.item.photo != e.startPhoto) {
            File(library.photos, e.item.photo).delete() // a crop that wasn't saved
        }
        _editor.value = null
    }

    /* ---------- Missing images ---------- */

    private val _shot = MutableStateFlow<PhotoShot?>(null)
    val shot: StateFlow<PhotoShot?> = _shot

    private val _shotWorking = MutableStateFlow(false)
    val shotWorking: StateFlow<Boolean> = _shotWorking

    /** Reads a camera photo for an item that has no image. Nothing is saved until it is confirmed. */
    fun readShot(itemId: String, file: File) {
        _shotWorking.value = true
        viewModelScope.launch {
            val shot = withContext(Dispatchers.Default) {
                runCatching { Recognizer.loadUpright(file).let { PhotoShot(itemId, it, Recognizer.square(it)) } }.getOrNull()
            }
            file.delete()
            _shot.value = shot
            _shotWorking.value = false
            if (shot == null) _message.value = "Couldn't open that picture. Try again."
        }
    }

    /** The same, for a picture chosen from the gallery. */
    fun readShot(itemId: String, uri: Uri) {
        val target = newCaptureFile()
        _shotWorking.value = true
        viewModelScope.launch {
            if (withContext(Dispatchers.IO) { copy(uri, target) }) readShot(itemId, target)
            else { _shotWorking.value = false; _message.value = "Couldn't open that picture." }
        }
    }

    fun rotateShot() {
        val s = _shot.value ?: return
        val turned = Bitmap.createBitmap(s.full, 0, 0, s.full.width, s.full.height, android.graphics.Matrix().apply { postRotate(90f) }, true)
        _shot.value = s.copy(full = turned, square = Recognizer.square(turned))
    }

    fun cropShot(left: Float, top: Float, side: Float) {
        val s = _shot.value ?: return
        _shot.value = s.copy(square = Recognizer.cropSquare(s.full, left, top, side))
    }

    fun discardShot() { _shot.value = null }

    /** Saves the confirmed picture as the item's image; the next item without one then comes up. */
    fun confirmShot() {
        val s = _shot.value ?: return
        val item = _items.value.firstOrNull { it.id == s.itemId } ?: run { _shot.value = null; return }
        _shotWorking.value = true
        viewModelScope.launch {
            val stamp = System.currentTimeMillis()
            val name = "${item.id}_$stamp.jpg"
            val original = "${item.id}_orig_$stamp.jpg"
            withContext(Dispatchers.Default) {
                savePhoto(s.square, File(library.photos, name))
                savePhoto(Recognizer.fit(s.full, 1600), File(library.photos, original))
            }
            listOf(item.photo, item.original).filter { it.isNotBlank() }.distinct().forEach { File(library.photos, it).delete() }
            val current = _items.value.firstOrNull { it.id == item.id }
            if (current != null) update(current.copy(photo = name, original = original))
            _shot.value = null
            _shotWorking.value = false
        }
    }

    /* ---------- Cropping ---------- */

    /** Opens the crop screen on the full original picture (or the current square for older items). */
    fun startCrop() {
        val item = _editor.value?.item ?: return
        viewModelScope.launch {
            val src = listOf(item.original, item.photo).map { File(library.photos, it) }.firstOrNull { it.isFile }
            _crop.value = src?.let { f -> withContext(Dispatchers.Default) { runCatching { Recognizer.loadUpright(f, 1600) }.getOrNull() } }
            if (_crop.value == null) _message.value = "Couldn't open the picture"
        }
    }

    fun rotateCrop() {
        val b = _crop.value ?: return
        _crop.value = Bitmap.createBitmap(b, 0, 0, b.width, b.height, android.graphics.Matrix().apply { postRotate(90f) }, true)
    }

    fun cancelCrop() { _crop.value = null }

    /** Saves the chosen square (in the picture's pixels; it may reach past the edges) as the item's image. */
    fun applyCrop(left: Float, top: Float, side: Float) {
        val src = _crop.value ?: return
        val e = _editor.value ?: return
        _crop.value = null
        viewModelScope.launch {
            val name = "${e.item.id}_${System.currentTimeMillis()}.jpg"
            withContext(Dispatchers.Default) { savePhoto(Recognizer.cropSquare(src, left, top, side), File(library.photos, name)) }
            val previous = e.item.photo
            _editor.update { it?.copy(item = it.item.copy(photo = name)) }
            if (previous != e.startPhoto) File(library.photos, previous).delete()
        }
    }

    fun deleteEditing() {
        val e = _editor.value ?: return
        delete(e.item)
        _editor.value = null
    }

    private fun fill(item: Item, m: Match, keepKind: Boolean, overwrite: Boolean = false): Item {
        fun pick(old: String, new: String) = if (new.isNotBlank() && (overwrite || old.isBlank())) new else old
        // The platform printed on the box wins; otherwise take the internet's when there is only one.
        val found = m.platforms.map { normalizePlatform(it) }.filter { it != MISC_PLATFORM }.distinct()
        val platform = when {
            item.platform.isNotBlank() && item.platform != MISC_PLATFORM && (!overwrite || found.isEmpty() || item.platform in found) -> item.platform
            found.size == 1 -> found[0]
            else -> item.platform.ifBlank { MISC_PLATFORM }
        }
        return item.copy(
            title = m.title.ifBlank { item.title },
            kind = if (keepKind) item.kind else m.kind ?: item.kind,
            info = pick(item.info, m.info),
            creator = pick(item.creator, m.creator),
            publisher = pick(item.publisher, m.publisher),
            released = pick(item.released, m.released),
            genre = pick(item.genre, m.genre),
            platform = platform,
            criticScore = pick(item.criticScore, m.criticScore),
            criticSource = if (m.criticScore.isNotBlank() && (overwrite || item.criticScore.isBlank())) m.criticSource else item.criticSource,
            ageRating = pick(item.ageRating, m.ageRating),
        )
    }

    /* ---------- Library ---------- */

    fun update(item: Item) = save(_items.value.map { if (it.id == item.id) item else it })

    fun delete(item: Item) {
        deleteFiles(item)
        save(_items.value.filterNot { it.id == item.id })
    }

    private fun deleteFiles(item: Item) =
        listOf(item.photo, item.original).filter { it.isNotBlank() }.distinct().forEach { File(library.photos, it).delete() }

    fun backup(target: Uri) = viewModelScope.launch {
        val ok = withContext(Dispatchers.IO) { runCatching { library.backup(_items.value, _settings.value, target) }.isSuccess }
        _message.value = if (ok) "Backup saved" else "Backup failed"
    }

    fun restore(source: Uri) = viewModelScope.launch {
        val result = withContext(Dispatchers.IO) { runCatching { library.restore(source, _items.value) } }
        result.onSuccess { (items, settings) ->
            save(items)
            settings?.let { setSettings(it) }
        }
        _message.value = result.fold({ "Restored. ${it.first.size} items in your library" }, { "That file isn't a Collector Inventory backup" })
    }

    /** Writes a spreadsheet of the library, amounts in the main currency. */
    fun exportReport(target: Uri) = viewModelScope.launch {
        val s = _settings.value
        val ok = withContext(Dispatchers.IO) {
            runCatching {
                fun cell(v: Any?) = v?.toString()?.let { if (it.contains(',') || it.contains('"') || it.contains('\n')) "\"" + it.replace("\"", "\"\"") + "\"" else it } ?: ""
                fun amt(v: Double?) = v?.let { "%.2f".format(java.util.Locale.US, it) }
                val header = listOf("List no.", "Title", "Type", "Status", "Quantity", "Bought from", "Platform", "Condition", "Progress", "My rating", "Critic score", "Age rating", "Developer / author", "Publisher",
                    "Released", "Genre", "Logged", "Paid currency", "Paid", "Shipping", "Total (${s.currency})",
                    "Market value (${s.currency})", "Info", "Remarks")
                val rows = _items.value.filterNot { it.draft }.sortedBy { it.title.lowercase() }.map { i ->
                    listOf(i.listNo, i.title, i.kind.label, i.status.label, i.quantity, i.source, i.platform, i.condition.label, if (i.kind == Kind.GAME) i.progress.label else "",
                        if (i.myRating > 0) i.myRating else "", listOf(i.criticScore, i.criticSource).filter { it.isNotBlank() }.joinToString(" "), i.ageRating,
                        i.creator, i.publisher, i.released, i.genre, i.logDate, i.currency, amt(i.cost), amt(i.shipping),
                        amt(s.convert(i.total, i.currency)), amt(i.market), i.info, i.notes)
                        .joinToString(",") { cell(it) }
                }
                getApplication<Application>().contentResolver.openOutputStream(target)!!.use {
                    it.write(("﻿" + (listOf(header.joinToString(",")) + rows).joinToString("\n")).toByteArray())
                }
            }.isSuccess
        }
        _message.value = if (ok) "Report saved" else "Couldn't save the report"
    }

    /* ---------- Settings ---------- */

    fun setCurrency(code: String) = setSettings(_settings.value.copy(currency = code))
    fun setSort(v: Sort) = setSettings(_settings.value.copy(sort = v))
    fun setGroup(v: Group) = setSettings(_settings.value.copy(group = v))
    fun setView(v: ViewMode) = setSettings(_settings.value.copy(view = v))
    fun setTheme(v: AppTheme) = setSettings(_settings.value.copy(theme = v))
    fun setPhotoSort(v: PhotoSort) = setSettings(_settings.value.copy(photoSort = v))

    fun setRate(code: String, perMain: Double) {
        val s = _settings.value
        // The user types "1 main = x code"; stored rates are per 1 AED.
        setSettings(s.copy(rates = s.rates + (code to perMain * s.rate(s.currency))))
    }

    fun updateRates(quiet: Boolean = false) = viewModelScope.launch {
        val fresh = Rates.fetch()
        if (fresh != null) {
            setSettings(_settings.value.copy(rates = _settings.value.rates + fresh, ratesDate = Rates.today()))
            if (!quiet) _message.value = "Exchange rates updated"
        } else if (!quiet) {
            _message.value = "Couldn't update rates. Check your connection."
        }
    }

    private fun setSettings(s: Settings) {
        _settings.value = s
        viewModelScope.launch(Dispatchers.IO) { saveLock.withLock { library.saveSettings(_settings.value) } }
    }

    private fun save(list: List<Item>) {
        _items.value = list
        // Always writes the newest list, one write at a time.
        viewModelScope.launch(Dispatchers.IO) { saveLock.withLock { library.save(_items.value) } }
    }

    private fun savePhoto(bmp: Bitmap, file: File) {
        file.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 88, it) }
    }
}
