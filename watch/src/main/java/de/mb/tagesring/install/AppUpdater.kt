package de.mb.tagesring.install

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import de.mb.tagesring.R
import java.io.File

/**
 * Installiert eine neue Version dieser Uhr-App, die das Handy per Bluetooth geschickt hat. Android verlangt
 * dafür eine Bestätigung auf der Uhr; sie kommt als Benachrichtigung („Update installieren“).
 */
object AppUpdater {

    private const val CHANNEL = "update"
    private const val NOTIFICATION_ID = 77

    /** Übergibt [apk] dem PackageInstaller. Der Rest läuft über [AppInstallReceiver]. */
    fun install(context: Context, apk: File) {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(context.packageName)
        val id = installer.createSession(params)
        installer.openSession(id).use { session ->
            apk.inputStream().use { input ->
                session.openWrite("app", 0, apk.length()).use { out ->
                    input.copyTo(out)
                    session.fsync(out)
                }
            }
            val intent = Intent(context, AppInstallReceiver::class.java).setPackage(context.packageName)
            val pending = PendingIntent.getBroadcast(
                context, id, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
            )
            session.commit(pending.intentSender)
        }
    }

    /** Öffnet die Einstellung „Unbekannte Apps installieren“ für diese App. */
    fun allowIntent(context: Context): PendingIntent = PendingIntent.getActivity(
        context, 2, settingsIntent(context), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    fun settingsIntent(context: Context): Intent =
        Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, android.net.Uri.parse("package:${context.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    internal fun notify(context: Context, title: String, text: String, action: PendingIntent?) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Updates", NotificationManager.IMPORTANCE_HIGH))
        val builder = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_provider)
            .setContentTitle(title)
            .setContentText(text)
            .setAutoCancel(true)
        if (action != null) builder.setContentIntent(action)
        manager.notify(NOTIFICATION_ID, builder.build())
    }
}

/** Ergebnis der Installation: Bestätigung anfordern, Fehler anzeigen. */
class AppInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()
        android.util.Log.i("TagesringUpdate", "status=$status $message")
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                if (confirm != null) {
                    confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    // Direkt öffnen (klappt, wenn die Uhr gerade benutzt wird) und zusätzlich als Benachrichtigung anbieten
                    runCatching { context.startActivity(confirm) }
                    AppUpdater.notify(
                        context, "Update installieren", "Tippen, um neXart Watch zu aktualisieren",
                        PendingIntent.getActivity(context, 1, confirm, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE),
                    )
                }
            }
            PackageInstaller.STATUS_SUCCESS -> Unit
            else -> AppUpdater.notify(context, "Update fehlgeschlagen", message.ifEmpty { "Status $status" }, null)
        }
    }
}
