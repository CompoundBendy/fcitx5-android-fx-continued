// SPDX-License-Identifier: LGPL-2.1-or-later
package org.fcitx.fcitx5.android.input.voice

internal object DoubaoRecovery {
    const val HANDSHAKE_TIMEOUT_MS = 2_500L
    const val END_STREAM_HUNG_HANDSHAKE_MS = 1_200L

    // Volcengine real-time recognition errors. Never replay authorization, quota or empty audio errors.
    fun transient(code: Int): Boolean = when (code) {
        45000081, 55000000, 55000001, 55000031, 55001010 -> true
        else -> false
    }

    fun mayReconnect(attempts: Int, audioComplete: Boolean) = attempts == 0 && audioComplete

    fun shouldAbortHungHandshakeAtEnd(
        wsReady: Boolean,
        elapsedSinceOpenMs: Long,
        attempts: Int,
        audioComplete: Boolean,
    ): Boolean = !wsReady &&
        elapsedSinceOpenMs >= END_STREAM_HUNG_HANDSHAKE_MS &&
        mayReconnect(attempts, audioComplete)
}
