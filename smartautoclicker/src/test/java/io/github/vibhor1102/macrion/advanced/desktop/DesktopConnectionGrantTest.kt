/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.desktop

import org.junit.Assert.*
import org.junit.Test

class DesktopConnectionGrantTest {
    @Test fun `listening grants nothing until the phone explicitly selects a computer`() {
        val grant = DesktopConnectionGrant { 0L }
        assertFalse(grant.consume(""))
        assertFalse(grant.consume("0".repeat(64)))
        val selected = grant.issue()
        assertTrue(selected.matches(Regex("[a-f0-9]{64}")))
        assertFalse(grant.consume("incorrect"))
        assertTrue(grant.consume(selected))
        assertFalse(grant.consume(selected))
    }
    @Test fun `expired rejected and superseded invitations cannot be claimed`() {
        var time = 0L
        val grant = DesktopConnectionGrant { time }
        val expired = grant.issue()
        time = 90_000
        assertFalse(grant.consume(expired))
        val rejected = grant.issue()
        grant.revoke(rejected)
        assertFalse(grant.consume(rejected))
        val previous = grant.issue()
        val current = grant.issue()
        grant.revoke(previous)
        assertFalse(grant.consume(previous))
        assertTrue(grant.consume(current))
    }
    @Test fun `simultaneous claims authorize only one receiver`() {
        val grant = DesktopConnectionGrant { 0L }
        val code = grant.issue()
        val winners = java.util.concurrent.atomic.AtomicInteger()
        val ready = java.util.concurrent.CountDownLatch(1)
        val threads = (1..8).map {
            Thread { ready.await(); if (grant.consume(code)) winners.incrementAndGet() }.also(Thread::start)
        }
        ready.countDown(); threads.forEach { it.join() }
        assertEquals(1, winners.get())
    }
}
