package com.fearmikey.camera.domain.model

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionGateTest {
    private val gate = SessionGate()
    private val photo = Any()
    private val video = Any()

    private fun frames(session: Any, count: Int = SessionGate.FRAMES) = (1..count).count { gate.frame(session) }

    @Test fun `ready once its own session delivers frames`() {
        val n = gate.bind()
        assertFalse(gate.ready)
        gate.configured(n, photo)
        assertFalse("configured alone is not enough", gate.ready)
        assertFalse(gate.frame(photo))
        assertTrue("told exactly once", frames(photo, 20) == 1)
        assertTrue(gate.ready)
    }

    @Test fun `frames of the session before don't count`() {
        gate.configured(gate.bind(), photo)
        frames(photo)
        val n = gate.bind()
        assertFalse(gate.ready)
        assertTrue("the old session runs on until the new one opens", frames(photo, 50) == 0)
        gate.configured(n, video)
        assertTrue(frames(photo, 50) == 0)
        assertTrue(frames(video) == 1)
    }

    @Test fun `a late answer for an earlier bind is ignored`() {
        val first = gate.bind()
        gate.bind()
        gate.configured(first, photo)
        assertTrue(frames(photo, 50) == 0)
        assertFalse(gate.ready)
    }

    @Test fun `a session that never opens is never ready`() {
        gate.bind()
        assertTrue(frames(photo, 100) == 0)
        assertFalse(gate.ready)
    }

    @Test fun `CameraX opening another session by itself starts the count again`() {
        val n = gate.bind()
        gate.configured(n, photo)
        gate.configured(n, photo) // both use cases report the same one
        frames(photo)
        assertTrue(gate.ready)
        gate.configured(n, video)
        assertFalse(gate.ready)
        assertTrue(frames(video) == 1)
        gate.unsettle()
        assertFalse(gate.ready)
        assertTrue(frames(video) == 1)
    }

    @Test fun `a closed session is not ready any more`() {
        val n = gate.bind()
        gate.configured(n, video)
        frames(video)
        gate.closed(photo) // an older one, closed late
        assertTrue(gate.ready)
        gate.closed(video)
        assertFalse(gate.ready)
        assertTrue("its last frames don't count", frames(video, 50) == 0)
        gate.configured(n, photo)
        assertTrue(frames(photo) == 1)
    }
}
