package com.medicinled.controller

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.text.format.DateFormat
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView

class MainActivity : Activity() {
    private companion object {
        const val REQUEST_NOTIFICATIONS = 1
    }

    private lateinit var host: EditText
    private lateinit var port: EditText
    private lateinit var username: EditText
    private lateinit var key: EditText
    private lateinit var status: TextView
    private lateinit var mqttStatus: TextView
    private lateinit var deviceStatus: TextView
    private lateinit var overlayButton: Button
    private lateinit var updateButton: Button
    private lateinit var libreEmail: EditText
    private lateinit var librePassword: EditText
    private lateinit var libreStatus: TextView
    private lateinit var panel: CommandPanel
    private lateinit var newVersionCard: LinearLayout
    private lateinit var newVersionTitle: TextView
    private lateinit var newVersionText: TextView
    private lateinit var installButton: Button
    private lateinit var checkButton: Button
    private lateinit var checkStatus: TextView

    private val listener: (MqttController.State) -> Unit = { render(it) }
    private val updateListener: (AppUpdater.State) -> Unit = { renderUpdate(it) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null && launchAsButton(intent)) return
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(20), dp(16), dp(24))
            setBackgroundColor(Color.rgb(247, 248, 250))
        }
        root.addView(TextView(this).apply { text = "Medicine LED"; textSize = 28f; setTextColor(Color.rgb(20, 33, 61)) })

        // Shown only while a newer version is available.
        newVersionCard = card(root)
        newVersionTitle = TextView(this).apply { textSize = 18f; setTypeface(typeface, Typeface.BOLD); setTextColor(Color.rgb(20, 33, 61)) }
        newVersionText = TextView(this).apply { textSize = 15f; setPadding(0, dp(6), 0, dp(6)); setTextColor(Color.DKGRAY) }
        installButton = Button(this).apply { setOnClickListener { installUpdate() } }
        newVersionCard.addView(newVersionTitle)
        newVersionCard.addView(newVersionText)
        newVersionCard.addView(installButton)

        val statusCard = card(root)
        mqttStatus = TextView(this).apply { textSize = 16f }
        deviceStatus = TextView(this).apply { textSize = 15f; setPadding(0, dp(6), 0, 0) }
        statusCard.addView(mqttStatus)
        statusCard.addView(deviceStatus)

        section(root, "Comandi")
        panel = CommandPanel(this)
        root.addView(panel)

        section(root, "Pulsante flottante")
        root.addView(TextView(this).apply {
            text = "Mostra i comandi sopra le altre app, ad esempio durante una videochiamata."
            textSize = 14f; setTextColor(Color.DKGRAY)
        })
        overlayButton = Button(this).apply { setOnClickListener { toggleOverlay() } }
        root.addView(overlayButton)

        section(root, "Connessione Adafruit IO")
        host = addField(root, "Broker", AppSettings.DEFAULT_HOST)
        port = addField(root, "Porta (8883 = TLS, 1883 = non cifrata)", AppSettings.DEFAULT_PORT.toString())
        username = addField(root, "Adafruit IO username", "")
        key = addField(root, "AIO Key", "", true)
        root.addView(Button(this).apply { text = "Salva e connetti"; setOnClickListener { saveSettings() } })
        status = TextView(this).apply { textSize = 15f; setPadding(0, dp(8), 0, 0) }
        root.addView(status)

        section(root, "Glicemia (LibreLinkUp)")
        root.addView(TextView(this).apply {
            text = "Mostra la glicemia del sensore FreeStyle Libre nel pannello. Usa un account LibreLinkUp (l'app per " +
                "chi segue il paziente) che il paziente ha invitato dall'app FreeStyle Libre: Menu > App connesse > LibreLinkUp. " +
                "Lascia vuoto per nascondere la glicemia."
            textSize = 14f; setTextColor(Color.DKGRAY)
        })
        libreEmail = addField(root, "Email LibreLinkUp", "")
        libreEmail.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
        librePassword = addField(root, "Password LibreLinkUp", "", true)
        root.addView(Button(this).apply { text = "Salva glicemia"; setOnClickListener { saveLibre() } })
        libreStatus = TextView(this).apply { textSize = 15f; setPadding(0, dp(8), 0, 0) }
        root.addView(libreStatus)
        root.addView(TextView(this).apply { text = "Durata del sensore"; setPadding(0, dp(12), 0, dp(2)) })
        val sensorChoice = RadioGroup(this)
        listOf(15 to "FreeStyle Libre 2 Plus (15 giorni)", 14 to "FreeStyle Libre 2 (14 giorni)").forEach { (days, label) ->
            sensorChoice.addView(RadioButton(this).apply {
                id = days; text = label; textSize = 15f
                isChecked = AppSettings.sensorDays(this@MainActivity) == days
            })
        }
        sensorChoice.setOnCheckedChangeListener { _, days ->
            AppSettings.setSensorDays(this, days)
            GlucoseMonitor.redraw()
        }
        root.addView(sensorChoice)

        section(root, "Firmware")
        root.addView(TextView(this).apply {
            text = "Scarica e installa l'ultima versione del firmware sul dispositivo, anche fuori casa."
            textSize = 14f; setTextColor(Color.DKGRAY)
        })
        updateButton = Button(this).apply { text = "Aggiorna firmware ESP32"; setOnClickListener { confirmFirmwareUpdate() } }
        root.addView(updateButton)

        section(root, "Aggiornamento app")
        root.addView(TextView(this).apply {
            text = "Versione installata: ${BuildConfig.VERSION_NAME}"
            textSize = 14f; setTextColor(Color.DKGRAY)
        })
        checkButton = Button(this).apply { text = "Cerca aggiornamenti"; setOnClickListener { AppUpdater.check() } }
        root.addView(checkButton)
        checkStatus = TextView(this).apply { textSize = 15f; setPadding(0, dp(8), 0, 0) }
        root.addView(checkStatus)

        val settings = AppSettings.load(this)
        host.setText(settings.host)
        port.setText(settings.port.toString())
        username.setText(settings.username)
        key.setText(settings.key)
        val libre = AppSettings.loadLibre(this)
        libreEmail.setText(libre.email)
        librePassword.setText(libre.password)
        if (!settings.isComplete) status.text = "Inserisci i dati di connessione."

        setContentView(ScrollView(this).apply { addView(root) })
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        launchAsButton(intent)
    }

    /**
     * Opening the app from the launcher shows only the floating button once it is set up.
     * The gear in the panel and the notification open this screen without ACTION_MAIN.
     */
    private fun launchAsButton(intent: Intent): Boolean {
        if (intent.action != Intent.ACTION_MAIN || !Settings.canDrawOverlays(this) || !AppSettings.load(this).isComplete) return false
        startForegroundService(Intent(this, OverlayService::class.java))
        finish()
        return true
    }

    override fun onStart() {
        super.onStart()
        MqttController.acquire(this)
        MqttController.addListener(listener)
        AppUpdater.addListener(updateListener)
        AppUpdater.checkIfDue()
    }

    override fun onResume() {
        super.onResume()
        updateOverlayButton()
    }

    override fun onStop() {
        AppUpdater.removeListener(updateListener)
        MqttController.removeListener(listener)
        MqttController.release()
        super.onStop()
    }

    private fun render(state: MqttController.State) {
        panel.render(state)
        updateButton.isEnabled = state.connection == MqttController.Connection.CONNECTED
        val (label, color) = CommandPanel.connectionLabel(state)
        mqttStatus.text = "MQTT / Adafruit IO: $label" + (state.connectionError?.let { "\n$it" } ?: "")
        mqttStatus.setTextColor(if (state.connection == MqttController.Connection.CONNECTED) Color.rgb(24, 121, 78) else color)
        deviceStatus.text = if (state.lastFeedbackAt == 0L) {
            "Dispositivo: nessuna risposta ricevuta finora"
        } else {
            "Dispositivo: ultima risposta alle ${DateFormat.getTimeFormat(this).format(state.lastFeedbackAt)} (${state.lastFeedback})"
        }
    }

    private fun confirmFirmwareUpdate() {
        AlertDialog.Builder(this)
            .setTitle("Aggiornare il firmware?")
            .setMessage("Il dispositivo scarica la nuova versione e si riavvia: i LED restano spenti per circa un minuto. Non togliere l'alimentazione durante l'aggiornamento.")
            .setNegativeButton("Annulla", null)
            .setPositiveButton("Aggiorna") { _, _ -> MqttController.requestFirmwareUpdate() }
            .show()
    }

    private fun renderUpdate(state: AppUpdater.State) {
        val idle = state.phase == AppUpdater.Phase.IDLE
        val color = if (state.isError) Color.rgb(198, 40, 40) else Color.DKGRAY
        checkButton.isEnabled = AppUpdater.isConfigured && idle
        checkStatus.text = if (AppUpdater.isConfigured) state.message else "Gli aggiornamenti automatici non sono attivi in questa versione."
        checkStatus.setTextColor(color)

        val release = state.release
        newVersionCard.visibility = if (release == null) View.GONE else View.VISIBLE
        if (release == null) return
        newVersionTitle.text = "Nuova versione ${release.versionName}"
        // Any message other than "version available" (which the title already says) replaces the description.
        newVersionText.text = if (state.isError || state.phase == AppUpdater.Phase.INSTALLING || state.confirming) state.message else
            listOf(release.notes, "L'app si chiude per qualche secondo. I LED e le impostazioni restano come sono.")
                .filter { it.isNotBlank() }.joinToString("\n")
        newVersionText.setTextColor(color)
        installButton.isEnabled = idle
        installButton.text = when (state.phase) {
            AppUpdater.Phase.DOWNLOADING -> "Scaricamento ${state.progress}%"
            AppUpdater.Phase.INSTALLING -> "Installazione…"
            else -> "Aggiorna app"
        }
    }

    private fun installUpdate() {
        if (packageManager.canRequestPackageInstalls()) {
            AppUpdater.install(this)
            return
        }
        // Asked once per phone. Android may close the app when the permission is given, so the user taps the button again.
        AlertDialog.Builder(this)
            .setTitle("Consenti gli aggiornamenti")
            .setMessage("Android chiede un permesso, solo la prima volta. Nella schermata che si apre attiva \"Consenti da questa origine\" per Medicine LED, poi torna qui e tocca di nuovo \"Aggiorna app\".")
            .setNegativeButton("Annulla", null)
            .setPositiveButton("Continua") { _, _ ->
                startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
            }
            .show()
    }

    private fun toggleOverlay() {
        if (OverlayService.isRunning) {
            startService(Intent(this, OverlayService::class.java).setAction(OverlayService.ACTION_STOP))
            overlayButton.postDelayed({ updateOverlayButton() }, 300)
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            status.text = "Consenti \"Mostra sopra altre app\" e poi torna qui."
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            return
        }
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATIONS)
            return
        }
        startOverlay()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        // The notification is only informative; start the overlay either way.
        if (requestCode == REQUEST_NOTIFICATIONS) startOverlay()
    }

    private fun startOverlay() {
        startForegroundService(Intent(this, OverlayService::class.java))
        overlayButton.postDelayed({ updateOverlayButton() }, 300)
    }

    private fun updateOverlayButton() {
        overlayButton.text = if (OverlayService.isRunning) "Nascondi pulsante flottante" else "Mostra pulsante flottante"
    }

    private fun card(parent: LinearLayout) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(Color.WHITE, 16)
        setPadding(dp(16), dp(14), dp(16), dp(14))
        parent.addView(this, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(16)
        })
    }

    private fun section(parent: LinearLayout, title: String) {
        parent.addView(TextView(this).apply {
            text = title; textSize = 18f; setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.rgb(20, 33, 61)); setPadding(0, dp(24), 0, dp(8))
        })
    }

    private fun addField(parent: LinearLayout, label: String, hintText: String, secret: Boolean = false): EditText {
        parent.addView(TextView(this).apply { text = label; setPadding(0, dp(8), 0, dp(2)) })
        val field = EditText(this).apply {
            hint = hintText; setSingleLine(true)
            if (secret) inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        parent.addView(field, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        return field
    }

    private fun saveSettings() {
        val p = port.text.toString().toIntOrNull()
        val connection = AppSettings.Connection(host.text.toString().trim(), p ?: -1, username.text.toString().trim(), key.text.toString().trim())
        if (!connection.isComplete) {
            status.text = "Controlla broker, porta, username e AIO Key."; return
        }
        AppSettings.save(this, connection)
        status.text = "Impostazioni salvate su questo telefono." +
            if (connection.port == 8883 || connection.port == 443) "" else
                "\nAttenzione: connessione non cifrata, la chiave AIO viaggia in chiaro. Usa la porta 8883."
        MqttController.reconnect()
    }

    private fun saveLibre() {
        val libre = AppSettings.Libre(libreEmail.text.toString().trim(), librePassword.text.toString())
        if (libre.email.isBlank() != libre.password.isBlank()) {
            libreStatus.text = "Inserisci sia l'email sia la password (oppure svuota entrambe)."; return
        }
        AppSettings.saveLibre(this, libre)
        libreStatus.text = if (libre.isComplete) "Salvato. La glicemia compare in cima al pannello \"Farmaci\"." else "Glicemia disattivata."
        GlucoseMonitor.settingsChanged(this)
    }
}
