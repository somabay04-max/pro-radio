package com.pro.radio

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.net.Uri
import android.app.KeyguardManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.MotionEvent
import android.view.View
import android.graphics.Color
import android.widget.Button
import android.widget.ImageView
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject

/**
 * Handset screen (approved design) + small «خاص» entry + settings toggles.
 * Channel buttons 1/2/3 = العامة/المشروع/المشرفين (3 hidden for workers).
 * «خاص» opens: private team channels he belongs to + people for 1-to-1
 * (anyone to anyone). Admin additionally creates/edits/deletes team channels.
 */
class RadioActivity : Activity(), RadioService.UiListener {
    private lateinit var prefs: Prefs
    private var service: RadioService? = null
    private var inviteChannel: String? = null
    private var inviteFrom: String = ""

    private lateinit var lcdSignal: TextView
    private lateinit var lcdChannelNum: TextView
    private lateinit var lcdChannelName: TextView
    private lateinit var lcdSpeaker: TextView
    private lateinit var lcdStatus: TextView
    private lateinit var lcdInvite: TextView
    private lateinit var ledStrip: View
    private lateinit var btnPtt: Button
    private lateinit var micIndicator: View
    private lateinit var spkIndicator: View
    private lateinit var micIcon: ImageView
    private lateinit var spkIcon: ImageView
    private lateinit var micLabel: TextView
    private lateinit var spkLabel: TextView
    private var connLabel = "بيعيد الاتصال"
    private var memberCount = 0
    private var talking = false
    private var incomingLaunch = false
    private val idleHandler = Handler(Looper.getMainLooper())
    private val idleFinish = Runnable {
        // Incoming call over and nobody talking: back to lock screen / off.
        if (incomingLaunch && isKeyguardLocked() && !talking) finish()
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            service = (binder as RadioService.LocalBinder).service()
            service?.ui = this@RadioActivity
            refreshFromService()
        }
        override fun onServiceDisconnected(name: ComponentName?) { service = null }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Lock-screen radio face: show over keyguard + wake screen, no PIN.
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        incomingLaunch = intent?.getBooleanExtra("incoming", false) == true
        prefs = Prefs(this)
        if (prefs.token.isEmpty()) {
            startActivity(Intent(this, LoginActivity::class.java)); finish(); return
        }
        setContentView(R.layout.activity_radio)
        lcdSignal = findViewById(R.id.lcdSignal)
        lcdChannelNum = findViewById(R.id.lcdChannelNum)
        lcdChannelName = findViewById(R.id.lcdChannelName)
        lcdSpeaker = findViewById(R.id.lcdSpeaker)
        lcdStatus = findViewById(R.id.lcdStatus)
        lcdInvite = findViewById(R.id.lcdInvite)
        ledStrip = findViewById(R.id.ledStrip)
        btnPtt = findViewById(R.id.btnPtt)
        micIndicator = findViewById(R.id.micIndicator)
        spkIndicator = findViewById(R.id.spkIndicator)
        micIcon = findViewById(R.id.micIcon)
        spkIcon = findViewById(R.id.spkIcon)
        micLabel = findViewById(R.id.micLabel)
        spkLabel = findViewById(R.id.spkLabel)
        setIndicators(talkingNow = false, receivingNow = false)

        // Approved reference shape, frozen: MENU = private list (long-press =
        // settings), ▲▼ = switch channel, OK = confirm invite / return to
        // general, small orange top button = settings.
        findViewById<Button>(R.id.btnMenu).setOnClickListener { openPrivateList() }
        findViewById<Button>(R.id.btnMenu).setOnLongClickListener {
            openSettings(); true
        }
        findViewById<View>(R.id.btnOrangeTop).setOnClickListener { openSettings() }
        findViewById<Button>(R.id.btnUp).setOnClickListener { cycleChannel(+1) }
        findViewById<Button>(R.id.btnDown).setOnClickListener { cycleChannel(-1) }
        findViewById<Button>(R.id.btnOk).setOnClickListener { okAction() }
        lcdInvite.setOnClickListener {
            val channel = inviteChannel ?: return@setOnClickListener
            lcdInvite.visibility = View.GONE
            service?.client?.join(channel, inviteFrom) {}
        }

