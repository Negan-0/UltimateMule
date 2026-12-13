package com.ultimatemule.app.ui

import android.app.AlertDialog
import android.graphics.Color
import android.graphics.Typeface
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.ultimatemule.app.MainActivity
import java.io.File

object ArchiveScreenBuilder {

    lateinit var archiveListContainer: LinearLayout

    fun build(activity: MainActivity): LinearLayout {
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL

            addView(UiComponents.sectionTitle(activity, "Archivio File Completati (Incoming) e Temp"))

            addView(UiComponents.compactButton(activity, "AGGIORNA ELENCO FILE", "#2563EB") {
                refreshFiles(activity)
            })

            archiveListContainer = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, 10, 0, 0)
            }
            addView(archiveListContainer)

            refreshFiles(activity)
        }
    }

    fun refreshFiles(activity: MainActivity) {
        if (!::archiveListContainer.isInitialized) return
        archiveListContainer.removeAllViews()

        val base = File(UiComponents.getBaseMulePath(activity))
        val incomingFiles = File(base, "Incoming")
            .walkTopDown()
            .filter { it.isFile }
            .sortedByDescending { it.lastModified() }
            .toList()

        val tempFiles = File(base, "Temp")
            .walkTopDown()
            .filter { it.isFile }
            .sortedByDescending { it.lastModified() }
            .toList()

        if (incomingFiles.isEmpty() && tempFiles.isEmpty()) {
            archiveListContainer.addView(
                UiComponents.infoLabel(activity, "Nessun file presente in Incoming o Temp.")
            )
            return
        }

        if (incomingFiles.isNotEmpty()) {
            archiveListContainer.addView(
                TextView(activity).apply {
                    text = "FILE COMPLETATI (${incomingFiles.size})"
                    textSize = 12f
                    setTextColor(Color.parseColor("#4ADE80"))
                    setTypeface(null, Typeface.BOLD)
                    setPadding(0, 6, 0, 8)
                }
            )
            incomingFiles.forEach { file ->
                archiveListContainer.addView(createFileCard(activity, file, isTemp = false))
            }
        }

        if (tempFiles.isNotEmpty()) {
            archiveListContainer.addView(
                TextView(activity).apply {
                    text = "INCOMPLETI IN TEMP (${tempFiles.size})"
                    textSize = 12f
                    setTextColor(Color.parseColor("#38BDF8"))
                    setTypeface(null, Typeface.BOLD)
                    setPadding(0, 14, 0, 8)
                }
            )
            tempFiles.forEach { file ->
                archiveListContainer.addView(createFileCard(activity, file, isTemp = true))
            }
        }
    }

    private fun createFileCard(activity: MainActivity, file: File, isTemp: Boolean): LinearLayout {
        val statusBadge = if (isTemp) "TEMP (.PART)" else "INCOMING"
        val ext = file.extension.uppercase().ifBlank { "FILE" }

        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#1C212B"))
            setPadding(20, 16, 20, 16)
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.setMargins(0, 0, 0, 12)
            layoutParams = lp

            addView(TextView(activity).apply {
                text = "[$ext]  ${file.name}"
                textSize = 13f
                setTextColor(Color.WHITE)
                setTypeface(null, Typeface.BOLD)
            })

            addView(TextView(activity).apply {
                text = "$statusBadge  |  ${file.length() / 1024} KB"
                textSize = 11f
                setTextColor(Color.parseColor("#9CA3AF"))
                setPadding(0, 4, 0, 8)
            })

            val btnRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
            }

            if (isTemp) {
                if (file.length() > 0L) {
                    btnRow.addView(UiComponents.compactRowButton(activity, "ANTEPRIMA VLC", "#0284C7", 1f) {
                        UiComponents.openFullscreenVlcDialog(activity, activity.vlcManager, file)
                    })
                }
            } else {
                btnRow.addView(UiComponents.compactRowButton(activity, "APRI", "#16A34A", 1f) {
                    UiComponents.openFileDirectly(activity, activity.vlcManager, file)
                })
            }

            btnRow.addView(UiComponents.compactRowButton(activity, "ELIMINA", "#991B1B", 1f) {
                confirmAndDeleteFile(activity, file)
            })

            addView(btnRow)
        }
    }

    private fun confirmAndDeleteFile(activity: MainActivity, file: File) {
        AlertDialog.Builder(activity)
            .setTitle("Elimina File")
            .setMessage("Eliminare definitivamente:\n${file.name}?")
            .setPositiveButton("ELIMINA") { _, _ ->
                activity.vlcManager.stopAndDetach()
                if (file.delete()) Toast.makeText(activity, "Eliminato", Toast.LENGTH_SHORT).show()
                refreshFiles(activity)
            }
            .setNegativeButton("Annulla", null)
            .show()
    }
}
