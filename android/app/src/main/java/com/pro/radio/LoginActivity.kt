package com.pro.radio

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import org.json.JSONObject

/**
 * Phone + SMS code login. Trial: server accepts the test code for
 * pre-registered numbers only; real SMS provider plugs in server-side
 * without changing this screen. Login is remembered via stored token.
 */
class LoginActivity : Activity() {
    private lateinit var prefs: Prefs
    private var client: RadioClient? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        if (prefs.token.isNotEmpty() && prefs.server.isNotEmpty()) {
            goRadio(); return
        }
        setContentView(R.layout.activity_login)
        val inputServer = findViewById<EditText>(R.id.inputServer)
        val inputPhone = findViewById<EditText>(R.id.inputPhone)
        val inputCode = findViewById<EditText>(R.id.inputCode)
        val status = findViewById<TextView>(R.id.loginStatus)
        inputServer.setText(prefs.server)

        fun ensureClient(): RadioClient? {
            val server = inputServer.text.toString().trim()
            if (server.isEmpty()) {
                status.text = "اكتب عنوان السيرفر الأول"
                return null
            }
            prefs.server = server
            client?.stop()
            val (host, port) = RadioClient.parseServer(server)
            val c = RadioClient(host, port, prefs, NoopListener)
            client = c
            c.start(autoAuth = false)
            return c
        }

        findViewById<Button>(R.id.btnRequestCode).setOnClickListener {
            val phone = inputPhone.text.toString().trim()
            if (phone.isEmpty()) { status.text = "اكتب رقم موبايلك"; return@setOnClickListener }
            status.text = "بيبعت الكود…"
            ensureClient()?.requestCode(phone) { res ->
                runOnUiThread {
                    status.text = if (res != null)
                        "لو رقمك مسجل، الكود هيوصلك. دخّله تحت."
                    else "السيرفر مش بيرد — اتأكد من العنوان والنت"
                }
            }
        }

        findViewById<Button>(R.id.btnLogin).setOnClickListener {
            val phone = inputPhone.text.toString().trim()
            val code = inputCode.text.toString().trim()
            if (phone.isEmpty() || code.isEmpty()) {
                status.text = "اكتب الرقم والكود"; return@setOnClickListener
            }
            status.text = "بيدخّل…"
            ensureClient()?.authWithCode(phone, code) { res ->
                runOnUiThread {
                    if (res != null && res.optBoolean("ok")) {
                        prefs.token = res.optString("token")
                        prefs.name = res.optString("name")
                        prefs.role = res.optString("role", "worker")
                        prefs.phone = res.optString("phone", phone)
                        client?.stop()
                        goRadio()
                    } else {
                        status.text = res?.optString("error")
                            ?: "السيرفر مش بيرد — اتأكد من العنوان والنت"
                    }
                }
            }
        }
    }

    private fun goRadio() {
        startActivity(Intent(this, RadioActivity::class.java))
        finish()
    }

    private object NoopListener : RadioClient.Listener {
        override fun onConnState(state: String) {}
        override fun onSnapshot(c: String, l: String, n: Int, s: String?) {}
        override fun onEvent(event: JSONObject) {}
        override fun onAudio(seq: Int, cur: ByteArray, prev: ByteArray?) {}
        override fun onTier(bitrate: Int, redundancy: Boolean) {}
        override fun onAuthFailed() {}
    }
}
