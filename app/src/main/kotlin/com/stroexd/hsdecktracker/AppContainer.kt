package com.stroexd.hsdecktracker

import android.content.Context
import android.content.res.Resources
import com.stroexd.hsdecktracker.core.cards.CardDatabase
import com.stroexd.hsdecktracker.core.cards.GameFormat
import com.stroexd.hsdecktracker.core.collection.CardCollection
import com.stroexd.hsdecktracker.core.collection.ChangedCard
import com.stroexd.hsdecktracker.core.collection.CollectionChange
import com.stroexd.hsdecktracker.core.collection.CollectionChanges
import com.stroexd.hsdecktracker.core.data.ActiveMatchJournalRepository
import com.stroexd.hsdecktracker.core.data.CardRepository
import com.stroexd.hsdecktracker.core.data.CollectionRepository
import com.stroexd.hsdecktracker.core.data.CollectionUndo
import com.stroexd.hsdecktracker.core.data.DeckRepository
import com.stroexd.hsdecktracker.core.data.GameLocales
import com.stroexd.hsdecktracker.core.data.HttpClient
import com.stroexd.hsdecktracker.core.data.MatchRepository
import com.stroexd.hsdecktracker.core.data.CompletedMatchCommitter
import com.stroexd.hsdecktracker.core.data.MatchOutboxRepository
import com.stroexd.hsdecktracker.core.data.MatchOutboxState
import com.stroexd.hsdecktracker.core.data.MatchTransferResult
import com.stroexd.hsdecktracker.core.data.MetaRepository
import com.stroexd.hsdecktracker.core.data.MetaState
import com.stroexd.hsdecktracker.core.data.SettingsRepository
import com.stroexd.hsdecktracker.core.data.VisualCaptureMode
import com.stroexd.hsdecktracker.core.data.VisualEvidenceEntry
import com.stroexd.hsdecktracker.core.data.VisualEvidenceRepository
import com.stroexd.hsdecktracker.core.data.VisualEvidenceStatus
import com.stroexd.hsdecktracker.core.data.BookmarkFeedback
import com.stroexd.hsdecktracker.core.data.BookmarkWorkflow
import com.stroexd.hsdecktracker.core.deck.Deck
import com.stroexd.hsdecktracker.core.meta.DeckPrediction
import com.stroexd.hsdecktracker.core.meta.FormatDetection
import com.stroexd.hsdecktracker.core.meta.MetaDeck
import com.stroexd.hsdecktracker.core.meta.MetaSnapshot
import com.stroexd.hsdecktracker.core.meta.OpponentPredictor
import com.stroexd.hsdecktracker.core.fusion.FusionImportRepository
import com.stroexd.hsdecktracker.core.fusion.FusionImportResult
import com.stroexd.hsdecktracker.core.fusion.FusionImporter
import com.stroexd.hsdecktracker.core.fusion.PostMatchCollectionRepository
import com.stroexd.hsdecktracker.core.fusion.PostMatchLogSnapshot
import com.stroexd.hsdecktracker.core.fusion.FusionImportState
import com.stroexd.hsdecktracker.core.stats.MatchResult
import com.stroexd.hsdecktracker.core.stats.MatchRecord
import com.stroexd.hsdecktracker.core.tracker.GameEvent
import com.stroexd.hsdecktracker.core.tracker.TrackerController
import com.stroexd.hsdecktracker.core.tracker.TrackerState
import com.stroexd.hsdecktracker.core.vision.CardNameIndex
import com.stroexd.hsdecktracker.core.vision.CollectionEvent
import com.stroexd.hsdecktracker.core.vision.CollectionScanner
import com.stroexd.hsdecktracker.core.vision.CollectionWatcher
import com.stroexd.hsdecktracker.core.vision.OcrFrame
import com.stroexd.hsdecktracker.core.vision.VisionGameTracker
import com.stroexd.hsdecktracker.vision.CapturePacing
import com.stroexd.hsdecktracker.vision.VisualEvidenceRecorder
import android.graphics.Bitmap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.io.File
import java.time.ZoneId
import java.util.Locale
import java.util.UUID

data class RecognitionStatus(
    val active: Boolean = false,
    val phase: VisionGameTracker.Phase = VisionGameTracker.Phase.IDLE,
    /** Only filled while the recognition debug line is shown (saves overlay redraws). */
    val recognized: List<String> = emptyList(),
    val frames: Int = 0,
    /** Frames that needed text recognition; the others were unchanged and reused the last result. */
    val ocrFrames: Int = 0,
    /** Set while the collection is read from Hearthstone instead of tracking games. */
    val scan: ScanProgress? = null,
)

data class ScanProgress(
    val pages: Int = 0,
    val cards: Int = 0,
    val copies: Int = 0,
    val lastPage: List<String> = emptyList(),
)

private sealed interface MatchJournalCommand {
    data class Barrier(val completion: kotlinx.coroutines.CompletableDeferred<Unit>) : MatchJournalCommand
    data class Save(val state: TrackerState) : MatchJournalCommand
    data class Clear(val draftId: String) : MatchJournalCommand
    data class Commit(val record: MatchRecord, val clearDraft: Boolean) : MatchJournalCommand
}

data class MatchExportSummary(
    val written: Int,
    val alreadyPresent: Int,
    val failed: Int,
)

/** The latest change the app made to the collection on its own, shown in the overlay. */
data class CollectionActivity(
    val id: Long,
    val kind: Kind,
    val cards: List<ChangedCard>,
    val dust: Int,
    /** Null while the change is only proposed (mass disenchant). */
    val undo: CollectionUndo?,
) {
    enum class Kind { PACK, DISENCHANT, CRAFT, MASS_DISENCHANT }
}

class AppContainer(context: Context) {
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val dataDir = File(context.filesDir, "data")
    private val cacheDir = File(context.filesDir, "cache")

