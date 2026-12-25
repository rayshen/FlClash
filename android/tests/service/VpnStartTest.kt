package com.follow.clash.service

import org.junit.Assert.assertEquals
import org.junit.Test

class VpnStartTest {
    private var requests = 0
    private val starts = VpnStartRequests { requests++ }

    @Test
    fun `a retained foreground VPN restores even without a start command`() {
        starts.restore(started = true, foreground = true)
        assertEquals(1, requests)

        starts.command(sticky = true, action = null)
        starts.command(sticky = false, action = RETAIN_VPN)
        assertEquals(1, requests)
    }

    @Test
    fun `binding and retaining a tunnel do not request a second run`() {
        starts.restore(started = false, foreground = false)
        starts.command(sticky = false, action = RETAIN_VPN)
        assertEquals(0, requests)
    }

    @Test
    fun `neither flag alone restores and a null command still starts the VPN`() {
        starts.restore(started = false, foreground = true)
        starts.restore(started = true, foreground = false)
        assertEquals(0, requests)

        starts.command(sticky = true, action = null)
        assertEquals(1, requests)
    }

    @Test
    fun `an explicit always-on start is still delivered after a restore`() {
        starts.restore(started = true, foreground = true)
        starts.command(sticky = false, action = null)
        assertEquals(2, requests)
    }
}
