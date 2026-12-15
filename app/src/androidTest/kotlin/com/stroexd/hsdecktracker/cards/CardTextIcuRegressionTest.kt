package com.stroexd.hsdecktracker.cards

import com.stroexd.hsdecktracker.core.cards.*
import java.util.regex.PatternSyntaxException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/** Android instrumentation: OpenJDK accepts the old pattern rejected by Android ICU. */
class CardTextIcuRegressionTest {
    @Test fun androidRejectsTheOriginalUnescapedClosingBrace() {
        assertThrows(PatternSyntaxException::class.java) { Regex("\\{\\d+}") }
    }
    @Test fun firstNonemptyDeckSearchInitializesCardTextWithoutCrashing() {
        val card=Card(dbfId=1,id="SYNTHETIC_SPELL",name="Écho",cardClass="MAGE",type="SPELL",
            collectible=true,set="CORE",text="[x]<b>Deal \$6 damage.</b>{0}{123}")
        val matches=CardSearch.filter(listOf(card),
            CardFilter(query="deal 6",classes=setOf(HsClass.MAGE,HsClass.NEUTRAL),format=GameFormat.STANDARD),FormatRules())
        assertEquals(listOf(card),matches)
        assertEquals("Deal 6 damage.",card.plainText);assertEquals("echo deal 6 damage ",card.searchText)
        assertEquals("",cleanCardText("{0}{123}{001}"));assertEquals("beforeafter",cleanCardText("before{0}after"))
        assertEquals("{text} 123 {}",cleanCardText("{text} 123 {}"))
        assertEquals("plain text",cleanCardText("plain text"));assertEquals("",cleanCardText(""))
        assertEquals(emptyList<Card>(),CardSearch.filter(listOf(card),CardFilter(query="123"),FormatRules()))
    }
}
