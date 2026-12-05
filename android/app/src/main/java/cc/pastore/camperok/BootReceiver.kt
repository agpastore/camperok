package cc.pastore.camperok

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.UserManager
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import cc.pastore.camperok.core.BootDecision
import cc.pastore.camperok.core.bootDecision
import cc.pastore.camperok.data.PanelPreferences

/** Valuta la ripresa automatica dopo un riavvio di Android o dopo la sostituzione del pacchetto. */
class BootReceiver : BroadcastReceiver() {
    /** Controlla evento, sblocco, preferenza e permessi prima di avviare il servizio. In caso di blocco indica all’utente come riaprire l’app. */
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action !in setOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED)) return
        // Le preferenze usate dal pannello sono disponibili dopo lo sblocco dell’archivio utente.
        if (!context.getSystemService(UserManager::class.java).isUserUnlocked) return
        if (intent.action == Intent.ACTION_MY_PACKAGE_REPLACED)
            (context.applicationContext as CamperApplication).installer.packageReplaced()
        val decision = bootDecision(PanelPreferences(context).settings.value.autoStart, true,
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED,
            Build.VERSION.SDK_INT < 29 || ContextCompat.checkSelfPermission(context,
                Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED)
        if (decision == BootDecision.DISABLED) return
        if (decision == BootDecision.START) {
            try {
                StartupRecord.write(context, intent.action!!, "requested")
                ContextCompat.startForegroundService(context, Intent(context, TrackingService::class.java)
                    .putExtra("automatic_start_source", intent.action))
                return
            } catch (_: RuntimeException) { StartupRecord.write(context, intent.action!!, "blocked") }
        } else StartupRecord.write(context, intent.action!!, "permission_required")
        // Dopo il boot, Android limita l’apertura di attività dal receiver. La notifica offre un percorso di recupero.
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("startup", "Ripresa dopo riavvio", NotificationManager.IMPORTANCE_DEFAULT))
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(context,
                Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val open = PendingIntent.getActivity(context, 1, Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        manager.notify(2, NotificationCompat.Builder(context, "startup").setSmallIcon(R.drawable.ic_tracking)
            .setContentTitle("CamperOk · riapri per riprendere")
            .setContentText("Verifica posizione sempre consentita e avvio automatico nelle impostazioni.")
            .setContentIntent(open).setAutoCancel(true).build())
    }
}

/** Conserva i dati diagnostici dell’ultimo tentativo di riavvio automatico nelle preferenze locali. */
object StartupRecord {
    /** Registra origine, risultato, numero di avvii di Android e orario del tentativo. */
    fun write(context: Context, source: String, result: String) {
        context.getSharedPreferences("startup", Context.MODE_PRIVATE).edit()
            .putString("source", source).putString("result", result)
            .putInt("boot_count", Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0))
            .putLong("recorded_at", System.currentTimeMillis()).apply()
    }
}
