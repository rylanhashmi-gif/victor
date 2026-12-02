package com.victor.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.ContactsContract
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.util.Locale

class CallService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var recognizer: SpeechRecognizer? = null
    private var busy = false
    private var lastNumber: String? = null
    private var tries = 0

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(i: Intent?, f: Int, id: Int) = START_STICKY

    override fun onCreate() {
        super.onCreate()
        startAsForeground()
        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale("hi", "IN")
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(id: String?) {}
                    @Deprecated("Deprecated in Java")
                    override fun onError(id: String?) {}
                    override fun onDone(id: String?) {
                        if (id == "ask") handler.post { listen() }
                    }
                })
            }
        }
        ContextCompat.registerReceiver(
            this, receiver,
            IntentFilter(TelephonyManager.ACTION_PHONE_STATE_CHANGED),
            ContextCompat.RECEIVER_EXPORTED
        )
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) {
            val state = i?.getStringExtra(TelephonyManager.EXTRA_STATE)
            @Suppress("DEPRECATION")
            val num = i?.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER)
            if (state == TelephonyManager.EXTRA_STATE_RINGING) {
                if (!num.isNullOrEmpty()) lastNumber = num
                if (!busy) {
                    busy = true
                    tries = 0
                    handler.postDelayed({ announce() }, 1200)
                }
            } else {
                busy = false
                lastNumber = null
                handler.removeCallbacksAndMessages(null)
                recognizer?.destroy()
                recognizer = null
                tts?.stop()
            }
        }
    }

    private fun contactName(number: String?): String? {
        if (number.isNullOrEmpty()) return null
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS)
            != PackageManager.PERMISSION_GRANTED
        ) return null
        val uri = Uri.withAppendedPath(
            ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number)
        )
        contentResolver.query(
            uri, arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null
        )?.use {
            if (it.moveToFirst()) return it.getString(0)
        }
        return null
    }

    private fun announce() {
        if (!busy) return
        val name = contactName(lastNumber) ?: "Anjaan number"
        tts?.speak(
            "Boss, $name ka call aa raha hai. Receive karun ya reject?",
            TextToSpeech.QUEUE_FLUSH, null, "ask"
        )
    }

    private fun listen() {
        if (!busy) return
        recognizer?.destroy()
        val r = SpeechRecognizer.createSpeechRecognizer(this)
        r.setRecognitionListener(object : RecognitionListener {
            override fun onResults(res: Bundle?) {
                val list = res?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                decide(list?.joinToString(" ")?.lowercase() ?: "")
            }
            override fun onError(error: Int) { retry() }
            override fun onReadyForSpeech(p: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(v: Float) {}
            override fun onBufferReceived(b: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onPartialResults(p: Bundle?) {}
            override fun onEvent(t: Int, p: Bundle?) {}
        })
        recognizer = r
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "hi-IN")
        i.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
        r.startListening(i)
    }

    private fun retry() {
        if (!busy) return
        tries++
        if (tries < 3) {
            tts?.speak("Samajh nahi aaya. Receive ya reject?", TextToSpeech.QUEUE_FLUSH, null, "ask")
        } else {
            tts?.speak("Theek hai, call ring hone deta hoon", TextToSpeech.QUEUE_FLUSH, null, "end")
        }
    }

    private fun decide(t: String) {
        val no = listOf("nahi", "nahin", "नहीं", "नही", "reject", "cut", "kaat", "काट", "रिजेक्ट", "no")
        val yes = listOf("haan", "han", "हाँ", "हां", "हा", "yes", "receive", "utha", "उठा", "रिसीव", "ok")
        when {
            no.any { t.contains(it) } -> act(false)
            yes.any { t.contains(it) } -> act(true)
            else -> retry()
        }
    }

    @SuppressLint("MissingPermission")
    private fun act(accept: Boolean) {
        val tm = getSystemService(TelecomManager::class.java)
        try {
            if (accept) tm.acceptRingingCall() else tm.endCall()
        } catch (e: SecurityException) {
        }
    }

    private fun startAsForeground() {
        val ch = "victor"
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(ch, "Victor", NotificationManager.IMPORTANCE_LOW)
        )
        val n = NotificationCompat.Builder(this, ch)
            .setContentTitle("Victor chalu hai")
            .setContentText("Call ka intezaar...")
            .setSmallIcon(android.R.drawable.ic_menu_call)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(1, n)
        }
    }

    override fun onDestroy() {
        try { unregisterReceiver(receiver) } catch (e: Exception) {}
        recognizer?.destroy()
        tts?.shutdown()
        super.onDestroy()
    }
}
