package com.mohit.phoneagent

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import androidx.core.content.ContextCompat
import java.net.NetworkInterface

class MainActivity : Activity() {

    private lateinit var status: TextView
    private lateinit var logView: TextView
    private lateinit var keyBox: EditText
    private lateinit var providerSpin: Spinner
    private lateinit var modelBox: EditText
    private lateinit var taskBox: EditText
    private val handler = Handler(Looper.getMainLooper())

    private val ticker = object : Runnable {
        override fun run() {
            refresh()
            handler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val sp = getSharedPreferences("cfg", MODE_PRIVATE)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 40, 40, 40)
        }

        fun btn(label: String, onClick: () -> Unit) {
            col.addView(Button(this).apply {
                text = label
                setOnClickListener { onClick() }
            })
        }

        col.addView(TextView(this).apply {
            text = "PhoneAgent"
            textSize = 26f
        })

        // ---- Setup ----
        btn("1. Accessibility ON karo") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        btn("2. Notification access ON karo") {
            startActivity(Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS"))
        }
        btn("3. Permissions do (SMS, Contacts, Call, Notif)") {
            requestPermissions(
                arrayOf(
                    Manifest.permission.READ_SMS,
                    Manifest.permission.SEND_SMS,
                    Manifest.permission.READ_CONTACTS,
                    Manifest.permission.CALL_PHONE,
                    Manifest.permission.POST_NOTIFICATIONS
                ), 1
            )
        }

        // ---- In-phone agent ----
        col.addView(TextView(this).apply {
            text = "\nAgent (PC ke bina)"
            textSize = 18f
        })
        providerSpin = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                listOf("Gemini (free)", "Claude (paid)")
            )
            setSelection(if (sp.getString("provider", "gemini") == "claude") 1 else 0)
        }
        col.addView(providerSpin)
        keyBox = EditText(this).apply {
            hint = "API key"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        col.addView(keyBox)
        modelBox = EditText(this).apply {
            hint = "Model"
        }
        col.addView(modelBox)
        providerSpin.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                val prov = if (pos == 1) "claude" else "gemini"
                keyBox.setText(sp.getString("key_$prov", ""))
                modelBox.setText(
                    sp.getString("model_$prov", if (prov == "claude") "claude-sonnet-5-5" else "gemini-2.5-flash")
                )
            }

            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
        taskBox = EditText(this).apply {
            hint = "Kya karna hai? (jaise: Chrome kholo aur mausam dekho)"
            minLines = 2
        }
        col.addView(taskBox)

        btn("▶ Agent chalao") {
            val key = keyBox.text.toString().trim()
            val task = taskBox.text.toString().trim()
            if (key.isEmpty() || task.isEmpty()) {
                logView.text = "API key aur task dono bharo."
            } else if (AgentAccessibilityService.instance == null) {
                logView.text = "Pehle Accessibility ON karo (button 1)."
            } else if (AgentRunner.running) {
                logView.text = "Agent pehle se chal raha hai."
            } else {
                val prov = if (providerSpin.selectedItemPosition == 1) "claude" else "gemini"
                val model = modelBox.text.toString().trim()
                    .ifEmpty { if (prov == "claude") "claude-sonnet-5-5" else "gemini-2.5-flash" }
                sp.edit().putString("provider", prov).putString("key_$prov", key)
                    .putString("model_$prov", model).apply()
                AgentRunner.clearLog()
                ContextCompat.startForegroundService(
                    this,
                    Intent(this, AgentService::class.java)
                        .putExtra("provider", prov).putExtra("key", key).putExtra("model", model).putExtra("task", task)
                )
            }
        }
        btn("⛔ Agent roko") {
            AgentRunner.cancel = true
        }

        logView = TextView(this).apply {
            textSize = 14f
            setTextIsSelectable(true)
            setPadding(0, 20, 0, 20)
        }
        col.addView(logView)

        // ---- PC mode (optional) ----
        col.addView(TextView(this).apply {
            text = "\nPC mode (optional)"
            textSize = 18f
        })
        btn("Server START") {
            ContextCompat.startForegroundService(this, Intent(this, ServerService::class.java))
        }
        btn("Server STOP (kill switch)") {
            stopService(Intent(this, ServerService::class.java))
        }
        status = TextView(this).apply {
            textSize = 14f
            setTextIsSelectable(true)
            setPadding(0, 20, 0, 0)
        }
        col.addView(status)

        setContentView(ScrollView(this).apply { addView(col) })
    }

    override fun onResume() {
        super.onResume()
        handler.post(ticker)
    }

    override fun onPause() {
        handler.removeCallbacks(ticker)
        super.onPause()
    }

    private fun refresh() {
        val a11y = AgentAccessibilityService.instance != null
        val lt = AgentRunner.logText()
        if (lt.isNotEmpty() && logView.text.toString() != lt) logView.text = lt
        status.text = buildString {
            appendLine("Accessibility: " + if (a11y) "ON ✅" else "OFF ❌")
            appendLine("PC server: " + if (ServerService.running) "chal raha ✅" else "band")
            if (ServerService.running) {
                appendLine("URL: http://${localIp()}:${ServerService.PORT}")
                appendLine("Token: ${ServerService.token(this@MainActivity)}")
            }
        }
    }

    private fun localIp(): String {
        try {
            for (ni in NetworkInterface.getNetworkInterfaces()) {
                for (addr in ni.inetAddresses) {
                    val h = addr.hostAddress ?: continue
                    if (!addr.isLoopbackAddress && !h.contains(':')) return h
                }
            }
        } catch (_: Exception) {
        }
        return "?.?.?.?"
    }
}
