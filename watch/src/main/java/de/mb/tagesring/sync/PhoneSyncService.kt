package de.mb.tagesring.sync

import com.google.android.gms.wearable.ChannelClient
import com.google.android.gms.wearable.DataEvent
import com.google.android.gms.wearable.DataEventBuffer
import com.google.android.gms.wearable.DataMapItem
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import de.mb.tagesring.data.CalendarEvent
import de.mb.tagesring.data.EventStore
import de.mb.tagesring.data.NotificationSnapshot
import de.mb.tagesring.data.NotificationStore
import de.mb.tagesring.data.ThemeStore
import de.mb.tagesring.provider.Refresh
import de.mb.tagesring.push.WatchFaceInstaller
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.tasks.await
import org.json.JSONObject

/** Verbindung zur Handy-App: Termine empfangen, Watchface-Installation auslösen, Status melden. */
class PhoneSyncService : WearableListenerService() {

    override fun onDataChanged(events: DataEventBuffer) {
        for (event in events) {
            val item = event.dataItem
            if (item.uri.path == SyncContract.PATH_THEME && event.type == DataEvent.TYPE_CHANGED) {
                val colors = DataMapItem.fromDataItem(item).dataMap
                    .getIntegerArrayList(SyncContract.T_COLORS).orEmpty()
                if (ThemeStore.save(this, Theme.fromList(colors))) Refresh.requestAll(applicationContext)
                continue
            }
            if (item.uri.path == SyncContract.PATH_COUNTERS && event.type == DataEvent.TYPE_CHANGED) {
                val m = DataMapItem.fromDataItem(item).dataMap
                val packages = m.getString(SyncContract.C_PACKAGES).orEmpty().split(',')
                    .mapNotNull { it.substringBefore('=').takeIf { k -> k.isNotBlank() }?.let { k -> k to (it.substringAfter('=').toIntOrNull() ?: 0) } }
                    .toMap()
                val changed = NotificationStore.update(
                    this,
                    NotificationSnapshot(
                        connected = m.getBoolean(SyncContract.C_CONNECTED),
                        phone = m.getInt(SyncContract.C_PHONE),
                        whatsapp = m.getInt(SyncContract.C_WHATSAPP),
                        mail = m.getInt(SyncContract.C_MAIL),
                        other = m.getInt(SyncContract.C_OTHER),
                        packages = packages,
                    ),
                )
                if (changed) Refresh.requestCounters(applicationContext)
                continue
            }
            if (item.uri.path != SyncContract.PATH_EVENTS) continue
            if (event.type == DataEvent.TYPE_DELETED) {
                EventStore.clear(this)
            } else {
                val map = DataMapItem.fromDataItem(item).dataMap
                val list = map.getDataMapArrayList(SyncContract.KEY_EVENTS).orEmpty().map {
                    CalendarEvent(
                        id = it.getLong(SyncContract.E_ID),
                        title = it.getString(SyncContract.E_TITLE).orEmpty(),
                        begin = it.getLong(SyncContract.E_BEGIN),
                        end = it.getLong(SyncContract.E_END),
                        location = it.getString(SyncContract.E_LOCATION)?.ifEmpty { null },
                        calendarName = it.getString(SyncContract.E_CALENDAR)?.ifEmpty { null },
                        color = it.getInt(SyncContract.E_COLOR),
                        allDay = it.getBoolean(SyncContract.E_ALL_DAY),
                    )
                }
                EventStore.save(this, list)
            }
            Refresh.requestAll(applicationContext)
        }
    }

    /**
     * Das Handy schickt das Watchface-Paket per Bluetooth (Channel): Prüf-Token, Länge, Paket. Wir speichern es,
     * installieren oder aktualisieren das Watchface mit Watch Face Push und melden das Ergebnis zurück.
     * Läuft auf einem Hintergrund-Thread; blockierende Aufrufe sind hier in Ordnung.
     */
    override fun onChannelOpened(channel: ChannelClient.Channel) {
        if (channel.path == SyncContract.PATH_APP) return receiveApp(channel)
        if (channel.path != SyncContract.PATH_FACE) return
        val file = File(cacheDir, "face_from_phone.apk")
        runBlocking {
            val result = try {
                val client = Wearable.getChannelClient(this@PhoneSyncService)
                val input = java.io.DataInputStream(client.getInputStream(channel).await().buffered(64 * 1024))
                val token = input.readUTF()
                val length = input.readLong()
                file.outputStream().use { out ->
                    var left = length
                    val buffer = ByteArray(16 * 1024)
                    while (left > 0) {
                        val n = input.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                        if (n < 0) throw java.io.IOException("Übertragung abgebrochen")
                        out.write(buffer, 0, n)
                        left -= n
                    }
                }
                runCatching { client.close(channel).await() }
                installAndReport(token) { file.inputStream() }
            } catch (e: Exception) {
                "Übertragung fehlgeschlagen: ${e.message ?: e.javaClass.simpleName}"
            } finally {
                file.delete()
            }
            reply(channel.nodeId, SyncContract.PATH_INSTALL_RESULT, result.toByteArray())
        }
    }

