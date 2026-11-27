package ca.gregoirepainchaud.pixelbridge.appel

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import rikka.shizuku.Shizuku
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * Assistant d'appel (0.20, étape 1 — preuve de capture) :
 * l'épreuve. Pendant un appel, ce service lie le service de
 * capture Shizuku (AudioCaptureUserService, identité shell),
 * force la source VOICE_CALL, capte 8 secondes, surveille le
 * flux (100 % muet soutenu = diagnostic explicite « VOICE_CALL
 * bloqué »), affiche la progression en bannière par-dessus
 * l'app d'appel, puis REJOUE l'extrait via AudioTrack : c'est
 * l'oreille de Grégoire qui tranche si la voix du correspondant
 * est dans la capture. Rien d'autre à cette étape — les
 * signaux Gemini en direct sont l'étape 2.
 *
 * Adapté du mode TEST de l'OverlayService de la référence
 * PianoAssistant v2 (Gemini, revue par Muse le 2026-11-27) :
 * même mécanique, mêmes seuils (20 blocs de ~100 ms à zéro =
 * 2 s de flux muet), mêmes messages. Différences : paquet
 * Gestion, fil d'exécution simple au lieu des coroutines
 * (Gestion ne les dépend pas), et le journal AppelEtat ne
 * reçoit que les jalons et les erreurs — la progression
 * seconde par seconde reste dans la bannière, elle noierait
 * le journal.
 */
class CaptureAppelService : Service() {

