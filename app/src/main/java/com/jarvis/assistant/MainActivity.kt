package com.jarvis.assistant

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.AlarmClock
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity(), TextToSpeech.OnInitListener {

    private lateinit var tts: TextToSpeech
    private var sr: SpeechRecognizer? = null
    private var isThinking = false
    private var isSpeaking = false
    private val handler = Handler(Looper.getMainLooper())
    private var flashOn = false
    private var fromWake = false
    private var pulseAnimator: ValueAnimator? = null

    private lateinit var tvStatus: TextView
    private lateinit var tvUser: TextView
    private lateinit var tvReply: TextView
    private lateinit var tvClock: TextView
    private lateinit var orbView: View
    private lateinit var container: View

    private val API_KEY = "" // Optional: Anthropic API key

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Show over lock screen instantly like Siri
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }
        window.addFlags(
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
            WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
            WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or
            WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD
        )

        setContentView(R.layout.activity_main)

        tvStatus  = findViewById(R.id.tvStatus)
        tvUser    = findViewById(R.id.tvUser)
        tvReply   = findViewById(R.id.tvReply)
        tvClock   = findViewById(R.id.tvClock)
        orbView   = findViewById(R.id.orbView)
        container = findViewById(R.id.container)

        fromWake = intent.getBooleanExtra("FROM_WAKE", false)

        tts = TextToSpeech(this, this)
        requestPermissions()
        startClock()
        startWakeService()
        setupButtons()

        // Animate in like Siri
        container.alpha = 0f
        container.animate().alpha(1f).setDuration(200).start()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        // Called when already open and wake word detected again
        if (intent?.getBooleanExtra("FROM_WAKE", false) == true) {
            if (!isThinking && !isSpeaking) {
                startListeningImmediately()
            }
        }
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            tts.language = Locale.UK
            tts.setPitch(0.85f)
            tts.setSpeechRate(0.95f)
            if (fromWake) {
                // Wake word detected - skip greeting, listen immediately
                startListeningImmediately()
            } else {
                val hr = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
                val g = if (hr < 12) "Good morning" else if (hr < 17) "Good afternoon" else "Good evening"
                respond("$g. JARVIS online.") { startListeningImmediately() }
            }
        }
    }

    private fun startListeningImmediately() {
        // Like Siri - start listening RIGHT AWAY with no delay
        setStatus("LISTENING")
        setUser("Speak now...")
        startPulse()
        sr?.destroy()
        sr = SpeechRecognizer.createSpeechRecognizer(this)

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-US")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            // Reduce silence timeout for snappier response
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1000L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 800L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 500L)
        }

        sr?.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(p: Bundle?) {
                // Instantly ready
                setStatus("LISTENING")
            }
            override fun onResults(b: Bundle?) {
                stopPulse()
                val text = b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull() ?: return
                setUser("\"$text\"")
                processCmd(text)
            }
            override fun onPartialResults(b: Bundle?) {
                val text = b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull() ?: return
                setUser("\"$text\"")
            }
            override fun onError(e: Int) {
                stopPulse()
                when (e) {
                    SpeechRecognizer.ERROR_NO_MATCH,
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                        setStatus("STANDBY")
                        setUser("Say something...")
                        // Auto-restart listening after timeout
                        if (!isThinking && !isSpeaking) {
                            handler.postDelayed({ startListeningImmediately() }, 500)
                        }
                    }
                    SpeechRecognizer.ERROR_NOT_ALLOWED -> {
                        setStatus("MIC DENIED")
                        setUser("Please allow microphone access")
                    }
                    else -> {
                        if (!isThinking && !isSpeaking) {
                            handler.postDelayed({ startListeningImmediately() }, 300)
                        }
                    }
                }
            }
            override fun onBeginningOfSpeech() { setStatus("HEARING YOU") }
            override fun onRmsChanged(v: Float) { updateOrbSize(v) }
            override fun onBufferReceived(b: ByteArray?) {}
            override fun onEndOfSpeech() { setStatus("PROCESSING") }
            override fun onEvent(t: Int, b: Bundle?) {}
        })

        sr?.startListening(intent)
    }

    private fun updateOrbSize(rms: Float) {
        // Orb pulses with voice volume like Siri
        val scale = 1f + (rms.coerceIn(0f, 10f) / 10f) * 0.4f
        runOnUiThread {
            orbView.scaleX = scale
            orbView.scaleY = scale
        }
    }

    private fun startPulse() {
        pulseAnimator = ValueAnimator.ofFloat(1f, 1.15f, 1f).apply {
            duration = 900
            repeatCount = ValueAnimator.INFINITE
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                val v = it.animatedValue as Float
                orbView.scaleX = v
                orbView.scaleY = v
            }
            start()
        }
    }

    private fun stopPulse() {
        pulseAnimator?.cancel()
        orbView.scaleX = 1f
        orbView.scaleY = 1f
    }

    private fun processCmd(cmd: String) {
        if (isThinking) return
        isThinking = true
        sr?.stopListening()
        setStatus("THINKING")
        val lower = cmd.lowercase(Locale.US)
        when {
            lower.contains("time") ->
                respond("It is " + SimpleDateFormat("hh:mm a", Locale.US).format(Date()) + ".")
            lower.contains("date") || lower.contains("today") ->
                respond("Today is " + SimpleDateFormat("EEEE, MMMM d", Locale.US).format(Date()) + ".")
            lower.contains("hello") || lower.contains("hi") ->
                respond("Hello! How can I help you?")
            lower.contains("how are you") ->
                respond("All systems optimal, sir.")
            lower.contains("who are you") || lower.contains("your name") ->
                respond("I am JARVIS, your personal AI assistant.")
            lower.contains("camera") -> {
                openIntent(Intent("android.media.action.IMAGE_CAPTURE"))
                respond("Opening camera.")
            }
            lower.contains("maps") || lower.contains("navigation") || lower.contains("directions") -> {
                openUrl("https://maps.google.com")
                respond("Launching Maps.")
            }
            lower.contains("youtube") -> {
                openUrl("https://youtube.com")
                respond("Opening YouTube.")
            }
            lower.contains("whatsapp") -> {
                openPkg("com.whatsapp")
                respond("Opening WhatsApp.")
            }
            lower.contains("instagram") -> {
                openPkg("com.instagram.android")
                respond("Opening Instagram.")
            }
            lower.contains("spotify") || lower.contains("music") -> {
                openPkg("com.spotify.music")
                respond("Opening Spotify.")
            }
            lower.contains("gmail") || lower.contains("email") -> {
                openUrl("https://mail.google.com")
                respond("Opening Gmail.")
            }
            lower.contains("alarm") -> {
                startActivity(Intent(AlarmClock.ACTION_SET_ALARM))
                respond("Opening alarm.")
            }
            lower.contains("flashlight") || lower.contains("torch") -> {
                toggleFlash()
                respond(if (flashOn) "Flashlight on." else "Flashlight off.")
            }
            lower.contains("wifi") -> {
                startActivity(Intent(Settings.ACTION_WIFI_SETTINGS))
                respond("Opening Wi-Fi settings.")
            }
            lower.contains("bluetooth") -> {
                startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
                respond("Opening Bluetooth.")
            }
            lower.contains("settings") -> {
                startActivity(Intent(Settings.ACTION_SETTINGS))
                respond("Opening settings.")
            }
            lower.contains("weather") -> {
                openUrl("https://weather.com")
                respond("Opening weather.")
            }
            lower.contains("call") -> {
                startActivity(Intent(Intent.ACTION_DIAL))
                respond("Opening dialer.")
            }
            lower.contains("battery") -> {
                respond("Battery information is available in your notification bar.")
            }
            lower.contains("thank") ->
                respond("You're welcome, sir.")
            lower.contains("joke") ->
                respond("Why do Java developers wear glasses? Because they don't see sharp.")
            lower.contains("stop") || lower.contains("bye") || lower.contains("goodbye") || lower.contains("dismiss") -> {
                respond("Goodbye. I will be listening.") {
                    handler.postDelayed({ finish() }, 500)
                }
            }
            lower.contains("search") || lower.contains("google") -> {
                val q = lower.replace("search for","").replace("google","").replace("search","").trim()
                if (q.isNotEmpty()) {
                    openUrl("https://www.google.com/search?q=" + Uri.encode(q))
                    respond("Searching for $q.")
                } else {
                    openUrl("https://google.com")
                    respond("Opening Google.")
                }
            }
            API_KEY.isNotEmpty() -> askAI(cmd)
            else -> {
                val r = listOf("I'm not sure about that.", "Could you rephrase that?", "I didn't quite get that.", "Try again, I'm listening.")
                respond(r[r.indices.random()])
            }
        }
    }

    private fun respond(text: String, onDone: (() -> Unit)? = null) {
        isThinking = false
        setReply(text)
        setStatus("SPEAKING")
        isSpeaking = true
        startPulse()
        val id = System.currentTimeMillis().toString()
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(u: String?) {}
            override fun onDone(u: String?) {
                handler.post {
                    isSpeaking = false
                    stopPulse()
                    onDone?.invoke()
                    // Auto listen again after speaking - just like Siri
                    if (onDone == null) {
                        handler.postDelayed({ startListeningImmediately() }, 300)
                    }
                }
            }
            override fun onError(u: String?) {
                handler.post {
                    isSpeaking = false
                    stopPulse()
                    onDone?.invoke()
                }
            }
        })
        tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, id)
    }

    private fun askAI(cmd: String) {
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val url = URL("https://api.anthropic.com/v1/messages")
                val conn = url.openConnection() as HttpURLConnection
                conn.requestMethod = "POST"
                conn.setRequestProperty("Content-Type", "application/json")
                conn.setRequestProperty("x-api-key", API_KEY)
                conn.setRequestProperty("anthropic-version", "2023-06-01")
                conn.connectTimeout = 5000
                conn.readTimeout = 8000
                conn.doOutput = true
                val body = JSONObject()
                body.put("model", "claude-sonnet-4-20250514")
                body.put("max_tokens", 100)
                body.put("system", "You are JARVIS, a voice assistant. Reply in 1 short sentence only. No formatting.")
                val messages = JSONArray()
                val msg = JSONObject()
                msg.put("role", "user")
                msg.put("content", cmd)
                messages.put(msg)
                body.put("messages", messages)
                OutputStreamWriter(conn.outputStream).use { it.write(body.toString()) }
                val reply = JSONObject(conn.inputStream.bufferedReader().readText())
                    .getJSONArray("content").getJSONObject(0).getString("text")
                withContext(Dispatchers.Main) { respond(reply) }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) { respond("I'm having trouble connecting right now.") }
            }
        }
    }

    private fun toggleFlash() {
        try {
            val cm = getSystemService(CAMERA_SERVICE) as CameraManager
            flashOn = !flashOn
            cm.setTorchMode(cm.cameraIdList[0], flashOn)
        } catch (e: Exception) {}
    }

    private fun openUrl(url: String) { try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (e: Exception) {} }
    private fun openPkg(pkg: String) {
        try { startActivity(packageManager.getLaunchIntentForPackage(pkg) ?: throw Exception()) }
        catch (e: Exception) { openUrl("https://play.google.com/store/apps/details?id=$pkg") }
    }
    private fun openIntent(i: Intent) { try { startActivity(i) } catch (e: Exception) {} }

    private fun setupButtons() {
        findViewById<Button>(R.id.btnStandby).setOnClickListener { finish() }
        findViewById<Button>(R.id.btnTime).setOnClickListener     { processCmd("What time is it") }
        findViewById<Button>(R.id.btnCamera).setOnClickListener   { processCmd("Open camera") }
        findViewById<Button>(R.id.btnMaps).setOnClickListener     { processCmd("Open maps") }
        findViewById<Button>(R.id.btnMusic).setOnClickListener    { processCmd("Play music") }
        findViewById<Button>(R.id.btnWeather).setOnClickListener  { processCmd("Open weather") }
        findViewById<Button>(R.id.btnYoutube).setOnClickListener  { processCmd("Open YouTube") }
        findViewById<Button>(R.id.btnWhatsapp).setOnClickListener { processCmd("Open WhatsApp") }
        findViewById<Button>(R.id.btnTorch).setOnClickListener    { processCmd("Toggle flashlight") }
    }

    private fun setStatus(s: String) = runOnUiThread { tvStatus.text = s }
    private fun setUser(s: String)   = runOnUiThread { tvUser.text = s }
    private fun setReply(s: String)  = runOnUiThread { tvReply.text = s }

    private fun startClock() {
        handler.post(object : Runnable {
            override fun run() {
                tvClock.text = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
                handler.postDelayed(this, 1000)
            }
        })
    }

    private fun startWakeService() {
        val i = Intent(this, VoskWakeService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(i) else startService(i)
    }

    private fun requestPermissions() {
        val needed = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            needed.add(Manifest.permission.RECORD_AUDIO)
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
            needed.add(Manifest.permission.CAMERA)
        if (needed.isNotEmpty()) ActivityCompat.requestPermissions(this, needed.toTypedArray(), 1)
    }

    override fun onDestroy() {
        super.onDestroy()
        stopPulse()
        tts.stop()
        tts.shutdown()
        sr?.destroy()
        handler.removeCallbacksAndMessages(null)
    }
}
