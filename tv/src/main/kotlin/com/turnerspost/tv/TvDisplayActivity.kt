package com.turnerspost.tv

import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.turnerspost.shared.TvDisplayPayload
import com.turnerspost.shared.TvProtocol
import kotlinx.coroutines.launch

class TvDisplayActivity : AppCompatActivity() {

    private lateinit var tvRoot: LinearLayout
    private lateinit var tvBrand: TextView
    private lateinit var tvConnStatus: TextView
    private lateinit var topGoldLine: View
    private lateinit var bottomGoldLine: View
    private lateinit var tvSenderHeader: TextView
    private lateinit var tvChunkText: TextView
    private lateinit var tvStatusBadge: TextView
    private lateinit var tvFooterHint: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }

        setContentView(R.layout.activity_tv_display)

        tvRoot = findViewById(R.id.tvRoot)
        tvBrand = findViewById(R.id.tvBrand)
        tvConnStatus = findViewById(R.id.tvConnStatus)
        topGoldLine = findViewById(R.id.topGoldLine)
        bottomGoldLine = findViewById(R.id.bottomGoldLine)
        tvSenderHeader = findViewById(R.id.tvSenderHeader)
        tvChunkText = findViewById(R.id.tvChunkText)
        tvStatusBadge = findViewById(R.id.tvStatusBadge)
        tvFooterHint = findViewById(R.id.tvFooterHint)

        ContextCompat.startForegroundService(this, Intent(this, TvBridgeService::class.java))

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    TvBridgeService.connectedFlow.collect { connected ->
                        tvConnStatus.text = if (connected) "PHONE LINKED" else "AUTO-LINK READY"
                    }
                }
                launch {
                    TvBridgeService.payloadFlow.collect { payload ->
                        if (payload != null) {
                            renderPayload(payload)
                        } else {
                            renderStandby()
                        }
                    }
                }
                launch {
                    TvBridgeService.hideEvents.collect {
                        moveTaskToBack(true)
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        TvBridgeService.payloadFlow.value?.let { renderPayload(it) }
    }

    private fun renderStandby() {
        tvRoot.setBackgroundColor(Color.parseColor("#0A0A0A"))
        tvBrand.setTextColor(Color.parseColor("#D8D8D8"))
        tvConnStatus.setTextColor(Color.parseColor("#A0A0A0"))
        topGoldLine.setBackgroundColor(Color.parseColor("#D4A637"))
        bottomGoldLine.setBackgroundColor(Color.parseColor("#D4A637"))
        tvSenderHeader.setTextColor(Color.parseColor("#F5C542"))
        tvChunkText.setTextColor(Color.parseColor("#FFFFFF"))
        tvFooterHint.setTextColor(Color.parseColor("#CCCCCC"))
        tvStatusBadge.setBackgroundResource(R.drawable.bg_pill_green)
        tvStatusBadge.setTextColor(Color.parseColor("#0A0A0A"))

        tvSenderHeader.text = "READY FOR BRIAN'S PHONE"
        tvChunkText.text = "TAP GREEN ON PHONE\nTO READ YOUR POST"
        tvStatusBadge.text = "STANDBY"
        tvFooterHint.text = "HANDSHAKE ACTIVE"
    }

    private fun renderPayload(p: TvDisplayPayload) {
        if (p.mode == TvProtocol.MODE_SCAM) {
            tvRoot.setBackgroundColor(Color.parseColor("#FF6D00"))
            tvBrand.setTextColor(Color.parseColor("#0A0A0A"))
            tvConnStatus.setTextColor(Color.parseColor("#1A1A1A"))
            topGoldLine.setBackgroundColor(Color.parseColor("#0A0A0A"))
            bottomGoldLine.setBackgroundColor(Color.parseColor("#0A0A0A"))
            tvSenderHeader.setTextColor(Color.parseColor("#0A0A0A"))
            tvChunkText.setTextColor(Color.parseColor("#0A0A0A"))
            tvFooterHint.setTextColor(Color.parseColor("#0A0A0A"))
            tvStatusBadge.setBackgroundResource(R.drawable.bg_pill_dark)
            tvStatusBadge.setTextColor(Color.parseColor("#FF6D00"))
        } else {
            tvRoot.setBackgroundColor(Color.parseColor("#0A0A0A"))
            tvBrand.setTextColor(Color.parseColor("#D8D8D8"))
            tvConnStatus.setTextColor(Color.parseColor("#A0A0A0"))
            topGoldLine.setBackgroundColor(Color.parseColor("#D4A637"))
            bottomGoldLine.setBackgroundColor(Color.parseColor("#D4A637"))
            tvSenderHeader.setTextColor(Color.parseColor("#F5C542"))
            tvChunkText.setTextColor(Color.parseColor("#FFFFFF"))
            tvFooterHint.setTextColor(Color.parseColor("#CCCCCC"))

            if (p.mode == TvProtocol.MODE_COMPOSING) {
                tvStatusBadge.setBackgroundResource(R.drawable.bg_pill_blue)
                tvStatusBadge.setTextColor(Color.parseColor("#FFFFFF"))
            } else {
                tvStatusBadge.setBackgroundResource(R.drawable.bg_pill_green)
                tvStatusBadge.setTextColor(Color.parseColor("#0A0A0A"))
            }
        }

        tvSenderHeader.text = if (p.appLabel.isNotBlank()) {
            "FROM: ${p.sender} (${p.appLabel})"
        } else {
            p.sender
        }
        tvChunkText.text = p.chunkText
        tvStatusBadge.text = p.statusBadge
        tvFooterHint.text = p.footerHint
    }
}
