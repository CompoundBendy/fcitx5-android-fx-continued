/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.voice

import android.content.Context
import android.os.Bundle
import android.util.Log
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.fcitx.fcitx5.android.common.ipc.IVoiceInputCallback
import org.fcitx.fcitx5.android.common.ipc.IVoiceInputProvider
import org.fcitx.fcitx5.android.common.ipc.VoiceInputIpc
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * Pure JVM encoder/decoder for Volcengine / Doubao SAUC v3 WebSocket binary framing.
 * Kept Android-free so it can be verified directly by JVM unit tests.
 */
object DoubaoProtocol {
    const val PROTOCOL_VERSION = 0x1
    const val HEADER_SIZE_WORDS = 0x1

    const val MSG_FULL_CLIENT_REQUEST = 0x1
    const val MSG_AUDIO_ONLY_REQUEST = 0x2
    const val MSG_FULL_SERVER_RESPONSE = 0x9
    const val MSG_SERVER_ERROR_RESPONSE = 0xF

    const val FLAG_NO_SEQUENCE = 0x0
    const val FLAG_POS_SEQUENCE = 0x1
    const val FLAG_LAST_NO_SEQUENCE = 0x2
    const val FLAG_LAST_POS_SEQUENCE = 0x3

    const val SERIALIZATION_NONE = 0x0
    const val SERIALIZATION_JSON = 0x1

    const val COMPRESSION_NONE = 0x0
    const val COMPRESSION_GZIP = 0x1

    sealed class ServerFrame {
        data class Result(
            val text: String,
            val isLast: Boolean,
            val sequence: Int?,
            val hasDefinite: Boolean,
        ) : ServerFrame()

        data class Error(
            val code: Int,
            val message: String,
        ) : ServerFrame()

        data object Ignored : ServerFrame()
    }

    private val json = Json { ignoreUnknownKeys = true }

    fun gzip(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(data.size)
        GZIPOutputStream(out).use { it.write(data) }
        return out.toByteArray()
    }

    fun gunzip(data: ByteArray): ByteArray {
        if (data.isEmpty()) return data
        return GZIPInputStream(ByteArrayInputStream(data)).use { it.readBytes() }
    }

    fun buildHeader(
        msgType: Int,
        flags: Int,
        serialization: Int,
        compression: Int,
    ): ByteArray = byteArrayOf(
        ((PROTOCOL_VERSION shl 4) or HEADER_SIZE_WORDS).toByte(),
        ((msgType shl 4) or flags).toByte(),
        ((serialization shl 4) or compression).toByte(),
        0x00,
    )

    fun buildFullClientRequest(
        uid: String,
        sampleRate: Int,
        bitsPerSample: Int,
        channels: Int,
        enablePunc: Boolean,
        enableItn: Boolean,
        enableDdc: Boolean,
    ): ByteArray {
        val payloadJson = buildJsonObject {
            putJsonObject("user") {
                put("uid", uid)
            }
            putJsonObject("audio") {
                put("format", "pcm")
                put("rate", sampleRate)
                put("bits", bitsPerSample)
                put("channel", channels)
            }
            putJsonObject("request") {
                put("model_name", "bigmodel")
                put("enable_itn", enableItn)
                put("enable_punc", enablePunc)
                put("enable_ddc", enableDdc)
                put("show_utterances", true)
            }
        }.toString()
        val payload = gzip(payloadJson.toByteArray(Charsets.UTF_8))
        val header = buildHeader(
            msgType = MSG_FULL_CLIENT_REQUEST,
            flags = FLAG_NO_SEQUENCE,
            serialization = SERIALIZATION_JSON,
            compression = COMPRESSION_GZIP,
        )
        return ByteBuffer.allocate(8 + payload.size).order(ByteOrder.BIG_ENDIAN).apply {
            put(header)
            putInt(payload.size)
            put(payload)
        }.array()
    }

    fun buildAudioPacket(pcm: ByteArray, isLast: Boolean): ByteArray {
        val payload = gzip(pcm)
        val header = buildHeader(
            msgType = MSG_AUDIO_ONLY_REQUEST,
            flags = if (isLast) FLAG_LAST_NO_SEQUENCE else FLAG_NO_SEQUENCE,
            serialization = SERIALIZATION_NONE,
            compression = COMPRESSION_GZIP,
        )
        return ByteBuffer.allocate(8 + payload.size).order(ByteOrder.BIG_ENDIAN).apply {
            put(header)
            putInt(payload.size)
            put(payload)
        }.array()
    }

