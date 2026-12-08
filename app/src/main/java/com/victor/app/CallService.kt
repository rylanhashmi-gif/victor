package com.victor.app

import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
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
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.ToneGenerator
import android.media.AudioManager
import android.media.audiofx.NoiseSuppressor
import android.media.audiofx.AutomaticGainControl
import android.net.Uri
import android.os.Build
import android.os.Bundle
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
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.math.sqrt


class CallService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var recorder: MediaRecorder? = null
    private var busy = false
    private var lastNumber: String? = null
    private var tries = 0

    private var keywordSpotter: KeywordSpotter? = null
    private var keywordStream: com.k2fsa.sherpa.onnx.OnlineStream? = null

    @Volatile private var running = true
    @Volatile private var paused = false
    @Volatile private var speaking = false
    @Volatile private var awaitUntil = 0L
    @Volatile private var lastClipTime = 0L

    private val YN_PROMPT =
    "karo, kar do, okay karo, haan, han, ha, haa, connect karo, accept Karo, हाँ, हां, हा, हाँ जी, yes, ji, ok, theek hai, nahi, nahin, na, no, mat karo, mat karna, rehne do, baad mein, not accept, I am busy, नहीं, नही, ना, मत करो"
    private val WAKE_PROMPT =
    "Victor. Hindi English mein general questions, " +
    "general knowledge, science, history, maths, " +
    "daily conversation aur information ke sawal. " +
    "Open YouTube, You Tube, Tube, WhatsApp, Whats App, " +
    "Chrome, Google, Camera, Gallery, Photos, Settings, Play Store. " +
    "यूट्यूब खोलो, ट्यूब खोलो, व्हाट्सएप खोलो, क्रोम खोलो, " +
    "कैमरा खोलो, गैलरी खोलो, सेटिंग्स खोलो। " +
    "Kisi ko call karo, contact ko phone lagao."

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(i: Intent?, f: Int, id: Int) = START_STICKY

    override fun onCreate() {
        super.onCreate()
        startAsForeground()

        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale("hi", "IN")
                tts?.setPitch(0.85f)
                tts?.setSpeechRate(0.95f)

                tts?.setOnUtteranceProgressListener(
                    object : UtteranceProgressListener() {

                        override fun onStart(id: String?) {
                            speaking = true
                        }

                        @Deprecated("Deprecated in Java")
                        override fun onError(id: String?) {
                            speaking = false
                        }

                        override fun onDone(id: String?) {
                            handler.postDelayed({
                                speaking = false
                            }, 400)

                            if (id == "ask") {
                                handler.post { listen() }
                            }
                        }
                    }
                )
            }
        }

        ContextCompat.registerReceiver(
            this,
            receiver,
            IntentFilter(TelephonyManager.ACTION_PHONE_STATE_CHANGED),
            ContextCompat.RECEIVER_EXPORTED
        )

        initKeywordSpotter()

        Thread {
            try {
                wakeLoop()
            } catch (e: Exception) {
                android.util.Log.e("VictorKWS", "Wake loop failed", e)
            }
        }.start()
    }

    private fun initKeywordSpotter() {
        try {
            val modelDir = "kws/model"

            val config = KeywordSpotterConfig(
                featConfig = FeatureConfig(
                    sampleRate = 16000,
                    featureDim = 80
                ),
                modelConfig = OnlineModelConfig(
                    transducer = OnlineTransducerModelConfig(
                        encoder = "$modelDir/encoder-epoch-12-avg-2-chunk-16-left-64.onnx",
                        decoder = "$modelDir/decoder-epoch-12-avg-2-chunk-16-left-64.onnx",
                        joiner = "$modelDir/joiner-epoch-12-avg-2-chunk-16-left-64.onnx"
                    ),
                    tokens = "$modelDir/tokens.txt",
                    modelType = "zipformer2",
                    numThreads = 2
                ),
                keywordsFile = "$modelDir/keywords.txt"
            )

            keywordSpotter = KeywordSpotter(
                assetManager = assets,
                config = config
            )

            keywordStream = keywordSpotter?.createStream()

            android.util.Log.i(
                "VictorKWS",
                "Offline wake word ready"
            )

        } catch (e: Exception) {
            android.util.Log.e(
                "VictorKWS",
                "Initialization failed",
                e
            )
        }
    }

    private val receiver = object : BroadcastReceiver() {

        override fun onReceive(c: Context?, i: Intent?) {
            val state = i?.getStringExtra(TelephonyManager.EXTRA_STATE)

            @Suppress("DEPRECATION")
            val num = i?.getStringExtra(
                TelephonyManager.EXTRA_INCOMING_NUMBER
            )

            if (state == TelephonyManager.EXTRA_STATE_RINGING) {
                paused = true

                if (!num.isNullOrEmpty()) {
                    lastNumber = num
                }

                if (!busy) {
                    busy = true
                    tries = 0
                    handler.postDelayed({ announce() }, 100)
                }

            } else if (state == TelephonyManager.EXTRA_STATE_OFFHOOK) {
                paused = true
                speaking = false
                tts?.stop()

            } else if (state == TelephonyManager.EXTRA_STATE_IDLE) {
                paused = false
                busy = false
                lastNumber = null
                stopRecorder()
                tts?.stop()
            }
        }
    }

    private fun playBeep() {
        try {
            val toneGen = ToneGenerator(
                AudioManager.STREAM_MUSIC,
                100
            )
            toneGen.startTone(ToneGenerator.TONE_CDMA_PIP, 150)
        } catch (e: Exception) {
        }
    }

    private fun say(t: String) {
        speaking = true
        handler.post {
            tts?.speak(
                t,
                TextToSpeech.QUEUE_FLUSH,
                null,
                "say"
            )
        }
    }

    
