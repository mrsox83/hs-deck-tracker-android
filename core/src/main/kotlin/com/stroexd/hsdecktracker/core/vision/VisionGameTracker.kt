package com.stroexd.hsdecktracker.core.vision

import com.stroexd.hsdecktracker.core.cards.HsClass
import com.stroexd.hsdecktracker.core.stats.MatchResult
import com.stroexd.hsdecktracker.core.stats.RecognitionCoverageState
import com.stroexd.hsdecktracker.core.tracker.GameEvent
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Normalized landscape coordinates measured on a 20:9 phone. x is first converted to that aspect
 * ratio ([boardX]): Hearthstone keeps the board height fixed and centers it horizontally.
 */
object ScreenRegions {
    const val REFERENCE_ASPECT = 2.22f

    fun boardX(x: Float, aspect: Float): Float = if (aspect <= 0f) x else 0.5f + (x - 0.5f) * aspect / REFERENCE_ASPECT

    fun toBoard(line: OcrLine, aspect: Float): OcrLine =
        if (aspect <= 0f) line else line.copy(left = boardX(line.left, aspect), right = boardX(line.right, aspect))

    fun isHand(l: OcrLine): Boolean = l.centerY >= 0.84f

    /** The enlarged hand row shown while the player touches the hand. */
    fun isHandZoomRow(l: OcrLine): Boolean = l.centerY in 0.84f..0.95f && l.centerX in 0.15f..0.85f

    fun isDrawPopup(l: OcrLine): Boolean = l.centerX >= 0.62f && l.centerY in 0.55f..0.75f

    fun isOpponentPopup(l: OcrLine): Boolean = l.centerX in 0.1f..0.48f && l.centerY in 0.15f..0.82f

    fun isMulliganCard(l: OcrLine): Boolean = l.centerX in 0.1f..0.97f && l.centerY in 0.25f..0.84f

    fun isTurnButton(l: OcrLine): Boolean = l.centerX in 0.72f..0.9f && l.centerY in 0.42f..0.58f && l.height <= 0.05f

    fun isBanner(l: OcrLine): Boolean = l.centerX in 0.35f..0.65f && l.centerY in 0.38f..0.62f

    fun isPlayerLabel(l: OcrLine): Boolean = l.centerY in 0.6f..0.78f &&
        (l.centerX in 0.18f..0.42f || l.centerX in 0.58f..0.82f) && l.height <= 0.05f

    fun isHeader(l: OcrLine): Boolean = l.centerY < 0.25f && l.centerX in 0.3f..0.7f

    /** An opponent's card flies in from the center before it settles on the left. */
    fun isOpponentCardEntering(l: OcrLine): Boolean = l.centerX >= 0.33f

    fun isTopBar(l: OcrLine): Boolean = l.centerY < 0.08f

    fun isResult(l: OcrLine): Boolean = l.centerX in 0.3f..0.7f && l.centerY in 0.3f..0.8f && l.height >= 0.03f
}

/**
 * Turns OCR frames of the Hearthstone screen into [GameEvent]s: game start (versus screen or
 * mulligan), classes (name plates, left = opponent), starting hand, drawn cards (enlarged on the
 * right or visible in the hand row), opponent plays (enlarged on the left during their turn),
 * turns (turn button) and the result.
 *
 * Only whole lines that stand alone count as card names, so names inside card texts
 * ("Herald Sinestra") or speech bubbles are ignored.
 */
