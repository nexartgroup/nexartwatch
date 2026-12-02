package de.mb.tagesring.phone.data

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Überträgt Watchface oder Uhr-App per Bluetooth an die Uhr. Läuft als Vordergrunddienst, damit das Betriebssystem
 * die App während der (bei der Uhr-App mehrminütigen) Übertragung nicht beendet, auch wenn man sie verlässt.
 */
class TransferService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val kind = intent?.getStringExtra(EXTRA_KIND) ?: KIND_FACE
        val title = if (kind == KIND_APP) "Sende Uhr-App an die Uhr …" else "Sende Watchface an die Uhr …"
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Übertragung", NotificationManager.IMPORTANCE_LOW))
        fun notification(text: String) = Notification.Builder(this, CHANNEL)
            .setSmallIcon(de.mb.tagesring.phone.R.drawable.ic_info_steps)
            .setContentTitle(title).setContentText(text).setOngoing(true).build()
        startForeground(NOTIFICATION_ID, notification("Bluetooth …"), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        scope.launch {
            val what = if (kind == KIND_APP) "Uhr-App" else "Watchface"
            var last = -1
            val progress: (Int) -> Unit = { p ->
                if (p != last) {
                    last = p
                    WatchState.installMessage.value = "Sende $what per Bluetooth … $p %"
                    if (p % 5 == 0) manager.notify(NOTIFICATION_ID, notification("$p %"))
                }
            }
            WatchState.installMessage.value = "Sende $what per Bluetooth …"
            val n = try {
                if (kind == KIND_APP) AppSender.send(this@TransferService, progress) else FaceSender.send(this@TransferService, progress)
            } catch (e: Exception) {
                WatchState.installMessage.value = "Senden fehlgeschlagen: ${e.message ?: e.javaClass.simpleName}"
                -1
            }
            if (n == 0 && kind == KIND_FACE) {
                // Ohne mitgeliefertes Paket: das in der Uhr-App eingebettete Watchface installieren lassen
                val m = runCatching { WatchLink.requestInstall(this@TransferService) }.getOrDefault(0)
                if (m == 0) WatchState.installMessage.value = "Keine Uhr mit installierter neXart-Watch-App erreichbar."
            } else if (n == 0) {
                WatchState.installMessage.value = "Keine Uhr mit installierter neXart-Watch-App erreichbar."
            } else if (n > 0) {
                WatchState.installMessage.value = if (kind == KIND_APP) {
                    "Gesendet. Die Uhr installiert gleich – bitte dort die Benachrichtigung „Update installieren“ antippen und bestätigen."
                } else {
                    "Gesendet. Die Uhr installiert das Watchface …"
                }
            }
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "transfer"
        private const val NOTIFICATION_ID = 21
        const val EXTRA_KIND = "kind"
        const val KIND_FACE = "face"
        const val KIND_APP = "app"

        fun start(context: Context, kind: String) {
            context.startForegroundService(Intent(context, TransferService::class.java).putExtra(EXTRA_KIND, kind))
        }
    }
}