private fun wakeLoop() {
    val rate = 16000
    val minBuf = AudioRecord.getMinBufferSize(
        rate,
        AudioFormat.CHANNEL_IN_MONO,
        AudioFormat.ENCODING_PCM_16BIT
    )

    var ar: AudioRecord? = null
    var noiseSuppressor: NoiseSuppressor? = null
var automaticGainControl: AutomaticGainControl? = null

fun releaseAudioEffects() {
    try { noiseSuppressor?.release() } catch (_: Exception) {}
    try { automaticGainControl?.release() } catch (_: Exception) {}
    noiseSuppressor = null
    automaticGainControl = null
}
    val chunk = ShortArray(1600)
    val pre = java.util.ArrayDeque<ShortArray>()
    val clip = ByteArrayOutputStream()

    var voiced = false
    var quiet = 0
    var total = 0

    fun put(s: ShortArray, n: Int) {
        val bb = ByteBuffer.allocate(n * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (k in 0 until n) bb.putShort(s[k])
        clip.write(bb.array())
        total += n
    }

    while (running) {
        try {
            if (paused || speaking || busy) {
                try { ar?.stop() } catch (_: Exception) {}
                releaseAudioEffects()
                ar?.release()
                ar = null

                voiced = false
                quiet = 0
                total = 0
                clip.reset()
                pre.clear()

                Thread.sleep(300)
                continue
            }

            if (ar == null) {
                if (ContextCompat.checkSelfPermission(
                        this,
                        Manifest.permission.RECORD_AUDIO
                    ) != PackageManager.PERMISSION_GRANTED
                ) {
                    Thread.sleep(2000)
                    continue
                }

                val a = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    rate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(minBuf, 16000)
                )

                if (a.state != AudioRecord.STATE_INITIALIZED) {
                    a.release()
                    Thread.sleep(1500)
                    continue
                }
                try {
    if (NoiseSuppressor.isAvailable()) {
        noiseSuppressor = NoiseSuppressor.create(a.audioSessionId)?.apply {
            enabled = true
        }
    }
} catch (e: Exception) {
    android.util.Log.w("VictorAudio", "Noise suppression unavailable", e)
}

try {
    if (AutomaticGainControl.isAvailable()) {
        automaticGainControl = AutomaticGainControl.create(a.audioSessionId)?.apply {
            enabled = true
        }
    }
} catch (e: Exception) {
    android.util.Log.w("VictorAudio", "Automatic gain control unavailable", e)
}

                a.startRecording()
                ar = a
            }

            val a = ar ?: continue
            val n = a.read(chunk, 0, chunk.size)
            if (n <= 0) continue

            // Offline wake-word detection
            if (System.currentTimeMillis() >= awaitUntil) {
                val stream = keywordStream
                val spotter = keywordSpotter

                if (stream != null && spotter != null) {
                    val samples = FloatArray(n) { index ->
                        chunk[index] / 32768.0f
                    }

                    stream.acceptWaveform(samples, rate)

                    while (spotter.isReady(stream)) {
                        spotter.decode(stream)
                    }

                    val result = spotter.getResult(stream)

                    if (result.keyword.isNotBlank()) {
                        spotter.reset(stream)

                        awaitUntil = System.currentTimeMillis() + 15000

                        voiced = false
                        quiet = 0
                        total = 0
                        clip.reset()
                        pre.clear()

                        say("Yes Boss")
                        continue
                    }
                }
            }

            var sum = 0.0
            for (k in 0 until n) {
                sum += chunk[k].toDouble() * chunk[k]
            }

            val rms = sqrt(sum / n)

            if (rms > 450) {
                if (!voiced) {
                    voiced = true
                    for (p in pre) put(p, p.size)
                    pre.clear()
                }

                quiet = 0
                put(chunk, n)

            } else if (voiced) {
                put(chunk, n)
                quiet++

            } else {
                pre.addLast(chunk.copyOf(n))
                if (pre.size > 3) pre.removeFirst()
            }

            if (voiced && (quiet >= 4 || total > rate * 8)) {
                val pcm = clip.toByteArray()
                val len = total

                voiced = false
                quiet = 0
                total = 0
                clip.reset()

                if (len >= 5600) {
                    handleClip(pcm)
                }
            }

        } catch (e: Exception) {
            android.util.Log.e("VictorKWS", "Audio error", e)
            try { Thread.sleep(1000) } catch (_: Exception) {}
        }
    }

    releaseAudioEffects()
    try { ar?.stop() } catch (_: Exception) {}
    ar?.release()
}


    private fun wav(pcm: ByteArray): ByteArray {
        val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        h.put("RIFF".toByteArray()); h.putInt(36 + pcm.size)
        h.put("WAVE".toByteArray()); h.put("fmt ".toByteArray())
        h.putInt(16); h.putShort(1); h.putShort(1)
        h.putInt(16000); h.putInt(32000); h.putShort(2); h.putShort(16)
        h.put("data".toByteArray()); h.putInt(pcm.size)
        return h.array() + pcm
    }

    private fun hasWake(t: String): Boolean {
    val s = t.lowercase()
    val words = s.split(Regex("[^a-zA-Z\\u0900-\\u097F]+"))
    return words.any { it in listOf("victor", "viktor", "विक्टर", "विकटर") }
}

    
private fun handleClip(pcm: ByteArray) {
    val now = System.currentTimeMillis()

    // Wake word ke baad hi transcription
    if (now >= awaitUntil) return

    if (now - lastClipTime < 1000) return
    lastClipTime = now

    val key = getSharedPreferences("victor", MODE_PRIVATE)
        .getString("groq", "") ?: ""

    if (key.isEmpty()) {
        awaitUntil = 0
        say("Groq key nahi mili")
        return
    }

    val prompt = if (pendingCall != null) YN_PROMPT else WAKE_PROMPT
    Thread {
        val text = try {
            transcribe(
                wav(pcm),
                "a.wav",
                "audio/wav",
                key,
                prompt
            )
        } catch (e: Exception) {
            ""
        }

        handler.post {
            if (text.isBlank()) {
    awaitUntil = 0
    return@post
}

            if (System.currentTimeMillis() >= awaitUntil) return@post

            val pending = pendingCall

if (pending != null) {
    when (local(text)) {
        "ACCEPT" -> {
            pendingCall = null
            awaitUntil = 0
            say("Theek hai, call laga raha hoon")
            handler.postDelayed({
                placeCall(pending.second)
            }, 500)
        }

        "REJECT" -> {
            pendingCall = null
            awaitUntil = 0
            say("Theek hai Boss, call nahi lagaunga")
        }

        else -> {
            awaitUntil = System.currentTimeMillis() + 8000
            say("Samajh nahi aaya. Haan ya nahi boliye")
        }
    }
    return@post
}
            awaitUntil = 0
            runCommand(text, key)
        }
    }.start()
}