    val okHttpClient: OkHttpClient = HttpClient.defaultClient()
    val http = HttpClient(okHttpClient)

    val settings = SettingsRepository(dataDir)
    val visualEvidence = VisualEvidenceRepository(dataDir)
    private val visualEvidenceRecorder = VisualEvidenceRecorder(File(context.filesDir, "visual-evidence"))
    val decks = DeckRepository(dataDir)
    val collection = CollectionRepository(dataDir)
    val matches = MatchRepository(dataDir)
    val fusionImports = FusionImportRepository(dataDir)
    val postMatchCollections = PostMatchCollectionRepository(dataDir)
    private val postMatchRecovery = appScope.async { postMatchCollections.recoverInterrupted() }
    private val fusionImporter = FusionImporter(fusionImports, ZoneId.systemDefault())
    private val fusionRecovery = appScope.async { fusionImports.recoverInterrupted() }
    private val activeMatchJournal = ActiveMatchJournalRepository(dataDir)
    private val matchJournalCommands = Channel<MatchJournalCommand>(Channel.UNLIMITED)
    private val matchExporter = CompletedMatchExporter(context)
    val matchOutbox = MatchOutboxRepository(dataDir)
    private val completedMatchCommitter = CompletedMatchCommitter(matches, matchOutbox) { record ->
        val folder = settings.value.matchExportFolder ?: error(appContext.getString(R.string.match_export_folder_missing))
        when (matchExporter.export(record, folder)) {
            CompletedMatchExporter.Result.WRITTEN -> MatchTransferResult.WRITTEN
            CompletedMatchExporter.Result.ALREADY_PRESENT -> MatchTransferResult.ALREADY_PRESENT
        }
    }
    private val appContext = context.applicationContext
    val cards = CardRepository(cacheDir, http)
    val meta = MetaRepository(cacheDir, http)
    val tracker = TrackerController()
    private val stoppedCaptures = com.stroexd.hsdecktracker.core.data.StoppedCaptureRepository(dataDir)
    val recognitionProducers = com.stroexd.hsdecktracker.core.vision.CaptureProducerRegistry()
    fun latestStoppedCapture(): File? = stoppedCaptures.latest()

    private val _activeCoachFinishTarget = MutableStateFlow<String?>(null)
    val activeCoachFinishTarget = _activeCoachFinishTarget.asStateFlow()
    private var activeFinishLease: Long? = null

    @Synchronized fun requestActiveCoachFinish(draftId: String): Boolean {
        if (_activeCoachFinishTarget.value != null) return _activeCoachFinishTarget.value == draftId
        if (draftId.isBlank()) return false
        activeFinishLease = recognitionProducers.acquireFinishLease()
        _activeCoachFinishTarget.value = draftId
        return true
    }

    @Synchronized fun closeActiveCoachFinish(draftId: String) {
        if (_activeCoachFinishTarget.value != draftId) return
        _activeCoachFinishTarget.value = null
        activeFinishLease?.let(recognitionProducers::releaseFinishLease)
        activeFinishLease = null
    }

    suspend fun latestActiveCoachFinish(): String? = withContext(Dispatchers.IO) { stoppedCaptures.latestFinishDraftId() }

    private suspend fun awaitMatchJournal() {
        val completion = kotlinx.coroutines.CompletableDeferred<Unit>()
        matchJournalCommands.send(MatchJournalCommand.Barrier(completion))
        kotlinx.coroutines.withTimeout(10_000) { completion.await() }
    }

    private val activeCaptureFinisher by lazy {
        com.stroexd.hsdecktracker.core.fusion.ActiveCaptureFinisher(tracker,
            preserve = { state -> withContext(Dispatchers.IO) { stoppedCaptures.preserve(state); Unit } },
            preserveFinish = { state, time -> withContext(Dispatchers.IO) { stoppedCaptures.preserveFinish(state, time) } },
            recover = { id -> withContext(Dispatchers.IO) { stoppedCaptures.finishFor(id) } },
            stopProducers = {
                try { kotlinx.coroutines.withTimeout(10_000) { recognitionProducers.stopAll() } }
                catch (failure: kotlinx.coroutines.TimeoutCancellationException) {
                    throw IllegalStateException("Recognition has not finished stopping. Capture retained; no log search started. Reopen and retry after shutdown.", failure)
                }
            },
            settleJournal = { awaitMatchJournal() }, savedMatch = matches::get,
            commit = { record ->
                // Local commit only. Coach JSON/ZIP remains an explicit save-picker choice.
                completedMatchCommitter.commit(record, transferEnabled = false)
                checkNotNull(matches.get(record.id))
            })
    }

    suspend fun prepareActiveCoachFinish(draftId: String): com.stroexd.hsdecktracker.core.fusion.ActiveCapturePreparation {
        val lease = recognitionProducers.acquireFinishLease()
        try { return activeCaptureFinisher.prepare(draftId) }
        finally { recognitionProducers.releaseFinishLease(lease) }
    }

    suspend fun confirmActiveCoachResult(draftId: String, result: MatchResult): MatchRecord {
        val lease = recognitionProducers.acquireFinishLease()
        try { return activeCaptureFinisher.confirmKnownResult(draftId, result) }
        finally { recognitionProducers.releaseFinishLease(lease) }
    }

    suspend fun activeCoachCaptureForTroubleshooting(draftId: String): File = withContext(Dispatchers.IO) {
        stoppedCaptures.finishFor(draftId)?.let { stoppedCaptures.preserve(it.state) }
            ?: checkNotNull(stoppedCaptures.snapshotFor(draftId)) { "No preserved snapshot for this capture; live capture was not cleared." }
    }

