// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors.
// Part of MOTO-HUB. Free software under the GNU AGPL v3; see LICENSE.
package io.motohub.android.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneDisplayDimmerStateTest {

    @Test
    fun `attach, idempotent dim, and restore lifecycle`() {
        val state = DisplayDimmerState<String>()

        assertFalse(state.isDimmed)
        assertEquals(DimAttachStart.PROCEED, state.beginAttach())
        assertEquals(DimAttachCompletion.ATTACHED, state.completeAttach("overlay-1"))
        assertTrue(state.isDimmed)

        // Repeated dim while attached is a no-op.
        assertEquals(DimAttachStart.ALREADY_ATTACHED, state.beginAttach())

        assertEquals("overlay-1", state.restore())
        assertFalse(state.isDimmed)
        assertNull(state.restore())

        // Still open: can attach again after restore.
        assertEquals(DimAttachStart.PROCEED, state.beginAttach())
        assertEquals(DimAttachCompletion.ATTACHED, state.completeAttach("overlay-2"))
        assertTrue(state.isDimmed)
    }

    @Test
    fun `close during in-flight attach forces immediate removal and prevents orphaned overlay`() {
        val state = DisplayDimmerState<String>()

        assertEquals(DimAttachStart.PROCEED, state.beginAttach())

        // stopSession() on IO thread calls close() before WindowManager.addView() returns.
        assertNull(state.close())

        // Main thread finishes addView() and hands the overlay to completeAttach().
        assertEquals(DimAttachCompletion.REMOVE_IMMEDIATELY, state.completeAttach("overlay-1"))
        assertFalse(state.isDimmed)

        // Dimmer stays permanently closed after teardown.
        assertEquals(DimAttachStart.REJECTED, state.beginAttach())
    }

    @Test
    fun `restore during in-flight attach removes overlay once added without closing dimmer`() {
        val state = DisplayDimmerState<String>()

        assertEquals(DimAttachStart.PROCEED, state.beginAttach())
        assertNull(state.restore())

        assertEquals(DimAttachCompletion.REMOVE_IMMEDIATELY, state.completeAttach("overlay-1"))
        assertFalse(state.isDimmed)

        // Because this was restore() rather than close(), a later dim() still succeeds.
        assertEquals(DimAttachStart.PROCEED, state.beginAttach())
        assertEquals(DimAttachCompletion.ATTACHED, state.completeAttach("overlay-2"))
        assertTrue(state.isDimmed)
    }

    @Test
    fun `close returns active overlay once and rejects future dim attempts`() {
        val state = DisplayDimmerState<String>()

        assertEquals(DimAttachStart.PROCEED, state.beginAttach())
        assertEquals(DimAttachCompletion.ATTACHED, state.completeAttach("overlay-1"))

        assertEquals("overlay-1", state.close())
        assertFalse(state.isDimmed)
        assertNull(state.close())
        assertNull(state.restore())
        assertEquals(DimAttachStart.REJECTED, state.beginAttach())
    }

    @Test
    fun `failed attach clears in-flight state so a subsequent dim can retry`() {
        val state = DisplayDimmerState<String>()

        assertEquals(DimAttachStart.PROCEED, state.beginAttach())
        state.failAttach()
        assertFalse(state.isDimmed)

        assertEquals(DimAttachStart.PROCEED, state.beginAttach())
        assertEquals(DimAttachCompletion.ATTACHED, state.completeAttach("overlay-1"))
        assertTrue(state.isDimmed)
    }
}