private fun askVictor(question: String, key: String) {
    if (key.isBlank()) {
        say("Boss, Groq API key save karo.")
        return
    }

    Thread {
        var answer = ""

        try {
            val connection = URL(
                "https://api.groq.com/openai/v1/chat/completions"
            ).openConnection() as HttpURLConnection

            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.connectTimeout = 15000
            connection.readTimeout = 30000

            connection.setRequestProperty(
                "Authorization", "Bearer $key"
            )
            connection.setRequestProperty(
                "Content-Type", "application/json"
            )

            val messages = JSONArray()
                .put(
                    JSONObject()
                        .put("role", "system")
                        .put(
                            "content",
                            "You are Victor, a helpful voice assistant. " +
                            "Reply in simple Hindi or Hinglish. " +
                            "Keep answers short and clear. " +
                            "Explain difficult words with examples. " +
                            "Never invent facts. If unsure, say so."
                        )
                )
                .put(
                    JSONObject()
                        .put("role", "user")
                        .put("content", question)
                )

            val body = JSONObject()
                .put("model", "openai/gpt-oss-120b")
                .put("messages", messages)
                .put("temperature", 0.4)
                .put("max_completion_tokens", 1500)
                .put("reasoning_effort", "low")

            connection.outputStream.use {
                it.write(body.toString().toByteArray(Charsets.UTF_8))
            }

            if (connection.responseCode == 200) {
                val response = connection.inputStream
                    .bufferedReader().use { it.readText() }

                answer = JSONObject(response)
                    .getJSONArray("choices")
                    .getJSONObject(0)
                    .getJSONObject("message")
                    .optString("content")
            } else {
                android.util.Log.e(
                    "VictorAI",
                    "API error: ${connection.responseCode}"
                )
            }

            connection.disconnect()

        } catch (e: Exception) {
            android.util.Log.e("VictorAI", "AI error", e)
        }

        handler.post {
            val cleanAnswer = answer
                .replace(Regex("[*#]"), "")
                .replace(Regex("\\s+"), " ")
                .trim()
                .take(900)

            if (cleanAnswer.isBlank()) {
                say("Boss, abhi jawab nahi mil paya. Internet check karo.")
            } else {
                say(cleanAnswer)
            }
        }
    }.start()
}

    private var pendingCall: Pair<String, String>? = null


