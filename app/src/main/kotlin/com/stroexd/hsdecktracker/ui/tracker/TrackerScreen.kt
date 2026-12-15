@file:OptIn(ExperimentalMaterial3Api::class)

package com.stroexd.hsdecktracker.ui.tracker

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Style
import androidx.compose.material3.Button
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import com.stroexd.hsdecktracker.R
import com.stroexd.hsdecktracker.overlay.BackgroundTracker
import com.stroexd.hsdecktracker.overlay.OverlayLauncher
import com.stroexd.hsdecktracker.overlay.rememberBackgroundTracking
import com.stroexd.hsdecktracker.overlay.rememberTrackingStarter
import com.stroexd.hsdecktracker.ui.LocalAppContainer
import com.stroexd.hsdecktracker.ui.components.ClassBadge
import com.stroexd.hsdecktracker.ui.components.EmptyState
import com.stroexd.hsdecktracker.ui.label
import com.stroexd.hsdecktracker.ui.labelRes
import com.stroexd.hsdecktracker.ui.toast

@Composable
fun TrackerScreen(navController: NavHostController) {
    val container = LocalAppContainer.current
    val context = LocalContext.current
    val state by container.tracker.state.collectAsStateWithLifecycle()
    val cardState by container.cards.state.collectAsStateWithLifecycle()
    val settings by container.settings.settings.collectAsStateWithLifecycle()
    val decks by container.decks.decks.collectAsStateWithLifecycle()
    val metaState by container.meta.state.collectAsStateWithLifecycle()
    val recognition by container.recognition.collectAsStateWithLifecycle()
    val startOverlay = rememberTrackingStarter()
    val background = rememberBackgroundTracking()
    var showBackgroundSetup by remember { mutableStateOf(false) }
    var preservedFinishes by remember { mutableStateOf(emptyList<com.stroexd.hsdecktracker.core.data.PreservedCaptureFinish>()) }
    var showPreserved by remember { mutableStateOf(false) }
    var finishRecoveryError by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(state?.draftId) {
        try { preservedFinishes = container.preservedCoachCaptures(); finishRecoveryError = null }
        catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (failure: Exception) {
            preservedFinishes = emptyList()
            finishRecoveryError = "Preserved finish could not be opened. Keep existing evidence and use game-log troubleshooting; nothing was cleared."
        }
    }
    LaunchedEffect(background) {
        if (background) showBackgroundSetup = false
    }
    if (showBackgroundSetup) {
        BackgroundSetupDialog(onDismiss = { showBackgroundSetup = false }, onUseScreenSharing = startOverlay)
    }
    if (showPreserved) AlertDialog(onDismissRequest = { showPreserved = false },
        title = { Text("Preserved captures") }, text = {
            LazyColumn(Modifier.heightIn(max = 440.dp)) {
                items(preservedFinishes, key = { it.state.draftId }) { capture ->
                    Button(modifier = Modifier.fillMaxWidth(), enabled = state?.draftActive != true || state?.draftId == capture.state.draftId, onClick = {
                        showPreserved = false
                        container.requestActiveCoachFinish(capture.state.draftId)
                    }) { Text("${java.text.DateFormat.getDateTimeInstance().format(java.util.Date(capture.stoppedAt))} • ${capture.state.draftId.takeLast(8)} • outcome Unknown") }
                }
            }
        }, confirmButton = { TextButton(onClick = { showPreserved = false }) { Text("Close") } })

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.tracker)) },
                navigationIcon = {
                    IconButton(onClick = { navController.popBackStack() }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.back))
                    }
                },
                actions = {
                    if (state != null && preservedFinishes.isNotEmpty()) TextButton(onClick = { showPreserved = true }) { Text("Captures (${preservedFinishes.size})") }
                    IconButton(onClick = { startOverlay() }) { Icon(Icons.Filled.Layers, contentDescription = stringResource(R.string.show_as_overlay)) }
                    IconButton(onClick = { showBackgroundSetup = true }) {
                        Icon(Icons.AutoMirrored.Filled.OpenInNew, contentDescription = stringResource(R.string.background_setup_title))
                    }
                    if (state != null) {
                        IconButton(onClick = {
                            container.tracker.stop()
                            OverlayLauncher.stop(context)
                        }) { Icon(Icons.Filled.Stop, contentDescription = stringResource(R.string.stop_tracker)) }
                    }
                },
            )
        },
    ) { padding ->
        val current = state
        if (current == null) {
            LazyColumn(Modifier.fillMaxSize().padding(padding), contentPadding = PaddingValues(bottom = 24.dp)) {
                finishRecoveryError?.let { reason -> item { Text(reason, Modifier.padding(16.dp)) } }
                if (preservedFinishes.isNotEmpty()) item {
                    Button(modifier = Modifier.fillMaxWidth().padding(16.dp), onClick = {
                        showPreserved = true
                    }) { Text("Preserved captures (${preservedFinishes.size})") }
                }
                item {
                    val needsSetup = !background && BackgroundTracker.isSupported
                    EmptyState(
                        icon = Icons.Filled.Style,
                        title = stringResource(
                            when {
                                recognition.active -> R.string.waiting_for_game
                                background -> R.string.background_tracking_on
                                else -> R.string.track_automatically
                            },
                        ),
                        message = if (!recognition.active && background) stringResource(R.string.just_open_hearthstone) else null,
                        actions = if (recognition.active) {
                            null
                        } else {
                            {
                                Button(onClick = { if (needsSetup) showBackgroundSetup = true else startOverlay() }) {
                                    Icon(Icons.Filled.PlayArrow, contentDescription = null)
                                    Text(
                                        stringResource(
                                            when {
                                                background -> R.string.open_hearthstone
                                                needsSetup -> R.string.set_up
                                                else -> R.string.play_and_track_button
                                            },
                                        ),
                                        Modifier.padding(start = 8.dp),
                                    )
                                }
                            }
                        },
                    )
                }
                item {
                    Text(
                        stringResource(R.string.or_pick_deck),
                        style = MaterialTheme.typography.labelLarge,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    )
                }
                items(decks.sortedByDescending { it.updatedAt }, key = { it.id }) { deck ->
                    ListItem(
                        headlineContent = { Text(deck.name) },
                        supportingContent = {
                            Text(
                                stringResource(
                                    R.string.deck_format_cards,
                                    deck.format.label(),
                                    pluralStringResource(R.plurals.card_count, deck.cardCount, deck.cardCount),
                                ),
                            )
                        },
                        leadingContent = { ClassBadge(deck.heroClass) },
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                        tonalElevation = 0.dp,
                        colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surface),
                        trailingContent = {
                            IconButton(onClick = { container.tracker.start(deck) }) { Icon(Icons.Filled.Style, contentDescription = stringResource(R.string.start)) }
                        },
                    )
                }
            }
            return@Scaffold
        }
        val predictions = remember(current.format, current.opponentClass, current.opponentCards, metaState) { container.predictOpponent(current, metaState) }
        Column(Modifier.fillMaxSize().padding(padding)) {
            if (current.draftActive) Button(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp), onClick = {
                container.requestActiveCoachFinish(current.draftId)
            }) { Text("Finish & export") }
            TrackerPanel(
                state = current,
                db = cardState.db,
                predictions = predictions,
                showOdds = settings.overlayShowOdds,
                compact = false,
                onUpdate = { container.tracker.update(it) },
                onFinish = { result ->
                    container.finishGame(result)
                    context.toast(context.getString(R.string.result_saved, context.getString(result.labelRes())))
                },
                onNewGame = { container.tracker.newGame() },
                modifier = Modifier.fillMaxSize(),
                decks = decks,
                onSelectDeck = { container.selectDeckForCurrentGame(it) },
            )
        }
    }
}
