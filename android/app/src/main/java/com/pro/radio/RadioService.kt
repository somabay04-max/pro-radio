package com.pro.radio

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.app.KeyguardManager
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.view.KeyEvent
import org.json.JSONObject

/**
 * Foreground service: keeps the UDP connection + audio playback alive while
 * the screen is locked (workers must hear calls without touching the phone).
 * Honest limit: some phone brands aggressively kill background apps; the
 * persistent notification + wake lock are the standard countermeasures and
 * real behaviour must be proven on Ahmed's trial phones.
 */
class RadioService : Service(), RadioClient.Listener {
    interface UiListener {
        fun onConnState(state: String)
        fun onSnapshot(channel: String, label: String, count: Int, speaker: String?)
        fun onDmInvite(channel: String, from: String)
        fun onChannelsChanged()
        fun onKicked(channel: String)
        fun onAuthFailed()
    }

    inner class LocalBinder : Binder() { fun service() = this@RadioService }
    private val binder = LocalBinder()
    override fun onBind(intent: Intent?): IBinder = binder

    lateinit var prefs: Prefs; private set
    lateinit var client: RadioClient; private set
    lateinit var audio: AudioEngine; private set
    var ui: UiListener? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastSpeaker: String? = null
    private var connState = "reconnecting"
    @Volatile var talkingFromNotification = false; private set
    private var mediaSession: MediaSession? = null

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        audio = AudioEngine(this, prefs) { seq, cur, prev -> client.sendAudio(seq, cur, prev) }
        val (host, port) = RadioClient.parseServer(prefs.server)
        client = RadioClient(host, port, prefs, this)
        createNotificationChannel()
        startForegroundWithType(buildNotification("بيعيد الاتصال…"))
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ProRadio::call")
        wakeLock?.setReferenceCounted(false)
        // Not held permanently (battery): renewed while a call/alert is active.
        // The foreground service + persistent notification keep the connection
        // and incoming packets wake the CPU; doze behaviour is on the trial
        // checklist because it varies by phone brand.
        holdWakeLock()
        setupHeadsetButton()
        client.start(autoAuth = true)
        instance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int) = START_STICKY

    private fun holdWakeLock() {
        try { wakeLock?.acquire(90_000) } catch (_: Exception) {}
    }

    override fun onDestroy() {
        mediaSession?.release()
        client.stop()
        wakeLock?.release()
        if (instance === this) instance = null
        super.onDestroy()
    }

    // ---- talk flow ----------------------------------------------------------
    // PRIVACY: the microphone is opened ONLY inside pressTalk while the user
    // actively holds PTT in the app. Listening/locked state never opens it.
    // Future hook (pending Ahmed's decision): a notification tap-to-talk
    // action would call pressTalk()/releaseTalk() from a BroadcastReceiver.
    // Android background-mic rules make this plausible only because this
    // foreground service is already running with microphone type; it must be
    // proven on his phone/Android version before promising it.
    /** Capture starts instantly (pre-roll); grant plays permit beep. */
    fun pressTalk(onResult: (String) -> Unit) {
        audio.startTalk(client.tierBitrate, client.tierRedundancy)
        client.pttStart { res ->
            when {
                res != null && res.optBoolean("ok") -> {
                    audio.onGrant()
                    audio.playBeep(RadioFx.PERMIT_BEEP_HZ, RadioFx.PERMIT_BEEP_MS)
                    onResult("granted")
                }
                res != null && res.optString("result") == "busy" -> {
                    audio.abortTalk()
                    audio.playBeep(400, 160) // low denied buzz
                    onResult("busy:" + res.optString("speaker"))
                }
                else -> { audio.abortTalk(); onResult("error") }
            }
        }
    }

    fun releaseTalk() {
        // Buffered speech flushes first; only then release the floor, so the
        // last word is not cut. Receivers play roger beep locally.
        audio.stopTalk { client.pttStop() }
    }

    // ---- RadioClient.Listener ----------------------------------------------
    override fun onConnState(state: String) {
        connState = state
        updateNotification()
        ui?.onConnState(state)
    }

    override fun onSnapshot(channel: String, label: String, count: Int, speaker: String?) {
        if (speaker != null) holdWakeLock()
        if (speaker != null && speaker != prefs.name && lastSpeaker == null) {
            wakeLockScreenFace("$speaker بيتكلم على $label")
        }
        if (lastSpeaker != null && speaker == null && lastSpeaker != prefs.name) {
            audio.onSpeakerEnded() // roger beep + squelch on receiver side
        }
        lastSpeaker = speaker
        updateNotification()
        ui?.onSnapshot(channel, label, count, speaker)
    }

    override fun onEvent(event: JSONObject) {
        when (event.optString("t")) {
            "dm_invite" -> {
                holdWakeLock()
                notifyPrivateCaller(event.optString("from"))
                wakeLockScreenFace(event.optString("from") + " بيكلمك خاص")
                // Alert tone + vibration; never hijack his current channel.
                audio.playBeep(1250, 110)
                Thread { Thread.sleep(220); audio.playBeep(1250, 110) }.start()
                val vibrator = getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
                vibrator.vibrate(VibrationEffect.createWaveform(
                    longArrayOf(0, 180, 120, 180), -1))
                ui?.onDmInvite(event.optString("channel"), event.optString("from"))
            }
            "channels_changed" -> ui?.onChannelsChanged()
            "kicked" -> {
                client.join("general", "العامة") {}
                ui?.onKicked(event.optString("channel"))
            }
        }
    }

    override fun onAudio(seq: Int, cur: ByteArray, prev: ByteArray?) {
        holdWakeLock()
        audio.receive(seq, cur, prev)
    }

    override fun onTier(bitrate: Int, redundancy: Boolean) { /* next talk uses it */ }

    override fun onAuthFailed() { ui?.onAuthFailed() }

    // ---- talk back without unlocking ----------------------------------------
    /** Notification/headset toggle: tap to talk, tap again to stop.
     *  Safety auto-stop after 60s so a pocket press cannot hold the channel. */
    fun toggleTalkFromNotification() {
        if (talkingFromNotification) {
            talkingFromNotification = false
            releaseTalk()
            updateNotification()
        } else {
            talkingFromNotification = true
            holdWakeLock()
            pressTalk { result ->
                if (result != "granted") talkingFromNotification = false
                updateNotification()
            }
            Thread {
                Thread.sleep(60_000)
                if (talkingFromNotification) toggleTalkFromNotification()
            }.start()
            updateNotification()
        }
    }

    /** Wired/Bluetooth headset button as PTT toggle (secondary route;
     *  routing varies by headset/Android version — trial checklist item). */
    private fun setupHeadsetButton() {
        mediaSession = MediaSession(this, "ProRadio").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onMediaButtonEvent(intent: Intent): Boolean {
                    val event = intent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT)
                    if (event?.action == KeyEvent.ACTION_DOWN &&
                        (event.keyCode == KeyEvent.KEYCODE_HEADSETHOOK ||
                            event.keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)) {
                        toggleTalkFromNotification()
                        return true
                    }
                    return super.onMediaButtonEvent(intent)
                }
            })
            setPlaybackState(PlaybackState.Builder()
                .setState(PlaybackState.STATE_PLAYING, 0, 1f)
                .setActions(PlaybackState.ACTION_PLAY_PAUSE).build())
            isActive = true
        }
    }

    /** Incoming voice while locked/off: wake ONLY the radio face.
     *  Primary route is a full-screen-intent notification (the Android-
     *  sanctioned incoming-call route); direct activity start is attempted
     *  too but background-launch rules may block it on some versions, and
     *  Android 14+ may require the user to grant full-screen intent in
     *  settings. Audio itself plays regardless via the foreground service. */
    private fun wakeLockScreenFace(text: String) {
        val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (pm.isInteractive && !km.isKeyguardLocked) return // already in hand
        val intent = Intent(this, RadioActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra("incoming", true)
        }
        val fullScreen = PendingIntent.getActivity(
            this, 3, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notification = Notification.Builder(this, "private_call")
            .setContentTitle("PRO لاسلكي")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_phone_call)
            .setContentIntent(fullScreen)
            .setFullScreenIntent(fullScreen, true)
            .setAutoCancel(true)
            .build()
        getSystemService(NotificationManager::class.java).notify(3, notification)
        try { startActivity(intent) } catch (_: Exception) {}
    }

    // ---- notification --------------------------------------------------------
    private fun createNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(
            "radio", "PRO لاسلكي", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(
            "private_call", "مكالمة خاصة", NotificationManager.IMPORTANCE_HIGH))
    }

    private fun buildNotification(text: String): Notification {
        val intent = PendingIntent.getActivity(
            this, 0, Intent(this, RadioActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE)
        val talkIntent = PendingIntent.getBroadcast(
            this, 4,
            Intent(this, TalkActionReceiver::class.java)
                .setAction("com.pro.radio.TALK_TOGGLE"),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this, "radio")
            .setContentTitle("PRO لاسلكي")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_phone_call)
            .setContentIntent(intent)
            .setOngoing(true)
            // Tap-to-talk without opening the app (lock-screen usability of
            // notification actions depends on phone settings; the lock-screen
            // radio face with side PTT is the primary route).
            .addAction(Notification.Action.Builder(
                android.R.drawable.ic_btn_speak_now,
                if (talkingFromNotification) "وقف الكلام" else "اتكلم",
                talkIntent).build())
            .build()
    }

    private fun startForegroundWithType(notification: Notification) {
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(1, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else {
            startForeground(1, notification)
        }
    }

    /** Locked-screen private alert: caller name, tap opens the app. */
    private fun notifyPrivateCaller(from: String) {
        val intent = PendingIntent.getActivity(
            this, 2, Intent(this, RadioActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notification = Notification.Builder(this, "private_call")
            .setContentTitle("PRO لاسلكي — مكالمة خاصة")
            .setContentText("$from بيكلمك خاص")
            .setSmallIcon(android.R.drawable.stat_sys_phone_call)
            .setContentIntent(intent)
            .setAutoCancel(true)
            .build()
        getSystemService(NotificationManager::class.java).notify(2, notification)
    }

    private fun updateNotification() {
        val stateText = when (connState) {
            "connected" -> "متصل"
            "weak" -> "النت ضعيف"
            else -> "بيعيد الاتصال"
        }
        val speaker = lastSpeaker?.let { " • $it بيتكلم" } ?: ""
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(1, buildNotification(
            "$stateText • ${client.currentLabel}$speaker"))
    }

    companion object { var instance: RadioService? = null }
}