private fun runCommand(
    text: String,
    k: String,
    pre: List<String>? = null
) {
    // App command ko pehle handle karo
    if (pre == null && openAppIfRequested(text)) {
        return
    }

    // Bina clear call command ke kisi ko call mat karo
    val t = text.lowercase()

    val callWords = listOf(
        "call", "कॉल", "phone lagao", "फोन लगाओ",
        "call karo", "कॉल करो", "milao", "मिलाओ",
        "dial", "डायल", "phone karo", "फोन करो"
    )

    if (pre == null && callWords.none { t.contains(it) }) {
    askVictor(text, k)
    return
}
    val names = pre ?: localNames(text)

    if (names.isEmpty()) {
        say("Kiska number call karna hai Boss?")
        return
    }

    var found: Pair<String, String>? = null
    var triedName = ""

    for (name in names) {
        triedName = name
        found = findContact(name)
        if (found != null) break
    }

    val contact = found

    if (contact == null) {
        say("$triedName naam ka contact nahi mila")
        return
    }

    pendingCall = contact
    awaitUntil = System.currentTimeMillis() + 12000

    say("${contact.first} ko call karni hai?")
}

    
@SuppressLint("MissingPermission")
private fun placeCall(number: String) {
    if (ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.CALL_PHONE
        ) != PackageManager.PERMISSION_GRANTED
    ) {
        say("Phone permission allow karo")
        return
    }

    val cleanNumber = number.replace(" ", "").replace("-", "")

    try {
        val telecom = getSystemService(TelecomManager::class.java)
        telecom.placeCall(Uri.parse("tel:$cleanNumber"), Bundle())
        say("Call connect karne ki koshish kar raha hoon")
    } catch (e: Exception) {
        android.util.Log.e("VictorCall", "Call failed", e)
        say("Call nahi lagi. Phone permission check karo")
    }
}


    private fun findContact(name: String): Pair<String, String>? {
    if (name.isBlank()) return null
    val search = name.lowercase().trim()

    // Hindi -> English map
    val hindiToEnglish = mapOf(
        "अब्दुल्ला" to "abdullah",
        "अब्दुला" to "abdullah",
        "डैड" to "dad",
        "पापा" to "papa",
        "मम्मी" to "mummy",
        "भाई" to "bhai",
        "बहन" to "behan"
    )
    val searchEng = hindiToEnglish[search] ?: search

    // Pehle direct try karo
    contentResolver.query(
        ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
        arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER),
        ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " LIKE ?",
        arrayOf("%$name%"), null
    )?.use {
        if (it.moveToFirst()) return Pair(it.getString(0), it.getString(1))
    }

    // Agar Hindi wala tha to English wala try karo
    if (searchEng != search) {
        contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER),
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " LIKE ?",
            arrayOf("%$searchEng%"), null
        )?.use {
            if (it.moveToFirst()) return Pair(it.getString(0), it.getString(1))
        }
    }

    // Last me saare contacts ghum ke check karo - case ignore karke
    contentResolver.query(
        ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
        arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER),
        null, null, null
    )?.use {
        while (it.moveToNext()) {
            val cName = it.getString(0) ?: continue
            val cNameLow = cName.lowercase()
            if (cNameLow.contains(search) || cNameLow.contains(searchEng) || search.contains(cNameLow)) {
                return Pair(cName, it.getString(1))
            }
        }
    }
    return null
}

    
private fun isOpenAppCommand(text: String): Boolean {
    val t = text.lowercase()
    val actions = listOf(
        "open", "kholo", "khol do", "chalao",
        "start", "launch", "ओपन", "खोलो",
        "खोल दो", "चालू करो"
    )
    return actions.any { t.contains(it) }
}

