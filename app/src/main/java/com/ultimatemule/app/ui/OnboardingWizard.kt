package com.ultimatemule.app.ui

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.provider.Settings
import java.io.File

class OnboardingWizard(private val activity: Activity) {

    private var isWizardDialogShowing = false

    fun checkAndRunNextStep() {
        if (isWizardDialogShowing || activity.isFinishing || activity.isDestroyed) return

        val prefs = activity.getSharedPreferences("UltimateMulePrefs", Context.MODE_PRIVATE)

        // Se l'utente ha scelto di rimandare i permessi per questa sessione, lasciamolo entrare nell'app
        if (prefs.getBoolean("wizard_skipped_for_now", false)) return

        // PASSO 1: Accesso completo a tutti i file (Android 11 - Android 16+)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val hasFileAccess = try {
                Environment.isExternalStorageManager()
            } catch (_: Throwable) {
                false
            }

            if (!hasFileAccess && !prefs.getBoolean("wizard_file_prompted", false)) {
                isWizardDialogShowing = true
                AlertDialog.Builder(activity)
                    .setTitle("Passo 1 di 3: Sblocco Memoria")
                    .setMessage("Benvenuto in UltimateMule.\nConcedi l'accesso ai file per salvare e leggere liberamente le cartelle Incoming, Temp e Config nella memoria interna.")
                    .setCancelable(true)
                    .setPositiveButton("SBLOCCA ORA") { _, _ ->
                        isWizardDialogShowing = false
                        prefs.edit().putBoolean("wizard_file_prompted", true).apply()
                        requestAllFilesAccess(activity)
                    }
                    .setNegativeButton("DOPO") { _, _ ->
                        isWizardDialogShowing = false
                        prefs.edit().putBoolean("wizard_file_prompted", true).apply()
                        checkAndRunNextStep()
                    }
                    .setOnCancelListener {
                        isWizardDialogShowing = false
                    }
                    .show()
                return
            }
        } else {
            if (activity.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                activity.requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE, Manifest.permission.READ_EXTERNAL_STORAGE), 100)
                return
            }
        }

        // PASSO 2: Scelta e creazione della cartella Incoming / Temp / Config
        if (!prefs.getBoolean("wizard_folder_configured", false)) {
            isWizardDialogShowing = true
            val defaultPath = try {
                File(Environment.getExternalStorageDirectory(), "UltimateMule").absolutePath
            } catch (_: Throwable) {
                File(activity.filesDir, "UltimateMule").absolutePath
            }

            val input = UiComponents.styledEditText(
                activity,
                prefs.getString("custom_download_path", defaultPath) ?: defaultPath
            )

            AlertDialog.Builder(activity)
                .setTitle("Passo 2 di 3: Cartella di Salvataggio")
                .setMessage("Conferma o personalizza il percorso dove creare le cartelle di UltimateMule:")
                .setView(input)
                .setCancelable(true)
                .setPositiveButton("CONFERMA") { _, _ ->
                    val chosen = input.text.toString().trim().ifEmpty { defaultPath }
                    prefs.edit()
                        .putString("custom_download_path", chosen)
                        .putBoolean("wizard_folder_configured", true)
                        .apply()
                    try {
                        UiComponents.verifyAndCreateFolders(activity, chosen)
                    } catch (_: Throwable) {}
                    isWizardDialogShowing = false
                    checkAndRunNextStep()
                }
                .setNegativeButton("PREDEFINITA") { _, _ ->
                    prefs.edit()
                        .putString("custom_download_path", defaultPath)
                        .putBoolean("wizard_folder_configured", true)
                        .apply()
                    isWizardDialogShowing = false
                    checkAndRunNextStep()
                }
                .setOnCancelListener {
                    isWizardDialogShowing = false
                }
                .show()
            return
        }

        // PASSO 3: Sblocco Batteria (Opzionale)
        try {
            val pm = activity.getSystemService(Context.POWER_SERVICE) as? PowerManager
            val isIgnoringBattery = pm?.isIgnoringBatteryOptimizations(activity.packageName) ?: true
            if (!isIgnoringBattery && !prefs.getBoolean("wizard_battery_prompted", false)) {
                isWizardDialogShowing = true
                AlertDialog.Builder(activity)
                    .setTitle("Passo 3 di 3: Ottimizzazione Batteria")
                    .setMessage("Per mantenere attivi i download e la rete KAD a schermo spento, consenti l'esecuzione in background.")
                    .setCancelable(true)
                    .setPositiveButton("SBLOCCA") { _, _ ->
                        prefs.edit().putBoolean("wizard_battery_prompted", true).apply()
                        isWizardDialogShowing = false
                        requestDisableBatteryOptimization(activity)
                    }
                    .setNegativeButton("IGNORA") { _, _ ->
                        prefs.edit().putBoolean("wizard_battery_prompted", true).apply()
                        isWizardDialogShowing = false
                        checkAndRunNextStep()
                    }
                    .setOnCancelListener {
                        isWizardDialogShowing = false
                    }
                    .show()
                return
            }
        } catch (_: Throwable) {}

        // PASSO 4: Permesso Notifiche (Android 13+)
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                if (activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
                    !prefs.getBoolean("wizard_notif_prompted", false)
                ) {
                    prefs.edit().putBoolean("wizard_notif_prompted", true).apply()
                    activity.requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
                }
            } catch (_: Throwable) {}
        }
    }

    companion object {
        fun requestAllFilesAccess(activity: Activity) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    try {
                        val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                            data = Uri.parse("package:${activity.packageName}")
                        }
                        activity.startActivity(intent)
                    } catch (_: Throwable) {
                        activity.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                    }
                }
            } catch (_: Throwable) {}
        }

        fun requestDisableBatteryOptimization(activity: Activity) {
            try {
                val pm = activity.getSystemService(Context.POWER_SERVICE) as? PowerManager
                if (pm != null && !pm.isIgnoringBatteryOptimizations(activity.packageName)) {
                    val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                        data = Uri.parse("package:${activity.packageName}")
                    }
                    activity.startActivity(intent)
                }
            } catch (_: Throwable) {
                try {
                    activity.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                } catch (_: Throwable) {}
            }
        }
    }
}
