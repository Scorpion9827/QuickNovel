package com.lagradost.quicknovel.util

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.quicknovel.BookDownloader2Helper.checkWrite
import com.lagradost.quicknovel.BookDownloader2Helper.requestRW
import com.lagradost.quicknovel.DataStore
import com.lagradost.quicknovel.DataStore.getDefaultSharedPrefs
import com.lagradost.quicknovel.DataStore.getSharedPrefs
import com.lagradost.quicknovel.DataStore.mapper
import com.lagradost.quicknovel.ErrorLoadingException
import com.lagradost.quicknovel.FileHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.lang.System.currentTimeMillis
import java.text.SimpleDateFormat
import java.util.Date

object BackupUtils {
    // Kinda hack, but I couldn't think of a better way
    data class BackupVars(
        @JsonProperty("_Bool") val _Bool: Map<String, Boolean>?,
        @JsonProperty("_Int") val _Int: Map<String, Int>?,
        @JsonProperty("_String") val _String: Map<String, String>?,
        @JsonProperty("_Float") val _Float: Map<String, Float>?,
        @JsonProperty("_Long") val _Long: Map<String, Long>?,
        @JsonProperty("_StringSet") val _StringSet: Map<String, Set<String>?>?,
    )

    data class BackupFile(
        @JsonProperty("datastore") val datastore: BackupVars,
        @JsonProperty("settings") val settings: BackupVars
    )

    /** Writes every value in [map] and returns how many were written */
    private fun <T> Context.restoreMap(
        map: Map<String, T>?,
        isEditingAppSettings: Boolean = false
    ): Int {
        if (map.isNullOrEmpty()) return 0
        val editor = DataStore.editor(this, isEditingAppSettings)
        map.forEach {
            editor.setKeyRaw(it.key, it.value)
        }
        // commit, not apply: the app restarts right after a restore, and an async apply
        // could still be pending when the process is killed
        if (!editor.commit()) {
            throw ErrorLoadingException("Unable to save the restored data")
        }
        System.gc()
        return map.size
    }

    /**
     * Restores a backup and returns how many entries were written.
     *
     * The caller has to restart the app afterwards (see [restartApp]): the library, downloads and
     * other screens keep what they loaded at startup in memory, and recreating the activity alone
     * keeps those screens' view models, so the restored data would not show up.
     */
    suspend fun restoreFromUri(context: Context, uri: Uri): Result<Int> =
        withContext(Dispatchers.IO) {
            runCatching {
                val restoredValue =
                    context.contentResolver.openInputStream(uri)?.use { inputStream ->
                        mapper.readValue<BackupFile>(inputStream)
                    } ?: throw ErrorLoadingException("Unable to open the selected file")
                val restored = restore(
                    context,
                    restoredValue,
                    restoreSettings = true,
                    restoreDataStore = true
                )
                if (restored <= 0) {
                    throw ErrorLoadingException("The selected file has no backup data in it")
                }
                restored
            }
        }

    /** Restarts the app process so every screen reloads its data from storage */
    fun restartApp(context: Context) {
        val launchIntent =
            context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return
        val component = launchIntent.component ?: return
        val restartIntent = Intent.makeRestartActivityTask(component)
        context.startActivity(restartIntent)
        Runtime.getRuntime().exit(0)
    }

    suspend fun createBackupFile(context: Context, activity: Activity?): Result<String> =
        withContext(Dispatchers.Default) {
            runCatching {
                if (!context.checkWrite()) {
                    activity?.requestRW()
                    throw ErrorLoadingException()
                }
                val date = SimpleDateFormat("yyyy_MM_dd_HH_mm").format(Date(currentTimeMillis()))
                val displayName = "QN_Backup_${date}"

                val allData = context.getSharedPrefs().all
                val allSettings = context.getDefaultSharedPrefs().all

                val allDataSorted = BackupVars(
                    allData.filter { it.value is Boolean } as? Map<String, Boolean>,
                    allData.filter { it.value is Int } as? Map<String, Int>,
                    allData.filter { it.value is String } as? Map<String, String>,
                    allData.filter { it.value is Float } as? Map<String, Float>,
                    allData.filter { it.value is Long } as? Map<String, Long>,
                    allData.filter { it.value as? Set<String> != null } as? Map<String, Set<String>>
                )

                val allSettingsSorted = BackupVars(
                    allSettings.filter { it.value is Boolean } as? Map<String, Boolean>,
                    allSettings.filter { it.value is Int } as? Map<String, Int>,
                    allSettings.filter { it.value is String } as? Map<String, String>,
                    allSettings.filter { it.value is Float } as? Map<String, Float>,
                    allSettings.filter { it.value is Long } as? Map<String, Long>,
                    allSettings.filter { it.value as? Set<String> != null } as? Map<String, Set<String>>
                )

                val backupFile = BackupFile(
                    allDataSorted,
                    allSettingsSorted
                )

                val file = FileHelper.backup.createFile(context, displayName)
                    ?: throw ErrorLoadingException("Unable to create file")
                val stream = file.openOutputStream(append = false)
                    ?: throw ErrorLoadingException("Unable to create stream")

                stream.use { stream ->
                    mapper.writeValue(stream, backupFile)
                }
                file.absolutePath ?: file.uri.toString()
            }
        }

    /** Returns the number of entries written */
    fun restore(
        context: Context,
        backupFile: BackupFile,
        restoreSettings: Boolean,
        restoreDataStore: Boolean
    ): Int {
        var count = 0
        context.apply {
            if (restoreSettings) {
                count += restoreMap(backupFile.settings._Bool, true)
                count += restoreMap(backupFile.settings._Int, true)
                count += restoreMap(backupFile.settings._String, true)
                count += restoreMap(backupFile.settings._Float, true)
                count += restoreMap(backupFile.settings._Long, true)
                count += restoreMap(backupFile.settings._StringSet, true)
            }

            if (restoreDataStore) {
                count += restoreMap(backupFile.datastore._Bool)
                count += restoreMap(backupFile.datastore._Int)
                count += restoreMap(backupFile.datastore._String)
                count += restoreMap(backupFile.datastore._Float)
                count += restoreMap(backupFile.datastore._Long)
                count += restoreMap(backupFile.datastore._StringSet)
            }
        }
        return count
    }
}
