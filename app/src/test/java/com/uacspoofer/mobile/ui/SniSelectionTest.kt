package com.uacspoofer.mobile.ui

import androidx.lifecycle.SavedStateHandle
import com.uacspoofer.mobile.settings.SniCatalog
import org.junit.Assert.*
import org.junit.Test

class SniSelectionTest {
    @Test
    fun oldDraftCannotOverrideStoredModeOnReopen() {
        val state = SavedStateHandle(mapOf("pending" to "chess.com", "base" to "auto"))
        val model = SniSelectionModel(state)
        model.reopen("auto")
        assertNull(selectedSniDomain("auto"))
        assertFalse(model.extended.value)
    }

    @Test
    fun savedFullListDomainIsVisibleAfterRestartWithoutChangingScanTargets() {
        val model = SniSelectionModel(SavedStateHandle())
        model.reopen("openlibrary.org")
        assertTrue(model.extended.value)
        val displayed = prioritizeSni(SniCatalog.all, "openlibrary.org")
        assertEquals("openlibrary.org", displayed.first())
        assertEquals(SniCatalog.all, displayed.sortedBy { SniCatalog.all.indexOf(it) })
        assertFalse("openlibrary.org" in SniCatalog.initial)
    }

    @Test
    fun switchingListsAndReturningKeepsTheListWhenDomainOccursInBoth() {
        val model = SniSelectionModel(SavedStateHandle())
        model.showFullList(true)
        model.reopen("chess.com")
        assertTrue(model.extended.value)
        model.showFullList(false)
        model.reopen("chess.com")
        assertFalse(model.extended.value)
    }

    @Test
    fun switchingModesOnlyShowsTheStoredDomain() {
        assertEquals("chess.com", selectedSniDomain("chess.com"))
        assertNull(selectedSniDomain("auto"))
        assertEquals("my.example", selectedSniDomain("my.example"))
        assertNull(selectedSniDomain(null))
    }

    @Test
    fun manualChoiceSurvivesReopeningWithoutADraft() {
        val state = SavedStateHandle(mapOf("pending" to "auto"))
        SniSelectionModel(state).reopen("openlibrary.org")
        assertTrue(SniSelectionModel(state).extended.value)
        assertEquals("openlibrary.org", selectedSniDomain("openlibrary.org"))
    }

    @Test
    fun autoIsNeverInjectedIntoFilteredResults() {
        val filtered = listOf("github.com", "chess.com")
        assertEquals(filtered, prioritizeSni(filtered, "auto"))
        assertEquals(filtered, prioritizeSni(filtered, "openlibrary.org"))
        assertEquals(filtered.reversed(), prioritizeSni(filtered, "chess.com"))
    }
}
