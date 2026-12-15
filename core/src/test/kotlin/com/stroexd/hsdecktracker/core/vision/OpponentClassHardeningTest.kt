package com.stroexd.hsdecktracker.core.vision

import com.stroexd.hsdecktracker.core.cards.*
import com.stroexd.hsdecktracker.core.data.*
import com.stroexd.hsdecktracker.core.stats.*
import com.stroexd.hsdecktracker.core.tracker.*
import com.stroexd.hsdecktracker.core.util.AppJson
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import kotlin.test.*

class OpponentClassHardeningTest {
    @get:Rule val temporary = TemporaryFolder()
    private val db = CardDatabase.parse("""[
        {"dbfId":1,"id":"SYNTHETIC_A","cardClass":"DEATHKNIGHT","type":"MINION"},
        {"dbfId":2,"id":"SYNTHETIC_B","cardClass":"DEATHKNIGHT","type":"MINION"},
        {"dbfId":3,"id":"SYNTHETIC_C","cardClass":"NEUTRAL","type":"MINION"},
        {"dbfId":4,"id":"SYNTHETIC_D","cardClass":"WARLOCK","classes":["WARLOCK","PRIEST"],"type":"SPELL"}
    ]""", "enUS")
    private fun line(text: String, x: Float) = OcrLine(text, x - .06f, .69f, x + .06f, .71f)
    private fun opening(t: Long, label: String = "WARLOCK", extra: List<OcrLine> = emptyList()) =
        OcrFrame(t, listOf(line(label, .3f), line("PRIEST", .7f)) + extra)
    private fun tracker() = VisionGameTracker(CardNameIndex(emptyList()))
    private fun opponent(events: List<GameEvent>) = events.filterIsInstance<GameEvent.ClassDetected>().filter { !it.friendly }.map { it.hsClass }
    @Test fun singleWrongLabelDoesNotAssign() {
        assertTrue(opponent(tracker().onFrame(opening(0, "DEATH KNIGHT"))).isEmpty())
    }
    @Test fun twoFreshSpacedLabelsAssign() {
        val t = tracker(); t.onFrame(opening(0))
        assertEquals(listOf(HsClass.WARLOCK), opponent(t.onFrame(opening(500))))
    }
    @Test fun rapidFreshFramesNeedTime() {
        val c = OpeningClassConsensus(); c.observe(HsClass.WARLOCK, 0, true)
        assertNull(c.observe(HsClass.WARLOCK, 499, true))
        assertEquals(HsClass.WARLOCK, c.observe(HsClass.WARLOCK, 500, true))
    }
    @Test fun reusedFramesCannotVote() {
        val t = tracker(); t.onFrame(opening(0))
        assertTrue(opponent(t.onFrame(opening(500), freshOcr = false)).isEmpty())
        assertEquals(listOf(HsClass.WARLOCK), opponent(t.onFrame(opening(1000))))
    }
    @Test fun duplicateTimestampCannotVote() {
        val t = tracker(); t.onFrame(opening(0))
        assertTrue(opponent(t.onFrame(opening(0))).isEmpty())
    }
    @Test fun outOfOrderCallbackCannotSupplyConflict() {
        val c = OpeningClassConsensus(); c.observe(HsClass.WARLOCK, 500, true)
        c.observe(HsClass.WARLOCK, 1000, true)
        assertNull(c.observe(HsClass.DEATHKNIGHT, 750, true)); assertEquals(HsClass.WARLOCK, c.accepted)
    }
    @Test fun gapRequiresNewConsensus() {
        val c = OpeningClassConsensus(); c.observe(HsClass.WARLOCK, 0, true)
        assertNull(c.observe(HsClass.WARLOCK, 2501, true))
        assertEquals(HsClass.WARLOCK, c.observe(HsClass.WARLOCK, 3001, true))
    }
    @Test fun missingOpeningBreaksPendingConsensus() {
        val c = OpeningClassConsensus(); c.observe(HsClass.WARLOCK, 0, true)
        c.observe(null, 500, true); assertNull(c.observe(HsClass.WARLOCK, 1000, true))
    }
    @Test fun alternationStaysUnknown() {
        val c = OpeningClassConsensus()
        repeat(10) { assertNull(c.observe(if (it % 2 == 0) HsClass.WARLOCK else HsClass.DEATHKNIGHT, it * 500L, true)) }
        assertEquals(HsClass.UNKNOWN, c.accepted)
    }
    @Test fun conflictingLabelRevokesAutomaticClaimBeforeNewConsensus() {
        val c = OpeningClassConsensus(); c.observe(HsClass.WARLOCK, 0, true); c.observe(HsClass.WARLOCK, 500, true)
        assertEquals(HsClass.UNKNOWN, c.observe(HsClass.DEATHKNIGHT, 1000, true))
        assertEquals(HsClass.DEATHKNIGHT, c.observe(HsClass.DEATHKNIGHT, 1500, true))
    }
    @Test fun conflictingLabelsInSameFrameCannotVote() {
        val t = tracker(); val f = opening(0, extra = listOf(line("DEATH KNIGHT", .32f)))
        t.onFrame(f); assertTrue(opponent(t.onFrame(f.copy(timestamp = 500))).isEmpty())
    }
    @Test fun rightSideDoesNotVoteForOpponent() {
        val t = tracker(); val f = OcrFrame(0, listOf(line("WARLOCK", .7f), OcrLine("Starting Hand", .4f,.1f,.6f,.14f)))
        t.onFrame(f); assertTrue(opponent(t.onFrame(f.copy(timestamp = 500))).isEmpty())
    }
    @Test fun localizedAndFuzzyLabelsKeepNormalRecognition() {
        for (label in listOf("WARLOCK", "WARLOK", "HEXENMEISTER", "\u0427\u0435\u0440\u043d\u043e\u043a\u043d\u0438\u0436\u043d\u0438\u043a")) {
            assertEquals(HsClass.WARLOCK, UiKeywords.heroClassLabel(label))
            val t = tracker(); t.onFrame(opening(0,label)); assertEquals(listOf(HsClass.WARLOCK),opponent(t.onFrame(opening(500,label))))
        }
    }
    @Test fun freshTrackerHasNoPriorConsensus() {
        val a = tracker(); a.onFrame(opening(0)); a.onFrame(opening(500))
        assertTrue(opponent(tracker().onFrame(opening(1000))).isEmpty())
    }
    @Test fun nextGameOnSameVisionTrackerRequiresItsOwnConsensus() {
        val t=VisionGameTracker(CardNameIndex(emptyList()),minGameMillis=0)
        t.onFrame(opening(0));t.onFrame(opening(500))
        t.onFrame(OcrFrame(1000,listOf(OcrLine("YOUR TURN",.4f,.4f,.6f,.45f))))
        assertEquals(VisionGameTracker.Phase.PLAYING,t.phase)
        val result=listOf(OcrLine("Victory!",.4f,.4f,.6f,.46f))
        t.onFrame(OcrFrame(1500,result));t.onFrame(OcrFrame(2000,result))
        assertEquals(VisionGameTracker.Phase.ENDED,t.phase)
        val first=t.onFrame(opening(20000,"DEATH KNIGHT"))
        assertTrue(first.contains(GameEvent.GameStarted));assertTrue(opponent(first).isEmpty())
        assertEquals(listOf(HsClass.DEATHKNIGHT),opponent(t.onFrame(opening(20500,"DEATH KNIGHT"))))
    }
    @Test fun repeatedOrDifferentClassCardsNeverAssignHeroClass() {
        val c = TrackerController(); c.onGameEvent(GameEvent.GameStarted,db)
        for (id in listOf(1,1,2,3,4)) c.onGameEvent(GameEvent.OpponentCardSeen(listOf(id)),db)
        assertEquals(HsClass.UNKNOWN,c.state.value!!.opponentClass)
        assertEquals(listOf(1,1,2,3,4),c.state.value!!.opponentCards)
    }
    @Test fun neutralCardsNeverAssignHeroClass() {
        val c=TrackerController(); c.onGameEvent(GameEvent.GameStarted,db)
        repeat(3){c.onGameEvent(GameEvent.OpponentCardSeen(listOf(3)),db)}
        assertEquals(HsClass.UNKNOWN,c.state.value!!.opponentClass)
    }
    @Test fun conflictEventClearsAutomaticButNotManualClass() {
        val c=TrackerController(); c.onGameEvent(GameEvent.GameStarted,db)
        c.onGameEvent(GameEvent.ClassDetected(false,HsClass.WARLOCK),db)
        c.onGameEvent(GameEvent.ClassDetected(false,HsClass.UNKNOWN),db)
        assertEquals(HsClass.UNKNOWN,c.state.value!!.opponentClass)
        c.update { it.withOpponentClass(HsClass.WARLOCK) }
        c.onGameEvent(GameEvent.ClassDetected(false,HsClass.UNKNOWN),db)
        c.onGameEvent(GameEvent.ClassDetected(false,HsClass.DEATHKNIGHT),db)
        assertEquals(HsClass.WARLOCK,c.state.value!!.opponentClass)
    }
    @Test fun manualUnknownIsAlsoProtected() {
        val c=TrackerController(); c.onGameEvent(GameEvent.GameStarted,db)
        c.update { it.withOpponentClass(HsClass.UNKNOWN) }
        c.onGameEvent(GameEvent.ClassDetected(false,HsClass.WARLOCK),db)
        assertEquals(HsClass.UNKNOWN,c.state.value!!.opponentClass)
    }
    @Test fun draftRestartPreservesManualClassAndOrigin() = runBlocking {
        val dir=temporary.newFolder(); val c=TrackerController();c.onGameEvent(GameEvent.GameStarted,db)
        c.update{it.withOpponentClass(HsClass.WARLOCK)}
        ActiveMatchJournalRepository(dir).save(c.state.value!!)
        val restored=TrackerController();restored.restore(ActiveMatchJournalRepository(dir).active!!)
        restored.onGameEvent(GameEvent.ClassDetected(false,HsClass.DEATHKNIGHT),db)
        assertEquals(HsClass.WARLOCK,restored.state.value!!.opponentClass)
        assertEquals(OpponentClassOrigin.MANUAL,restored.state.value!!.opponentClassOrigin)
    }
    @Test fun savedCorrectionReopensAndExportsExactManualTruth() = runBlocking {
        val dir=temporary.newFolder(); val r=MatchRecord(timestamp=1,result=MatchResult.LOSS,opponentClass=HsClass.DEATHKNIGHT)
        val repo=MatchRepository(dir);repo.add(r)
        val edited=r.withManualOpponentClass(HsClass.WARLOCK).copy(revision=2,editedAt=5)
        repo.update(edited)
        val reopened=MatchRepository(dir).get(r.id)!!
        val exported=AppJson.decodeFromString(MatchRecord.serializer(),MatchJsonExport.encode(reopened))
        assertEquals(edited,exported);assertEquals(OpponentClassOrigin.MANUAL,exported.opponentClassOrigin)
        assertTrue(MatchJsonExport.filename(exported).contains("_r2_"))
    }
    @Test fun runningManualClassTransfersToCompletedRecord() {
        val c=TrackerController(clock={10000});c.onGameEvent(GameEvent.GameStarted,db);c.update{it.withOpponentClass(HsClass.WARLOCK)}
        val r=c.onGameEvent(GameEvent.GameEnded(MatchResult.LOSS),db)!!
        assertEquals(HsClass.WARLOCK,r.opponentClass);assertEquals(OpponentClassOrigin.MANUAL,r.opponentClassOrigin)
    }
    @Test fun legacyRecordDoesNotInventManualOrigin() {
        val r=AppJson.decodeFromString(MatchRecord.serializer(),"""{"id":"legacy","timestamp":1,"result":"LOSS","opponentClass":"WARLOCK"}""")
        assertEquals(OpponentClassOrigin.LEGACY_UNSPECIFIED,r.opponentClassOrigin)
        assertEquals(HsClass.WARLOCK,r.opponentClass)
    }
    @Test fun newlyCreatedManualRecordHasExplicitOrigin() {
        val r=MatchRecord(timestamp=1,result=MatchResult.LOSS,source=MatchSource.MANUAL).withManualOpponentClass(HsClass.WARLOCK)
        val decoded=AppJson.decodeFromString(MatchRecord.serializer(),MatchJsonExport.encode(r))
        assertEquals(OpponentClassOrigin.MANUAL,decoded.opponentClassOrigin)
    }
    @Test fun legacyDraftKnownClassRemainsProtectedUntilNewGame() {
        val old=TrackerState.empty(0).copy(opponentClass=HsClass.WARLOCK)
        val bytes=JsonObject(AppJson.parseToJsonElement(AppJson.encodeToString(TrackerState.serializer(),old)).jsonObject - "opponentClassOrigin").toString()
        assertFalse(bytes.contains("opponentClassOrigin"))
        val c=TrackerController();c.restore(AppJson.decodeFromString(TrackerState.serializer(),bytes))
        c.onGameEvent(GameEvent.ClassDetected(false,HsClass.DEATHKNIGHT),db)
        assertEquals(HsClass.WARLOCK,c.state.value!!.opponentClass)
        c.newGame();c.onGameEvent(GameEvent.ClassDetected(false,HsClass.DEATHKNIGHT),db)
        assertEquals(HsClass.DEATHKNIGHT,c.state.value!!.opponentClass)
    }
    @Test fun newGameClearsManualOrigin() {
        val c=TrackerController();c.onGameEvent(GameEvent.GameStarted,db);c.update{it.withOpponentClass(HsClass.WARLOCK)}
        c.newGame();assertEquals(OpponentClassOrigin.LEGACY_UNSPECIFIED,c.state.value!!.opponentClassOrigin)
        c.onGameEvent(GameEvent.ClassDetected(false,HsClass.DEATHKNIGHT),db)
        assertEquals(HsClass.DEATHKNIGHT,c.state.value!!.opponentClass)
    }
}
