package com.photosend.android.ui

import java.util.concurrent.atomic.AtomicBoolean

/**
 * Thread-safe atomic gate preventing consecutive CameraX frames from triggering
 * duplicate pairing submissions while a request is in flight or has succeeded.
 */
class QrScanGate {
    private val locked = AtomicBoolean(false)

    fun tryAccept(rawPayload: String): String? {
        val trimmed = rawPayload.trim()
        if (trimmed.isEmpty()) return null
        if (!locked.compareAndSet(false, true)) return null
        return trimmed
    }

    fun reset() {
        locked.set(false)
    }
}
