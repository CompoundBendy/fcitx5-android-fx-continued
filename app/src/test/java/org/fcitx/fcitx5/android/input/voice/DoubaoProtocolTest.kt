/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class DoubaoProtocolTest {
    @Test
    fun retryOnlyOnceWithCompleteAudio() {
        assertTrue(DoubaoRecovery.mayReconnect(0, true))
        assertFalse(DoubaoRecovery.mayReconnect(1, true))
        assertFalse(DoubaoRecovery.mayReconnect(0, false))
    }

    @Test
    fun hungHandshakeAbortsImmediatelyAtEndStreamOnlyWhenRetryAllowed() {
        assertTrue(DoubaoRecovery.shouldAbortHungHandshakeAtEnd(false, 1_200L, 0, true))
        assertTrue(DoubaoRecovery.shouldAbortHungHandshakeAtEnd(false, 2_430L, 0, true))
        assertFalse(DoubaoRecovery.shouldAbortHungHandshakeAtEnd(false, 1_199L, 0, true))
        assertFalse(DoubaoRecovery.shouldAbortHungHandshakeAtEnd(true, 5_000L, 0, true))
        assertFalse(DoubaoRecovery.shouldAbortHungHandshakeAtEnd(false, 2_430L, 1, true))
        assertFalse(DoubaoRecovery.shouldAbortHungHandshakeAtEnd(false, 2_430L, 0, false))
    }

    @Test
    fun retryOnlyTransientServerErrors() {
        for (code in listOf(45000081, 55000000, 55000001, 55000031, 55001010)) {
            assertTrue(DoubaoRecovery.transient(code))
        }
        for (code in listOf(45000002, 45000010, 45000151, -3, 401, 403, 429)) {
            assertFalse(DoubaoRecovery.transient(code))
        }
    }

    @Test
    fun nullAndMalformedResultsDoNotEscapeSocketListener() {
        fun reply(json: String): DoubaoProtocol.ServerFrame {
            val payload = json.toByteArray()
            val packet = ByteBuffer.allocate(8 + payload.size).order(ByteOrder.BIG_ENDIAN)
                .put(0x11).put(0x92.toByte()).put(0x10).put(0)
                .putInt(payload.size).put(payload).array()
            return DoubaoProtocol.parseServerFrame(packet)
        }
        val empty = reply("""{"result":null}""") as DoubaoProtocol.ServerFrame.Result
        assertTrue(empty.isLast)
        assertTrue(empty.text.isEmpty())
        assertTrue(reply("""{"result":[]}""") is DoubaoProtocol.ServerFrame.Error)
    }

    @Test
    fun fullClientRequestHeaderAndGzipJson() {
        val frame = DoubaoProtocol.buildFullClientRequest(
            uid = "test-uid",
            sampleRate = 16000,
            bitsPerSample = 16,
            channels = 1,
            enablePunc = true,
            enableItn = true,
            enableDdc = false,
        )
        assertEquals(0x11, frame[0].toInt() and 0xFF)
        assertEquals(0x10, frame[1].toInt() and 0xFF)
        assertEquals(0x11, frame[2].toInt() and 0xFF)
        assertEquals(0x00, frame[3].toInt() and 0xFF)

        val size = ByteBuffer.wrap(frame, 4, 4).order(ByteOrder.BIG_ENDIAN).int
        assertEquals(frame.size - 8, size)
        val json = DoubaoProtocol.gunzip(frame.copyOfRange(8, frame.size)).toString(Charsets.UTF_8)
        assertTrue(json.contains("\"model_name\":\"bigmodel\""))
        assertTrue(json.contains("\"rate\":16000"))
        assertTrue(json.contains("\"enable_punc\":true"))
    }

    @Test
    fun audioPacketFlags() {
        val mid = DoubaoProtocol.buildAudioPacket(ByteArray(320), isLast = false)
        assertEquals(0x11, mid[0].toInt() and 0xFF)
        assertEquals(0x20, mid[1].toInt() and 0xFF)
        assertEquals(0x01, mid[2].toInt() and 0xFF)

        val last = DoubaoProtocol.buildAudioPacket(ByteArray(0), isLast = true)
        assertEquals(0x22, last[1].toInt() and 0xFF)
    }

    @Test
    fun parseServerResponseWithSequenceAndLastFlag() {
        val body = """{"result":{"text":"你好世界","utterances":[{"definite":true}]}}"""
            .toByteArray(Charsets.UTF_8)
        val gz = DoubaoProtocol.gzip(body)
        val packet = ByteBuffer.allocate(12 + gz.size).order(ByteOrder.BIG_ENDIAN).apply {
            put(0x11)
            put(((DoubaoProtocol.MSG_FULL_SERVER_RESPONSE shl 4) or DoubaoProtocol.FLAG_LAST_POS_SEQUENCE).toByte())
            put(((DoubaoProtocol.SERIALIZATION_JSON shl 4) or DoubaoProtocol.COMPRESSION_GZIP).toByte())
            put(0x00)
            putInt(7)
            putInt(gz.size)
            put(gz)
        }.array()

        val parsed = DoubaoProtocol.parseServerFrame(packet)
        assertTrue(parsed is DoubaoProtocol.ServerFrame.Result)
        val res = parsed as DoubaoProtocol.ServerFrame.Result
        assertEquals("你好世界", res.text)
        assertTrue(res.isLast)
        assertEquals(7, res.sequence)
        assertTrue(res.hasDefinite)
    }

    @Test
    fun parseServerErrorFrame() {
        val msg = "invalid api key".toByteArray(Charsets.UTF_8)
        val packet = ByteBuffer.allocate(12 + msg.size).order(ByteOrder.BIG_ENDIAN).apply {
            put(0x11)
            put((DoubaoProtocol.MSG_SERVER_ERROR_RESPONSE shl 4).toByte())
            put(0x00)
            put(0x00)
            putInt(45000010)
            putInt(msg.size)
            put(msg)
        }.array()

        val parsed = DoubaoProtocol.parseServerFrame(packet)
        assertTrue(parsed is DoubaoProtocol.ServerFrame.Error)
        val err = parsed as DoubaoProtocol.ServerFrame.Error
        assertEquals(45000010, err.code)
        assertEquals("invalid api key", err.message)
        assertFalse(err.message.isBlank())
    }
}
