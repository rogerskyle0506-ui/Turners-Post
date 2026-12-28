package com.turnerspost.phone

import android.content.Intent
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var cockpitLayout: LinearLayout
    private lateinit var scamOverlay: FrameLayout
    private lateinit var txtScamSub: TextView
    private lateinit var btnTopSwitch: Button
    private lateinit var btnBottomSwitch: Button
    private lateinit var headerBadge: LinearLayout

    private var secretTapCount = 0
    private var lastSecretTapMs = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        volumeControlStream = AudioManager.STREAM_MUSIC
        setContentView(R.layout.activity_main)
        enableImmersiveFullscreen()

        cockpitLayout = findViewById(R.id.cockpitLayout)
        scamOverlay = findViewById(R.id.scamOverlay)
        txtScamSub = findViewById(R.id.txtScamSub)
        btnTopSwitch = findViewById(R.id.btnTopSwitch)
        btnBottomSwitch = findViewById(R.id.btnBottomSwitch)
        headerBadge = findViewById(R.id.headerBadge)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                PlaybackOrchestrator.onBackPressed()
            }
        })

        btnTopSwitch.setOnClickListener {
            triggerSwitchThump(heavy = false)
            PlaybackOrchestrator.onTopSwitchPressed()
        }

        btnBottomSwitch.setOnClickListener {
            triggerSwitchThump(heavy = true)
            PlaybackOrchestrator.onBottomSwitchPressed()
        }

        scamOverlay.setOnClickListener {
            triggerSwitchThump(heavy = true)
            PlaybackOrchestrator.onScamOverlayTapped()
        }

        headerBadge.setOnClickListener {
            val now = System.currentTimeMillis()
            if (now - lastSecretTapMs > 1800L) secretTapCount = 0
            lastSecretTapMs = now
            secretTapCount++
            if (secretTapCount >= 5) {
                secretTapCount = 0
                startActivity(Intent(this, SetupActivity::class.java))
            }
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                PlaybackOrchestrator.uiState.collect { state ->
                    renderCockpitState(state)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        enableImmersiveFullscreen()
    }

    private fun renderCockpitState(state: CockpitUiState) {
        when (state.mode) {
            ScreenMode.HOME -> {
                scamOverlay.visibility = View.GONE
                cockpitLayout.visibility = View.VISIBLE
                btnTopSwitch.setBackgroundResource(R.drawable.bg_switch_green)
                btnTopSwitch.text = "READ"
                btnBottomSwitch.setBackgroundResource(R.drawable.bg_switch_red)
                btnBottomSwitch.text = "DONE"
            }
            ScreenMode.READING -> {
                scamOverlay.visibility = View.GONE
                cockpitLayout.visibility = View.VISIBLE
                btnTopSwitch.setBackgroundResource(R.drawable.bg_switch_green)
                btnTopSwitch.text = "NEXT"
                btnBottomSwitch.setBackgroundResource(R.drawable.bg_switch_blue)
                btnBottomSwitch.text = "AGAIN"
            }
            ScreenMode.SCAM_WARNING -> {
                cockpitLayout.visibility = View.GONE
                scamOverlay.visibility = View.VISIBLE
                txtScamSub.text = state.scamSubLabel
                triggerScamPulse()
            }
        }
    }

    private fun triggerSwitchThump(heavy: Boolean) {
        try {
            val vibrator = getAppVibrator() ?: return
            val ms = if (heavy) 65L else 40L
            val amp = if (heavy) 240 else 180
            vibrator.vibrate(VibrationEffect.createOneShot(ms, amp))
        } catch (_: Throwable) {}
    }

    private fun triggerScamPulse() {
        try {
            val vibrator = getAppVibrator() ?: return
            vibrator.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 120, 90, 120), -1))
        } catch (_: Throwable) {}
    }

    private fun getAppVibrator(): Vibrator? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val vm = getSystemService(VibratorManager::class.java)
            vm?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            getSystemService(VIBRATOR_SERVICE) as? Vibrator
        }
    }

    private fun enableImmersiveFullscreen() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.let { controller ->
                controller.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                controller.systemBarsBehavior =
                    WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        }
    }
}
