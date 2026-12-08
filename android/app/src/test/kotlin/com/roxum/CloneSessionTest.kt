package com.roxum

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CloneSessionTest {

    private val handle = GitHandle(pid = 4000, startTime = 111L)

    @Test
    fun `starts in Starting with no handle`() {
        val session = CloneSession("repo")
        assertEquals(Phase.Starting, session.phase)
        assertNull(session.git)
        assertFalse(session.abortedByService)
    }

    @Test
    fun `attach moves to Owned and returns the handle`() {
        val session = CloneSession("repo")
        val attach = session.attach(handle)
        assertTrue(attach is Attach.Owned)
        assertEquals(handle, (attach as Attach.Owned).handle)
        assertEquals(Phase.Owned, session.phase)
        assertEquals(handle, session.git)
    }

    @Test
    fun `attach before the service starts is accepted once`() {
        val session = CloneSession("repo")
        assertTrue(session.attach(handle) is Attach.Owned)
        val second = session.attach(handle)
        assertTrue(second is Attach.NotOwned)
        assertEquals(Refusal.AlreadyAttached, (second as Attach.NotOwned).refusal)
    }

    @Test
    fun `attach after stop is refused`() {
        val session = CloneSession("repo")
        session.requestStop()
        val attach = session.attach(handle)
        assertTrue(attach is Attach.NotOwned)
        assertEquals(Phase.Stopping, session.phase)
        assertNull(session.git)
    }

    @Test
    fun `refusal echoes the identity so the caller can verify before signalling`() {
        val session = CloneSession("repo")
        session.attach(handle)
        val refused = session.attach(handle) as Attach.NotOwned
        // Without this the caller cannot prove the pid before ending the group.
        assertEquals(handle.startTime, refused.startTime)
    }

    @Test
    fun `requestStop hands the handle over exactly once`() {
        val session = CloneSession("repo")
        session.attach(handle)
        assertEquals(handle, session.requestStop())
        // A second teardown must not end the group twice.
        assertNull(session.requestStop())
    }

    @Test
    fun `promotion is answered once and replays the result`() {
        val session = CloneSession("repo")
        val seen = mutableListOf<Boolean>()
        session.onPromotion { seen += it }
        session.settle(true)
        session.settle(false)
        session.onPromotion { seen += it }
        assertEquals(listOf(true, true), seen)
    }

    @Test
    fun `abort flag is reported once`() {
        val session = CloneSession("repo")
        assertFalse(session.consumeAborted())
        session.noteAborted()
        assertTrue(session.consumeAborted())
        assertFalse(session.consumeAborted())
    }
}
