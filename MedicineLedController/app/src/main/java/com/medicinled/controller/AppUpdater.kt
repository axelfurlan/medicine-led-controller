package com.medicinled.controller

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.widget.Toast
import androidx.core.content.IntentCompat
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.Executors

/**
 * Updates the app from a private GitHub repository that holds only version.json and the APK (written by
 * publish_app.py). Repository and read-only token are packed in at build time from app-update.properties.
 * Android accepts the new APK only if it is signed with the same key as the installed one.
 * All state changes and listener calls happen on the main thread.
 */
object AppUpdater {
    enum class Phase { IDLE, CHECKING, DOWNLOADING, INSTALLING }

    data class Release(
        val versionCode: Int,
        val versionName: String,
        val notes: String,
        val apk: String,
        val size: Long,
        val sha256: String,
    )

    data class State(
        val phase: Phase = Phase.IDLE,
        /** The published version, only when it is newer than the installed one. */
        val release: Release? = null,
        /** Download progress, 0-100. */
        val progress: Int = 0,
        val message: String? = null,
        val isError: Boolean = false,
        /** Android is asking the user to confirm the installation. */
        val confirming: Boolean = false,
    )

    private class UpdateException(message: String) : Exception(message)

    private const val CHECK_EVERY_MS = 6 * 60 * 60_000L
    private const val TIMEOUT_MS = 20_000

    val isConfigured = BuildConfig.UPDATE_REPO.isNotEmpty() && BuildConfig.UPDATE_TOKEN.isNotEmpty()

    var state = State()
        private set

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val listeners = mutableListOf<(State) -> Unit>()
    /** Last successful check (elapsedRealtime), 0 = never. */
    private var lastCheck = 0L

    fun addListener(listener: (State) -> Unit) {
        listeners += listener
        listener(state)
    }

    fun removeListener(listener: (State) -> Unit) {
        listeners -= listener
    }

    /** Called whenever a screen opens; asks GitHub at most once every [CHECK_EVERY_MS]. */
    fun checkIfDue() {
        if (lastCheck == 0L || SystemClock.elapsedRealtime() - lastCheck > CHECK_EVERY_MS) check()
    }

    fun check() {
        if (!isConfigured || state.phase != Phase.IDLE) return
        update(state.copy(phase = Phase.CHECKING, message = "Controllo in corso…", isError = false, confirming = false))
        worker.execute {
            val result = runCatching { fetchRelease() }
            main.post {
                result.onSuccess { release ->
                    lastCheck = SystemClock.elapsedRealtime()
                    val newer = release.takeIf { it.versionCode > BuildConfig.VERSION_CODE }
                    update(State(
                        release = newer,
                        message = if (newer == null) "L'app è aggiornata." else "È disponibile la versione ${newer.versionName}.",
                    ))
                }.onFailure { fail(it) }
            }
        }
    }

    /**
     * Downloads the release straight into an install session and commits it. Android then either asks for a
     * confirmation or replaces the app right away; [UpdateReceiver] gets the outcome.
     */
    fun install(context: Context) {
        val app = context.applicationContext
        val release = state.release ?: return
        if (state.phase != Phase.IDLE) return
        update(state.copy(phase = Phase.DOWNLOADING, progress = 0, message = null, isError = false, confirming = false))
        worker.execute {
            val result = runCatching { downloadAndCommit(app, release) }
            main.post { result.onFailure { fail(it) } }
        }
    }

