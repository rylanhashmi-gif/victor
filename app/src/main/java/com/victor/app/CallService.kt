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
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.ContactsContract
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

class CallService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var recorder: MediaRecorder? = null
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
                    handler.postDelayed({ announce() }, 200)
                }
            } else {
                busy = false
                lastNumber = null
                handler.removeCallbacksAndMessages(null)
                stopRecorder()
                tts?.stop()
            }
        }
    }

    private fun stopRecorder() {
        val r = recorder ?: return
        recorder = null
        try { r.stop() } catch (e: Exception) {}
        try { r.release() } catch (e: Exception) {}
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
        val name = contactName(lastNumber) ?: "Unkown number"
        tts?.speak(
            "Boss, $name ki call hai. Accept karu?",
            TextToSpeech.QUEUE_FLUSH, null, "ask"
        )
    }

    @Suppress("DEPRECATION")
    private fun listen() {
        if (!busy) return
        stopRecorder()
        try {
            val f = File(cacheDir, "a.m4a")
            if (f.exists()) f.delete()
            val r = MediaRecorder()
            r.setAudioSource(MediaRecorder.AudioSource.MIC)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            r.setAudioSamplingRate(16000)
            r.setOutputFile(f.absolutePath)
            r.prepare()
            r.start()
            recorder = r
            handler.postDelayed({ stopAndSend() }, 4000)
        } catch (e: Exception) {
            retry()
        }
    }

    private fun stopAndSend() {
        if (!busy) return
        stopRecorder()
        val key = getSharedPreferences("victor", MODE_PRIVATE).getString("groq", "") ?: ""
        val f = File(cacheDir, "a.m4a")
        Thread {
            val text = try { transcribe(f, key) } catch (e: Exception) { "" }
            handler.post { android.widget.Toast.makeText(this, "Suna: '" + text + "' key=" + key.length, android.widget.Toast.LENGTH_LONG).show() }
            val ans = when {
                text.isBlank() -> "SILENT"
                else -> try { classify(text, key) } catch (e: Exception) { local(text) }
            }
            handler.post {
                if (busy) when (ans) {
                    "ACCEPT" -> act(true)
                    "REJECT" -> declined()
                    "SILENT" -> {}
                    else -> retry()
                }
            }
        }.start()
    }

    private fun transcribe(f: File, key: String): String {
        if (!f.exists() || key.isEmpty()) return ""
        val b = "VictorBoundary"
        val c = URL("https://api.groq.com/openai/v1/audio/transcriptions")
            .openConnection() as HttpURLConnection
        c.requestMethod = "POST"
        c.doOutput = true
        c.connectTimeout = 10000
        c.readTimeout = 15000
        c.setRequestProperty("Authorization", "Bearer $key")
        c.setRequestProperty("Content-Type", "multipart/form-data; boundary=$b")
        c.outputStream.use { o ->
            fun field(n: String, v: String) {
                o.write("--$b\r\nContent-Disposition: form-data; name=\"$n\"\r\n\r\n$v\r\n".toByteArray())
            }
            field("model", "whisper-large-v3-turbo")
            field("language", "hi")
            field("prompt", "haan, ha, na, nahi, utha lo")
            o.write(("--$b\r\nContent-Disposition: form-data; name=\"file\"; filename=\"a.m4a\"\r\nContent-Type: audio/mp4\r\n\r\n").toByteArray())
            o.write(f.readBytes())
            o.write("\r\n--$b--\r\n".toByteArray())
        }
        if (c.responseCode != 200) return ""
        return JSONObject(c.inputStream.bufferedReader().readText()).optString("text")
    }

    private fun classify(text: String, key: String): String {
        val c = URL("https://api.groq.com/openai/v1/chat/completions")
            .openConnection() as HttpURLConnection
        c.requestMethod = "POST"
        c.doOutput = true
        c.connectTimeout = 10000
        c.readTimeout = 15000
        c.setRequestProperty("Authorization", "Bearer $key")
        c.setRequestProperty("Content-Type", "application/json")
        val msgs = JSONArray()
            .put(JSONObject().put("role", "system").put("content",
                "User ne poocha gaya hai ki call receive karni hai ya nahi. Agar user haan/ha/utha lo/ji/ok karo/thik hai/connect karo/okay connect karo bole to sirf ACCEPT likho. Agar user na/nahi/mat uthao/rehne do/रहने दो/baad mein/बाद में bole to sirf REJECT likho. Samajh na aaye to sirf UNKNOWN likho. Koi aur shabd mat likho."))
            .put(JSONObject().put("role", "user").put("content", text))
        val body = JSONObject()
            .put("model", "llama-3.1-8b-instant")
            .put("temperature", 0)
            .put("max_tokens", 5)
            .put("messages", msgs)
        c.outputStream.use { it.write(body.toString().toByteArray()) }
        if (c.responseCode != 200) return local(text)
        val out = JSONObject(c.inputStream.bufferedReader().readText())
            .getJSONArray("choices").getJSONObject(0)
            .getJSONObject("message").getString("content").uppercase()
        return when {
            out.contains("ACCEPT") -> "ACCEPT"
            out.contains("REJECT") -> "REJECT"
            else -> "UNKNOWN"
        }
    }

    private fun local(t0: String): String {
        val t = t0.lowercase()
        val no = listOf(
    "nahi", "nahin", "नहीं", "नही", "na", "ना", "mat", "मत", "no",
    "rehne do", "रहने दो", "baad mein", "बाद में"
)
        val yes = listOf("haan", "han", "हाँ", "हां", "हा", "ha", "yes", "uthalo", "उठालो", "ji", "जी", "okay connect karo", "ok karo", "thik hai", "theek hai", "ठीक है", "connect karo", "कनेक्ट करो")
        return when {
            no.any { t.contains(it) } -> "REJECT"
            yes.any { t.contains(it) } -> "ACCEPT"
            else -> "UNKNOWN"
        }
    }

    private fun declined() {
        tts?.speak("Theek hai, ring hone deta hoon", TextToSpeech.QUEUE_FLUSH, null, "end")
    }

    private fun retry() {
        if (!busy) return
        tries++
        if (tries < 2) {
            tts?.speak("Samajh nahi aaya. mr. Khan", TextToSpeech.QUEUE_FLUSH, null, "ask")
        } else {
            tts?.speak("Theek hai, call ring hone deta hoon", TextToSpeech.QUEUE_FLUSH, null, "end")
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
        stopRecorder()
        tts?.shutdown()
        super.onDestroy()
    }
}
