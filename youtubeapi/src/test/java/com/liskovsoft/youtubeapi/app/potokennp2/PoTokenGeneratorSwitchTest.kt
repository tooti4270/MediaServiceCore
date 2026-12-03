package com.liskovsoft.youtubeapi.app.potokennp2

import com.liskovsoft.youtubeapi.app.potokennp2.generators.PoTokenWebView
import com.liskovsoft.youtubeapi.app.potokennp2.generators.PoTokenWebView4
import com.liskovsoft.youtubeapi.app.potokennp2.misc.PoTokenGeneratorSwitch
import com.liskovsoft.youtubeapi.app.potokennp2.misc.selectFactory
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * NEWTUBE(pot-wv4): PoTokenWebView4 is the generator by default since NEWTUBE(live-pot-phase1);
 * the phone's debug switch (debug.arc.pot_gen=legacy) can still ask for the legacy PoTokenWebView
 * for an A/B comparison. Pure: the factories are companion objects, and nothing here builds a
 * WebView.
 */
class PoTokenGeneratorSwitchTest {
    @After
    fun restoreDefault() {
        PoTokenGeneratorSwitch.select(PoTokenGeneratorSwitch.V4)
    }

    @Test
    fun theDefaultIsTheHomepageGenerator() {
        assertEquals(PoTokenGeneratorSwitch.V4, PoTokenGeneratorSwitch.getSelected())
        assertSame(PoTokenWebView4, selectFactory())
    }

    @Test
    fun legacySelectsTheWaaCreateGeneratorAndReachesTheProvider() {
        assertTrue(PoTokenGeneratorSwitch.select("legacy"))

        assertSame(PoTokenWebView, selectFactory())
        // PoTokenGate may have been initialized before the switch was read: the provider's factory
        // is what the next generator build uses.
        assertSame(PoTokenWebView, PoTokenProviderImpl.poTokenFactory)

        assertTrue(PoTokenGeneratorSwitch.select(PoTokenGeneratorSwitch.V4))
        assertSame(PoTokenWebView4, PoTokenProviderImpl.poTokenFactory)
    }

    @Test
    fun unknownNamesLeaveTheSelectionAlone() {
        for (name in listOf(null, "", "4", "1", "webview4", "none")) {
            assertFalse("name: $name", PoTokenGeneratorSwitch.select(name))
            assertSame(PoTokenWebView4, selectFactory())
        }

        // setprop values are trimmed and case-insensitive
        assertTrue(PoTokenGeneratorSwitch.select(" LEGACY "))
        assertSame(PoTokenWebView, selectFactory())
    }
}
