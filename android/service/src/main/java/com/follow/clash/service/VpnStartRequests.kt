package com.follow.clash.service

internal const val RETAIN_VPN = "com.follow.clash.action.RETAIN_VPN"

internal class VpnStartRequests(private val request: () -> Unit) {
    private var restoredOnCreate = false

    fun restore(started: Boolean, foreground: Boolean) {
        if (!started || !foreground) return
        restoredOnCreate = true
        request()
    }

    fun command(sticky: Boolean, action: String?) {
        if (action == RETAIN_VPN || (sticky && restoredOnCreate)) return
        request()
    }
}