private fun openAppIfRequested(text: String): Boolean {
    val t = text.lowercase()
        .replace("victor", " ")
        .replace("विक्टर", " ")
        .replace(Regex("[^a-z0-9\\u0900-\\u097F ]"), " ")
        .replace(Regex("\\s+"), " ")
        .trim()

    val appAliases = mapOf(
        "youtube" to listOf("youtube", "you tube", "youtub", "tube", "यूट्यूब", "ट्यूब"),
        "whatsapp" to listOf("whatsapp", "what's app", "whats app", "व्हाट्सएप", "व्हाट्स ऐप"),
        "chrome" to listOf("chrome", "google chrome", "क्रोम"),
        "camera" to listOf("camera", "कैमरा"),
        "gallery" to listOf("gallery", "गैलरी"),
        "photos" to listOf("photos", "photo", "फोटो", "गूगल फोटोज"),
        "settings" to listOf("settings", "setting", "सेटिंग", "सेटिंग्स"),
        "play store" to listOf("play store", "playstore", "प्ले स्टोर")
    )

    val actions = listOf(
        "open", "kholo", "khol", "chalao", "start",
        "launch", "ओपन", "खोलो", "खोल", "चलाओ",
        "चालू करो", "खोल दो"
    )

    val target = appAliases.entries.firstOrNull { entry ->
        entry.value.any { alias -> t.contains(alias) }
    } ?: return false

    if (actions.none { t.contains(it) } &&
        target.key != "youtube" &&
        target.key != "whatsapp") {
        return false
    }

    val pm = packageManager
    val launcher = Intent(Intent.ACTION_MAIN)
        .addCategory(Intent.CATEGORY_LAUNCHER)

    val apps = pm.queryIntentActivities(launcher, 0)
    val terms = target.value

    val match = apps.firstOrNull { info ->
        val label = info.loadLabel(pm).toString().lowercase()
        val pkg = info.activityInfo.packageName.lowercase()
        terms.any { term ->
            val clean = term.replace(" ", "")
            label.contains(term) || pkg.contains(clean)
        }
    }

    if (match == null) {
        say("${target.key} app nahi mili Boss")
        return true
    }

    val launch = pm.getLaunchIntentForPackage(
        match.activityInfo.packageName
    )

    if (launch == null) {
        say("App open nahi ho payi Boss")
        return true
    }

    try {
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(launch)
    } catch (e: Exception) {
        android.util.Log.e("VictorApps", "Open failed", e)
        say("App open nahi ho payi Boss")
    }

    return true
}

    private fun localNames(text: String): List<String> {
    var t = text.lowercase()
    // Victor hata do
    t = t.replace("victor", " ").replace("viktor", " ").replace("विक्टर", " ")
    // Faltu shabd hata do
    val remove = listOf("call", "कॉल", "karo", "करो", "kar", "do", "ko", "को", "ke", "ki", "ka", "please", "lagao", "milao", "phone", "bhai", "zara")
    for (w in remove) {
        t = t.replace("\\b$w\\b".toRegex(), " ")
    }
    t = t.replace("[^a-zA-Z\\u0900-\\u097F ]".toRegex(), " ")
    val words = t.split(" ").map { it.trim() }.filter { it.length >= 2 }
    return words
}
    private fun stopRecorder() {
        val r = recorder ?: return
        recorder = null
        try { r.stop() } catch (e: Exception) {}
        try { r.release() } catch (e: Exception) {}
    }

    private fun contactName(number: String?): String? {
        if (number.isNullOrEmpty()) return null
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return null
        val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number))
        contentResolver.query(uri, arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) return it.getString(0)
        }
        return null
    }

    private fun announce() {
        if (!busy) return
        val name = contactName(lastNumber) ?: "Unknown number"
        tts?.speak("Sir, $name ki call hai. Connect karni hai?", TextToSpeech.QUEUE_FLUSH, null, "ask")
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
            r.prepare(); r.start()
            recorder = r
            handler.postDelayed({ stopAndSend() }, 5000)
        } catch (e: Exception) { retry() }
    }

    private fun stopAndSend() {
        if (!busy) return
        stopRecorder()
        val key = getSharedPreferences("victor", MODE_PRIVATE).getString("groq", "") ?: ""
        val f = File(cacheDir, "a.m4a")
        Thread {
            val text = try { if (f.exists()) transcribe(f.readBytes(), "a.m4a", "audio/mp4", key, YN_PROMPT) else "" } catch (e: Exception) { "" }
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

    private fun transcribe(data: ByteArray, name: String, mime: String, key: String, prompt: String): String {
        if (key.isEmpty()) return ""
        val b = "VictorBoundary"
        val c = URL("https://api.groq.com/openai/v1/audio/transcriptions").openConnection() as HttpURLConnection
        c.requestMethod = "POST"; c.doOutput = true
        c.connectTimeout = 10000; c.readTimeout = 15000
        c.setRequestProperty("Authorization", "Bearer $key")
        c.setRequestProperty("Content-Type", "multipart/form-data; boundary=$b")
        c.outputStream.use { o ->
            fun field(n: String, v: String) { o.write("--$b\r\nContent-Disposition: form-data; name=\"$n\"\r\n\r\n$v\r\n".toByteArray()) }
            field("model", "whisper-large-v3-turbo")
            field("prompt", prompt)
            o.write(("--$b\r\nContent-Disposition: form-data; name=\"file\"; filename=\"$name\"\r\nContent-Type: $mime\r\n\r\n").toByteArray())
            o.write(data)
            o.write("\r\n--$b--\r\n".toByteArray())
        }
        if (c.responseCode != 200) return ""
        return JSONObject(c.inputStream.bufferedReader().readText()).optString("text")
    }

    private fun classify(text: String, key: String): String {
        val c = URL("https://api.groq.com/openai/v1/chat/completions").openConnection() as HttpURLConnection
        c.requestMethod = "POST"; c.doOutput = true
        c.connectTimeout = 10000; c.readTimeout = 15000
        c.setRequestProperty("Authorization", "Bearer $key")
        c.setRequestProperty("Content-Type", "application/json")
        val msgs = JSONArray()
            .put(JSONObject().put("role", "system").put("content", "User se poocha gaya hai ki call receive karni hai ya nahi. Agar haan/ha/utha lo/ji/ok karo/thik hai/connect karo bole to sirf ACCEPT likho. Agar na/nahi/mat uthao/rehne do/baad mein bole to sirf REJECT likho. Samajh na aaye to sirf UNKNOWN likho."))
            .put(JSONObject().put("role", "user").put("content", text))
        val body = JSONObject().put("model", "llama-3.1-8b-instant").put("temperature", 0).put("max_tokens", 5).put("messages", msgs)
        c.outputStream.use { it.write(body.toString().toByteArray()) }
        if (c.responseCode != 200) return local(text)
        val out = JSONObject(c.inputStream.bufferedReader().readText()).getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content").uppercase()
        return when {
            out.contains("ACCEPT") -> "ACCEPT"
            out.contains("REJECT") -> "REJECT"
            else -> "UNKNOWN"
        }
    }

    private fun local(t0: String): String {
        val t = t0.lowercase()
        val no = listOf("nahi", "nahin", "नहीं", "नही", "na", "ना", "mat", "मत", "no", "rehne do", "रहने दो", "baad mein", "बाद में")
        val yes = listOf(
    "karo", "करो",
    "kar do", "कर दो",
    "accept karo", "एक्सेप्ट करो",
    "okay karo", "ok karo", "ओके करो",
    "haan", "han", "हाँ", "हां", "हा", "ha",
    "yes", "ji", "जी", "ok", "okay",
    "thik hai", "theek hai", "ठीक है",
    "connect karo", "कनेक्ट करो"
)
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
            tts?.speak("Samajh nahi aaya. Haan ya na bolo", TextToSpeech.QUEUE_FLUSH, null, "ask")
        } else {
            tts?.speak("Theek hai, call ring hone deta hoon", TextToSpeech.QUEUE_FLUSH, null, "end")
        }
    }

    @SuppressLint("MissingPermission")
    private fun act(accept: Boolean) {
        val tm = getSystemService(TelecomManager::class.java)
        try { if (accept) tm.acceptRingingCall() else tm.endCall() } catch (e: SecurityException) {}
    }

    private fun startAsForeground() {
        val ch = "victor"
        getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel(ch, "Victor", NotificationManager.IMPORTANCE_LOW))
        val n = NotificationCompat.Builder(this, ch)
            .setContentTitle("Victor chalu hai")
            .setContentText("'Victor' bolo...")
            .setSmallIcon(android.R.drawable.ic_menu_call)
            .setOngoing(true).build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(1, n)
        }
    }

    override fun onDestroy() {
    running = false

    try { unregisterReceiver(receiver) } catch (e: Exception) {}

    stopRecorder()

    try {
        keywordStream?.release()
        keywordStream = null
        keywordSpotter?.release()
        keywordSpotter = null
    } catch (e: Exception) {}

    tts?.shutdown()
    super.onDestroy()
}
}
