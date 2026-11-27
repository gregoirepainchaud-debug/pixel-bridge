package ca.gregoirepainchaud.pixelbridge.appel

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.net.Uri
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import rikka.shizuku.Shizuku

/**
 * Assistant d'appel (0.20, étape 1) : le bloc de l'écran
 * Oreille. Tout est visible en toutes lettres, aucun état
 * caché : l'état de Shizuku (inactif / actif sans permission /
 * actif avec permission), l'état de l'affichage par-dessus,
 * le bouton de l'épreuve et le journal court de l'épreuve
 * (AppelEtat). Les boutons d'autorisation n'apparaissent que
 * quand l'action est possible et requise ; le bouton de test
 * dit toujours ce qui manque avant de lancer quoi que ce soit.
 *
 * Cycle de vie piloté par OreilleActivity : demarrer() /
 * arreter() pour les écouteurs Shizuku, rafraichir() au rythme
 * du sondage de l'écran (500 ms).
 */
class AppelBlocView(context: Context) : LinearLayout(context) {

    private val statutShizuku: TextView
    private val statutOverlay: TextView
    private val boutonAutoriserShizuku: Button
    private val boutonAutoriserOverlay: Button
    private val boutonTest: Button
    private val journal: TextView

    private val permissionListener = Shizuku.OnRequestPermissionResultListener { _, _ ->
        rafraichir()
    }
    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        post { rafraichir() }
    }
    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        AppelEtat.log("Shizuku s'est arrêté")
        post { rafraichir() }
    }

    init {
        orientation = VERTICAL
        setPadding(0, 24, 0, 8)

        addView(TextView(context).apply {
            text = "Assistant d'appel — test de capture"
            textSize = 17f
            setTypeface(null, Typeface.BOLD)
            setPadding(0, 0, 0, 8)
        })
        statutShizuku = TextView(context).apply {
            textSize = 15f
            setPadding(0, 0, 0, 4)
        }
        addView(statutShizuku)
        statutOverlay = TextView(context).apply {
            textSize = 15f
            setPadding(0, 0, 0, 8)
        }
        addView(statutOverlay)

        boutonAutoriserShizuku = Button(context).apply {
            text = "Autoriser Shizuku"
            textSize = 16f
            layoutParams = LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (56 * resources.displayMetrics.density).toInt()
            ).apply { bottomMargin = 8 }
            setOnClickListener {
                if (Shizuku.pingBinder()) {
                    Shizuku.requestPermission(DEMANDE_SHIZUKU)
                } else {
                    Toast.makeText(
                        context,
                        "Shizuku inactif — démarre l'app Shizuku d'abord",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
        addView(boutonAutoriserShizuku)

        boutonAutoriserOverlay = Button(context).apply {
            text = "Autoriser l'affichage par-dessus"
            textSize = 16f
            layoutParams = LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (56 * resources.displayMetrics.density).toInt()
            ).apply { bottomMargin = 8 }
            setOnClickListener {
                context.startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:${context.packageName}")
                    )
                )
            }
        }
        addView(boutonAutoriserOverlay)

        boutonTest = Button(context).apply {
            text = "Tester la capture d'appel (8 s + relecture)"
            textSize = 17f
            layoutParams = LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (64 * resources.displayMetrics.density).toInt()
            )
            setOnClickListener { lancerTest() }
        }
        addView(boutonTest)

        addView(TextView(context).apply {
            text = "À lancer pendant un appel : reste silencieux, laisse le correspondant parler, puis écoute la relecture."
            textSize = 13f
            setPadding(0, 8, 0, 0)
        })

        journal = TextView(context).apply {
            textSize = 12.5f
            typeface = Typeface.MONOSPACE
            setPadding(0, 8, 0, 0)
            maxLines = 8
        }
        addView(journal)

        rafraichir()
    }

    /** Enregistre les écouteurs Shizuku (état du serveur et
     *  résultat de la demande de permission). À appeler quand
     *  l'écran devient vivant. */
    fun demarrer() {
        Shizuku.addRequestPermissionResultListener(permissionListener)
        Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
        Shizuku.addBinderDeadListener(binderDeadListener)
        rafraichir()
    }

    /** Retire les écouteurs enregistrés par demarrer(). */
    fun arreter() {
        Shizuku.removeRequestPermissionResultListener(permissionListener)
        Shizuku.removeBinderReceivedListener(binderReceivedListener)
        Shizuku.removeBinderDeadListener(binderDeadListener)
    }

    /** Repose tous les états visibles depuis l'état réel :
     *  serveur Shizuku, sa permission, l'affichage par-dessus,
     *  le test en cours et le journal. */
    fun rafraichir() {
        val binder = Shizuku.pingBinder()
        val permission = binder &&
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        statutShizuku.text = when {
            !binder -> "Shizuku : INACTIF — démarre l'app Shizuku (débogage sans fil), puis reviens ici"
            permission -> "Shizuku : ACTIF — permission accordée ✓"
            else -> "Shizuku : ACTIF — permission à accorder"
        }
        boutonAutoriserShizuku.visibility = if (binder && !permission) View.VISIBLE else View.GONE

        val overlay = Settings.canDrawOverlays(context)
        statutOverlay.text = "Affichage par-dessus les autres apps : " +
            if (overlay) "accordé ✓" else "à accorder"
        boutonAutoriserOverlay.visibility = if (overlay) View.GONE else View.VISIBLE

        val enCours = AppelEtat.enCours
        boutonTest.isEnabled = !enCours
        boutonTest.text = if (enCours) {
            "Test de capture en cours…"
        } else {
            "Tester la capture d'appel (8 s + relecture)"
        }
        journal.text = AppelEtat.journalTexte()
    }

    private fun lancerTest() {
        if (!Settings.canDrawOverlays(context)) {
            Toast.makeText(context, "Autorise d'abord l'affichage par-dessus", Toast.LENGTH_LONG).show()
            return
        }
        if (!Shizuku.pingBinder()) {
            Toast.makeText(context, "Shizuku inactif — démarre l'app Shizuku d'abord", Toast.LENGTH_LONG).show()
            return
        }
        if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(context, "Autorise d'abord Shizuku", Toast.LENGTH_LONG).show()
            return
        }
        context.startForegroundService(
            Intent(context, CaptureAppelService::class.java).apply {
                action = CaptureAppelService.ACTION_TEST
            }
        )
    }

    companion object {
        private const val DEMANDE_SHIZUKU = 1002
    }
}
