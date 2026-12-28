package com.turnerspost.phone

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.Button
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.turnerspost.shared.TvDisplayPayload
import com.turnerspost.shared.TvProtocol
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class SetupActivity : AppCompatActivity() {

    private lateinit var txtStatus: TextView

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        refreshStatus()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_setup)

        txtStatus = findViewById(R.id.txtStatusReport)

        findViewById<Button>(R.id.btnGrantPermissions).setOnClickListener {
            val perms = mutableListOf(
                Manifest.permission.RECORD_AUDIO,
                Manifest.permission.SEND_SMS,
                Manifest.permission.READ_SMS,
                Manifest.permission.READ_CONTACTS
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                perms.add(Manifest.permission.NEARBY_WIFI_DEVICES)
                perms.add(Manifest.permission.POST_NOTIFICATIONS)
            }
            permLauncher.launch(perms.toTypedArray())
        }

        findViewById<Button>(R.id.btnNotificationAccess).setOnClickListener {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }

        findViewById<Button>(R.id.btnBatteryUnrestricted).setOnClickListener {
            @SuppressLint("BatteryLife")
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            }
            runCatching { startActivity(intent) }
        }

        findViewById<Button>(R.id.btnTestVoiceAndTv).setOnClickListener {
            lifecycleScope.launch {
                TvConnectionManager.showOnTv(
                    TvDisplayPayload(
                        mode = TvProtocol.MODE_READING,
                        sender = "SYSTEM CHECK",
                        appLabel = "TURNER'S POST",
                        chunkText = "EMMA VOICE AND TV READY",
                        statusBadge = "CONNECTED",
                        footerHint = "ALL SYSTEMS GREEN"
                    )
                )
                EmmaVoiceEngine.speakMessageChunk("setup_test", "Good afternoon Brian. Turner's Post is ready to roll.")
                delay(2000L)
                TvConnectionManager.hideTv()
                refreshStatus()
            }
        }

        findViewById<Button>(R.id.btnInjectDemoMessages).setOnClickListener {
            MessageQueueStore.enqueue(
                IncomingMessage(
                    id = "demo1",
                    notificationKey = null,
                    packageName = "com.whatsapp",
                    appLabel = "WhatsApp",
                    sender = "Mark",
                    phoneNumber = "DEMO",
                    body = "Do you still want to go for a ride on Sunday? The weather is cracking.",
                    timestamp = System.currentTimeMillis()
                )
            )
            MessageQueueStore.enqueue(
                IncomingMessage(
                    id = "demo2",
                    notificationKey = null,
                    packageName = "com.google.android.apps.messaging",
                    appLabel = "Text Message",
                    sender = "notice@toll-407-pay.xyz",
                    phoneNumber = null,
                    body = "FINAL NOTICE: You have an unpaid Highway 407 ETR toll. Pay now at https://407-pay-ontario.xyz to avoid plate denial.",
                    timestamp = System.currentTimeMillis() + 1000
                )
            )
            refreshStatus()
        }

        findViewById<Button>(R.id.btnBackToCockpit).setOnClickListener {
            finish()
        }
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    private fun refreshStatus() {
        val mic = hasPerm(Manifest.permission.RECORD_AUDIO)
        val sms = hasPerm(Manifest.permission.SEND_SMS)
        val contacts = hasPerm(Manifest.permission.READ_CONTACTS)
        val notif = PostNotificationListener.activeInstance != null
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val battery = pm.isIgnoringBatteryOptimizations(packageName)
        val emma = EmmaVoiceEngine.isKokoroReady()
        val asr = VoiceReplyRecognizer.isReady()
        val tv = TvConnectionManager.isConnected()

        fun badge(ok: Boolean) = if (ok) "[OK]" else "[MISSING]"

        txtStatus.text = buildString {
            appendLine("${badge(notif)} Notification Listener Active")
            appendLine("${badge(mic)} Microphone Permission")
            appendLine("${badge(sms)} Offline SMS Permission")
            appendLine("${badge(contacts)} Contacts Lookup Permission")
            appendLine("${badge(battery)} Battery Unrestricted")
            appendLine("${badge(emma)} Emma Kokoro Voice Loaded")
            appendLine("${badge(asr)} Offline Speech-to-Text Loaded")
            appendLine("${badge(tv)} Firestick TV Link (${TvConnectionManager.currentTvIp()})")
            appendLine("Queued Messages: ${MessageQueueStore.snapshot().size}")
        }
    }

    private fun hasPerm(p: String): Boolean =
        ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED
}