    companion object {
        const val ACTION_TEST = "ACTION_TEST"
        const val ACTION_STOP = "ACTION_STOP"
        private const val CHANNEL_ID = "assistant_appel"
        private const val DUREE_TEST_MS = 8000L
        // 20 blocs consécutifs de ~100 ms entièrement à zéro.
        private const val BLOCS_MUETS_DIAGNOSTIC = 20
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    private var windowManager: WindowManager? = null
    private var overlayTextView: TextView? = null
    private var captureService: IAudioCaptureService? = null
    private var readThread: Thread? = null
    private var readPipeFd: ParcelFileDescriptor? = null

    @Volatile
    private var actif = false

    private val hideOverlayRunnable = Runnable {
        overlayTextView?.text = ""
        overlayTextView?.visibility = View.GONE
    }

    private val userServiceArgs by lazy {
        Shizuku.UserServiceArgs(ComponentName(packageName, AudioCaptureUserService::class.java.name))
            .daemon(false)
            .processNameSuffix("audio_capture")
            // Première intégration dans Gestion : la version
            // du service utilisateur part à 1 (celle de la
            // référence v2 était relative à son propre v1).
            .version(1)
    }

    private val shizukuConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            captureService = IAudioCaptureService.Stub.asInterface(service)
            startAudioPipeline()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            captureService = null
            if (actif) {
                AppelEtat.log("ERREUR : Shizuku déconnecté pendant le test")
                showBanner("Shizuku déconnecté", isError = true)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_TEST -> {
                if (!Shizuku.pingBinder()) {
                    AppelEtat.log("Impossible de démarrer le test : Shizuku inactif")
                    stopSelf()
                    return START_NOT_STICKY
                }
                if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                    AppelEtat.log("Impossible de démarrer le test : permission Shizuku manquante")
                    stopSelf()
                    return START_NOT_STICKY
                }

                actif = true
                AppelEtat.poserEnCours(true)
                AppelEtat.log("Test de capture lancé — reste silencieux, laisse le correspondant parler")
                startForegroundNotification()
                createOverlay()
                showBanner(
                    "Test 8s : reste silencieux, laisse le correspondant parler",
                    isError = false,
                    autoHideMs = 0L
                )
                bindShizukuAudio()
            }
        }
        return START_NOT_STICKY
    }

    private fun startForegroundNotification() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Assistant d'appel", NotificationManager.IMPORTANCE_LOW)
        )

        val stopIntent = Intent(this, CaptureAppelService::class.java).apply { action = ACTION_STOP }
        val stopPending = PendingIntent.getService(this, 0, stopIntent, PendingIntent.FLAG_IMMUTABLE)

        val notif = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Assistant d'appel")
            .setContentText("Test de capture d'appel (8 s)")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .addAction(Notification.Action.Builder(null, "Arrêter", stopPending).build())
            .build()

        // minSdk 34 : le type specialUse est toujours disponible.
        startForeground(1, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
    }

    private fun createOverlay() {
        if (overlayTextView != null) return
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        windowManager = wm
        val maxWidthPx = (resources.displayMetrics.widthPixels * 0.85f).toInt()

        val tv = TextView(this).apply {
            textSize = 19f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#FFCA28"))
            setPadding(36, 20, 36, 20)
            maxWidth = maxWidthPx
            gravity = Gravity.CENTER
            visibility = View.GONE
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E6101010"))
                cornerRadius = 36f
            }
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = 260
        }

        try {
            wm.addView(tv, params)
            overlayTextView = tv
        } catch (e: Exception) {
            AppelEtat.log("ERREUR : bannière impossible à afficher (${e.message}) — le test continue, journal seulement")
        }
    }

    /** Bannière par-dessus l'appel. La progression passe ici ;
     *  seuls les jalons et les erreurs vont aussi au journal
     *  (AppelEtat), via les appels explicites des émetteurs. */
    private fun showBanner(text: String, isError: Boolean, autoHideMs: Long = 12000L) {
        mainHandler.post {
            mainHandler.removeCallbacks(hideOverlayRunnable)
            overlayTextView?.apply {
                setTextColor(if (isError) Color.parseColor("#FF6B6B") else Color.parseColor("#FFCA28"))
                this.text = text
                visibility = View.VISIBLE
            }
            if (autoHideMs > 0L) {
                mainHandler.postDelayed(hideOverlayRunnable, autoHideMs)
            }
        }
    }

    private fun bindShizukuAudio() {
        try {
            Shizuku.bindUserService(userServiceArgs, shizukuConnection)
        } catch (e: Exception) {
            AppelEtat.log("ERREUR Shizuku : ${e.message}")
            showBanner("Erreur Shizuku: ${e.message}", isError = true)
            arreterApresDelai()
        }
    }

    private fun startAudioPipeline() {
        val svc = captureService ?: return
        val pipe = ParcelFileDescriptor.createPipe()
        val lectureFd = pipe[0]
        readPipeFd = lectureFd
        val writePipeFd = pipe[1]

        val startErr = try {
            svc.startCapture(MediaRecorder.AudioSource.VOICE_CALL, writePipeFd)
        } catch (e: Exception) {
            "Erreur IPC Shizuku: ${e.message}"
        } finally {
            runCatching { writePipeFd.close() }
        }

        if (startErr != null) {
            AppelEtat.log("ERREUR capture : $startErr")
            showBanner(startErr, isError = true, autoHideMs = 15000L)
            arreterApresDelai()
            return
        }

        readThread = Thread({
            val input = ParcelFileDescriptor.AutoCloseInputStream(lectureFd)
            val buf = ByteArray(3200)
            val testBytes = ByteArrayOutputStream()
            val startTime = System.currentTimeMillis()
            var silentChunks = 0
            var warnedSilence = false

            try {
                while (actif) {
                    val read = input.read(buf)
                    if (read <= 0) {
                        if (actif) {
                            AppelEtat.log("ERREUR : flux audio interrompu pendant le test")
                            showBanner("Flux audio interrompu", isError = true)
                        }
                        break
                    }

                    val allZero = (0 until read).all { buf[it].toInt() == 0 }
                    if (allZero) {
                        silentChunks++
                        if (silentChunks >= BLOCS_MUETS_DIAGNOSTIC && !warnedSilence) {
                            warnedSilence = true
                            AppelEtat.log("Diagnostic : flux muet (0 PCM) — VOICE_CALL bloqué par GrapheneOS/modem")
                            showBanner(
                                "Flux muet (0 PCM) — VOICE_CALL bloqué par GrapheneOS/modem",
                                isError = true,
                                autoHideMs = 15000L
                            )
                        }
                    } else {
                        silentChunks = 0
                        warnedSilence = false
                    }

                    testBytes.write(buf, 0, read)
                    val db = calculateDb(buf, read)
                    val elapsed = (System.currentTimeMillis() - startTime) / 1000
                    showBanner("Capture VOICE_CALL (${elapsed}s/8s) : ${db.toInt()} dB", isError = false, autoHideMs = 0L)
                    if (System.currentTimeMillis() - startTime >= DUREE_TEST_MS) {
                        val recorded = testBytes.toByteArray()
                        if (warnedSilence || recorded.all { it.toInt() == 0 }) {
                            AppelEtat.log("Échec du test : flux 100 % silencieux — rien à relire")
                            showBanner("Échec test : flux 100 % silencieux", isError = true, autoHideMs = 8000L)
                        } else {
                            showBanner("Relecture de l'extrait capté...", isError = false, autoHideMs = 0L)
                            playPcm(recorded)
                            AppelEtat.log("Test terminé : extrait relu — la voix du correspondant y était-elle ?")
                            showBanner("Test terminé — as-tu entendu le correspondant ?", isError = false, autoHideMs = 6000L)
                        }
                        mainHandler.postDelayed({ stopSelf() }, 6000)
                        break
                    }
                }
            } catch (e: Exception) {
                if (actif) {
                    AppelEtat.log("ERREUR lecture du flux : ${e.message}")
                    showBanner("Erreur lecture pipe: ${e.message}", isError = true)
                }
            } finally {
                runCatching { input.close() }
            }
        }, "CaptureAppelLecture")
        readThread?.start()
    }

    /** Échec fatal avant ou pendant le démarrage : le message
     *  reste lisible (bannière + journal), puis le service se
     *  ferme tout seul au lieu de rester accroché. */
    private fun arreterApresDelai() {
        mainHandler.postDelayed({ stopSelf() }, 6000)
    }

    private fun playPcm(pcmData: ByteArray) {
        if (pcmData.isEmpty()) return
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(16000)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(pcmData.size)
            .setTransferMode(AudioTrack.MODE_STATIC)
            .build()
        try {
            track.write(pcmData, 0, pcmData.size)
            track.play()
            Thread.sleep((pcmData.size / 32L).coerceAtMost(8500L))
        } finally {
            runCatching { track.stop() }
            runCatching { track.release() }
        }
    }

    private fun calculateDb(buffer: ByteArray, length: Int): Double {
        val shorts = ShortArray(length / 2)
        ByteBuffer.wrap(buffer, 0, length).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(shorts)
        var sum = 0.0
        for (s in shorts) sum += s * s
        val rms = sqrt(sum / maxOf(shorts.size, 1))
        return if (rms > 1.0) 20 * log10(rms / 32767.0) else -90.0
    }

    override fun onDestroy() {
        actif = false
        AppelEtat.poserEnCours(false)
        mainHandler.removeCallbacksAndMessages(null)
        runCatching { captureService?.stopCapture() }
        runCatching { Shizuku.unbindUserService(userServiceArgs, shizukuConnection, true) }
        runCatching { readPipeFd?.close() }
        overlayTextView?.let { runCatching { windowManager?.removeView(it) } }
        overlayTextView = null
        super.onDestroy()
    }
}