    /** Verify an immutable private snapshot before the existing stop callback clears the draft. */
    suspend fun stopTrackingPreservingCapture(): File? {
        var preserved: File? = null
        tracker.state.value?.takeIf { it.draftActive }?.let { state ->
            preserved = withContext(Dispatchers.IO) { stoppedCaptures.preserve(state) }
        }
        try { kotlinx.coroutines.withTimeout(10_000) { recognitionProducers.stopAll() } }
        catch (failure: kotlinx.coroutines.TimeoutCancellationException) {
            throw IllegalStateException("Recognition has not finished stopping. Capture retained; no log search started. Wait and retry or export troubleshooting.", failure)
        }
        com.stroexd.hsdecktracker.core.data.CaptureStopCoordinator.stop(tracker) { state ->
            preserved = withContext(Dispatchers.IO) { stoppedCaptures.preserve(state) }
        }
        return preserved ?: withContext(Dispatchers.IO) { stoppedCaptures.latest() }
    }

    suspend fun prepareCoachExport(record: com.stroexd.hsdecktracker.core.fusion.TrackerEvidenceInput, zipped: Boolean): Pair<File, String> = withContext(Dispatchers.IO) {
        val job = kotlinx.coroutines.currentCoroutineContext()
        val originalFile = fusionImports.artifactForExport(record.id)
        val original = originalFile.inputStream().use {
            com.stroexd.hsdecktracker.core.fusion.FusionTransportIO.read(it, 32 * 1024 * 1024) { job.ensureActive() }
        }
        // Repository filename is its immutable logical fusion ID, not the tracker ID.
        val entry = fusionImports.entries.value.single { it.matchId == record.id && it.state == FusionImportState.FUSED_LOCAL }
        val prepared = com.stroexd.hsdecktracker.core.fusion.CoachEvidenceExport.prepare(original, originalFile.nameWithoutExtension) { job.ensureActive() }
        val companion = record.savedRecord?.let { saved -> com.stroexd.hsdecktracker.core.fusion.CoachEvidenceExport.withSavedMatch(prepared, saved, entry) }
            ?: prepared.copy(savedMatchConsistency = "CAPTURE_ONLY_OUTCOME_UNKNOWN", message = prepared.message + " Captured outcome and completion remain UNKNOWN; excluded from W/L statistics.")
        job.ensureActive()
        val bytes = if (zipped) com.stroexd.hsdecktracker.core.fusion.CoachEvidenceExport.zip(original, companion) { job.ensureActive() }
            else com.stroexd.hsdecktracker.core.fusion.CoachEvidenceExport.json(original, companion) { job.ensureActive() }
        val dir = File(appContext.cacheDir, "coach-export").apply { check(isDirectory || mkdirs()) }
        val output = File.createTempFile("coach-", if (zipped) ".zip" else ".json", dir)
        output.writeBytes(bytes)
        output to com.stroexd.hsdecktracker.ui.stats.coachNotice(companion)

    }


    private fun input(record: MatchRecord) = com.stroexd.hsdecktracker.core.fusion.EvidenceAdapters.tracker(record)
    suspend fun prepareCoachExport(record: MatchRecord, zipped: Boolean) = prepareCoachExport(input(record), zipped)
    suspend fun collectPostMatchLogs(record: MatchRecord, sessions: List<String>, snapshot: suspend (String) -> PostMatchLogSnapshot.Snapshot) = collectPostMatchLogs(input(record), sessions, snapshot)
    suspend fun retryCollectedLogs(record: MatchRecord, collectionId: String) = retryCollectedLogs(input(record), collectionId)
    suspend fun discoverPostMatchLogs(record: MatchRecord, sessions: List<String>, snapshot: suspend (String, Long) -> PostMatchLogSnapshot.Snapshot, previous: com.stroexd.hsdecktracker.core.fusion.PostMatchDiscoveryResult? = null) = discoverPostMatchLogs(input(record), sessions, snapshot, previous)
    suspend fun reviewDiscoveredCandidate(record: MatchRecord, result: com.stroexd.hsdecktracker.core.fusion.PostMatchDiscoveryResult, sourceId: String) = reviewDiscoveredCandidate(input(record), result, sourceId)
    suspend fun exportFusedGameLogs(record: MatchRecord) = exportFusedGameLogs(input(record))
    suspend fun confirmDiscoveredMatch(record: MatchRecord, result: com.stroexd.hsdecktracker.core.fusion.PostMatchDiscoveryResult) = confirmDiscoveredMatch(input(record), result)
    suspend fun importFusionBundles(record: MatchRecord, bundles: List<ByteArray>, confirmedSourceId: String? = null) = importFusionBundles(input(record), bundles, confirmedSourceId)

    suspend fun preservedCoachCaptures() = withContext(Dispatchers.IO) { stoppedCaptures.finishes() }
    suspend fun exportCapturedGame(capture: com.stroexd.hsdecktracker.core.data.PreservedCaptureFinish): File = withContext(Dispatchers.IO) {
        check(stoppedCaptures.finishFor(capture.state.draftId) == capture) { "Capture changed; reopen preserved evidence" }
        val bytes = com.stroexd.hsdecktracker.core.fusion.EvidenceAdapters.capturedBytes(capture)
        val dir = File(appContext.cacheDir, "capture-export").apply { check(isDirectory || mkdirs()) }
        File.createTempFile("captured-", ".json", dir).also { it.writeBytes(bytes) }
    }

    /** English names are always recognized too: many play with an English client. */
    private val cardsEnglish = CardRepository(cacheDir, http, withSetNames = false)

    /** Hearthstone locale (e.g. "deDE") used for card data and the app language. */
    val gameLocale: StateFlow<String> = settings.settings
        .map { it.gameLocale(deviceLanguage()) }
        .stateIn(appScope, SharingStarted.Eagerly, settings.value.gameLocale(deviceLanguage()))

    val appLocale: StateFlow<Locale> = gameLocale
        .map(::toLocale)
        .stateIn(appScope, SharingStarted.Eagerly, toLocale(gameLocale.value))

    private val _collectionActivity = MutableStateFlow<CollectionActivity?>(null)
    val collectionActivity: StateFlow<CollectionActivity?> = _collectionActivity.asStateFlow()