    /** Neue Version der Uhr-App vom Handy: speichern und dem PackageInstaller geben (Bestätigung auf der Uhr). */
    private fun receiveApp(channel: ChannelClient.Channel) {
        val file = File(cacheDir, "update.apk")
        if (!packageManager.canRequestPackageInstalls()) {
            // Ohne diese Freigabe darf die Uhr-App sich nicht selbst aktualisieren: gleich melden statt 15 MB zu empfangen
            runBlocking {
                runCatching { Wearable.getChannelClient(this@PhoneSyncService).close(channel).await() }
                de.mb.tagesring.install.AppUpdater.notify(
                    this@PhoneSyncService, "Updates vom Handy erlauben", "Tippen und „Unbekannte Apps installieren“ einschalten",
                    de.mb.tagesring.install.AppUpdater.allowIntent(this@PhoneSyncService),
                )
                reply(channel.nodeId, SyncContract.PATH_INSTALL_RESULT,
                    "Auf der Uhr zuerst „Unbekannte Apps installieren“ für neXart Watch erlauben (App neXart Watch → „Updates vom Handy erlauben“), dann erneut senden.".toByteArray())
            }
            return
        }
        runBlocking {
            val result = try {
                val client = Wearable.getChannelClient(this@PhoneSyncService)
                val input = java.io.DataInputStream(client.getInputStream(channel).await().buffered(256 * 1024))
                val length = input.readLong()
                file.outputStream().use { out ->
                    var left = length
                    val buffer = ByteArray(32 * 1024)
                    while (left > 0) {
                        val n = input.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                        if (n < 0) throw java.io.IOException("Übertragung abgebrochen")
                        out.write(buffer, 0, n)
                        left -= n
                    }
                }
                runCatching { client.close(channel).await() }
                de.mb.tagesring.install.AppUpdater.install(this@PhoneSyncService, file)
                "Uhr-App empfangen. Bitte auf der Uhr die Benachrichtigung „Update installieren“ antippen und bestätigen."
            } catch (e: Exception) {
                "Update fehlgeschlagen: ${e.message ?: e.javaClass.simpleName}"
            }
            reply(channel.nodeId, SyncContract.PATH_INSTALL_RESULT, result.toByteArray())
        }
    }

    /** Installiert das Watchface (aus dem Asset oder von [stream]), versucht es zu aktivieren und meldet Schritte/Puls an. */
    private suspend fun installAndReport(token: String? = null, stream: (() -> java.io.InputStream)? = null): String {
        val installer = WatchFaceInstaller(this)
        var result = if (token != null && stream != null) installer.installOrUpdate(token, stream) else installer.installOrUpdate()
        if (result.startsWith("Watchface") && installer.canActivate()) {
            result += ". " + installer.setActive()
        } else if (result.startsWith("Watchface")) {
            result += ". Zum Aktivieren die App neXart Watch auf der Uhr öffnen."
        }
        // Schritte und Puls (Zusatzinfos) anmelden, sobald die Rechte da sind
        if (de.mb.tagesring.health.HealthSync.hasPermissions(this)) {
            de.mb.tagesring.health.HealthSync.enable(this)
            Refresh.requestInfo(applicationContext)
        }
        return result
    }

    /** Läuft auf einem Hintergrund-Thread; blockierende Aufrufe sind hier in Ordnung. */
    override fun onMessageReceived(message: MessageEvent) {
        when (message.path) {
            SyncContract.PATH_INSTALL -> runBlocking {
                reply(message.sourceNodeId, SyncContract.PATH_INSTALL_RESULT, installAndReport().toByteArray())
            }

            SyncContract.PATH_STATUS_REQUEST -> runBlocking {
                reply(message.sourceNodeId, SyncContract.PATH_STATUS, statusJson().toByteArray())
            }
        }
    }

    private suspend fun statusJson(): String {
        val s = WatchFaceInstaller(this).status()
        val phone = EventStore.load(this)
        return JSONObject()
            .put("version", packageManager.getPackageInfo(packageName, 0).versionName)
            .put("faceSupported", s.supported)
            .put("faceInstalled", s.installed)
            .put("faceUpToDate", s.upToDate)
            .put("faceActive", s.active)
            .put("canActivate", s.canActivate)
            .put("faceVersion", s.installedVersion)
            .put("appVersionCode", packageManager.getPackageInfo(packageName, 0).longVersionCode)
            .put("canInstallApps", packageManager.canRequestPackageInstalls())
            .put("eventsAt", phone?.receivedAt ?: 0L)
            .put("eventCount", phone?.events?.size ?: 0)
            .put("error", s.error ?: "")
            .toString()
    }

    private suspend fun reply(nodeId: String, path: String, data: ByteArray) {
        try {
            Wearable.getMessageClient(this).sendMessage(nodeId, path, data).await()
        } catch (_: Exception) {
        }
    }
}
