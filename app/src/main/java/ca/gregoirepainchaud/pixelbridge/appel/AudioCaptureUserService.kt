package ca.gregoirepainchaud.pixelbridge.appel

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.os.ParcelFileDescriptor
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.system.exitProcess

/**
 * Assistant d'appel (0.20, étape 1 — preuve de capture) :
 * service de capture lié par Shizuku, qui le fait rouler sous
 * l'identité shell — la seule voie sans root pour ouvrir la
 * source VOICE_CALL (les deux côtés d'un appel). Le PCM 16 kHz
 * mono part en continu dans le tuyau fourni par l'app ;
 * l'analyse (détection de flux muet, relecture) vit côté app,
 * dans CaptureAppelService.
 *
 * Adapté de la référence PianoAssistant v2 (Gemini, revue par
 * Muse le 2026-11-27, sauvegardée dans le dossier du chantier) :
 * mêmes gardes, mêmes messages d'erreur explicites retournés
 * en String — aucun échec silencieux. Seul le paquet change.
 */
class AudioCaptureUserService : IAudioCaptureService.Stub() {

    private val isRecording = AtomicBoolean(false)
    private var audioRecord: AudioRecord? = null
    private var captureThread: Thread? = null

    @SuppressLint("MissingPermission")
    override fun startCapture(audioSource: Int, writeFd: ParcelFileDescriptor): String? {
        stopCapture()

        val sampleRate = 16000
        val channelConfig = AudioFormat.CHANNEL_IN_MONO
        val audioFormat = AudioFormat.ENCODING_PCM_16BIT
        val minBufSize = AudioRecord.getMinBufferSize(sampleRate, channelConfig, audioFormat)
        if (minBufSize <= 0) {
            runCatching { writeFd.close() }
            return "getMinBufferSize invalide ($minBufSize)"
        }
        val bufferSize = maxOf(minBufSize * 2, 6400)

        val recorder = try {
            AudioRecord(audioSource, sampleRate, channelConfig, audioFormat, bufferSize)
        } catch (e: Exception) {
            runCatching { writeFd.close() }
            return "Échec création AudioRecord (source=$audioSource): ${e.message}"
        }

        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { recorder.release() }
            runCatching { writeFd.close() }
            return "AudioRecord non initialisé (source=$audioSource) — permission CAPTURE_AUDIO_OUTPUT refusée ou source bloquée"
        }

        audioRecord = recorder
        isRecording.set(true)
        try {
            recorder.startRecording()
        } catch (e: Exception) {
            isRecording.set(false)
            runCatching { recorder.release() }
            runCatching { writeFd.close() }
            return "startRecording refusé: ${e.message}"
        }

        captureThread = thread(name = "ShizukuAudioCapture") {
            val outStream = ParcelFileDescriptor.AutoCloseOutputStream(writeFd)
            val buffer = ByteArray(3200) // ~100ms à 16kHz 16-bit mono
            try {
                while (isRecording.get()) {
                    val read = recorder.read(buffer, 0, buffer.size)
                    if (read > 0) {
                        outStream.write(buffer, 0, read)
                        outStream.flush()
                    } else if (read < 0) {
                        break
                    }
                }
            } catch (_: Exception) {
                // Pipe fermé côté client à l'arrêt
            } finally {
                runCatching { outStream.close() }
                runCatching { recorder.stop() }
                runCatching { recorder.release() }
            }
        }
        return null
    }

    override fun stopCapture() {
        isRecording.set(false)
        runCatching { audioRecord?.stop() }
        runCatching { audioRecord?.release() }
        audioRecord = null
        captureThread = null
    }

    override fun destroy() {
        stopCapture()
        exitProcess(0)
    }
}