class VisionGameTracker(
    private val index: CardNameIndex,
    private val contextProvider: () -> Set<Int> = { emptySet() },
    private val opponentRepeatMillis: Long = 2_500,
    private val popupRepeatMillis: Long = 4_000,
    private val idleTimeoutMillis: Long = 4 * 60_000,
    private val minGameMillis: Long = 90_000,
) {
    enum class Phase { IDLE, MULLIGAN, PLAYING, ENDED }

    var phase: Phase = Phase.IDLE
        private set

    var lastRecognized: List<String> = emptyList()
        private set

    var decisionLog: ((String) -> Unit)? = null

    private fun log(message: () -> String) {
        decisionLog?.invoke(message())
    }

    private fun describe(card: CardLine): String =
        "${card.name} \"${card.line.text}\" @%.2f/%.2f".format(java.util.Locale.ROOT, card.line.centerX, card.line.centerY)

    private class CardLine(val key: String, val name: String, val line: OcrLine)

    private class FrameInfo(
        val mulliganSignal: Boolean,
        val turn: Boolean?,
        val yourTurnBanner: Boolean,
        val result: MatchResult?,
        val openingExtraCard: Boolean,
        val choice: Boolean,
        val friendlyClass: HsClass?,
        val opponentClass: HsClass?,
        val cards: List<CardLine>,
    ) {
        val isGameIntro: Boolean
            get() = (friendlyClass != null && opponentClass != null) ||
                (mulliganSignal && (friendlyClass != null || opponentClass != null))
    }

    private val ids = HashMap<String, List<Int>>()
    private var lastActivity = 0L
    private var endedAt = 0L
    private val buttonHistory = ArrayDeque<Boolean>()
    private val localeVotes = ArrayDeque<String>()
    private var lastCoverageState: RecognitionCoverageState? = null
    private var lastCoverageEmittedAt = 0L
    private var pendingCoverage: GameEvent.RecognitionCoverageObserved? = null

    fun takeCoverageObservation(): GameEvent.RecognitionCoverageObserved? = pendingCoverage.also { pendingCoverage = null }

    /** Client language read from UI texts (e.g. the turn button), null until it is clear. */
    var gameLocale: String? = null
        private set

    private class Game(val startedAt: Long) {
        val opponentConsensus = OpeningClassConsensus()
        var friendlyClass: HsClass? = null
        var opponentClass: HsClass? = null

        val initialHand = HashMap<String, Int>()
        val keptHand = HashMap<String, Int>()
        var mulliganSignalSeen = false
        var mulliganConfirmed = false
        var framesWithoutSignal = 0
        var framesWithoutRow = 0
        var keptFrames = 0
        var lastMulliganSignal = startedAt

        var turnState: Boolean? = null
        var pendingTurn: Boolean? = null
        var ownTurnHoldUntil = 0L
        var turnCounter = 0
        var turnOrderKnown = false
        var extraCardFrames = 0
        var lastExtraCardAt = 0L
        var openingSecondConfirmed = false

        /** Copies received per card, and how many of them left the hand. */
        val drawn = HashMap<String, Int>()
        val played = HashMap<String, Int>()
        var pendingHandCounts: Map<String, Int>? = null
        var pendingHandSince = 0L
        var pendingHandFrames = 0
        var stableHandEstablished = false
        val popupLastSeen = HashMap<String, Long>()
        val lastChoice = HashMap<String, Long>()

        val opponentLastSeen = HashMap<String, Long>()
        val opponentSettled = HashMap<String, Boolean>()

        var resultStreak = 0
        var lastResult: MatchResult? = null
    }

    private var game = Game(0)

    fun onFrame(frame: OcrFrame, freshOcr: Boolean = true): List<GameEvent> {
        val f = classify(frame)
        val now = frame.timestamp
        val events = mutableListOf<GameEvent>()
        buttonHistory.addLast(f.turn != null)
        if (buttonHistory.size > BUTTON_WINDOW) buttonHistory.removeFirst()

        val wasTracking = phase == Phase.PLAYING || phase == Phase.MULLIGAN
        if (wasTracking) {
            if (f.result != null) {
                game.resultStreak = if (f.result == game.lastResult) game.resultStreak + 1 else 1
                game.lastResult = f.result
                if (game.resultStreak >= 2) {
                    queueCoverage(f, now, force = true)
                    // Very short "games" are misrecognitions and don't belong in the match history
                    if (phase == Phase.PLAYING && (game.turnCounter >= 2 || now - game.startedAt >= minGameMillis)) {
                        events += GameEvent.GameEnded(f.result)
                    }
                    phase = Phase.ENDED
                    endedAt = now
                    return events
                }
            } else {
                game.resultStreak = 0
                game.lastResult = null
            }
        }

        when (phase) {
            Phase.IDLE, Phase.ENDED -> {
                val sinceEnd = now - endedAt
                when {
                    f.result != null || (phase == Phase.ENDED && sinceEnd < RESTART_COOLDOWN_MILLIS) -> Unit
                    f.isGameIntro || (f.mulliganSignal && mulliganCards(f).size >= 2) -> {
                        startGame(events, now)
                        phase = Phase.MULLIGAN
                        onMulliganFrame(f, now, events, freshOcr)
                    }
                    (phase == Phase.IDLE || sinceEnd > MID_GAME_AFTER_END_MILLIS) &&
                        buttonHistory.count { it } >= MID_GAME_FRAMES -> {
                        startGame(events, now)
                        phase = Phase.PLAYING
                        game.turnOrderKnown = true
                        onPlayingFrame(f, now, events)
                    }
                }
            }
            Phase.MULLIGAN -> onMulliganFrame(f, now, events, freshOcr)
            Phase.PLAYING -> onPlayingFrame(f, now, events)
        }
        if (wasTracking || phase == Phase.PLAYING || phase == Phase.MULLIGAN) queueCoverage(f, now)
        return events
    }

    private fun classify(frame: OcrFrame): FrameInfo {
        val lines = frame.lines.map { ScreenRegions.toBoard(it, frame.aspect) }
        var mulliganSignal = false
        var turn: Boolean? = null
        var banner = false
        var result: MatchResult? = null
        var openingExtraCard = false
        var choiceHeader = false
        var friendly: HsClass? = null
        var opponent: HsClass? = null
        val cards = mutableListOf<CardLine>()
        val labels = mutableListOf<OcrLine>()
        val nameCandidates = mutableListOf<OcrLine>()
        for (line in lines) {
            val normalized = CardNameIndex.normalize(line.text)
            if (normalized.none { it.isLetter() }) continue
            UiKeywords.localeOf(normalized)?.let(::voteLocale)
            if (UiKeywords.matches(normalized, UiKeywords.confirm) || UiKeywords.matches(normalized, UiKeywords.mulligan)) {
                mulliganSignal = true
                continue
            }
            if (ScreenRegions.isHeader(line) && normalized in UiKeywords.choice) {
                choiceHeader = true
                continue
            }
            if (ScreenRegions.isTurnButton(line)) {
                val state = UiKeywords.turnButton(normalized)
                if (state != null) {
                    turn = state
                    continue
                }
            }
            if (ScreenRegions.isBanner(line) && UiKeywords.isYourTurnBanner(normalized)) {
                banner = true
                continue
            }
            if (ScreenRegions.isResult(line)) {
                val r = UiKeywords.result(normalized)
                if (r != null) {
                    result = r
                    continue
                }
            }
            if (normalized in UiKeywords.coin || normalized in UiKeywords.extraCard) {
                // Card names/popups and later generated Coins do not establish starting order.
                // Only the explicit opening message, in its header region, is evidence.
                if (normalized in UiKeywords.extraCard && line.centerX in 0.35f..0.9f &&
                    line.centerY in 0.1f..0.3f) openingExtraCard = true
                continue
            }
            if (ScreenRegions.isPlayerLabel(line)) {
                val cls = UiKeywords.heroClassLabel(line.text)
                if (cls != null) {
                    if (line.centerX < 0.5f) {
                        opponent = if (opponent != null && opponent != cls) HsClass.UNKNOWN else cls
                    } else friendly = cls
                    labels += line
                    continue
                }
            }
            // Sentences (card texts, speech bubbles) end with a period, card names never do
            if (ScreenRegions.isTopBar(line) || line.text.trimEnd().endsWith('.')) continue
            nameCandidates += line
        }
        val preferred by lazy(LazyThreadSafetyMode.NONE) { contextProvider() }
        for (line in nameCandidates) {
            if (line.continuesText(lines)) continue
            // Hero name above the class on the versus screen ("Broxigar" is also a card)
            if (labels.any { isDirectlyAbove(line, it) }) continue
            val match = index.match(line.text, preferred) ?: continue
            val key = match.dbfIds.minOrNull()?.toString() ?: continue
            ids[key] = match.dbfIds
            cards += CardLine(key, match.key, line)
        }
        lastRecognized = cards.map { it.name }
        // Class words in card text are not opening nameplates. A versus pair or an
        // explicit mulligan signal supplies context; the turn button rules out gameplay.
        val openingLabels = turn == null && !banner && result == null &&
            (mulliganSignal || (friendly != null && opponent != null))
        val outsideHand = cards.filter { !ScreenRegions.isHand(it.line) }
        return FrameInfo(
            mulliganSignal = mulliganSignal,
            turn = if (banner) true else turn,
            yourTurnBanner = banner,
            result = result,
            openingExtraCard = openingExtraCard,
            choice = choiceHeader || isCardRow(outsideHand),
            friendlyClass = friendly.takeIf { openingLabels },
            opponentClass = opponent.takeIf { openingLabels },
            cards = cards,
        )
    }

    private fun isDirectlyAbove(line: OcrLine, below: OcrLine): Boolean =
        below.top - line.bottom in -0.01f..(1.5f * max(line.height, below.height)) &&
            min(line.right, below.right) > max(line.left, below.left)

    /** Several enlarged cards side by side: a choice (Discover) or the mulligan. */
    private fun isCardRow(cards: List<CardLine>): Boolean {
        for (i in cards.indices) {
            for (j in i + 1 until cards.size) {
                val a = cards[i].line
                val b = cards[j].line
                if (abs(a.centerY - b.centerY) <= 0.04f && abs(a.centerX - b.centerX) >= 0.12f) return true
            }
        }
        return false
    }

    private fun voteLocale(locale: String) {
        localeVotes.addLast(locale)
        if (localeVotes.size > LOCALE_WINDOW) localeVotes.removeFirst()
        val counts = localeVotes.groupingBy { it }.eachCount().entries.sortedByDescending { it.value }
        val best = counts.first()
        val second = counts.getOrNull(1)?.value ?: 0
        if (best.value >= 3 && best.value >= 2 * second) gameLocale = best.key
    }

    private fun mulliganCards(f: FrameInfo): List<CardLine> =
        f.cards.filter { !ScreenRegions.isHand(it.line) && ScreenRegions.isMulliganCard(it.line) }

    private fun startGame(events: MutableList<GameEvent>, now: Long) {
        events += GameEvent.GameStarted
        game = Game(now)
        lastActivity = now
        lastCoverageState = null
        lastCoverageEmittedAt = 0L
    }

    private fun queueCoverage(f: FrameInfo, now: Long, force: Boolean = false) {
        val rowCounts = f.cards.filter { ScreenRegions.isHandZoomRow(it.line) }.groupingBy { it.key }.eachCount()
        val eligible = phase == Phase.PLAYING && game.turnState == true && !f.choice &&
            game.stableHandEstablished && rowCounts.values.sum() >= MIN_HAND_ROW_SIZE &&
            game.pendingHandCounts == rowCounts && game.pendingHandFrames >= HAND_FRAMES_FOR_PLAYED &&
            now - game.pendingHandSince >= PLAYED_MIN_MILLIS
        val state = if (eligible) RecognitionCoverageState.PLAY_DETECTION_ELIGIBLE
            else RecognitionCoverageState.FRAME_OBSERVED
        if (force || state != lastCoverageState || now - lastCoverageEmittedAt >= COVERAGE_HEARTBEAT_MILLIS) {
            pendingCoverage = GameEvent.RecognitionCoverageObserved(now, state)
            lastCoverageState = state
            lastCoverageEmittedAt = now
        }
    }

    private fun updateClasses(f: FrameInfo, now: Long, freshOcr: Boolean, events: MutableList<GameEvent>) {
        game.opponentConsensus.observe(f.opponentClass, now, freshOcr)?.let {
            game.opponentClass = it
            events += GameEvent.ClassDetected(friendly = false, hsClass = it)
        }
        f.friendlyClass?.takeIf { it != game.friendlyClass }?.let {
            game.friendlyClass = it
            events += GameEvent.ClassDetected(friendly = true, hsClass = it)
        }
    }

    private fun onMulliganFrame(f: FrameInfo, now: Long, events: MutableList<GameEvent>, freshOcr: Boolean) {
        updateClasses(f, now, freshOcr, events)
        if (!game.mulliganConfirmed && now - game.startedAt in 0..MULLIGAN_TIMEOUT_MILLIS &&
            f.mulliganSignal && f.openingExtraCard && f.turn == null && !f.yourTurnBanner) {
            game.extraCardFrames = if (game.extraCardFrames > 0 && now > game.lastExtraCardAt &&
                now - game.lastExtraCardAt <= 2_000) game.extraCardFrames + 1 else 1
            game.lastExtraCardAt = now
            if (game.extraCardFrames >= 2) game.openingSecondConfirmed = true
        } else game.extraCardFrames = 0
        f.turn?.let { game.turnState = it }
        val counts = mulliganCards(f).groupingBy { it.key }.eachCount()

        if (f.mulliganSignal) {
            game.mulliganSignalSeen = true
            game.lastMulliganSignal = now
            game.framesWithoutSignal = 0
        } else {
            game.framesWithoutSignal++
        }
        // Once "Confirm" is gone, the row only holds kept and replacement cards
        if (game.mulliganSignalSeen && game.framesWithoutSignal >= 2) game.mulliganConfirmed = true

        if (!game.mulliganConfirmed) {
            counts.forEach { (key, count) -> game.initialHand.merge(key, count, ::maxOf) }
        } else if (counts.isNotEmpty()) {
            counts.forEach { (key, count) -> game.keptHand.merge(key, count, ::maxOf) }
            game.keptFrames++
        }
        game.framesWithoutRow = if (counts.isEmpty()) game.framesWithoutRow + 1 else 0
        if (counts.isNotEmpty() || f.mulliganSignal) lastActivity = now

        val done = f.yourTurnBanner ||
            (game.mulliganConfirmed && game.framesWithoutRow >= 2) ||
            (game.mulliganConfirmed && now - game.lastMulliganSignal > MULLIGAN_TIMEOUT_MILLIS) ||
            (!game.mulliganSignalSeen && now - game.startedAt > MULLIGAN_TIMEOUT_MILLIS)
        if (done) {
            finishMulligan(events)
            phase = Phase.PLAYING
            onPlayingFrame(f, now, events)
        }
    }

    private fun finishMulligan(events: MutableList<GameEvent>) {
        log { "Mulligan: dealt ${game.initialHand}, kept ${game.keptHand} (${game.keptFrames} frames)" }
        // Replaced cards still count for deck recognition, then go back into the deck
        val keptReliable = game.keptFrames >= 2 && game.keptHand.isNotEmpty()
        val final = if (keptReliable) game.keptHand else HashMap(game.initialHand).apply { game.keptHand.forEach { (k, c) -> merge(k, c, ::maxOf) } }
        for ((key, count) in game.initialHand) {
            val candidates = ids[key] ?: continue
            repeat(count) { events += GameEvent.FriendlyCardSeen(candidates) }
            game.drawn[key] = count
        }
        for ((key, count) in game.initialHand) {
            val back = count - (final[key] ?: 0)
            if (back <= 0) continue
            val candidates = ids[key] ?: continue
            repeat(back) { events += GameEvent.FriendlyCardMulliganed(candidates) }
            game.drawn[key] = count - back
        }
        for ((key, count) in final) {
            val extra = count - (game.initialHand[key] ?: 0)
            if (extra <= 0) continue
            val candidates = ids[key] ?: continue
            repeat(extra) { events += GameEvent.FriendlyCardSeen(candidates) }
            game.drawn[key] = count
        }
        if (game.openingSecondConfirmed && !game.turnOrderKnown) {
            game.turnOrderKnown = true
            events += GameEvent.TurnOrderDetected(friendlyWentFirst = false)
        }
    }

    private fun onPlayingFrame(f: FrameInfo, now: Long, events: MutableList<GameEvent>) {
        // Hero class labels belong to the opening screen, not early-game card tooltips.
        f.turn?.let { handleTurn(it, f.yourTurnBanner, now, events) }
        if (f.choice) f.cards.forEach { if (!ScreenRegions.isHand(it.line)) game.lastChoice[it.key] = now }
        handleOwnCards(f, now, events)
        handleOpponent(f, now, events)
        if (f.turn != null || f.cards.isNotEmpty()) lastActivity = now
        if (now - lastActivity > idleTimeoutMillis) phase = Phase.IDLE
    }

    /**
     * A turn change needs two equal readings. After the "Your Turn" banner the button still shows
     * the opponent's turn for a moment, which is ignored.
     */
    private fun handleTurn(own: Boolean, banner: Boolean, now: Long, events: MutableList<GameEvent>) {
        if (banner) game.ownTurnHoldUntil = now + BANNER_HOLD_MILLIS
        if (!own && now < game.ownTurnHoldUntil && game.turnState == true) return
        if (own == game.turnState && game.turnCounter > 0) {
            game.pendingTurn = null
            return
        }
        if (!banner && game.pendingTurn != own) {
            game.pendingTurn = own
            return
        }
        game.pendingTurn = null
        if (game.turnCounter == 0) {
            game.turnCounter = 1
            // The first observed turn can follow missed turns. Keep starting order UNKNOWN
            // unless the opening supplied explicit evidence; turn counting is independent.
        } else {
            game.turnCounter++
        }
        game.turnState = own
        events += GameEvent.TurnChanged(game.turnCounter)
    }

    private fun inHand(key: String): Int = (game.drawn[key] ?: 0) - (game.played[key] ?: 0)

    private fun emitDraw(key: String, count: Int, fromDeck: Boolean, events: MutableList<GameEvent>) {
        val candidates = ids[key] ?: return
        repeat(count) { events += GameEvent.FriendlyCardSeen(candidates, fromDeck) }
        game.drawn[key] = (game.drawn[key] ?: 0) + count
    }

    /**
     * A stable hand row can confirm that a known card disappeared, but cannot safely establish how
     * an unfamiliar card entered the hand. Only the dedicated enlarged-card signal emits draws;
     * otherwise OCR fluctuations could repeatedly turn the same card into a draw and a play.
     */
    private fun handleOwnCards(f: FrameInfo, now: Long, events: MutableList<GameEvent>) {
        val hand = f.cards.filter { ScreenRegions.isHand(it.line) }
        detectPlayedCards(hand, now, events)
        if (game.turnState == false || f.choice) return
        for (card in f.cards) {
            if (!ScreenRegions.isDrawPopup(card.line)) continue
            val last = game.popupLastSeen.put(card.key, now)
            if (last != null && now - last < popupRepeatMillis) continue
            if (inHand(card.key) > 0) continue
            val chosen = game.lastChoice[card.key]?.let { now - it < CHOICE_MEMORY_MILLIS } == true
            log { "Drawn${if (chosen) " (picked)" else ""}: ${describe(card)}" }
            emitDraw(card.key, 1, fromDeck = !chosen, events)
        }
    }

    /**
     * Reconciles a stable enlarged-hand reading with the cards previously seen. Requiring the
     * whole recognized row to remain unchanged protects against one-frame OCR omissions while
     * still allowing several cards to have been played between two hand inspections.
     */
    private fun detectPlayedCards(hand: List<CardLine>, now: Long, events: MutableList<GameEvent>) {
        val rowCounts = hand.filter { ScreenRegions.isHandZoomRow(it.line) }.groupingBy { it.key }.eachCount()
        if (rowCounts.values.sum() < MIN_HAND_ROW_SIZE) {
            clearPendingHand()
            return
        }
        if (game.pendingHandCounts != rowCounts) {
            game.pendingHandCounts = rowCounts
            game.pendingHandSince = now
            game.pendingHandFrames = 1
            return
        }
        game.pendingHandFrames++
        if (game.pendingHandFrames < HAND_FRAMES_FOR_PLAYED || now - game.pendingHandSince < PLAYED_MIN_MILLIS) return
        if (!game.stableHandEstablished) {
            for ((key, count) in rowCounts) {
                val unseen = count - inHand(key)
                if (unseen > 0) emitDraw(key, unseen, fromDeck = true, events)
            }
            game.stableHandEstablished = true
        }
        for (key in game.drawn.keys.toList()) {
            val known = inHand(key)
            val count = rowCounts[key] ?: 0
            if (known <= count) continue
            log { "Played: $key (missing from stable hand row)" }
            val played = known - count
            ids[key]?.let { candidates -> repeat(played) { events += GameEvent.FriendlyCardPlayed(candidates) } }
            game.played[key] = (game.played[key] ?: 0) + played
        }
    }

    private fun clearPendingHand() {
        game.pendingHandCounts = null
        game.pendingHandFrames = 0
        game.pendingHandSince = 0L
    }

    private fun handleOpponent(f: FrameInfo, now: Long, events: MutableList<GameEvent>) {
        if (game.turnState != false || f.choice) return
        // While the player inspects the hand, related cards may pop up on the left: only trust cards flying in
        val inspectingHand = f.cards.count { ScreenRegions.isHandZoomRow(it.line) } >= 2
        for (card in f.cards) {
            if (!ScreenRegions.isOpponentPopup(card.line)) continue
            val entering = ScreenRegions.isOpponentCardEntering(card.line)
            if (inspectingHand && !entering) continue
            val last = game.opponentLastSeen.put(card.key, now)
            val wasSettled = game.opponentSettled.put(card.key, !entering) == true
            // The same card flying in again is a second copy
            if (last == null || now - last > opponentRepeatMillis || (entering && wasSettled)) {
                log { "Opponent: ${describe(card)}" }
                ids[card.key]?.let { events += GameEvent.OpponentCardSeen(it) }
            }
        }
    }

    companion object {
        private const val BUTTON_WINDOW = 8
        private const val MID_GAME_FRAMES = 6
        private const val MIN_HAND_ROW_SIZE = 3
        private const val HAND_FRAMES_FOR_PLAYED = 4
        private const val PLAYED_MIN_MILLIS = 2_000L
        private const val COVERAGE_HEARTBEAT_MILLIS = 5_000L
        private const val RESTART_COOLDOWN_MILLIS = 15_000L
        private const val MID_GAME_AFTER_END_MILLIS = 120_000L
        private const val MULLIGAN_TIMEOUT_MILLIS = 60_000L
        private const val CHOICE_MEMORY_MILLIS = 6_000L
        private const val BANNER_HOLD_MILLIS = 3_000L
        private const val LOCALE_WINDOW = 30

        fun replay(index: CardNameIndex, frames: List<OcrFrame>): List<GameEvent> {
            val tracker = VisionGameTracker(index)
            return frames.flatMap { tracker.onFrame(it) }
        }
    }
}
