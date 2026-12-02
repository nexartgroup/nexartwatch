package de.mb.tagesring.phone.adb

import android.app.Application
import de.mb.tagesring.phone.data.CounterSync
import de.mb.tagesring.phone.data.FaceSender
import de.mb.tagesring.phone.data.WatchLink
import de.mb.tagesring.phone.data.WatchState
import de.mb.tagesring.phone.data.WatchSync
import io.github.muntashirakon.adb.AdbPairingRequiredException
import io.github.muntashirakon.adb.android.AdbMdns
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File

/**
 * Installiert die Uhr-App (steckt als Asset in dieser Handy-App) samt Watchface ohne PC auf der Uhr:
 * Koppeln und Verbinden über „Debugging über WLAN“ der Uhr (Wireless-ADB), APK installieren, Rechte erteilen
 * und das Watchface über die Uhr-App (Watch Face Push) einspielen.
 */
class WatchSetup(private val app: Application) {

    enum class Phase { IDLE, SEARCHING, PAIRING, CONNECTING, INSTALLING, DONE, FAILED }

    data class Endpoint(val host: String, val port: Int)

    data class State(
        val phase: Phase = Phase.IDLE,
        /** Kopplungs-Adresse der Uhr (nur sichtbar, solange „Neues Gerät koppeln“ auf der Uhr offen ist). */
        val pairing: Endpoint? = null,
        /** Verbindungs-Adresse der Uhr („Debugging über WLAN“ ist an); die Uhr meldet manchmal auch veraltete Ports. */
        val connect: Endpoint? = null,
        val connectAll: List<Endpoint> = emptyList(),
        val paired: Boolean = false,
        val message: String = "",
        val log: List<String> = emptyList(),
    ) {
        val busy get() = phase == Phase.PAIRING || phase == Phase.CONNECTING || phase == Phase.INSTALLING
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(State(paired = app.getSharedPreferences("adb", 0).getBoolean("paired", false)))
    val state: StateFlow<State> = _state

    private var pairingMdns: AdbMdns? = null
    private var connectMdns: AdbMdns? = null
    private var job: Job? = null

    // ------------------------------------------------------------------ Suche im WLAN (mDNS)

    fun startSearch() {
        if (pairingMdns?.isRunning == true) return
        _state.update { it.copy(phase = if (it.busy) it.phase else Phase.SEARCHING, message = "Suche die Uhr im WLAN …") }
        pairingMdns = AdbMdns(app, AdbMdns.SERVICE_TYPE_TLS_PAIRING) { host, port ->
            android.util.Log.i(TAG, "mDNS Kopplung: ${host?.hostAddress}:$port")
            _state.update { it.copy(pairing = if (port > 0) Endpoint(host?.hostAddress ?: "", port) else null) }
        }.also { it.start() }
        connectMdns = AdbMdns(app, AdbMdns.SERVICE_TYPE_TLS_CONNECT) { host, port ->
            android.util.Log.i(TAG, "mDNS Verbindung: ${host?.hostAddress}:$port")
            val e = Endpoint(host?.hostAddress ?: "", port)
            _state.update {
                val all = if (port > 0) (it.connectAll.filterNot { x -> x == e } + e) else it.connectAll.filterNot { x -> x.host == e.host }
                it.copy(connect = all.lastOrNull(), connectAll = all)
            }
        }.also { it.start() }
    }

    fun stopSearch() {
        pairingMdns?.stop()
        connectMdns?.stop()
        pairingMdns = null
        connectMdns = null
    }

    // ------------------------------------------------------------------ Koppeln

    /** [manual]: Adresse von Hand (IP und Kopplungs-Port vom Bildschirm der Uhr), sonst die gefundene. */
    fun pair(code: String, manual: Endpoint? = null) {
        val target = manual ?: _state.value.pairing
        if (target == null) {
            say("Keine Kopplungs-Adresse gefunden. Auf der Uhr „Neues Gerät koppeln“ öffnen oder die Adresse eintragen.")
            return
        }
        job?.cancel()
        job = scope.launch {
            android.util.Log.i(TAG, "Koppeln mit ${target.host}:${target.port}")
            _state.update { it.copy(phase = Phase.PAIRING, message = "Koppeln mit ${target.host}:${target.port} …") }
            try {
                val ok = AdbManager.get(app).pair(target.host, target.port, code.trim())
                if (ok) {
                    app.getSharedPreferences("adb", 0).edit().putBoolean("paired", true).apply()
                    _state.update { it.copy(phase = Phase.SEARCHING, paired = true, pairing = null,
                        message = "Gekoppelt ✓ – jetzt „Debugging über WLAN“ auf der Uhr offen lassen und installieren.") }
                } else {
                    fail("Kopplung abgelehnt (Code falsch oder abgelaufen).")
                }
            } catch (e: Exception) {
                fail("Kopplung fehlgeschlagen: ${e.message ?: e.javaClass.simpleName}", e)
            }
        }
    }

    // ------------------------------------------------------------------ Installieren

    /** [manual]: Adresse von Hand (IP und Port von „Debugging über WLAN“), sonst die gefundene. */
    fun install(manual: Endpoint? = null) {
        // Neueste Meldung zuerst; die Uhr behält manchmal veraltete Einträge (dort ist der Port zu)
        val targets = if (manual != null) listOf(manual) else _state.value.connectAll.reversed()
        if (targets.isEmpty()) {
            say("Keine Uhr gefunden. „Debugging über WLAN“ auf der Uhr einschalten oder die Adresse eintragen.")
            return
        }
        job?.cancel()
        job = scope.launch { runInstall(targets) }
    }

    private suspend fun runInstall(targets: List<Endpoint>) {
        val adb = AdbManager.get(app)
        _state.update { it.copy(phase = Phase.CONNECTING, log = emptyList(), message = "Verbinde mit der Uhr …") }
        try {
            var target: Endpoint? = null
            var pairingRequired = false
            for (candidate in targets) {
                say("Verbinde mit ${candidate.host}:${candidate.port} …")
                try {
                    adb.setHostAddress(candidate.host)
                    if (adb.connect(candidate.host, candidate.port)) {
                        target = candidate
                        break
                    }
                } catch (e: AdbPairingRequiredException) {
                    pairingRequired = true
                    android.util.Log.w(TAG, "Kopplung nötig bei ${candidate.port}")
                } catch (e: java.io.IOException) {
                    android.util.Log.w(TAG, "Port ${candidate.port} nicht erreichbar: ${e.message}")
                }
            }
            if (target == null) {
                if (pairingRequired) throw AdbPairingRequiredException("Kopplung nötig")
                return fail("Verbindung zur Uhr nicht möglich. Ist „Debugging über WLAN“ eingeschaltet und die Uhr im selben WLAN?")
            }
            log("Verbunden mit ${target.host}:${target.port}")
            val model = shell(adb, "getprop ro.product.model").trim()
            log("Gerät: $model")

            _state.update { it.copy(phase = Phase.INSTALLING, message = "Installiere die Uhr-App …") }
            val apk = File(app.cacheDir, "watch.apk")
            app.assets.open("watch.apk").use { input -> apk.outputStream().use { input.copyTo(it) } }
            val result = installApk(adb, apk)
            log("Installation: $result")
            if (!result.contains("Success")) return fail("Installation fehlgeschlagen: $result")

            _state.update { it.copy(message = "Erteile Berechtigungen …") }
            grantPermissions(adb)
            log(shell(adb, "am start -n de.mb.tagesring/.ui.SetupActivity").trim().ifEmpty { "Uhr-App gestartet" })
            runCatching { adb.disconnect() }

            _state.update { it.copy(message = "Installiere das Watchface auf der Uhr …") }
            installFace()
        } catch (e: AdbPairingRequiredException) {
            _state.update { it.copy(paired = false) }
            app.getSharedPreferences("adb", 0).edit().putBoolean("paired", false).apply()
            fail("Die Uhr kennt dieses Handy noch nicht: bitte zuerst koppeln („Neues Gerät koppeln“ auf der Uhr).")
        } catch (e: Throwable) {
            fail("Fehler: ${e.message ?: e.javaClass.simpleName}", e)
        }
    }

    private suspend fun installApk(adb: AdbManager, apk: File): String {
        // -r: ersetzen, -g: alle Berechtigungen der App gleich erteilen, -S: Größe (APK kommt über den Datenstrom)
        val stream = adb.openStream("exec:cmd package install -r -g -S ${apk.length()}")
        stream.use { s ->
            val out = s.openOutputStream()
            apk.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                var sent = 0L
                var lastPercent = -1
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    out.write(buffer, 0, n)
                    sent += n
                    val percent = (sent * 100 / apk.length()).toInt()
                    if (percent / 10 != lastPercent / 10) {
                        lastPercent = percent
                        _state.update { it.copy(message = "Übertrage die Uhr-App … $percent %") }
                    }
                }
                out.flush()
            }
            return s.openInputStream().bufferedReader().readText().trim()
        }
    }

    private suspend fun grantPermissions(adb: AdbManager) {
        val perms = listOf(
            "com.google.wear.permission.SET_PUSHED_WATCH_FACE_AS_ACTIVE",
            "android.permission.READ_CALENDAR",
            "android.permission.ACTIVITY_RECOGNITION",
            "android.permission.health.READ_HEART_RATE",
            "android.permission.health.READ_STEPS",
        )
        // Health Services übernimmt frisch erteilte Rechte erst nach dem zweiten Durchlauf zuverlässig
        repeat(2) { round ->
            perms.forEach { shell(adb, "pm grant de.mb.tagesring $it") }
            if (round == 0) delay(2000)
        }
        log("Berechtigungen erteilt")
    }

    /** Die Uhr-App nimmt jetzt Nachrichten an: Watchface installieren lassen, danach Farben, Termine, Zähler senden. */
    private suspend fun installFace() {
        WatchState.installMessage.value = ""
        var reached = 0
        for (attempt in 1..15) {
            // Das Watchface kommt aus dieser Handy-App per Bluetooth; ersatzweise das in der Uhr-App eingebettete
            reached = try { FaceSender.send(app) } catch (_: Exception) { 0 }
            if (reached == 0) reached = try { WatchLink.requestInstall(app) } catch (_: Exception) { 0 }
            if (reached > 0) break
            delay(3000)
        }
        if (reached == 0) return fail("Die Uhr-App ist installiert, antwortet aber noch nicht. Öffne auf der Uhr die App „neXart Watch“ und tippe in dieser App auf „Watchface auf Uhr installieren“.")
        for (i in 1..20) {
            if (WatchState.installMessage.value.isNotEmpty()) break
            delay(1000)
        }
        log("Watchface: " + WatchState.installMessage.value.ifEmpty { "keine Antwort" })
        runCatching {
            WatchSync.pushTheme(app)
            WatchSync.push(app)
            if (CounterSync.current.value.connected) CounterSync.push(app)
        }
        _state.update { it.copy(phase = Phase.DONE, message = "Fertig ✓ – „Debugging über WLAN“ kannst du auf der Uhr jetzt ausschalten.") }
    }

    private fun shell(adb: AdbManager, command: String): String {
        android.util.Log.i(TAG, "shell: $command")
        val stream = adb.openStream("shell:$command")
        android.util.Log.i(TAG, "Datenstrom offen")
        // Befehle ohne Ausgabe schließen den Datenstrom sofort: das ist kein Fehler
        val text = try {
            stream.use { it.openInputStream().bufferedReader().readText() }
        } catch (_: java.io.IOException) {
            ""
        }
        android.util.Log.i(TAG, "shell fertig: ${text.take(80).trim()}")
        return text
    }

    private fun log(line: String) {
        android.util.Log.i(TAG, line)
        _state.update { it.copy(log = it.log + line) }
    }

    private fun say(text: String) {
        android.util.Log.i(TAG, text)
        _state.update { it.copy(message = text) }
    }

    private fun fail(text: String, e: Throwable? = null): Unit {
        android.util.Log.e(TAG, text, e)
        _state.update { it.copy(phase = Phase.FAILED, message = text) }
    }

    companion object {
        private const val TAG = "NexartSetup"

        @Volatile
        private var instance: WatchSetup? = null

        /** Eine gemeinsame Instanz (Oberfläche und Test-Empfänger). */
        fun get(app: Application): WatchSetup = instance ?: synchronized(this) {
            instance ?: WatchSetup(app).also { instance = it }
        }
    }
}
