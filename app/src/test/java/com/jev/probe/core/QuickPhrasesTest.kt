package com.jev.probe.core

import org.junit.Assert.*
import org.junit.Test

class QuickPhrasesTest {
    @Test fun defaultsOnlySeedAbsentStorageNotAnEmptySavedList() {
        assertEquals(4, QuickPhrases.decode(null).size)
        assertTrue(QuickPhrases.decode("[]").isEmpty())
    }
    @Test fun customPhrasesRoundTripWithUnicodeAndLineBreaks() {
        val items = QuickPhrases.save(emptyList(), null, "中文 / ą ć č ř ő ű ł\n第二行")
        assertEquals(items, QuickPhrases.decode(QuickPhrases.encode(items)))
    }
    @Test fun editsKeepIdentityAndDoNotOverwriteOtherPhrases() {
        val original = QuickPhrases.defaults
        val changed = QuickPhrases.save(original, original[1].id, "更新的句子")
        assertEquals(original[0], changed[0]); assertEquals(original[1].id, changed[1].id)
        assertEquals("更新的句子", changed[1].text)
    }
    @Test fun rejectsBlankDuplicateAndOversizedPhrases() {
        for (text in listOf(" ", QuickPhrases.defaults[0].text, "字".repeat(QuickPhrases.MAX_LENGTH + 1))) {
            assertThrows(IllegalArgumentException::class.java) { QuickPhrases.save(QuickPhrases.defaults, null, text) }
        }
        assertThrows(IllegalArgumentException::class.java) { QuickPhrases.save(QuickPhrases.defaults, "missing", "新句子") }
    }
    @Test fun rejectsInvalidStoredIdsAndNonTextFields() {
        for (raw in listOf("[{\"id\":\"a\",\"text\":123}]", "[{\"id\":\"a\",\"text\":\"x\"},{\"id\":\"a\",\"text\":\"y\"}]")) {
            assertThrows(IllegalArgumentException::class.java) { QuickPhrases.decode(raw) }
        }
    }
}