    fun parseServerFrame(raw: ByteArray): ServerFrame {
        if (raw.size < 4) return ServerFrame.Ignored
        val headerSizeBytes = (raw[0].toInt() and 0x0F) * 4
        if (headerSizeBytes < 4 || raw.size < headerSizeBytes) return ServerFrame.Ignored

        val msgType = (raw[1].toInt() ushr 4) and 0x0F
        val flags = raw[1].toInt() and 0x0F
        val serialization = (raw[2].toInt() ushr 4) and 0x0F
        val compression = raw[2].toInt() and 0x0F

        val buf = ByteBuffer.wrap(raw).order(ByteOrder.BIG_ENDIAN)
        var pos = headerSizeBytes

        if (msgType == MSG_SERVER_ERROR_RESPONSE) {
            if (raw.size < pos + 8) {
                return ServerFrame.Error(-1, "Malformed error frame (${raw.size} bytes)")
            }
            buf.position(pos)
            val errCode = buf.int
            val errSize = buf.int
            pos += 8
            val end = (pos + errSize).coerceAtMost(raw.size)
            var msgBytes = if (errSize > 0 && pos < end) raw.copyOfRange(pos, end) else ByteArray(0)
            if (compression == COMPRESSION_GZIP && msgBytes.isNotEmpty()) {
                msgBytes = runCatching { gunzip(msgBytes) }.getOrDefault(msgBytes)
            }
            return ServerFrame.Error(errCode, msgBytes.toString(Charsets.UTF_8))
        }

        if (msgType != MSG_FULL_SERVER_RESPONSE) return ServerFrame.Ignored

        var sequence: Int? = null
        if (flags == FLAG_POS_SEQUENCE || flags == FLAG_LAST_POS_SEQUENCE) {
            if (raw.size < pos + 4) return ServerFrame.Ignored
            buf.position(pos)
            sequence = buf.int
            pos += 4
        }
        val isLast = (flags and FLAG_LAST_NO_SEQUENCE) != 0

        if (raw.size < pos + 4) return ServerFrame.Ignored
        buf.position(pos)
        val payloadSize = buf.int
        pos += 4
        if (payloadSize < 0 || raw.size < pos + payloadSize) return ServerFrame.Ignored

        var payload = raw.copyOfRange(pos, pos + payloadSize)
        if (compression == COMPRESSION_GZIP && payload.isNotEmpty()) {
            payload = runCatching { gunzip(payload) }.getOrElse {
                return ServerFrame.Error(-2, "Failed to decompress server payload: ${it.message}")
            }
        }
        if (serialization != SERIALIZATION_JSON || payload.isEmpty()) {
            return ServerFrame.Result("", isLast, sequence, false)
        }

        val textPayload = payload.toString(Charsets.UTF_8)
        val obj = runCatching { json.parseToJsonElement(textPayload).jsonObject }.getOrElse {
            return ServerFrame.Error(-3, "Invalid JSON payload: ${it.message}")
        }
        return runCatching { parseResultObject(obj, isLast, sequence) }
            .getOrElse { ServerFrame.Error(-3, "Invalid result structure") }
    }

    private fun parseResultObject(
        obj: JsonObject,
        isLast: Boolean,
        sequence: Int?,
    ): ServerFrame.Result {
        val resultObj = obj["result"]?.takeUnless { it is kotlinx.serialization.json.JsonNull }?.jsonObject
        val text = resultObj?.get("text")?.jsonPrimitive?.contentOrNull.orEmpty()
        val hasDefinite = resultObj?.get("utterances")?.let { elem ->
            runCatching {
                elem.jsonArray.any { item ->
                    item.jsonObject["definite"]?.jsonPrimitive?.booleanOrNull == true
                }
            }.getOrDefault(false)
        } ?: false
        return ServerFrame.Result(
            text = text,
            isLast = isLast,
            sequence = sequence,
            hasDefinite = hasDefinite,
        )
    }
}

/**
 * In-process Volcengine / Doubao cloud streaming ASR provider.
 *
 * Runs directly inside the Fcitx5 IME process so there is no cross-process
 * bindService/AIDL hop for HyperOS WakePathChecker / AutoRevoke / GreezeManager
 * to block or freeze.
 *
 * Strict cloud-only contract: never falls back to any offline/local model.
 * Includes full-session PCM buffering (up to 90s) and one automatic reconnect
 * + full replay if the WebSocket drops mid-utterance or during finalization.
 *
 * Recognized text and credentials are never written to logs.
 */
