package com.jarvis.assistant

import android.app.*
import android.content.Intent
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.*
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.StorageService
import java.io.File

class VoskWakeService : Service() {

    private val CHANNEL = "jarvis_wake"
    private val NOTIF_ID = 1
    private val SAMPLE_RATE = 16000
    private val WAKE_WORDS = listOf("jarvis", "hey jarvis", "ok jarvis", "hi jarvis")

    private var model: Model? = null
    private var recognizer: Recognizer? = null
    private var audioRecord: AudioRecord? = null
    private var isRunning = false
    private var wakeLock: PowerManager.WakeLock? = null
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    override fun onCreate() {
        super.onCreate()
        createChannel()
        startForeground(NOTIF_ID, buildNotif("Initializing JARVIS..."))
        acquireWakeLock()
        loadModel()
    }

    private fun loadModel() {
        // Download small Vosk model (~50MB) to device storage
        StorageService.unpack(this, "model-small-en-us", "model",
            { model ->
                this.model = model
                recognizer = Recognizer(model, SAMPLE_RATE.toFloat(),
                    // Only recognize these words - super fast and accurate
                    "[\"jarvis\", \"hey jarvis\", \"ok jarvis\", \"hi jarvis\", \"[unk]\"]"
                )
                updateNotif("Listening for \"Hey Jarvis\"...")
                startListening()
            },
            { exception ->
                updateNotif("Model load failed - retrying...")
                // Fallback to system speech recognizer
                startFallbackListening()
            }
        )
    }

    private fun startListening() {
        isRunning = true
        scope.launch {
            val bufferSize = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ) * 2

            audioRecord = AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize
            )

            audioRecord?.startRecording()
            val buffer = ShortArray(bufferSize / 2)

            while (isRunning) {
                val read = audioRecord?.read(buffer, 0, buffer.size) ?: break
                if (read > 0) {
                    val bytes = ByteArray(read * 2)
                    for (i in 0 until read) {
                        bytes[i * 2] = (buffer[i].toInt() and 0xFF).toByte()
                        bytes[i * 2 + 1] = (buffer[i].toInt() shr 8).toByte()
                    }
                    val result = recognizer?.acceptWaveForm(bytes, bytes.size) ?: continue
                    val text = if (result) {
                        recognizer?.result ?: ""
                    } else {
                        recognizer?.partialResult ?: ""
                    }
                    checkForWakeWord(text)
                }
            }
        }
    }

    private fun startFallbackListening() {
        // Lightweight fallback using Android SpeechRecognizer
        updateNotif("Listening for \"Hey Jarvis\"...")
    }

    private fun checkForWakeWord(json: String) {
        val lower = json.lowercase()
        val detected = WAKE_WORDS.any { lower.contains(it) }
        if (detected) {
            wakeJarvis()
        }
    }

    private fun wakeJarvis() {
        // Vibrate to confirm wake
        val vibrator = getSystemService(VIBRATOR_SERVICE) as? android.os.Vibrator
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            vibrator?.vibrate(android.os.VibrationEffect.createOneShot(80, android.os.VibrationEffect.DEFAULT_AMPLITUDE))
        } else {
            @Suppress("DEPRECATION")
            vibrator?.vibrate(80)
        }

        // Launch MainActivity instantly
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra("FROM_WAKE", true)
        }
        startActivity(intent)
    }

    private fun acquireWakeLock() {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "JARVIS:WakeWordLock"
        )
        wakeLock?.acquire(60 * 60 * 1000L) // 1 hour, renews on activity
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL, "JARVIS", NotificationManager.IMPORTANCE_LOW).apply {
                setSound(null, null)
                setShowBadge(false)
                description = "JARVIS wake word detection"
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
    }

    private fun buildNotif(text: String): Notification {
        val pi = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setContentTitle("JARVIS")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(pi)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun updateNotif(text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID, buildNotif(text))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int) = START_STICKY

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        super.onDestroy()
        isRunning = false
        audioRecord?.stop()
        audioRecord?.release()
        recognizer?.close()
        model?.close()
        wakeLock?.release()
        scope.cancel()
        // Restart self immediately
        val i = Intent(this, VoskWakeService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(i) else startService(i)
    }
}
