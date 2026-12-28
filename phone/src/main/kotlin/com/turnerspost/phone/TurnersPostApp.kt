package com.turnerspost.phone

import android.app.Application
import android.util.Log

class TurnersPostApp : Application() {

    override fun onCreate() {
        super.onCreate()
        instance = this
        Log.i(TAG, "Turner's Post booting — instant background warmup")

        MessageQueueStore.init(this)
        TvConnectionManager.init(this)
        EmmaVoiceEngine.init(this)
        VoiceReplyRecognizer.init(this)
        PlaybackOrchestrator.init(this)
    }

    companion object {
        private const val TAG = "TurnersPostApp"
        lateinit var instance: TurnersPostApp
            private set
    }
}