class DoubaoCloudVoiceProvider(
    context: Context,
) : IVoiceInputProvider.Stub() {

    private val context = context.applicationContext

    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS) // WebSocket keepalive handled by pingInterval
        .pingInterval(15, TimeUnit.SECONDS)
        .build()

    private val worker: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "doubao-voice-asr").apply { isDaemon = true }
    }

    private val sessionSeq = AtomicInteger(0)

    @Volatile private var sampleRate = DEFAULT_SAMPLE_RATE
    @Volatile private var bitsPerSample = DEFAULT_BITS_PER_SAMPLE
    @Volatile private var channels = DEFAULT_CHANNELS
    @Volatile private var silenceMs = DEFAULT_SILENCE_MS

    private var activeSession: ActiveSession? = null

    override fun isAvailable(): Boolean = DoubaoVoicePrefs.hasCredentials(context)

    override fun getPreferredConfig(): Bundle = Bundle().apply {
        putInt(VoiceInputIpc.ConfigKeys.SAMPLE_RATE, sampleRate)
        putInt(VoiceInputIpc.ConfigKeys.BITS_PER_SAMPLE, bitsPerSample)
        putInt(VoiceInputIpc.ConfigKeys.CHANNELS, channels)
        putLong(VoiceInputIpc.ConfigKeys.SILENCE_MS, silenceMs)
    }

    override fun configure(params: Bundle) {
        params.getInt(VoiceInputIpc.ConfigKeys.SAMPLE_RATE, DEFAULT_SAMPLE_RATE)
            .takeIf { it > 0 }?.let { sampleRate = it }
        params.getInt(VoiceInputIpc.ConfigKeys.BITS_PER_SAMPLE, DEFAULT_BITS_PER_SAMPLE)
            .takeIf { it == 16 }?.let { bitsPerSample = it }
        params.getInt(VoiceInputIpc.ConfigKeys.CHANNELS, DEFAULT_CHANNELS)
            .takeIf { it == 1 }?.let { channels = it }
        params.getLong(VoiceInputIpc.ConfigKeys.SILENCE_MS, DEFAULT_SILENCE_MS)
            .takeIf { it > 0 }?.let { silenceMs = it }
    }

    override fun startSession(cb: IVoiceInputCallback) {
        worker.execute {
            activeSession?.abortSilently()
            val cfg = DoubaoVoicePrefs.load(context)
            if (!cfg.hasCredentials) {
                runCatching { cb.onError(ERR_NO_CREDENTIALS, "豆包语音未配置 API Key，请前往设置 → 键盘 → 豆包云端语音") }
                runCatching { cb.onSessionEnded() }
                return@execute
            }
            val session = ActiveSession(
                id = sessionSeq.incrementAndGet(),
                config = cfg,
                sampleRate = sampleRate,
                bitsPerSample = bitsPerSample,
                channels = channels,
                cb = cb,
            )
            activeSession = session
            session.start()
        }
    }

    override fun feedAudio(pcm: ByteArray, offset: Int, len: Int, ptsMs: Long) {
        if (offset < 0 || len <= 0 || offset + len > pcm.size) return
        val copy = pcm.copyOfRange(offset, offset + len)
        worker.execute {
            activeSession?.feedAudio(copy)
        }
    }

    override fun endStream() {
        worker.execute {
            activeSession?.endStream()
        }
    }

    override fun cancelSession() {
        worker.execute {
            val s = activeSession
            activeSession = null
            s?.cancel()
        }
    }

    override fun stopSession() {
        worker.execute {
            val s = activeSession
            activeSession = null
            s?.stop()
        }
    }

    fun shutdown() {
        worker.execute {
            activeSession?.abortSilently()
            activeSession = null
        }
        worker.shutdown()
        runCatching { httpClient.dispatcher.executorService.shutdown() }
    }

    private inner class ActiveSession(
        val id: Int,
        val config: DoubaoVoicePrefs.Config,
        val sampleRate: Int,
        val bitsPerSample: Int,
        val channels: Int,
        val cb: IVoiceInputCallback,
    ) {
        private val fullAudio = ByteArrayOutputStream(64 * 1024)
        private val pendingChunks = ArrayDeque<ByteArray>()
        private val terminalized = AtomicBoolean(false)

        private var ws: WebSocket? = null
        private var wsReady = false
        private var wsOpenStartedAtMs = 0L
        private var streamEnded = false
        private var reconnectAttempts = 0
        private var lastText = ""
        private var handshakeTimeout: ScheduledFuture<*>? = null
        private var finalizeTimeout: ScheduledFuture<*>? = null
        private var lastPacketSent = false
        private var canReplay = true

        fun start() {
            Log.i(TAG, "session#$id start mode=${config.endpointMode} res=${config.effectiveResourceId}")
            // Emit onReady immediately so VoiceInputProviderManager flushes its pre-roll buffer
            // right away and never drops the first syllables during WebSocket handshake.
            runCatching { cb.onReady() }
            openWebSocket(isRetry = false)
        }

        fun feedAudio(chunk: ByteArray) {
            if (terminalized.get() || streamEnded) return
            if (fullAudio.size() + chunk.size <= MAX_BUFFER_BYTES) {
                fullAudio.write(chunk)
            } else {
                // Never replay a truncated prefix as if it were the whole utterance.
                canReplay = false
            }
            val currentWs = ws
            if (wsReady && currentWs != null) {
                val packet = DoubaoProtocol.buildAudioPacket(chunk, isLast = false)
                if (!currentWs.send(packet.toByteString())) {
                    pendingChunks.addLast(chunk)
                    handleSocketDrop("send returned false")
                }
            } else {
                pendingChunks.addLast(chunk)
            }
        }

        fun endStream() {
            if (terminalized.get() || streamEnded) return
            streamEnded = true
            Log.i(TAG, "session#$id endStream totalBytes=${fullAudio.size()} wsReady=$wsReady")
            if (fullAudio.size() == 0) {
                failAndEnd(ERR_NO_AUDIO, "未采集到声音，请检查麦克风后再试")
                return
            }
            armFinalizeTimeout()
            val currentWs = ws
            if (wsReady && currentWs != null) {
                flushPendingChunks(currentWs)
                sendLastPacket(currentWs)
            } else if (currentWs == null) {
                // Socket dropped earlier; replay once immediately.
                tryReconnectAndReplay("socket null at endStream")
            } else if (DoubaoRecovery.shouldAbortHungHandshakeAtEnd(
                    wsReady = false,
                    elapsedSinceOpenMs = System.currentTimeMillis() - wsOpenStartedAtMs,
                    attempts = reconnectAttempts,
                    audioComplete = canReplay,
                )
            ) {
                // Do not sit on a hung initial handshake waiting for finalizeTimeout.
                handleSocketDrop("ws handshake hung at endStream", forceCancel = true)
            }
        }

        fun cancel() {
            if (!terminalized.compareAndSet(false, true)) return
            cancelFinalizeTimeout()
            closeWsQuietly()
            runCatching { cb.onSessionEnded() }
        }

        fun stop() {
            if (!terminalized.compareAndSet(false, true)) return
            cancelFinalizeTimeout()
            closeWsQuietly()
            runCatching { cb.onSessionEnded() }
        }

        fun abortSilently() {
            if (!terminalized.compareAndSet(false, true)) return
            cancelFinalizeTimeout()
            closeWsQuietly()
        }

        private fun openWebSocket(isRetry: Boolean) {
            if (terminalized.get()) return
            if (isRetry) {
                runCatching { httpClient.connectionPool.evictAll() }
            }
            if (isRetry && streamEnded) armFinalizeTimeout()
            cancelHandshakeTimeout()
            wsReady = false
            lastPacketSent = false
            wsOpenStartedAtMs = System.currentTimeMillis()

            val reqBuilder = Request.Builder()
                .url(config.wsUrl)
                .header("X-Api-Resource-Id", config.effectiveResourceId)
                .header("X-Api-Connect-Id", UUID.randomUUID().toString())
            if (config.authMode == DoubaoVoicePrefs.AUTH_MODE_LEGACY) {
                reqBuilder
                    .header("X-Api-App-Key", config.appKey)
                    .header("X-Api-Access-Key", config.accessKey)
            } else {
                reqBuilder.header("X-Api-Key", config.apiKey)
            }

            Log.i(TAG, "session#$id opening ws (retry=$isRetry)")
            val socket = httpClient.newWebSocket(reqBuilder.build(), object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    worker.execute {
                        if (terminalized.get() || ws !== webSocket) return@execute
                        cancelHandshakeTimeout()
                        Log.i(TAG, "session#$id ws opened http=${response.code}")
                        val hello = DoubaoProtocol.buildFullClientRequest(
                            uid = config.uid,
                            sampleRate = sampleRate,
                            bitsPerSample = bitsPerSample,
                            channels = channels,
                            enablePunc = config.enablePunc,
                            enableItn = config.enableItn,
                            enableDdc = config.enableDdc,
                        )
                        if (!webSocket.send(hello.toByteString())) {
                            handleSocketDrop("failed to send full client request")
                            return@execute
                        }
                        wsReady = true
                        if (isRetry) {
                            replayFullAudio(webSocket)
                        } else {
                            flushPendingChunks(webSocket)
                        }
                        if (streamEnded && !lastPacketSent && ws === webSocket && !terminalized.get()) {
                            sendLastPacket(webSocket)
                        }
                    }
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    val frame = runCatching { DoubaoProtocol.parseServerFrame(bytes.toByteArray()) }
                        .getOrElse { DoubaoProtocol.ServerFrame.Error(-3, "Invalid frame") }
                    worker.execute {
                        if (terminalized.get() || ws !== webSocket) return@execute
                        handleServerFrame(frame)
                    }
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    worker.execute {
                        if (terminalized.get() || ws !== webSocket) return@execute
                        Log.i(TAG, "session#$id ws closed code=$code streamEnded=$streamEnded")
                        if (streamEnded) {
                            // If server closed before sending isLast, still deliver the best text we got.
                            if (lastText.isNotBlank()) {
                                completeAndEnd(lastText)
                            } else {
                                handleSocketDrop("closed before final result (code=$code)")
                            }
                        } else {
                            handleSocketDrop("ws closed mid-stream (code=$code)")
                        }
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    val httpCode = response?.code
                    val detail = buildString {
                        if (httpCode != null) append("HTTP $httpCode ")
                        append(t.javaClass.simpleName)
                    }.trim()
                    worker.execute {
                        if (terminalized.get() || ws !== webSocket) return@execute
                        Log.w(TAG, "session#$id ws failure: $detail")
                        // Do not retry deterministic auth/client errors.
                        if (httpCode != null && httpCode in 400..499 && httpCode != 408 && httpCode != 429) {
                            failAndEnd(ERR_AUTH_OR_REQUEST, "豆包语音鉴权或请求错误 ($detail)")
                            return@execute
                        }
                        handleSocketDrop(detail)
                    }
                }
            })
            ws = socket
            handshakeTimeout = worker.schedule(
                {
                    if (terminalized.get() || wsReady || ws !== socket) return@schedule
                    Log.w(TAG, "session#$id ws handshake timeout (${DoubaoRecovery.HANDSHAKE_TIMEOUT_MS}ms) retry=$isRetry")
                    handleSocketDrop("ws handshake timeout", forceCancel = true)
                },
                DoubaoRecovery.HANDSHAKE_TIMEOUT_MS,
                TimeUnit.MILLISECONDS,
            )
        }

        private fun handleServerFrame(frame: DoubaoProtocol.ServerFrame) {
            when (frame) {
                is DoubaoProtocol.ServerFrame.Result -> {
                    if (frame.text.isNotBlank()) {
                        lastText = frame.text
                        if (!streamEnded) {
                            runCatching { cb.onPartialResult(frame.text) }
                        }
                    }
                    if (streamEnded && frame.isLast) {
                        Log.i(TAG, "session#$id received final isLast len=${lastText.length}")
                        completeAndEnd(lastText)
                    }
                }
                is DoubaoProtocol.ServerFrame.Error -> {
                    Log.w(TAG, "session#$id server error code=${frame.code}")
                    when {
                        DoubaoRecovery.transient(frame.code) -> handleSocketDrop("服务错误 ${frame.code}")
                        frame.code == 45000002 -> failAndEnd(ERR_NO_AUDIO, "豆包未收到有效声音，请检查麦克风")
                        else -> failAndEnd(frame.code, "豆包语音服务错误（${frame.code}）")
                    }
                }
                DoubaoProtocol.ServerFrame.Ignored -> Unit
            }
        }

        private fun flushPendingChunks(webSocket: WebSocket) {
            while (pendingChunks.isNotEmpty()) {
                val chunk = pendingChunks.removeFirst()
                val packet = DoubaoProtocol.buildAudioPacket(chunk, isLast = false)
                if (!webSocket.send(packet.toByteString())) {
                    pendingChunks.addFirst(chunk)
                    handleSocketDrop("send failed while flushing pending chunks")
                    return
                }
            }
        }

        private fun replayFullAudio(webSocket: WebSocket) {
            pendingChunks.clear()
            val all = fullAudio.toByteArray()
            if (all.isEmpty()) return
            Log.i(TAG, "session#$id replaying full audio bytes=${all.size}")
            var offset = 0
            while (offset < all.size) {
                val end = (offset + REPLAY_CHUNK_BYTES).coerceAtMost(all.size)
                val slice = all.copyOfRange(offset, end)
                val isLastSlice = streamEnded && end >= all.size
                val packet = DoubaoProtocol.buildAudioPacket(slice, isLast = isLastSlice)
                if (!webSocket.send(packet.toByteString())) {
                    failAndEnd(ERR_NETWORK, "豆包语音重传失败，请检查网络")
                    return
                }
                if (isLastSlice) lastPacketSent = true
                offset = end
            }
        }

        private fun sendLastPacket(webSocket: WebSocket) {
            if (lastPacketSent || terminalized.get() || ws !== webSocket) return
            lastPacketSent = true
            val lastPacket = DoubaoProtocol.buildAudioPacket(ByteArray(0), isLast = true)
            if (!webSocket.send(lastPacket.toByteString())) {
                lastPacketSent = false
                handleSocketDrop("failed to send final packet")
            }
        }

        private fun handleSocketDrop(reason: String, forceCancel: Boolean = false) {
            if (terminalized.get()) return
            closeWsQuietly(forceCancel = forceCancel || !wsReady)
            if (!tryReconnectAndReplay(reason)) {
                if (lastText.isNotBlank()) {
                    Log.w(TAG, "session#$id committing partial text len=${lastText.length} after drop: $reason")
                    completeAndEnd(lastText)
                } else {
                    failAndEnd(ERR_NETWORK, "豆包语音连接中断：$reason")
                }
            }
        }

        private fun tryReconnectAndReplay(reason: String): Boolean {
            if (!DoubaoRecovery.mayReconnect(reconnectAttempts, canReplay)) return false
            reconnectAttempts++
            Log.w(TAG, "session#$id reconnect attempt=$reconnectAttempts reason=$reason")
            openWebSocket(isRetry = true)
            return true
        }

        private fun armFinalizeTimeout() {
            cancelFinalizeTimeout()
            finalizeTimeout = worker.schedule(
                {
                    if (terminalized.get()) return@schedule
                    Log.w(TAG, "session#$id finalize timeout len=${lastText.length}")
                    if (lastText.isNotBlank()) {
                        completeAndEnd(lastText)
                    } else if (DoubaoRecovery.mayReconnect(reconnectAttempts, canReplay)) {
                        closeWsQuietly()
                        tryReconnectAndReplay("final response timeout")
                    } else {
                        failAndEnd(ERR_TIMEOUT, "豆包语音响应超时，请重试")
                    }
                },
                FINALIZE_TIMEOUT_MS,
                TimeUnit.MILLISECONDS,
            )
        }

        private fun cancelHandshakeTimeout() {
            handshakeTimeout?.cancel(false)
            handshakeTimeout = null
        }

        private fun cancelFinalizeTimeout() {
            finalizeTimeout?.cancel(false)
            finalizeTimeout = null
        }

        private fun completeAndEnd(text: String) {
            if (text.isBlank()) {
                failAndEnd(ERR_NO_AUDIO, "没识别到说话声，请靠近麦克风再试")
                return
            }
            if (!terminalized.compareAndSet(false, true)) return
            cancelFinalizeTimeout()
            closeWsQuietly()
            if (activeSession === this) activeSession = null
            runCatching { cb.onSegmentFinal(text) }
            runCatching { cb.onSessionEnded() }
        }

        private fun failAndEnd(code: Int, message: String) {
            if (!terminalized.compareAndSet(false, true)) return
            cancelFinalizeTimeout()
            closeWsQuietly()
            if (activeSession === this) activeSession = null
            runCatching { cb.onError(code, message) }
            runCatching { cb.onSessionEnded() }
        }

        private fun closeWsQuietly(forceCancel: Boolean = false) {
            cancelHandshakeTimeout()
            val old = ws
            ws = null
            wsReady = false
            runCatching { if (forceCancel) old?.cancel() else old?.close(1000, "done") }
        }
    }

    companion object {
        private const val TAG = "FcitxDoubaoVoice"
        const val PROVIDER_ID = "plugin:voice_doubao_cloud"

        const val DEFAULT_SAMPLE_RATE = 16000
        const val DEFAULT_BITS_PER_SAMPLE = 16
        const val DEFAULT_CHANNELS = 1
        const val DEFAULT_SILENCE_MS = 3000L

        /** 90 seconds of 16kHz 16-bit mono PCM (~2.88 MB) for reconnect replay. */
        private const val MAX_BUFFER_BYTES = 16000 * 2 * 90

        /** 200ms chunk when replaying buffered PCM after reconnect. */
        private const val REPLAY_CHUNK_BYTES = 6400
        private const val FINALIZE_TIMEOUT_MS = 6_000L

        const val ERR_NO_CREDENTIALS = 1001
        const val ERR_AUTH_OR_REQUEST = 1002
        const val ERR_NETWORK = 1003
        const val ERR_TIMEOUT = 1004
        const val ERR_NO_AUDIO = 1005

        /**
         * Performs a real WebSocket handshake + short silence packet against Volcengine
         * to verify credentials and latency without recording from the microphone.
         */
        fun testConnection(context: Context): Result<String> {
            val cfg = DoubaoVoicePrefs.load(context)
            if (!cfg.hasCredentials) {
                return Result.failure(IllegalStateException("请先填写 API Key（或 App Key + Access Key）"))
            }
            val client = OkHttpClient.Builder()
                .connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(8, TimeUnit.SECONDS)
                .build()
            val reqBuilder = Request.Builder()
                .url(cfg.wsUrl)
                .header("X-Api-Resource-Id", cfg.effectiveResourceId)
                .header("X-Api-Connect-Id", UUID.randomUUID().toString())
            if (cfg.authMode == DoubaoVoicePrefs.AUTH_MODE_LEGACY) {
                reqBuilder
                    .header("X-Api-App-Key", cfg.appKey)
                    .header("X-Api-Access-Key", cfg.accessKey)
            } else {
                reqBuilder.header("X-Api-Key", cfg.apiKey)
            }

            val latch = CountDownLatch(1)
            val startAt = System.currentTimeMillis()
            var outcome: Result<String> = Result.failure(IllegalStateException("连接超时"))

            val socket = client.newWebSocket(reqBuilder.build(), object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    val hello = DoubaoProtocol.buildFullClientRequest(
                        uid = cfg.uid,
                        sampleRate = DEFAULT_SAMPLE_RATE,
                        bitsPerSample = DEFAULT_BITS_PER_SAMPLE,
                        channels = DEFAULT_CHANNELS,
                        enablePunc = cfg.enablePunc,
                        enableItn = cfg.enableItn,
                        enableDdc = cfg.enableDdc,
                    )
                    webSocket.send(hello.toByteString())
                    // 0.3s silence + final flag
                    val silence = ByteArray(DEFAULT_SAMPLE_RATE * 2 * 3 / 10)
                    webSocket.send(DoubaoProtocol.buildAudioPacket(silence, isLast = true).toByteString())
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    when (val frame = DoubaoProtocol.parseServerFrame(bytes.toByteArray())) {
                        is DoubaoProtocol.ServerFrame.Result -> {
                            if (frame.isLast) {
                                val ms = System.currentTimeMillis() - startAt
                                outcome = Result.success("连接成功（${ms}ms，模式：${cfg.endpointMode}，资源：${cfg.effectiveResourceId}）")
                                webSocket.close(1000, "ok")
                                latch.countDown()
                            }
                        }
                        is DoubaoProtocol.ServerFrame.Error -> {
                            outcome = Result.failure(IllegalStateException("服务端错误(${frame.code}): ${frame.message}"))
                            webSocket.close(1000, "err")
                            latch.countDown()
                        }
                        DoubaoProtocol.ServerFrame.Ignored -> Unit
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    val code = response?.code
                    val msg = buildString {
                        if (code != null) append("HTTP $code ")
                        append(t.message ?: t.javaClass.simpleName)
                    }.trim()
                    outcome = Result.failure(IllegalStateException("连接失败：$msg"))
                    latch.countDown()
                }
            })

            val finished = latch.await(10, TimeUnit.SECONDS)
            if (!finished) socket.cancel()
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
            return outcome
        }
    }
}
