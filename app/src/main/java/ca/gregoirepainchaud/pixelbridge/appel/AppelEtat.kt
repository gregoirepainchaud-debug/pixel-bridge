package ca.gregoirepainchaud.pixelbridge.appel

import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/**
 * Assistant d'appel (0.20, étape 1) : état partagé de l'épreuve
 * de capture — le service (CaptureAppelService) écrit, le bloc
 * de l'écran Oreille (AppelBlocView) lit au même rythme que le
 * reste de l'écran (sondage de 500 ms). Même processus, aucun
 * fichier intermédiaire.
 *
 * L'esprit d'AppState de la référence PianoAssistant v2 (un
 * journal court et lisible, les 30 dernières lignes, horodaté),
 * sans la dépendance coroutines que Gestion n'a pas : un objet
 * synchronisé suffit, l'écran sonde déjà.
 */
object AppelEtat {

    /** Vrai pendant qu'un test de capture roule. */
    @Volatile
    var enCours: Boolean = false
        private set

    private val lignes = ArrayDeque<String>()
    private val formatHeure = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    fun poserEnCours(valeur: Boolean) {
        enCours = valeur
    }

    @Synchronized
    fun log(message: String) {
        lignes.addLast("[${formatHeure.format(Date())}] $message")
        while (lignes.size > 30) lignes.removeFirst()
    }

    @Synchronized
    fun journalTexte(): String = lignes.joinToString("\n")
}
