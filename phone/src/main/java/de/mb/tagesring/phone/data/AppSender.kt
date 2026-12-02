package de.mb.tagesring.phone.data

import android.content.Context
import android.content.pm.PackageManager
import com.google.android.gms.wearable.Wearable
import de.mb.tagesring.sync.SyncContract
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.io.DataOutputStream
import java.io.File

/**
 * Schickt die in dieser Handy-App mitgelieferte Uhr-App per Bluetooth an die Uhr. Die Uhr-App übergibt sie dem
 * PackageInstaller; der Nutzer bestätigt die Installation auf der Uhr (Benachrichtigung „Update installieren“).
 * Das geht nur, wenn die Uhr-App schon installiert ist – die erste Installation läuft über „Uhr einrichten“.
 */
object AppSender {

    class Package(val apk: File, val versionCode: Long)

    suspend fun embedded(context: Context): Package? = withContext(Dispatchers.IO) {
        try {
            val file = File(context.cacheDir, "watch-app.apk")
            context.assets.open("watch.apk").use { input -> file.outputStream().use { input.copyTo(it) } }
            val version = context.packageManager.getPackageArchiveInfo(file.absolutePath, PackageManager.PackageInfoFlags.of(0))
                ?.longVersionCode ?: 0L
            Package(file, version)
        } catch (_: Exception) {
            null
        }
    }

    /** @return Anzahl der Uhren, an die gesendet wurde */
    suspend fun send(context: Context, onProgress: (Int) -> Unit = {}): Int {
        val pack = embedded(context) ?: return 0
        val nodes = WatchLink.connection(context).withApp
        val channels = Wearable.getChannelClient(context)
        for (node in nodes) {
            val channel = channels.openChannel(node.id, SyncContract.PATH_APP).await()
            try {
                val out = DataOutputStream(channels.getOutputStream(channel).await().buffered(256 * 1024))
                withContext(Dispatchers.IO) {
                    out.writeLong(pack.apk.length())
                    pack.apk.inputStream().use { input ->
                        val buffer = ByteArray(32 * 1024)
                        var sent = 0L
                        var last = -1
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            out.write(buffer, 0, n)
                            sent += n
                            val percent = (sent * 100 / pack.apk.length()).toInt()
                            if (percent != last) {
                                last = percent
                                onProgress(percent)
                            }
                        }
                    }
                    out.flush()
                    out.close()
                }
            } catch (e: Exception) {
                runCatching { channels.close(channel).await() }
                throw e
            }
            // Den Channel schließt die Uhr, sobald sie alles gelesen hat (vorzeitiges Schließen würde die Übertragung abschneiden)
        }
        return nodes.size
    }
}