        btnPtt.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    lcdSpeaker.text = "…"
                    service?.pressTalk { result ->
                        runOnUiThread {
                            when {
                                result == "granted" -> {
                                    talking = true
                                    lcdSpeaker.text = "انت بتتكلم"
                                    ledStrip.setBackgroundResource(R.drawable.led_strip_red)
                                    setIndicators(talkingNow = true, receivingNow = false)
                                }
                                result.startsWith("busy:") -> {
                                    setIndicators(talkingNow = false, receivingNow = true)
                                    lcdSpeaker.text =
                                        "القناة مشغولة — ${result.removePrefix("busy:")} بيتكلم"
                                }
                                else -> {
                                    setIndicators(talkingNow = false, receivingNow = false)
                                    lcdSpeaker.text = "مش عارف يوصل — جرب تاني"
                                }
                            }
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    talking = false
                    setIndicators(talkingNow = false, receivingNow = false)
                    service?.releaseTalk()
                    true
                }
                else -> false
            }
        }

        applyLockedModeRestrictions()
        requestPermissionsIfNeeded()
        val intent = Intent(this, RadioService::class.java)
        startForegroundService(intent)
        bindService(intent, connection, Context.BIND_AUTO_CREATE)
        maybePromptBatteryExemption()
    }

    /** ▲▼ cycle the built-in channels this role may use. Private channels
     *  are entered from MENU; ▲▼ from private returns to العامة first. */
    private fun cycleChannel(dir: Int) {
        val client = service?.client ?: return
        val cycle = mutableListOf("general" to "العامة", "project" to "المشروع")
        if (prefs.role != "worker") cycle.add("supervisors" to "المشرفين")
        val idx = cycle.indexOfFirst { it.first == client.currentChannel }
        val next = if (idx < 0) cycle[0]
            else cycle[(idx + dir + cycle.size) % cycle.size]
        client.join(next.first, next.second) { res ->
            runOnUiThread {
                if (res == null || !res.optBoolean("ok"))
                    toast(res?.optString("error") ?: "مش عارف يوصل للسيرفر")
            }
        }
    }

    /** OK: accept a pending private invite, else return from private to
     *  العامة, else just refresh the LCD from the service snapshot. */
    private fun okAction() {
        val client = service?.client ?: return
        val invite = inviteChannel
        when {
            invite != null && lcdInvite.visibility == View.VISIBLE -> {
                lcdInvite.visibility = View.GONE
                client.join(invite, inviteFrom) {}
            }
            client.currentChannel !in listOf("general", "project", "supervisors") ->
                client.join("general", "العامة") {}
            else -> refreshFromService()
        }
    }

    // ---- hear it with the screen locked: battery exemption ------------------
    private fun isBatteryExempt(): Boolean {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    private fun maybePromptBatteryExemption() {
        if (isBatteryExempt() || prefs.batteryPromptShown) return
        prefs.batteryPromptShown = true
        AlertDialog.Builder(this)
            .setTitle("عشان تسمع اللاسلكي والشاشة مقفولة")
            .setMessage(
                "بعض الموبايلات بتقفل البرامج في الخلفية عشان توفر بطارية، " +
                "وساعتها مش هتسمع النداء وانت قافل الشاشة.\n\n" +
                "اعمل الخطوات دي مرة واحدة:\n" +
                "1) دوس «افتح الإعدادات» تحت\n" +
                "2) اختار «السماح» / «عدم التحسين» لبرنامج PRO لاسلكي\n" +
                "3) ارجع للبرنامج وكمل عادي\n\n" +
                "الميكروفون مش بيفتح وانت قافل الشاشة — بيفتح بس وانت دايس زر الكلام جوه البرنامج.")
            .setPositiveButton("افتح الإعدادات") { _, _ -> openBatterySettings() }
            .setNegativeButton("بعدين", null)
            .show()
    }

    private fun openBatterySettings() {
        try {
            startActivity(Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:$packageName")))
        } catch (_: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (_: Exception) {
                toast("افتح إعدادات البطارية من موبايلك واسمح للبرنامج يشتغل في الخلفية")
            }
        }
    }

    override fun onDestroy() {
        service?.ui = null
        try { unbindService(connection) } catch (_: Exception) {}
        super.onDestroy()
    }

    private fun isKeyguardLocked(): Boolean {
        val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        return km.isKeyguardLocked
    }

    /** Over the lock screen ONLY the radio face works: PTT + ▲▼ + OK.
     *  MENU (private list), settings and logout stay behind the PIN. */
    private fun applyLockedModeRestrictions() {
        val locked = isKeyguardLocked()
        findViewById<Button>(R.id.btnMenu).isEnabled = !locked
        findViewById<View>(R.id.btnOrangeTop).isEnabled = !locked
        if (locked) scheduleIdleFinish()
    }

    override fun onResume() {
        super.onResume()
        applyLockedModeRestrictions()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent?.getBooleanExtra("incoming", false) == true) {
            incomingLaunch = true
            applyLockedModeRestrictions()
        }
    }

    private fun scheduleIdleFinish() {
        idleHandler.removeCallbacks(idleFinish)
        idleHandler.postDelayed(idleFinish, 10_000)
    }

    private fun requestPermissionsIfNeeded() {
        val needed = mutableListOf<String>()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED) needed.add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED) needed.add(Manifest.permission.POST_NOTIFICATIONS)
        if (needed.isNotEmpty()) requestPermissions(needed.toTypedArray(), 1)
    }

    /** Mic/speaker indicators in the lower panel (Ahmed's empty-panel
     *  request): mic red while talking, speaker cyan/green while
     *  receiving, both dim when the channel is free. */
    private fun setIndicators(talkingNow: Boolean, receivingNow: Boolean) {
        if (!::micIndicator.isInitialized) return
        micIndicator.setBackgroundResource(
            if (talkingNow) R.drawable.indicator_mic_on else R.drawable.indicator_off)
        micIcon.setColorFilter(Color.parseColor(if (talkingNow) "#FF6B61" else "#5A6572"))
        micLabel.setTextColor(Color.parseColor(if (talkingNow) "#FF8A80" else "#8A94A0"))
        spkIndicator.setBackgroundResource(
            if (receivingNow) R.drawable.indicator_spk_on else R.drawable.indicator_off)
        spkIcon.setColorFilter(Color.parseColor(if (receivingNow) "#57C8F2" else "#5A6572"))
        spkLabel.setTextColor(Color.parseColor(if (receivingNow) "#7DE8B0" else "#8A94A0"))
    }

    private fun refreshFromService() {
        val s = service ?: return
        onSnapshot(s.client.currentChannel, s.client.currentLabel,
            s.client.memberCount, s.client.speakerName)
    }

    private fun toast(text: String) =
        Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    // ---- UiListener (called from network threads) ----------------------------
    override fun onConnState(state: String) = runOnUiThread {
        connLabel = when (state) {
            "connected" -> "متصل"
            "weak" -> "النت ضعيف"
            else -> "بيعيد الاتصال"
        }
        lcdSignal.text = when (state) {
            "connected" -> "▂▄▆█"
            "weak" -> "▂▄__"
            else -> "____"
        }
        if (!talking) {
            ledStrip.setBackgroundResource(when (state) {
                "connected" -> R.drawable.led_strip_green
                "weak" -> R.drawable.led_strip_amber
                else -> R.drawable.led_strip_red
            })
        }
        lcdStatus.text = "$memberCount متصلين • $connLabel"
    }

    override fun onSnapshot(channel: String, label: String, count: Int, speaker: String?) =
        runOnUiThread {
            memberCount = count
            lcdChannelNum.text = when (channel) {
                "general" -> "CH 01"
                "project" -> "CH 02"
                "supervisors" -> "CH 03"
                else -> "خاص"
            }
            lcdChannelName.text = when (channel) {
                "general" -> "العامة"
                "project" -> "المشروع"
                "supervisors" -> "المشرفين"
                else -> label
            }
            lcdSpeaker.text = when {
                speaker == null -> "القناة فاضية"
                speaker == prefs.name -> "انت بتتكلم"
                else -> "$speaker بيتكلم"
            }
            if (!talking) {
                ledStrip.setBackgroundResource(
                    if (speaker != null) R.drawable.led_strip_red
                    else R.drawable.led_strip_green)
            }
            // Mic = I am the speaker (PTT held here, or notification/headset
            // toggle); speaker = someone else is talking and I am receiving.
            setIndicators(
                talkingNow = talking || speaker == prefs.name,
                receivingNow = speaker != null && speaker != prefs.name)
            lcdStatus.text = "$count متصلين • $connLabel"
            if (incomingLaunch && isKeyguardLocked()) {
                if (speaker != null) idleHandler.removeCallbacks(idleFinish)
                else scheduleIdleFinish()
            }
        }

    override fun onDmInvite(channel: String, from: String) = runOnUiThread {
        inviteChannel = channel
        inviteFrom = from
        lcdInvite.text = "$from بيكلمك خاص — دوس هنا للدخول"
        lcdInvite.visibility = View.VISIBLE
    }

    override fun onChannelsChanged() { /* list refreshes next time خاص opens */ }

    override fun onKicked(channel: String) = runOnUiThread {
        toast("الإدارة شالتك من القناة الخاصة، رجعتك للعامة")
    }

    override fun onAuthFailed() = runOnUiThread {
        toast("الدخول انتهى — سجل دخول تاني")
        stopService(Intent(this, RadioService::class.java))
        startActivity(Intent(this, LoginActivity::class.java))
        finish()
    }

    // ---- خاص: private teams + 1-to-1 people ---------------------------------
    private fun openPrivateList() {
        val client = service?.client ?: return
        client.control(JSONObject().put("t", "my_channels")) { chRes ->
            client.control(JSONObject().put("t", "people")) { pRes ->
                runOnUiThread {
                    if (chRes == null || pRes == null) {
                        toast("مش عارف يوصل للسيرفر — النت ضعيف، جرب تاني")
                        return@runOnUiThread
                    }
                    showPrivateList(
                        chRes.optJSONArray("channels") ?: JSONArray(),
                        pRes.optJSONArray("people") ?: JSONArray())
                }
            }
        }
    }

    private fun showPrivateList(channels: JSONArray, people: JSONArray) {
        val items = mutableListOf<String>()
        val actions = mutableListOf<() -> Unit>()
        for (i in 0 until channels.length()) {
            val ch = channels.getJSONObject(i)
            if (ch.optString("kind") != "team") continue
            items.add("قناة فريق خاصة: ${ch.optString("label")}")
            actions.add { onTeamSelected(ch, people) }
        }
        for (i in 0 until people.length()) {
            val person = people.getJSONObject(i)
            if (person.optString("phone") == prefs.phone) continue
            val online = person.optBoolean("online")
            items.add("خاص: ${person.optString("name")} (${if (online) "متصل" else "غير متصل"})")
            actions.add { openDm(person) }
        }
        if (prefs.role == "admin") {
            items.add("+ إنشاء قناة فريق خاصة")
            actions.add { createTeamDialog(people) }
        }
        AlertDialog.Builder(this)
            .setTitle("خاص")
            .setItems(items.toTypedArray()) { _, which -> actions[which]() }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun openDm(person: JSONObject) {
        val client = service?.client ?: return
        val name = person.optString("name")
        client.control(JSONObject().put("t", "open_dm")
            .put("phone", person.optString("phone"))) { res ->
            runOnUiThread {
                if (res != null && res.optBoolean("ok")) {
                    if (!res.optBoolean("online")) {
                        lcdStatus.text = "$name غير متصل دلوقتي"
                        toast("$name غير متصل — هتفضل على القناة لحد ما يدخل")
                    }
                    client.join(res.optString("channel"), name) {}
                } else {
                    toast(res?.optString("error") ?: "مش عارف يوصل للسيرفر")
                }
            }
        }
    }

    private fun onTeamSelected(team: JSONObject, people: JSONArray) {
        val id = team.optString("id")
        val label = team.optString("label")
        if (prefs.role != "admin") {
            service?.client?.join(id, label) {}
            return
        }
        AlertDialog.Builder(this)
            .setTitle(label)
            .setItems(arrayOf("دخول القناة", "تعديل الأعضاء", "حذف القناة")) { _, which ->
                when (which) {
                    0 -> service?.client?.join(id, label) {}
                    1 -> editTeamMembers(team, people)
                    2 -> AlertDialog.Builder(this)
                        .setTitle("حذف «$label»؟")
                        .setMessage("القناة هتتمسح من عند كل الأعضاء.")
                        .setPositiveButton("احذف") { _, _ ->
                            service?.client?.control(JSONObject()
                                .put("t", "delete_team").put("channel", id)) { res ->
                                runOnUiThread {
                                    toast(if (res?.optBoolean("ok") == true)
                                        "اتمسحت" else "مش عارف يمسح — جرب تاني")
                                }
                            }
                        }
                        .setNegativeButton("إلغاء", null)
                        .show()
                }
            }
            .show()
    }

    private fun pickMembers(
        title: String, people: JSONArray, preselected: Set<String>,
        onDone: (List<String>) -> Unit,
    ) {
        val names = mutableListOf<String>()
        val phones = mutableListOf<String>()
        for (i in 0 until people.length()) {
            val p = people.getJSONObject(i)
            names.add(p.optString("name"))
            phones.add(p.optString("phone"))
        }
        val checked = BooleanArray(names.size) { phones[it] in preselected }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMultiChoiceItems(names.toTypedArray(), checked) { _, which, isChecked ->
                checked[which] = isChecked
            }
            .setPositiveButton("حفظ") { _, _ ->
                onDone(phones.filterIndexed { i, _ -> checked[i] })
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun createTeamDialog(people: JSONArray) {
        val input = EditText(this).apply { hint = "اسم القناة، مثال: فريق الإيبوكسي" }
        AlertDialog.Builder(this)
            .setTitle("قناة فريق خاصة جديدة")
            .setView(input)
            .setPositiveButton("التالي: اختيار الأعضاء") { _, _ ->
                val label = input.text.toString().trim()
                if (label.isEmpty()) { toast("اكتب اسم القناة"); return@setPositiveButton }
                pickMembers("أعضاء «$label»", people, setOf(prefs.phone)) { members ->
                    val arr = JSONArray()
                    (members + prefs.phone).distinct().forEach { arr.put(it) }
                    service?.client?.control(JSONObject()
                        .put("t", "create_team").put("label", label)
                        .put("members", arr)) { res ->
                        runOnUiThread {
                            if (res != null && res.optBoolean("ok")) {
                                toast("اتعملت قناة «$label»")
                                val id = res.optJSONObject("channel")?.optString("id") ?: ""
                                if (id.isNotEmpty()) service?.client?.join(id, label) {}
                            } else {
                                toast(res?.optString("error") ?: "مش عارف يعملها — جرب تاني")
                            }
                        }
                    }
                }
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun editTeamMembers(team: JSONObject, people: JSONArray) {
        val current = mutableSetOf<String>()
        val arr = team.optJSONArray("members") ?: JSONArray()
        for (i in 0 until arr.length()) current.add(arr.optString(i))
        pickMembers("أعضاء «${team.optString("label")}»", people, current) { members ->
            val out = JSONArray()
            members.forEach { out.put(it) }
            service?.client?.control(JSONObject()
                .put("t", "update_team").put("channel", team.optString("id"))
                .put("members", out)) { res ->
                runOnUiThread {
                    toast(if (res?.optBoolean("ok") == true)
                        "اتحفظ الأعضاء" else "مش عارف يحفظ — جرب تاني")
                }
            }
        }
    }

    // ---- settings -------------------------------------------------------------
    private fun openSettings() {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 8)
        }
        val beeps = Switch(this).apply {
            text = "بيب اللاسلكي"
            isChecked = prefs.beepsOn
            setOnCheckedChangeListener { _, v -> prefs.beepsOn = v }
        }
        val fx = Switch(this).apply {
            text = "تأثير صوت اللاسلكي"
            isChecked = prefs.fxOn
            setOnCheckedChangeListener { _, v -> prefs.fxOn = v }
        }
        layout.addView(beeps)
        layout.addView(fx)
        if (!isBatteryExempt()) {
            val warn = TextView(this).apply {
                text = "تنبيه: البرنامج مش معفي من توفير البطارية، فممكن ما تسمعش " +
                    "النداء والشاشة مقفولة. دوس الزر اللي تحت واسمح له يشتغل في الخلفية."
                setPadding(0, 28, 0, 12)
            }
            val btn = Button(this).apply {
                text = "إعفاء من توفير البطارية"
                setOnClickListener { openBatterySettings() }
            }
            layout.addView(warn)
            layout.addView(btn)
        }
        AlertDialog.Builder(this)
            .setTitle("الإعدادات")
            .setView(layout)
            .setPositiveButton("تمام", null)
            .setNeutralButton("تسجيل خروج") { _, _ ->
                prefs.clearSession()
                stopService(Intent(this, RadioService::class.java))
                startActivity(Intent(this, LoginActivity::class.java))
                finish()
            }
            .show()
    }
}
