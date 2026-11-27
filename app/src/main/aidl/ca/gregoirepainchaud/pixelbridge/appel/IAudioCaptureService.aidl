package ca.gregoirepainchaud.pixelbridge.appel;

import android.os.ParcelFileDescriptor;

// Assistant d'appel (0.20, étape 1) : interface du service de
// capture que Shizuku fait rouler sous l'identité shell dans
// le processus de l'app. startCapture retourne null si la
// capture démarre, ou le message d'erreur exact sinon — aucun
// échec silencieux (adapté de la référence PianoAssistant v2).
interface IAudioCaptureService {
    String startCapture(int audioSource, in ParcelFileDescriptor writeFd);
    void stopCapture();
    void destroy();
}