    private val _recognition = MutableStateFlow(RecognitionStatus())
    val recognition: StateFlow<RecognitionStatus> = _recognition.asStateFlow()

    private var nameIndex: CardNameIndex? = null
    private var collectionNameIndex: CardNameIndex? = null
    private var nameIndexSources: Pair<CardDatabase, CardDatabase>? = null
    private var visionTracker: VisionGameTracker? = null

    @Volatile
    private var collectionScanner: CollectionScanner? = null
    private var collectionWatcher: CollectionWatcher? = null
    private var frameCount = 0
    private var ocrFrameCount = 0

    init {
        activeMatchJournal.active?.let { draft ->
            if (matches.contains(draft.draftId) || matchOutbox.contains(draft.draftId)) {
                matchJournalCommands.trySend(MatchJournalCommand.Clear(draft.draftId))
            } else {
                tracker.restore(draft)
            }
        }
        tracker.onStateChanged = { previous, current ->
            when {
                current?.draftActive == true -> matchJournalCommands.trySend(MatchJournalCommand.Save(current))
                current == null && previous != null -> matchJournalCommands.trySend(MatchJournalCommand.Clear(previous.draftId))
            }
        }
        appScope.launch {
            for (command in matchJournalCommands) {
                try {
                    processMatchJournalCommand(command)
                } catch (error: kotlinx.coroutines.CancellationException) {
                    throw error
                } catch (error: Exception) {
                    android.util.Log.e("MatchJournal", "Journal command failed", error)
                }
            }
        }
        appScope.launch {
            gameLocale.collect { locale ->
                cards.load(locale)
                if (locale != GameLocales.ENGLISH) cardsEnglish.load(GameLocales.ENGLISH)
            }
        }
        appScope.launch { appLocale.collect { Locale.setDefault(it) } }
        appScope.launch {
            combine(meta.state, cards.state) { metaState, cardState -> metaState.snapshots[GameFormat.STANDARD] to cardState.db }
                .collect { (snapshot, db) -> followRotation(snapshot, db) }
        }
        appScope.launch {
            val exportSettings = settings.value
            completedMatchCommitter.recover(
                transferEnabled = exportSettings.autoExportMatches && exportSettings.matchExportFolder != null,
            )
        }
        tracker.deckCandidates = {
            decks.decks.value.sortedByDescending { it.updatedAt } + metaDecks().map { it.toDeck(0) }
        }
        tracker.preferredOpponentIds = { metaDecks().flatMapTo(HashSet()) { it.cards.keys } }
    }

    /** New sets and rotations arrive without an app update: a new game build brings the cards, the meta the rotation. */
    fun checkForUpdates() {
        appScope.launch {
            cards.checkForUpdate()
            if (gameLocale.value != GameLocales.ENGLISH) cardsEnglish.checkForUpdate()
            meta.refresh(GameFormat.STANDARD, settings.value, cards.db)
        }
    }

    private suspend fun followRotation(snapshot: MetaSnapshot?, db: CardDatabase) {
        if (snapshot == null || !snapshot.fromHsReplay) return
        val detected = FormatDetection.fromStandardDecks(snapshot.decks, db) ?: return
        val current = settings.value
        if (current.detectedStandardSets == detected.standard && current.detectedWildSets == detected.wild) return
        settings.update { it.copy(detectedStandardSets = detected.standard, detectedWildSets = detected.wild) }
    }

    fun refreshCards() {
        appScope.launch { cards.load(gameLocale.value, forceRefresh = true) }
    }

    private fun metaDecks(): List<MetaDeck> =
        meta.state.value.snapshots[GameFormat.STANDARD]?.decks.orEmpty() +
            meta.state.value.snapshots[GameFormat.WILD]?.decks.orEmpty()

    fun predictOpponent(state: TrackerState, metaState: MetaState = meta.state.value): List<DeckPrediction> {
        val format = if (state.format == GameFormat.WILD) GameFormat.WILD else GameFormat.STANDARD
        val decks = metaState.snapshots[format]?.decks ?: return emptyList()
        if (!state.opponentClass.isPlayable) return emptyList()
        return OpponentPredictor.predict(state.opponentClass, state.opponentCards, decks)
    }

    fun finishGame(result: MatchResult) {
        val state = tracker.state.value ?: return
        val archetype = predictOpponent(state)
            .firstOrNull()
            ?.takeIf { it.matchedCards >= 2 }
            ?.deck
            ?.archetypeName
        val record = tracker.finishGame(result, archetype) ?: return
        saveCompletedMatch(record, clearDraft = true)
    }

    fun saveCompletedMatch(record: MatchRecord, clearDraft: Boolean = false) {
        matchJournalCommands.trySend(MatchJournalCommand.Commit(record, clearDraft))
    }

