package com.stroexd.hsdecktracker.core

import com.stroexd.hsdecktracker.core.cards.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CardTextSearchTest {
    @Test fun removesNumericReferencesIncludingEmbeddedAndAdjacentMarkers() {
        assertEquals("", cleanCardText("{0}{123}{001}"))
        assertEquals("beforeafter", cleanCardText("before{0}after"))
        assertEquals("Deal damage.", cleanCardText("Deal {123} damage."))
    }
    @Test fun preservesOrdinaryNumbersAndNonReferenceBraces() {
        val text = "{text} {12x} { 12 } {12 12} 123 {} {12"
        assertEquals(text, cleanCardText(text))
        assertEquals("plain text", cleanCardText("plain text"))
        assertEquals("", cleanCardText(""))
    }
    @Test fun preservesExistingFormattingCleanup() {
        assertEquals("Deal 6 damage to all minions. 12",
            cleanCardText("[x]<b>Deal \$6 damage</b>\\nto_@all\nminions. #12 {0}{123}"))
    }
    @Test fun buildsNormalizedSearchTextWithoutReferenceNumbers() {
        val card = spell()
        assertEquals("Deal 6 damage.", card.plainText)
        assertEquals("echo deal 6 damage dragon battlecry fire", card.searchText)
    }
    @Test fun deckSearchTraversesCardTextForNonemptyQueries() {
        val cards = listOf(spell(), Card(dbfId=2,id="SYNTHETIC_ARMOR",name="Shield",text="Gain 4 Armor.",
            collectible=true,type="SPELL",set="CORE"))
        fun search(query: String) = CardSearch.filter(cards,
            CardFilter(query=query,classes=setOf(HsClass.MAGE,HsClass.NEUTRAL),format=GameFormat.STANDARD),FormatRules()).map { it.dbfId }
        assertEquals(listOf(1,2),search(""));assertEquals(listOf(1),search("deal 6"))
        assertEquals(listOf(1),search("ÉCHO"));assertEquals(listOf(2),search("armor"))
        assertTrue(search("123").isEmpty());assertTrue(search("no matching card").isEmpty())
        assertEquals(listOf(1,2),search(""))
    }
    private fun spell() = Card(dbfId=1,id="SYNTHETIC_SPELL",name="Écho",text="<b>Deal \$6 damage.</b>{123}",
        races=listOf("DRAGON"),mechanics=listOf("BATTLECRY"),spellSchool="FIRE",
        collectible=true,type="SPELL",cardClass="MAGE",set="CORE")
}
