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
import java.util.zip.ZipInputStream

/**
 * Schickt das Watchface-Paket dieser Handy-App per Bluetooth (Wearable Data Layer) an die Uhr-App, die es mit
 * Watch Face Push installiert – ohne adb. Das Paket samt Prüf-Token steckt in der mitgelieferten Uhr-App (`watch.apk`).
 */
object FaceSender {

    class Package(val apk: File, val token: String, val version: Long)

    /** Entpackt Watchface-Paket und Token aus der eingebetteten Uhr-App (einmal pro App-Version). */
    suspend fun embedded(context: Context): Package? = withContext(Dispatchers.IO) {
        try {
            val dir = File(context.cacheDir, "face").apply { mkdirs() }
            val apk = File(dir, "watchface.apk")
            var token: String? = null
            context.assets.open("watch.apk").use { raw ->
                ZipInputStream(raw).use { zip ->
                    var entry = zip.nextEntry
                    while (entry != null) {
                        when (entry.name) {
                            "assets/tagesring_watchface.apk" -> apk.outputStream().use { zip.copyTo(it) }
                            "assets/tagesring_watchface_token.txt" -> token = String(zip.readBytes(), Charsets.UTF_8).trim()
                        }
                        entry = zip.nextEntry
                    }
                }
            }
            val version = context.packageManager.getPackageArchiveInfo(apk.absolutePath, PackageManager.PackageInfoFlags.of(0))
                ?.longVersionCode ?: 0L
            if (apk.length() == 0L || token.isNullOrEmpty()) null else Package(apk, token!!, version)
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Sendet das Paket an alle Uhren mit installierter Uhr-App.
     * @return Anzahl der Uhren, an die gesendet wurde (0 = keine erreichbar oder kein Paket vorhanden)
     */
    suspend fun send(context: Context, onProgress: (Int) -> Unit = {}): Int {
        val pack = embedded(context) ?: return 0
        val nodes = WatchLink.connection(context).withApp
        val channels = Wearable.getChannelClient(context)
        for (node in nodes) {
            val channel = channels.openChannel(node.id, SyncContract.PATH_FACE).await()
            try {
                val out = DataOutputStream(channels.getOutputStream(channel).await().buffered(64 * 1024))
                out.writeUTF(pack.token)
                out.writeLong(pack.apk.length())
                withContext(Dispatchers.IO) {
                    pack.apk.inputStream().use { input ->
                        val buffer = ByteArray(16 * 1024)
                        var sent = 0L
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            out.write(buffer, 0, n)
                            sent += n
                            onProgress((sent * 100 / pack.apk.length()).toInt())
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