    private suspend fun processMatchJournalCommand(command: MatchJournalCommand) {
        when (command) {
            is MatchJournalCommand.Barrier -> command.completion.complete(Unit)
            is MatchJournalCommand.Save -> activeMatchJournal.save(command.state)
            is MatchJournalCommand.Clear -> activeMatchJournal.clear(command.draftId)
            is MatchJournalCommand.Commit -> {
                val exportSettings = settings.value
                val result = completedMatchCommitter.commit(
                    command.record,
                    transferEnabled = exportSettings.autoExportMatches && exportSettings.matchExportFolder != null,
                )
                if (command.clearDraft) activeMatchJournal.clear(command.record.id)
                if (result.entry.state == MatchOutboxState.TRANSFER_FAILED) {
                    android.util.Log.w("MatchExport", "Completed match export failed: ${result.entry.lastError}")
                    withContext(Dispatchers.Main) {
                        android.widget.Toast.makeText(appContext, R.string.match_export_failed, android.widget.Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    suspend fun exportSavedMatch(matchId: String): CompletedMatchExporter.Result {
        checkNotNull(settings.value.matchExportFolder) { appContext.getString(R.string.match_export_folder_missing) }
        val record = checkNotNull(matches.get(matchId)) { "Saved match not found" }
        val result = completedMatchCommitter.commit(record, transferEnabled = true)
        if (result.entry.state == MatchOutboxState.TRANSFER_FAILED) error(result.entry.lastError ?: "Match export failed")
        return when (result.transferResult) {
            MatchTransferResult.WRITTEN -> CompletedMatchExporter.Result.WRITTEN
            MatchTransferResult.ALREADY_PRESENT, null -> CompletedMatchExporter.Result.ALREADY_PRESENT
        }
    }

    /** Foreground manual pilot only. Reader is supplied by the explicit screen's lifecycle. */
    suspend fun collectPostMatchLogs(
        record: com.stroexd.hsdecktracker.core.fusion.TrackerEvidenceInput,
        sessions: List<String>,
        snapshot: suspend (String) -> PostMatchLogSnapshot.Snapshot,
    ): FusionImportResult {
        require(sessions.size in 1..2 && sessions.distinct().size == sessions.size) { "Select one or two sessions" }
        require(tracker.state.value?.draftActive != true) { "Finish or stop active tracking before collecting post-match logs" }
        require(fusionImports.entries.value.none { it.matchId == record.id && it.state == FusionImportState.FUSED_LOCAL }) {
            "This match is already fused locally; the manual pilot will not overwrite it"
        }
        postMatchRecovery.await()
        val entry = postMatchCollections.begin(record.id)
        try {
            for (session in sessions) {
                try {
                    postMatchCollections.retain(entry.id, snapshot(session))
                } catch (error: kotlinx.coroutines.CancellationException) { throw error
                } catch (error: Exception) {
                    postMatchCollections.recordReadFailure(entry.id, session, error.message ?: "Log read failed")
                }
            }
            return retryCollectedLogs(record, entry.id)
        } catch (error: kotlinx.coroutines.CancellationException) {
            withContext(kotlinx.coroutines.NonCancellable) { postMatchCollections.fail(entry.id, "Interrupted; retry retained raw logs") }
            throw error
        } catch (error: Exception) {
            postMatchCollections.fail(entry.id, error.message ?: "Collection failed")
            throw error
        }
    }

    suspend fun retryCollectedLogs(record: com.stroexd.hsdecktracker.core.fusion.TrackerEvidenceInput, collectionId: String): FusionImportResult {
        postMatchRecovery.await()
        val entry = postMatchCollections.entries.value.firstOrNull { it.id == collectionId && it.matchId == record.id }
            ?: error("No retained collection for this match")
        fusionImports.entries.value.firstOrNull { it.matchId == record.id && it.state == FusionImportState.FUSED_LOCAL }
            ?.let { return FusionImportResult(it, listOf(com.stroexd.hsdecktracker.core.fusion.PostMatchPresentation.EXISTING_ARTIFACT_PRESERVED)) }
        val caller = kotlinx.coroutines.currentCoroutineContext()
        val bundle = postMatchCollections.buildBundle(entry.id) { caller.ensureActive(); false }
        val bytes = withContext(Dispatchers.IO) { bundle.readBytes() }
        val hasMatches = withContext(Dispatchers.Default) {
            com.stroexd.hsdecktracker.core.fusion.EvidenceAdapters.exporterBundle(bytes).matches.isNotEmpty()
        }
        require(hasMatches) {
            "Raw log retained locally but no matches decoded; use the companion exporter or select another session"
        }
        return importFusionBundles(record, listOf(bytes))
    }

    suspend fun discoverPostMatchLogs(record: com.stroexd.hsdecktracker.core.fusion.TrackerEvidenceInput, sessions: List<String>,
        snapshot: suspend (String, Long) -> PostMatchLogSnapshot.Snapshot,
        previous: com.stroexd.hsdecktracker.core.fusion.PostMatchDiscoveryResult? = null): com.stroexd.hsdecktracker.core.fusion.PostMatchDiscoveryResult {
        require(tracker.state.value?.draftActive != true) { "Finish or stop active tracking before searching logs" }
        require(fusionImports.entries.value.none { it.matchId == record.id && it.state == FusionImportState.FUSED_LOCAL }) {
            "Already fused locally; existing artifact preserved"
        }
        postMatchRecovery.await()
        val ids = record.timeline.mapNotNull { it.cardId ?: it.dbfId?.let { id -> cards.db.byDbfId(id)?.id } }.toSet()
        return com.stroexd.hsdecktracker.core.fusion.PostMatchDiscovery(postMatchCollections, ZoneId.systemDefault())
            .searchEvidence(record, sessions, ids, previous, snapshot)
    }

    suspend fun reviewDiscoveredCandidate(record: com.stroexd.hsdecktracker.core.fusion.TrackerEvidenceInput,
        result: com.stroexd.hsdecktracker.core.fusion.PostMatchDiscoveryResult,
        sourceId: String): com.stroexd.hsdecktracker.core.fusion.PostMatchDiscoveryResult {
        require(tracker.state.value?.draftActive != true) { "Stop active tracking before reviewing logs" }
        require(fusionImports.entries.value.none { it.matchId == record.id && it.state == FusionImportState.FUSED_LOCAL }) {
            "Already fused locally; existing artifact preserved"
        }
        postMatchRecovery.await()
        val ids = record.timeline.mapNotNull { it.cardId ?: it.dbfId?.let { id -> cards.db.byDbfId(id)?.id } }.toSet()
        return com.stroexd.hsdecktracker.core.fusion.PostMatchDiscovery(postMatchCollections, ZoneId.systemDefault())
            .reviewEvidence(record, result, sourceId, ids)
    }

    suspend fun exportFusedGameLogs(record: com.stroexd.hsdecktracker.core.fusion.TrackerEvidenceInput): File {
        postMatchRecovery.await()
        val artifact = withContext(Dispatchers.IO) {
            com.stroexd.hsdecktracker.core.fusion.FusionArtifactCodec.decode(fusionImports.artifactForExport(record.id).readText())
        }
        val accepted = artifact.sources.single { it.id == artifact.pairing.acceptedSourceId }
        val incorporated = setOf(accepted.id) + accepted.parentSourceIds
        val sessionHashes = artifact.sources.filter { it.id in incorporated }.flatMap { source ->
            source.contentSha256.filterKeys { it.endsWith("/Power.log") }.map { (path, hash) -> path.substringBefore('/') to hash }
        }.distinct()
        require(sessionHashes.groupBy { it.first }.values.all { it.map { pair -> pair.second }.distinct().size == 1 }) {
            "Multiple raw revisions in fused scope; use advanced recovery"
        }
        return postMatchCollections.buildGameBundle(record.id, sessionHashes.toMap())
    }

    suspend fun confirmDiscoveredMatch(record: com.stroexd.hsdecktracker.core.fusion.TrackerEvidenceInput,
        result: com.stroexd.hsdecktracker.core.fusion.PostMatchDiscoveryResult): FusionImportResult {
        require(result.matchId == record.id && result.pairing.status == com.stroexd.hsdecktracker.core.fusion.PairingStatus.ACCEPTED) {
            "No supported discovery candidate to confirm"
        }
        require(tracker.state.value?.draftActive != true) { "Stop active tracking before fusion" }
        val caller = kotlinx.coroutines.currentCoroutineContext()
        val bytes = result.bundles.map { bundle ->
            require(postMatchCollections.entries.value.any { it.id == bundle.collectionId && it.matchId == record.id }) {
                "Discovery collection ownership changed"
            }
            val file = postMatchCollections.buildBundle(bundle.collectionId) { caller.ensureActive(); false }
            withContext(Dispatchers.IO) { file.readBytes().also {
                require(com.stroexd.hsdecktracker.core.fusion.EvidenceAdapters.sha256(it) == bundle.sha256) {
                    "Saved search evidence changed; search again"
                }
            } }
        }
        return importFusionBundles(record, bytes, checkNotNull(result.pairing.acceptedSourceId))
    }

    suspend fun importFusionBundles(record: com.stroexd.hsdecktracker.core.fusion.TrackerEvidenceInput, bundles: List<ByteArray>, confirmedSourceId: String? = null): FusionImportResult =
        withContext(Dispatchers.Default) {
            fusionRecovery.await()
            val trackerCardIds = record.timeline.mapNotNull { event ->
                event.cardId ?: event.dbfId?.let { cards.db.byDbfId(it)?.id }
            }.toSet()
            fusionImporter.importEvidence(record, bundles, trackerCardIds, confirmedSourceId)
        }

    suspend fun recordFusionAccessFailure(matchId: String, error: Throwable) {
        fusionRecovery.await()
        fusionImports.recordAccessFailure(matchId, error.message ?: "Selected evidence bundle could not be read")
    }

    suspend fun exportMissingMatches(records: List<MatchRecord> = matches.matches.value): MatchExportSummary {
        checkNotNull(settings.value.matchExportFolder) { appContext.getString(R.string.match_export_folder_missing) }
        var written = 0
        var alreadyPresent = 0
        var failed = 0
        records.forEach { record ->
            runCatching {
                completedMatchCommitter.commit(record, transferEnabled = true).let { result ->
                    if (result.entry.state == MatchOutboxState.TRANSFER_FAILED) error(result.entry.lastError ?: "Match export failed")
                    result.transferResult
                }
            }
                .onSuccess { result ->
                    when (result) {
                        MatchTransferResult.WRITTEN -> written++
                        MatchTransferResult.ALREADY_PRESENT, null -> alreadyPresent++
                    }
                }
                .onFailure { error ->
                    if (error is kotlinx.coroutines.CancellationException) throw error
                    android.util.Log.w("MatchExport", "Saved match export failed", error)
                    failed++
                }
        }
        return MatchExportSummary(written, alreadyPresent, failed)
    }

    fun onGameEvent(event: GameEvent) {
        if (event is GameEvent.GameEnded) {
            if (settings.value.autoRecordMatches) finishGame(event.result) else tracker.newGame()
            return
        }
        tracker.onGameEvent(event, cards.db)
    }

    fun selectDeckForCurrentGame(deck: Deck) {
        tracker.selectDeckForCurrentGame(deck, cards.db)
    }

    private val recognitionSessions = com.stroexd.hsdecktracker.core.vision.RecognitionSessionGate()
    @Volatile private var currentCaptureMethod: String? = null

    @Synchronized
    fun onRecognitionStarted(captureMethod: String): Long {
        visualEvidenceRecorder.failPending("Visual capture restarted before the bookmark frame arrived")
        val session = recognitionSessions.start()
        currentCaptureMethod = captureMethod
        visionTracker = null
        frameCount = 0
        ocrFrameCount = 0
        _recognition.value = RecognitionStatus(active = true, scan = _recognition.value.scan)
        checkForUpdates()
        return session
    }

    @Synchronized
    fun isRecognitionSessionCurrent(session: Long): Boolean = recognitionSessions.isCurrent(session)

    @Synchronized
    fun onRecognitionStopped(session: Long): Boolean {
        if (!recognitionSessions.stop(session)) return false
        tracker.onGameEvent(GameEvent.RecognitionStopped(System.currentTimeMillis()), cards.db)
        currentCaptureMethod = null
        visualEvidenceRecorder.failPending("Visual capture stopped before the bookmark frame arrived")
        visionTracker = null
        collectionScanner = null
        _recognition.update { it.copy(active = false, phase = VisionGameTracker.Phase.IDLE, scan = null) }
        return true
    }

    fun startCollectionScan() {
        collectionScanner = null
        _recognition.update { it.copy(scan = ScanProgress()) }
    }

    fun finishCollectionScan(save: Boolean, onSaved: (changedCards: Int) -> Unit = {}) {
        val scanner = collectionScanner
        collectionScanner = null
        _recognition.update { it.copy(scan = null) }
        if (!save || scanner == null) return
        val totals = synchronized(scanner) { scanner.totals() }
        appScope.launch {
            val changed = collection.applyScan(totals, cards.db, settings.value.formatRules)
            withContext(Dispatchers.Main) { onSaved(changed) }
        }
    }

    /** Outside of a game the versus screen stays long enough for a slower pace. */
    fun capturePacing(): CapturePacing {
        if (_recognition.value.scan != null) return CapturePacing(intervalMillis = 400, maxReuseMillis = 1_000)
        return when (_recognition.value.phase) {
            VisionGameTracker.Phase.PLAYING -> CapturePacing(intervalMillis = 500, maxReuseMillis = 1_500)
            VisionGameTracker.Phase.MULLIGAN -> CapturePacing(intervalMillis = 600, maxReuseMillis = 1_500)
            VisionGameTracker.Phase.IDLE, VisionGameTracker.Phase.ENDED -> CapturePacing(intervalMillis = 1_500, maxReuseMillis = 4_000)
        }
    }

    /** Always called from the same background thread. */
    fun onScreenFrame(frame: OcrFrame, notes: MutableList<String>? = null, reused: Boolean = false): List<GameEvent> {
        val index = currentNameIndex() ?: return emptyList()
        if (_recognition.value.scan != null) {
            scanFrame(frame, notes)
            return emptyList()
        }
        val vision = visionTracker ?: VisionGameTracker(index, contextProvider = ::recognitionContext).also { visionTracker = it }
        vision.decisionLog = notes?.let { list -> { note: String -> list += note } }
        val events = vision.onFrame(frame, freshOcr = !reused)
        var coverage = vision.takeCoverageObservation()
        events.forEach { event ->
            if (event is GameEvent.GameEnded) {
                coverage?.let { onGameEvent(it) }
                coverage = null
            }
            onGameEvent(event)
        }
        coverage?.let { onGameEvent(it) }
        if (vision.phase == VisionGameTracker.Phase.IDLE || vision.phase == VisionGameTracker.Phase.ENDED) watchMenus(frame, notes)
        followClientLanguage(vision.gameLocale)
        frameCount++
        if (!reused) ocrFrameCount++
        // Every status change redraws the overlay, so publish only what is visible
        val debug = settings.value.showRecognitionDebug
        val current = _recognition.value
        if (current.phase != vision.phase || debug || frameCount % STATUS_EVERY_FRAMES == 0) {
            _recognition.value = current.copy(
                phase = vision.phase,
                recognized = if (debug) vision.lastRecognized.take(8) else emptyList(),
                frames = frameCount,
                ocrFrames = ocrFrameCount,
            )
        }
        return events
    }

    suspend fun clearVisualEvidence() {
        visualEvidenceRecorder.clear()
        visualEvidence.clear()
    }

    /** A timestamp always persists; when capture is active, the next frame is attached without any rolling buffer. */
    private val _bookmarkFeedback = MutableSharedFlow<BookmarkFeedback>(extraBufferCapacity = 8)
    val bookmarkFeedback = _bookmarkFeedback.asSharedFlow()

    fun recordVisualBookmark() {
        val observedAt = System.currentTimeMillis()
        val id = "bookmark-$observedAt-${UUID.randomUUID()}"
        val mode = VisualCaptureMode.AUTOMATIC_ROUTE
        val (captureActive, session, captureMethod) = synchronized(this) {
            Triple(recognition.value.active, recognitionSessions.snapshot(), currentCaptureMethod)
        }
        val status = if (captureActive) VisualEvidenceStatus.KEYFRAME_PENDING else VisualEvidenceStatus.TIMESTAMP_ONLY
        val entry = VisualEvidenceEntry(
            id = id,
            observedAt = observedAt,
            matchId = tracker.state.value?.draftId,
            reason = "manual_bookmark",
            requestedCaptureMode = mode,
            status = status,
            captureMethod = if (captureActive) captureMethod else null,
        )
        appScope.launch {
            val enqueue: (((Result<com.stroexd.hsdecktracker.core.data.VisualKeyframe>) -> Unit) -> Boolean)? =
                if (!captureActive) null else { callback ->
                    synchronized(this@AppContainer) {
                        if (!recognition.value.active || !recognitionSessions.isCurrent(session)) false
                        else { visualEvidenceRecorder.requestManual(id, callback); true }
                    }
                }
            BookmarkWorkflow(visualEvidence, appScope, _bookmarkFeedback::emit).submit(entry, enqueue)
        }
    }

    /** Called from the existing recognition worker; only named trigger frames are written. */
    fun onVisualFrame(
        frame: OcrFrame,
        bitmap: Bitmap,
        contentWidth: Int,
        contentHeight: Int,
        events: List<GameEvent>,
        matchIdBeforeFrame: String?,
        ocrReused: Boolean,
    ) {
        val reason = events.firstNotNullOfOrNull { event ->
            when (event) {
                GameEvent.GameStarted -> "game_started"
                is GameEvent.TurnChanged -> "turn_${event.turn}"
                is GameEvent.GameEnded -> "game_${event.result.name.lowercase()}"
                else -> null
            }
        }
        val producingCaptureMethod = currentCaptureMethod
        visualEvidenceRecorder.onFrame(bitmap, contentWidth, contentHeight, frame.timestamp, frame, ocrReused, reason) { result ->
            val id = "trigger-${frame.timestamp}-${UUID.randomUUID()}"
            val matchId = matchIdBeforeFrame ?: tracker.state.value?.draftId
            result.onSuccess { keyframe ->
                appScope.launch {
                    visualEvidence.add(
                        VisualEvidenceEntry(
                            id = id,
                            observedAt = frame.timestamp,
                            matchId = matchId,
                            reason = requireNotNull(reason),
                            requestedCaptureMode = VisualCaptureMode.AUTOMATIC_ROUTE,
                            captureMethod = producingCaptureMethod,
                            status = VisualEvidenceStatus.KEYFRAME_SAVED,
                            keyframe = keyframe,
                        ),
                    )
                }
            }
        }
    }

    private fun watchMenus(frame: OcrFrame, notes: MutableList<String>?) {
        if (!settings.value.trackCollectionChanges) return
        val watcher = collectionWatcher ?: CollectionWatcher(currentCollectionNameIndex()).also { collectionWatcher = it }
        watcher.decisionLog = notes?.let { list -> { note: String -> list += "menu: $note" } }
        watcher.onFrame(frame).forEach { event -> appScope.launch { applyCollectionEvent(event) } }
    }

    private suspend fun applyCollectionEvent(event: CollectionEvent) {
        val db = cards.db
        val (kind, compute) = when (event) {
            is CollectionEvent.CardsReceived ->
                CollectionActivity.Kind.PACK to { c: CardCollection -> CollectionChanges.receive(c, event.copies, db) }
            is CollectionEvent.Disenchanted ->
                CollectionActivity.Kind.DISENCHANT to { c: CardCollection -> CollectionChanges.disenchant(c, event.dbfIds, event.copies, db) }
            is CollectionEvent.Crafted -> CollectionActivity.Kind.CRAFT to { c: CardCollection ->
                CollectionChanges.craft(c, event.dbfIds, event.copies, db, settings.value.formatRules)
            }
            CollectionEvent.MassDisenchantClosed -> {
                // Hearthstone doesn't show whether it was confirmed, so the overlay asks
                val proposal = CollectionChanges.withoutExtras(collection.collection.value, db)
                if (!proposal.isEmpty) showActivity(CollectionActivity.Kind.MASS_DISENCHANT, proposal, undo = null)
                return
            }
        }
        val (change, undo) = collection.apply(compute)
        if (!change.isEmpty) showActivity(kind, change, undo)
    }

    private fun showActivity(kind: CollectionActivity.Kind, change: CollectionChange, undo: CollectionUndo?) {
        _collectionActivity.value = CollectionActivity(System.currentTimeMillis(), kind, change.cards, change.dust, undo)
    }

    fun confirmMassDisenchant() {
        _collectionActivity.value = null
        appScope.launch {
            val (change, undo) = collection.apply { CollectionChanges.withoutExtras(it, cards.db) }
            if (!change.isEmpty) showActivity(CollectionActivity.Kind.MASS_DISENCHANT, change, undo)
        }
    }

    fun undoCollectionActivity() {
        val undo = _collectionActivity.value?.undo
        _collectionActivity.value = null
        if (undo != null) appScope.launch { collection.undo(undo) }
    }

    fun dismissCollectionActivity() {
        _collectionActivity.value = null
    }

    private fun scanFrame(frame: OcrFrame, notes: MutableList<String>?) {
        val scanner = collectionScanner ?: CollectionScanner(currentCollectionNameIndex()).also { collectionScanner = it }
        val progress = synchronized(scanner) {
            scanner.decisionLog = notes?.let { list -> { note: String -> list += note } }
            if (!scanner.onFrame(frame)) return
            val totals = scanner.totals()
            ScanProgress(
                pages = scanner.pageCount,
                cards = totals.size,
                copies = totals.values.sum(),
                lastPage = scanner.lastPage.map { tile ->
                    val name = cards.db.byDbfId(tile.dbfIds.first())?.name ?: tile.name
                    if (tile.copies > 1) "$name ×${tile.copies}" else name
                },
            )
        }
        _recognition.update { status -> if (status.scan != null) status.copy(scan = progress) else status }
    }

    private fun followClientLanguage(detected: String?) {
        if (detected == null || detected == settings.value.detectedGameLocale) return
        appScope.launch { settings.update { it.copy(detectedGameLocale = detected) } }
    }

    /** Cards that are plausible right now; they are matched with a slightly lower threshold. */
    private fun recognitionContext(): Set<Int> {
        val result = HashSet<Int>()
        tracker.state.value?.deckCards?.keys?.let { result += it }
        decks.decks.value.forEach { result += it.cards.keys }
        metaDecks().forEach { result += it.cards.keys }
        return result
    }

    private fun currentNameIndex(): CardNameIndex? {
        val primary = cards.db
        val english = cardsEnglish.db
        if (primary.isEmpty && english.isEmpty) return null
        val sources = primary to english
        val gameRunning = visionTracker?.phase.let { it == VisionGameTracker.Phase.MULLIGAN || it == VisionGameTracker.Phase.PLAYING }
        // Never swap the index mid-game, the game state would be lost
        if (sources != nameIndexSources && (nameIndex == null || !gameRunning)) {
            nameIndex = CardNameIndex(
                primary.recognitionCards.map { it.dbfId to it.name } + english.recognitionCards.map { it.dbfId to it.name },
            )
            nameIndexSources = sources
            collectionNameIndex = null
            visionTracker = null
            collectionWatcher = null
        }
        return nameIndex
    }

    /** Menu/collection OCR must not confuse generated cards with collectible printings. */
    private fun currentCollectionNameIndex(): CardNameIndex = collectionNameIndex ?: CardNameIndex(
        cards.db.deckCards.map { it.dbfId to it.name } + cardsEnglish.db.deckCards.map { it.dbfId to it.name },
    ).also { collectionNameIndex = it }

    private companion object {
        const val STATUS_EVERY_FRAMES = 20

        fun deviceLanguage(): String = Resources.getSystem().configuration.locales[0].language

        fun toLocale(gameLocale: String): Locale =
            Locale.forLanguageTag(gameLocale.take(2) + "-" + gameLocale.drop(2))
    }
}