    private fun downloadAndCommit(context: Context, release: Release) {
        val installer = context.packageManager.packageInstaller
        // Sessions left behind by an interrupted or unconfirmed update.
        installer.mySessions.forEach { runCatching { installer.abandonSession(it.sessionId) } }

        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            setSize(release.size)
            if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = installer.createSession(params)
        try {
            installer.openSession(id).use { session ->
                session.openWrite("app.apk", 0, release.size).use { out ->
                    val digest = MessageDigest.getInstance("SHA-256")
                    open(release.apk) { input ->
                        val buffer = ByteArray(64 * 1024)
                        var total = 0L
                        var shown = 0
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            out.write(buffer, 0, n)
                            digest.update(buffer, 0, n)
                            total += n
                            val percent = (total * 100 / release.size).toInt().coerceAtMost(100)
                            if (percent != shown) {
                                shown = percent
                                main.post { if (state.phase == Phase.DOWNLOADING) update(state.copy(progress = percent)) }
                            }
                        }
                    }
                    session.fsync(out)
                    if (digest.digest().joinToString("") { "%02x".format(it) } != release.sha256) {
                        throw UpdateException("Il file scaricato non è integro. Riprova tra qualche minuto.")
                    }
                }
                main.post { update(state.copy(phase = Phase.INSTALLING, message = "Installazione in corso…")) }
                AppSettings.setUpdating(context, overlayWasRunning = OverlayService.isRunning)
                // Mutable: the system adds the outcome to the intent.
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
                val intent = Intent(context, UpdateReceiver::class.java).setAction(UpdateReceiver.ACTION_STATUS)
                session.commit(PendingIntent.getBroadcast(context, 0, intent, flags).intentSender)
            }
        } catch (e: Exception) {
            runCatching { installer.abandonSession(id) }
            throw e
        }
    }

    private fun fetchRelease(): Release {
        val text = open("version.json") { it.readBytes().toString(Charsets.UTF_8) }
        val json = JSONObject(text)
        return Release(
            versionCode = json.getInt("versionCode"),
            versionName = json.getString("versionName"),
            notes = json.optString("notes"),
            apk = json.getString("apk"),
            size = json.getLong("size"),
            sha256 = json.getString("sha256"),
        )
    }

    /** Reads a file of the repository through the GitHub API (which, unlike raw.githubusercontent.com, is not cached). */
    private fun <T> open(path: String, read: (InputStream) -> T): T {
        val connection = URL("${BuildConfig.UPDATE_API}/repos/${BuildConfig.UPDATE_REPO}/contents/$path").openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = TIMEOUT_MS
            connection.setRequestProperty("Accept", "application/vnd.github.raw+json")
            connection.setRequestProperty("Authorization", "Bearer ${BuildConfig.UPDATE_TOKEN}")
            connection.setRequestProperty("User-Agent", "MedicineLedController")
            when (val code = connection.responseCode) {
                200 -> return connection.inputStream.use(read)
                // GitHub answers 401 to an expired or revoked token and 404 when the token cannot see the repository.
                401, 404 -> throw UpdateException("L'accesso agli aggiornamenti è scaduto o non è valido: serve un nuovo APK da installare a mano.")
                else -> throw UpdateException("Il server degli aggiornamenti non risponde come previsto (HTTP $code). Riprova più tardi.")
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun fail(e: Throwable) = fail(
        when (e) {
            is UpdateException -> e.message.orEmpty()
            is JSONException -> "Le informazioni sull'aggiornamento non sono leggibili."
            is IOException -> "Server degli aggiornamenti non raggiungibile: controlla la connessione a Internet."
            else -> "Aggiornamento non riuscito: ${e.message ?: e.javaClass.simpleName}"
        }
    )

    private fun fail(message: String) = update(state.copy(phase = Phase.IDLE, message = message, isError = true, confirming = false))

    /** Outcome of the install session. On success the process is killed, so nothing arrives here. */
    fun onInstallStatus(context: Context, intent: Intent) {
        when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_SUCCESS -> {}
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                // Back to IDLE: if the confirmation is dismissed without an answer, the button must work again.
                update(state.copy(phase = Phase.IDLE, message = "Conferma l'installazione nella finestra di Android.", confirming = true))
                IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java)
                    ?.let { context.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            }
            else -> {
                AppSettings.takeUpdating(context)
                fail(when (status) {
                    PackageInstaller.STATUS_FAILURE_ABORTED -> "Installazione annullata."
                    PackageInstaller.STATUS_FAILURE_STORAGE -> "Spazio insufficiente sul telefono."
                    PackageInstaller.STATUS_FAILURE_CONFLICT, PackageInstaller.STATUS_FAILURE_INCOMPATIBLE ->
                        "Questa versione non può sostituire quella installata: va installata a mano."
                    else -> "Installazione non riuscita: ${intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "errore $status"}"
                })
            }
        }
    }

    private fun update(newState: State) {
        if (newState == state) return
        state = newState
        listeners.toList().forEach { it(newState) }
    }
}

/** Outcome of an update, and the first start of the new version (which brings the floating button back). */
class UpdateReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION_STATUS = "com.medicinled.controller.INSTALL_STATUS"
    }

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_STATUS -> AppUpdater.onInstallStatus(context, intent)
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                // Null when the new version was not installed by AppUpdater (e.g. adb or a downloaded APK).
                val overlayWasRunning = AppSettings.takeUpdating(context) ?: return
                Toast.makeText(context, "Medicine LED aggiornata alla versione ${BuildConfig.VERSION_NAME}", Toast.LENGTH_LONG).show()
                if (overlayWasRunning && Settings.canDrawOverlays(context)) {
                    context.startForegroundService(Intent(context, OverlayService::class.java))
                }
            }
        }
    }
}
