package com.pro.radio

import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread
import kotlin.random.Random

/**
 * UDP client for the PRO radio relay (see PROTOCOL.md).
 * Weak-network behaviour:
 *  - control messages: ack + retry every 400ms (login/join/PTT survive loss)
 *  - audio: unreliable, newest wins; previous frame piggybacked as redundancy
 *  - ping every 3s (tiny, also keeps the mobile NAT mapping alive); pong
 *    carries a full channel snapshot so any lost event self-heals
 *  - no pong for 7s -> reconnect with backoff 0.5/1/2/4/8s, token re-auth
 *    and rejoin of the same channel (incl. private) with zero user input
 * Callbacks arrive on network threads; UI must post to main thread.
 */
class RadioClient(
    private val host: String,
    private val port: Int,
    private val prefs: Prefs,
    private val listener: Listener,
) {
    interface Listener {
        fun onConnState(state: String) // connected | weak | reconnecting
        fun onSnapshot(channel: String, label: String, count: Int, speaker: String?)
        fun onEvent(event: JSONObject) // dm_invite, kicked, channels_changed...
        fun onAudio(seq: Int, cur: ByteArray, prev: ByteArray?)
        fun onTier(bitrate: Int, redundancy: Boolean)
        fun onAuthFailed()
    }

    @Volatile var clientId = 0; private set
    @Volatile var currentChannel: String = prefs.lastChannel; private set
    @Volatile var currentLabel: String = prefs.lastChannelLabel; private set
    @Volatile var speakerName: String? = null; private set
    @Volatile var memberCount = 0; private set
    @Volatile var tierBitrate = 8000; private set
    @Volatile var tierRedundancy = true; private set

    @Volatile private var socket: DatagramSocket? = null
    @Volatile private var serverAddr: InetAddress? = null
    @Volatile private var running = false
    @Volatile private var lastPongAt = 0L
    @Volatile private var rttMs = 0L
    private var cidSeq = 0
    private val pending = ConcurrentHashMap<Int, (JSONObject?) -> Unit>()
    private var expectedSeq = -1
    private var rxReceived = 0
    private var rxLost = 0
    @Volatile var rxLossPercent = 0; private set

    fun start(autoAuth: Boolean = true) {
        if (running) return
        running = true
        thread(name = "radio-net") { connectLoop(autoAuth) }
        thread(name = "radio-ping") { pingLoop() }
    }

    fun stop() {
        running = false
        socket?.close()
    }

    private fun connectLoop(autoAuth: Boolean) {
        var backoffMs = 500L
        while (running) {
            try {
                listener.onConnState("reconnecting")
                serverAddr = InetAddress.getByName(host)
                val sock = DatagramSocket()
                socket = sock
                lastPongAt = System.currentTimeMillis()
                if (autoAuth && prefs.token.isNotEmpty()) {
                    control(JSONObject().put("t", "auth").put("token", prefs.token)) { res ->
                        if (res != null && res.optBoolean("ok")) {
                            clientId = res.optInt("clientId")
                            join(currentChannel, currentLabel) {}
                        } else if (res != null) {
                            prefs.clearSession()
                            listener.onAuthFailed()
                        }
                    }
                }
                receiveLoop(sock)
            } catch (_: Exception) {
                // fall through to backoff + reconnect
            }
            if (!running) break
            listener.onConnState("reconnecting")
            Thread.sleep(backoffMs + Random.nextLong(0, 300))
            backoffMs = minOf(backoffMs * 2, 8000)
            if (System.currentTimeMillis() - lastPongAt < 7000) backoffMs = 500
        }
    }

    private fun receiveLoop(sock: DatagramSocket) {
        val buf = ByteArray(4096)
        while (running && !sock.isClosed) {
            val packet = DatagramPacket(buf, buf.size)
            sock.receive(packet) // throws on close -> reconnect path
            val data = packet.data.copyOf(packet.length)
            if (data.isEmpty()) continue
            when (data[0].toInt()) {
                2 -> onAudioPacket(data)
                4 -> onPong(JSONObject(String(data, 1, data.size - 1, Charsets.UTF_8)))
                1 -> {
                    val msg = JSONObject(String(data, 1, data.size - 1, Charsets.UTF_8))
                    if (msg.optString("t") == "ack") {
                        pending.remove(msg.optInt("cid"))?.invoke(msg)
                    } else {
                        if (msg.optString("t") == "speaker" ||
                            msg.optString("t") == "presence") {
                            applySnapshot(msg)
                        }
                        listener.onEvent(msg)
                    }
                }
            }
            // Watchdog: socket alive but server silent (dead zone) -> recycle.
            if (System.currentTimeMillis() - lastPongAt > 7000 &&
                prefs.token.isNotEmpty()) {
                sock.close()
                throw RuntimeException("pong timeout")
            }
        }
    }

    private fun onAudioPacket(data: ByteArray) {
        if (data.size < 7) return
        val seq = ((data[3].toInt() and 0xFF) shl 8) or (data[4].toInt() and 0xFF)
        val flags = data[5].toInt()
        val curLen = data[6].toInt() and 0xFF
        if (7 + curLen > data.size) return
        val cur = data.copyOfRange(7, 7 + curLen)
        val prev = if (flags and 1 == 1 && data.size > 7 + curLen)
            data.copyOfRange(7 + curLen, data.size) else null
        if (expectedSeq >= 0) {
            val gap = (seq - expectedSeq + 65536) % 65536
            if (gap in 1..999) rxLost += gap
        }
        expectedSeq = (seq + 1) % 65536
        rxReceived++
        listener.onAudio(seq, cur, prev)
    }

    private fun onPong(msg: JSONObject) {
        lastPongAt = System.currentTimeMillis()
        rttMs = lastPongAt - msg.optLong("ts", lastPongAt)
        val total = rxReceived + rxLost
        rxLossPercent = if (total > 0) rxLost * 100 / total else 0
        rxReceived = 0; rxLost = 0
        if (msg.has("channel")) applySnapshot(msg)
        val tier = msg.optJSONObject("tier")
        if (tier != null) applyTier(tier)
        listener.onConnState(
            if (rttMs > 600 || rxLossPercent > 5) "weak" else "connected")
    }

    private fun applySnapshot(msg: JSONObject) {
        val channel = msg.optString("channel", currentChannel)
        if (channel != currentChannel) return
        val label = msg.optString("label", currentLabel)
        // DM snapshot label from server may be the other side's stored name;
        // keep the label this phone chose when joining.
        memberCount = msg.optInt("count", memberCount)
        val newSpeaker = if (msg.isNull("speaker")) null
            else msg.optString("speaker").ifEmpty { null }
        if (newSpeaker != speakerName) expectedSeq = -1
        speakerName = newSpeaker
        listener.onSnapshot(channel, currentLabel, memberCount, speakerName)
        @Suppress("UNUSED_EXPRESSION") label
    }

    private fun applyTier(tier: JSONObject) {
        tierBitrate = tier.optInt("bitrate", tierBitrate)
        tierRedundancy = tier.optBoolean("redundancy", tierRedundancy)
        listener.onTier(tierBitrate, tierRedundancy)
    }

    private fun pingLoop() {
        while (running) {
            Thread.sleep(3000)
            if (!running) break
            val ping = JSONObject().put("t", "ping")
                .put("ts", System.currentTimeMillis())
                .put("rxLoss", rxLossPercent).put("rtt", rttMs)
            sendRaw(byteArrayOf(3) + ping.toString().toByteArray(Charsets.UTF_8))
            if (prefs.token.isNotEmpty() &&
                System.currentTimeMillis() - lastPongAt > 7000) {
                listener.onConnState("reconnecting")
                socket?.close() // receive loop throws -> backoff reconnect
            }
        }
    }

    private fun sendRaw(bytes: ByteArray) {
        val sock = socket ?: return
        val addr = serverAddr ?: return
        try { sock.send(DatagramPacket(bytes, bytes.size, addr, port)) }
        catch (_: Exception) {}
    }

    /** Reliable control: resend every 400ms until ack or 8s timeout. */
    fun control(msg: JSONObject, callback: (JSONObject?) -> Unit) {
        val cid = ++cidSeq
        msg.put("cid", cid)
        pending[cid] = callback
        val payload = byteArrayOf(1) + msg.toString().toByteArray(Charsets.UTF_8)
        thread(name = "radio-ctl-$cid") {
            val started = System.currentTimeMillis()
            while (running && pending.containsKey(cid)) {
                sendRaw(payload)
                Thread.sleep(400)
                if (System.currentTimeMillis() - started > 8000) {
                    pending.remove(cid)?.invoke(null)
                    break
                }
            }
        }
    }

    fun requestCode(phone: String, cb: (JSONObject?) -> Unit) =
        control(JSONObject().put("t", "request_code").put("phone", phone), cb)

    fun authWithCode(phone: String, code: String, cb: (JSONObject?) -> Unit) =
        control(JSONObject().put("t", "auth").put("phone", phone).put("code", code)) { res ->
            if (res != null && res.optBoolean("ok")) clientId = res.optInt("clientId")
            cb(res)
        }

    fun join(channel: String, label: String, cb: (JSONObject?) -> Unit) {
        control(JSONObject().put("t", "join").put("channel", channel)) { res ->
            if (res != null && res.optBoolean("ok")) {
                currentChannel = channel
                currentLabel = res.optString("label", label)
                memberCount = res.optInt("count", memberCount)
                speakerName = if (res.isNull("speaker")) null
                    else res.optString("speaker").ifEmpty { null }
                prefs.lastChannel = channel
                prefs.lastChannelLabel = currentLabel
                expectedSeq = -1
                listener.onSnapshot(channel, currentLabel, memberCount, speakerName)
            }
            cb(res)
        }
    }

    fun pttStart(cb: (JSONObject?) -> Unit) =
        control(JSONObject().put("t", "ptt_start")) { res ->
            res?.optJSONObject("tier")?.let { applyTier(it) }
            cb(res)
        }

    fun pttStop() = control(JSONObject().put("t", "ptt_stop")) {}

    fun sendAudio(seq: Int, cur: ByteArray, prev: ByteArray?) {
        val head = ByteArray(7)
        head[0] = 2
        head[1] = (clientId shr 8).toByte(); head[2] = clientId.toByte()
        head[3] = (seq shr 8).toByte(); head[4] = seq.toByte()
        head[5] = if (prev != null) 1 else 0
        head[6] = cur.size.toByte()
        sendRaw(head + cur + (prev ?: ByteArray(0)))
    }

    companion object {
        /** "host" or "host:port" (trial server address from login screen). */
        fun parseServer(text: String): Pair<String, Int> {
            val parts = text.trim().split(":")
            return if (parts.size == 2) parts[0] to (parts[1].toIntOrNull() ?: 8080)
            else text.trim() to 8080
        }
    }
}
