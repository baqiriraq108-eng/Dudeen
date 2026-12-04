package com.example.data.notebook

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import com.example.data.local.WordHistoryEntity
import com.example.util.ExportSharingManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

data class BackupFolder(
    val uriString: String,
    val displayName: String,
    val isPrimary: Boolean = false,
    val isReachable: Boolean = true,
    val lastBackupTimestamp: Long = 0L,
    val lastErrorMessage: String? = null
) {
    val uri: Uri get() = Uri.parse(uriString)
}

data class BackupResult(
    val totalWritten: Int,
    val successfulFolders: Int,
    val totalFolders: Int
)

/**
 * Manages multiple backup folders for all notebooks as JSON files.
 * Provides automatic mirror backups on notebook modifications and manual "Jetzt sichern".
 */
class NotebookBackupManager(
    private val context: Context,
    private val notebookRepository: NotebookRepository
) {
    companion object {
        private const val TAG = "NotebookBackupManager"
        private const val PREFS_NAME = "notebook_backup_folders_prefs"
        private const val KEY_FOLDERS_JSON = "registered_backup_folders_json"

        fun formatBackupTimestamp(timestamp: Long, appLanguage: String = "de"): String {
            if (timestamp <= 0L) {
                return when (appLanguage.lowercase().trim()) {
                    "en" -> "Not backed up yet"
                    "ar" -> "لم يتم النسخ الاحتياطي بعد"
                    else -> "Noch nicht gesichert"
                }
            }
            val sdf = SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.GERMAN)
            val dateStr = sdf.format(Date(timestamp))
            return when (appLanguage.lowercase().trim()) {
                "en" -> "Last backed up: $dateStr"
                "ar" -> "آخر نسخ احتياطي: $dateStr"
                else -> "Zuletzt gesichert: $dateStr"
            }
        }

        fun shortenPathMiddle(path: String, maxLength: Int = 30): String {
            val clean = path.trim()
            if (clean.length <= maxLength) return clean
            val partLen = (maxLength - 3) / 2
            return clean.take(partLen) + "..." + clean.takeLast(partLen)
        }
    }

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _backupFolders = MutableStateFlow<List<BackupFolder>>(emptyList())
    val backupFolders: StateFlow<List<BackupFolder>> = _backupFolders.asStateFlow()

    private val _isBackingUp = MutableStateFlow(false)
    val isBackingUp: StateFlow<Boolean> = _isBackingUp.asStateFlow()

    private val notebookDebounceJobs = ConcurrentHashMap<String, Job>()
    private var allBackupDebounceJob: Job? = null

    init {
        loadFoldersFromPrefs()
    }

    private fun loadFoldersFromPrefs() {
        val rawJson = prefs.getString(KEY_FOLDERS_JSON, null)
        if (rawJson.isNullOrBlank()) {
            _backupFolders.value = emptyList()
            return
        }
        try {
            val jsonArray = JSONArray(rawJson)
            val list = mutableListOf<BackupFolder>()
            for (i in 0 until jsonArray.length()) {
                val obj = jsonArray.getJSONObject(i)
                val uriStr = obj.optString("uriString")
                if (uriStr.isNotBlank()) {
                    list.add(
                        BackupFolder(
                            uriString = uriStr,
                            displayName = obj.optString("displayName", "Backup-Ordner"),
                            isPrimary = obj.optBoolean("isPrimary", false),
                            isReachable = obj.optBoolean("isReachable", true),
                            lastBackupTimestamp = obj.optLong("lastBackupTimestamp", 0L),
                            lastErrorMessage = if (obj.has("lastErrorMessage")) obj.optString("lastErrorMessage") else null
                        )
                    )
                }
            }
            _backupFolders.value = list
        } catch (e: Exception) {
            Log.e(TAG, "Failed to load backup folders from prefs", e)
            _backupFolders.value = emptyList()
        }
    }

    private fun saveFoldersToPrefs(folders: List<BackupFolder>) {
        try {
            val jsonArray = JSONArray()
            folders.forEach { f ->
                val obj = JSONObject().apply {
                    put("uriString", f.uriString)
                    put("displayName", f.displayName)
                    put("isPrimary", f.isPrimary)
                    put("isReachable", f.isReachable)
                    put("lastBackupTimestamp", f.lastBackupTimestamp)
                    if (f.lastErrorMessage != null) put("lastErrorMessage", f.lastErrorMessage)
                }
                jsonArray.put(obj)
            }
            prefs.edit().putString(KEY_FOLDERS_JSON, jsonArray.toString()).apply()
            _backupFolders.value = folders
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save backup folders to prefs", e)
        }
    }

    /**
     * Resolves a clean, user-friendly display name from a Document tree URI.
     */
    fun resolveFolderDisplayName(uri: Uri): String {
        val docFile = try {
            DocumentFile.fromTreeUri(context, uri)
        } catch (e: Exception) {
            null
        }

        val treeDocId = try {
            DocumentsContract.getTreeDocumentId(uri)
        } catch (e: Exception) {
            null
        }

        return when {
            treeDocId != null && treeDocId.contains(":") -> {
                val parts = treeDocId.split(":", limit = 2)
                val volume = if (parts[0].equals("primary", ignoreCase = true)) "" else "/${parts[0]}"
                val subPath = parts[1].trimStart('/')
                val result = if (volume.isEmpty()) "/$subPath" else "$volume/$subPath"
                result.ifBlank { docFile?.name?.let { "/$it" } ?: "/Backup" }
            }
            !docFile?.name.isNullOrBlank() -> "/${docFile!!.name}"
            else -> uri.lastPathSegment?.let { "/$it" } ?: "/Backup"
        }
    }

    /**
     * Adds a new backup folder, takes persistable URI permissions, and immediately triggers an initial backup.
     */
    suspend fun addFolder(uri: Uri): BackupFolder = withContext(Dispatchers.IO) {
        val uriStr = uri.toString()

        // Take persistent read/write permissions
        try {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            context.contentResolver.takePersistableUriPermission(uri, flags)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to take persistable URI permission for $uri", e)
        }

        val resolvedName = resolveFolderDisplayName(uri)
        val currentList = _backupFolders.value.toMutableList()

        // Check if already registered
        val existingIndex = currentList.indexOfFirst { it.uriString == uriStr }
        val newFolder = if (existingIndex >= 0) {
            val existing = currentList[existingIndex]
            existing.copy(displayName = resolvedName, isReachable = true)
        } else {
            BackupFolder(
                uriString = uriStr,
                displayName = resolvedName,
                isPrimary = false,
                isReachable = true,
                lastBackupTimestamp = 0L
            )
        }

        if (existingIndex >= 0) {
            currentList[existingIndex] = newFolder
        } else {
            currentList.add(newFolder)
        }

        saveFoldersToPrefs(currentList)

        // Perform initial backup of all notebooks to this new folder and internal System_Backups
        backupFolderInternal(newFolder)
        _backupFolders.value.find { it.uriString == uriStr } ?: newFolder
    }

    /**
     * Designates a specific folder as the Primary storage location (Fresh Baseline Rule).
     * All other locations become backup locations.
     *
     * Rules enforced at the exact moment of switch:
     * 1. No Retroactive Deletions: Past bulk deletions ("Clear All") or state differences from the
     *    previous Primary Storage NEVER overwrite or delete items from the newly promoted Primary folder.
     * 2. Clean Baseline: The promoted folder's current contents immediately become the clean baseline
     *    for both the new Primary Storage (including local Primary storage) and the corresponding
     *    Backup Storages (including the previous Primary folder, which is now a Backup folder).
     */
    fun setPrimaryFolder(uriString: String) {
        val currentList = _backupFolders.value
        val updated = currentList.map { folder ->
            folder.copy(isPrimary = (folder.uriString == uriString))
        }
        saveFoldersToPrefs(updated)

        val newPrimary = updated.find { it.isPrimary } ?: return
        if (!isFolderReachable(newPrimary)) return

        val allNotebooks = notebookRepository.listAllNotebooks()
        val updatedFolders = updated.toMutableList()
        var foldersChanged = false

        for (nb in allNotebooks) {
            try {
                val fileName = ExportSharingManager.buildNotebookFileName(nb.name, defaultName = "Notizbuch")
                val promotedWords = readNotebookWordsFromFolder(newPrimary, fileName)

                val baselineWords = if (promotedWords != null) {
                    // The promoted backup has an existing record: use its exact contents as the clean baseline!
                    notebookRepository.saveNotebookHistoryLocalOnly(nb.id, promotedWords)
                    // Ensure standardized Notebooks/Notebook_<Name>.json is up to date in newPrimary
                    val primaryJson = notebookRepository.buildNotebookJsonString(nb.id, promotedWords)
                    writeNotebookJsonToFolder(newPrimary, fileName, primaryJson)
                    promotedWords
                } else {
                    // File does not exist yet in the newly designated primary folder: initialize from local primary
                    val localWords = notebookRepository.loadNotebookHistoryLocalOnly(nb.id)
                    val primaryJson = notebookRepository.buildNotebookJsonString(nb.id, localWords)
                    writeNotebookJsonToFolder(newPrimary, fileName, primaryJson)
                    localWords
                }

                // Sync baseline cumulatively into Internal System Backup
                notebookRepository.saveSystemBackupHistory(nb.id, baselineWords)

                // Sync baseline cumulatively into all other Backup folders (including the old Primary folder)
                for (i in updatedFolders.indices) {
                    val folder = updatedFolders[i]
                    if (folder.isPrimary) {
                        updatedFolders[i] = folder.copy(
                            isReachable = true,
                            lastBackupTimestamp = System.currentTimeMillis(),
                            lastErrorMessage = null
                        )
                        foldersChanged = true
                        continue
                    }
                    if (!isFolderReachable(folder)) continue
                    val backupJson = notebookRepository.buildNotebookJsonString(nb.id, baselineWords)
                    if (writeNotebookJsonToFolder(folder, fileName, backupJson)) {
                        updatedFolders[i] = folder.copy(
                            isReachable = true,
                            lastBackupTimestamp = System.currentTimeMillis(),
                            lastErrorMessage = null
                        )
                        foldersChanged = true
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Error promoting baseline for notebook ${nb.name}: ${e.message}")
            }
        }

        if (foldersChanged) {
            saveFoldersToPrefs(updatedFolders)
        }
    }

    /**
     * Unregisters a backup folder and releases persistable URI permissions.
     */
    fun removeFolder(uriString: String) {
        try {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            context.contentResolver.releasePersistableUriPermission(Uri.parse(uriString), flags)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to release persistable URI permission for $uriString", e)
        }

        val updated = _backupFolders.value.filterNot { it.uriString == uriString }
        saveFoldersToPrefs(updated)
    }

    /**
     * Schedules a debounced backup for a specific notebook.
     * Called whenever a notebook is modified (word added/deleted/edited, settings changed, etc.).
     */
    fun scheduleBackup(notebookId: String) {
        if (notebookRepository.isPlaceholderId(notebookId)) return
        if (_backupFolders.value.isEmpty()) return
        notebookDebounceJobs[notebookId]?.cancel()
        notebookDebounceJobs[notebookId] = scope.launch {
            delay(400) // Debounce rapid keystrokes/imports
            backupSingleNotebookInternal(notebookId)
        }
    }

    /**
     * Immediately writes/merges a single notebook to all registered Primary and Backup folders
     * without waiting for the 400ms debounce delay.
     */
    fun backupSingleNotebookNow(notebookId: String) {
        if (notebookRepository.isPlaceholderId(notebookId)) return
        if (_backupFolders.value.isEmpty()) return
        notebookDebounceJobs[notebookId]?.cancel()
        try {
            backupSingleNotebookInternal(notebookId)
        } catch (e: Exception) {
            Log.w(TAG, "Error in immediate single-notebook backup for $notebookId: ${e.message}")
        }
    }

    /**
     * Schedules a debounced backup for all notebooks.
     */
    fun scheduleAllBackup() {
        if (_backupFolders.value.isEmpty()) return
        if (!notebookRepository.hasSavedNotebooks()) return
        allBackupDebounceJob?.cancel()
        allBackupDebounceJob = scope.launch {
            delay(500)
            backupAllNotebooksInternal()
        }
    }

    private fun isBackupFileSafeToRemoveOrOverwrite(
        rawJsonText: String?,
        fileName: String,
        targetNotebookId: String?,
        activeNotebooks: List<Notebook>
    ): Boolean {
        if (!rawJsonText.isNullOrBlank()) {
            val trimmed = rawJsonText.trim()
            if (trimmed.startsWith("{")) {
                val storedId = runCatching { JSONObject(trimmed).optString("notebook_id").trim() }.getOrDefault("")
                if (storedId.isNotBlank() && !targetNotebookId.isNullOrBlank() && storedId != targetNotebookId) {
                    return false
                }
            }
        }
        val otherUsesName = activeNotebooks.any { nb ->
            nb.id != targetNotebookId && (
                ExportSharingManager.buildNotebookFileName(nb.name, defaultName = "Notizbuch").equals(fileName, ignoreCase = true) ||
                    "${ExportSharingManager.sanitizeFileName(nb.name, defaultName = "Notizbuch")}.json".equals(fileName, ignoreCase = true)
                )
        }
        return !otherUsesName
    }

    /**
     * Handles notebook renaming: preserves cumulative backup entries from the old file in each backup folder,
     * writes the new file, and removes the old JSON file only if it belongs to [newNotebookId].
     */
    fun onNotebookRenamed(oldName: String, newNotebookId: String) {
        if (notebookRepository.isPlaceholderId(newNotebookId)) return
        scope.launch {
            val cleanOld = ExportSharingManager.stripNotebookPrefix(oldName)
            val safeOld = ExportSharingManager.sanitizeFileName(cleanOld, defaultName = "Notizbuch")
            val oldLegacyFileName = "$safeOld.json"
            val oldPrefixedFileName = ExportSharingManager.buildNotebookFileName(cleanOld, defaultName = "Notizbuch")
            val activeNotebooks = notebookRepository.listAllNotebooks()
            val nb = activeNotebooks.find { it.id == newNotebookId } ?: return@launch
            val newFileName = ExportSharingManager.buildNotebookFileName(nb.name, defaultName = "Notizbuch")
            val primaryWords = notebookRepository.loadNotebookHistory(newNotebookId)
            val folders = _backupFolders.value

            for (folder in folders) {
                try {
                    // Read existing backup words from the old file before deleting it so backup-only entries are preserved
                    if (!folder.isPrimary && isFolderReachable(folder)) {
                        val oldDoc = notebookDocument(folder, oldPrefixedFileName, false)
                        val oldRaw = oldDoc?.let { doc ->
                            runCatching {
                                context.contentResolver.openInputStream(doc.uri)?.bufferedReader()?.use { it.readText() }
                            }.getOrNull()
                        }
                        val existingOldWords = if (oldRaw != null && isBackupFileSafeToRemoveOrOverwrite(oldRaw, oldPrefixedFileName, newNotebookId, activeNotebooks)) {
                            runCatching { parseWordsFromNotebookOrHistoryJson(oldRaw) }.getOrDefault(emptyList())
                        } else {
                            emptyList()
                        }
                        val mergedWords = notebookRepository.mergeItemsCumulatively(existingOldWords, primaryWords)
                        val jsonToWrite = notebookRepository.buildNotebookJsonString(newNotebookId, mergedWords)
                        writeNotebookJsonToFolder(folder, newFileName, jsonToWrite)
                    }

                    if (folder.uri.scheme == "file") {
                        val dir = java.io.File(folder.uri.path ?: continue)
                        if (dir.exists() && dir.canWrite()) {
                            val nbSub = java.io.File(dir, ExportSharingManager.SUBFOLDER_NOTEBOOKS)
                            if (!oldPrefixedFileName.equals(newFileName, ignoreCase = true)) {
                                listOf(java.io.File(nbSub, oldPrefixedFileName), java.io.File(dir, oldPrefixedFileName)).forEach { candidate ->
                                    if (candidate.exists() && candidate.isFile) {
                                        val txt = runCatching { candidate.readText(Charsets.UTF_8) }.getOrNull()
                                        if (isBackupFileSafeToRemoveOrOverwrite(txt, candidate.name, newNotebookId, activeNotebooks)) {
                                            candidate.delete()
                                        }
                                    }
                                }
                            }
                            if (!oldLegacyFileName.equals(newFileName, ignoreCase = true)) {
                                listOf(java.io.File(nbSub, oldLegacyFileName), java.io.File(dir, oldLegacyFileName)).forEach { candidate ->
                                    if (candidate.exists() && candidate.isFile) {
                                        val txt = runCatching { candidate.readText(Charsets.UTF_8) }.getOrNull()
                                        if (isBackupFileSafeToRemoveOrOverwrite(txt, candidate.name, newNotebookId, activeNotebooks)) {
                                            candidate.delete()
                                        }
                                    }
                                }
                            }
                        }
                    } else {
                        val docDir = DocumentFile.fromTreeUri(context, folder.uri)
                        if (docDir != null && docDir.exists() && docDir.canWrite()) {
                            val nbSub = docDir.findFile(ExportSharingManager.SUBFOLDER_NOTEBOOKS)
                            if (!oldPrefixedFileName.equals(newFileName, ignoreCase = true)) {
                                listOfNotNull(nbSub?.findFile(oldPrefixedFileName), docDir.findFile(oldPrefixedFileName)).forEach { candidate ->
                                    val txt = runCatching { context.contentResolver.openInputStream(candidate.uri)?.bufferedReader()?.use { it.readText() } }.getOrNull()
                                    if (isBackupFileSafeToRemoveOrOverwrite(txt, oldPrefixedFileName, newNotebookId, activeNotebooks)) {
                                        candidate.delete()
                                    }
                                }
                            }
                            if (!oldLegacyFileName.equals(newFileName, ignoreCase = true)) {
                                listOfNotNull(nbSub?.findFile(oldLegacyFileName), docDir.findFile(oldLegacyFileName)).forEach { candidate ->
                                    val txt = runCatching { context.contentResolver.openInputStream(candidate.uri)?.bufferedReader()?.use { it.readText() } }.getOrNull()
                                    if (isBackupFileSafeToRemoveOrOverwrite(txt, oldLegacyFileName, newNotebookId, activeNotebooks)) {
                                        candidate.delete()
                                    }
                                }
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Error cleaning up renamed notebook in ${folder.displayName}", e)
                }
            }
            backupSingleNotebookInternal(newNotebookId)
        }
    }

    /**
     * Handles notebook deletion: removes the corresponding JSON file from all reachable backup folders
     * only if owned by [deletedNotebookId] and not shared by another active notebook.
     */
    fun onNotebookDeleted(deletedNotebookName: String, deletedNotebookId: String? = null) {
        val cleanDeleted = ExportSharingManager.stripNotebookPrefix(deletedNotebookName)
        val safeName = ExportSharingManager.sanitizeFileName(cleanDeleted, defaultName = "Notizbuch")
        val legacyFileName = "$safeName.json"
        val prefixedFileName = ExportSharingManager.buildNotebookFileName(cleanDeleted, defaultName = "Notizbuch")
        val activeNotebooks = notebookRepository.listAllNotebooks().filterNot { it.id == deletedNotebookId }
        val folders = _backupFolders.value

        for (folder in folders) {
            try {
                if (folder.uri.scheme == "file") {
                    val dir = java.io.File(folder.uri.path ?: continue)
                    if (dir.exists() && dir.canWrite()) {
                        val nbSub = java.io.File(dir, ExportSharingManager.SUBFOLDER_NOTEBOOKS)
                        listOf(
                            java.io.File(nbSub, prefixedFileName),
                            java.io.File(nbSub, legacyFileName),
                            java.io.File(dir, prefixedFileName),
                            java.io.File(dir, legacyFileName)
                        ).forEach { target ->
                            if (target.exists() && target.isFile) {
                                val txt = runCatching { target.readText(Charsets.UTF_8) }.getOrNull()
                                if (isBackupFileSafeToRemoveOrOverwrite(txt, target.name, deletedNotebookId, activeNotebooks)) {
                                    target.delete()
                                }
                            }
                        }
                    }
                } else {
                    val docDir = DocumentFile.fromTreeUri(context, folder.uri)
                    if (docDir != null && docDir.exists() && docDir.canWrite()) {
                        val nbSub = docDir.findFile(ExportSharingManager.SUBFOLDER_NOTEBOOKS)
                        listOfNotNull(
                            nbSub?.findFile(prefixedFileName),
                            nbSub?.findFile(legacyFileName),
                            docDir.findFile(prefixedFileName),
                            docDir.findFile(legacyFileName)
                        ).forEach { doc ->
                            val txt = runCatching { context.contentResolver.openInputStream(doc.uri)?.bufferedReader()?.use { it.readText() } }.getOrNull()
                            if (isBackupFileSafeToRemoveOrOverwrite(txt, doc.name ?: prefixedFileName, deletedNotebookId, activeNotebooks)) {
                                doc.delete()
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Error deleting file in ${folder.displayName}", e)
            }
        }
    }

    /**
     * Manually triggers an immediate backup to all registered folders ("Jetzt sichern").
     */
    suspend fun backupAllNotebooks(): BackupResult = withContext(Dispatchers.IO) {
        _isBackingUp.value = true
        try {
            backupAllNotebooksInternal(replay = true)
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Log.e(TAG, "Could not synchronize notebooks", e)
            BackupResult(-1, 0, _backupFolders.value.size)
        } finally {
            _isBackingUp.value = false
        }
    }

    /**
     * Resolves a DocumentFile from a tree URI or a file URI.
     */
    fun getDocumentDir(context: Context, uri: Uri): DocumentFile? {
        return try {
            if (uri.scheme == "file") {
                val path = uri.path ?: return null
                val file = java.io.File(path)
                if (!file.exists()) file.mkdirs()
                DocumentFile.fromFile(file)
            } else {
                DocumentFile.fromTreeUri(context, uri)
            }
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Checks if a registered folder is currently accessible and writable.
     */
    fun isFolderReachable(folder: BackupFolder): Boolean {
        return try {
            if (folder.uri.scheme == "file") {
                val path = folder.uri.path ?: return false
                val file = java.io.File(path)
                file.exists() && file.canWrite()
            } else {
                val docDir = DocumentFile.fromTreeUri(context, folder.uri)
                docDir != null && docDir.exists() && docDir.canWrite()
            }
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Parses words from either a unified notebook JSON object or a raw JSON array.
     */
    private fun parseWordsFromNotebookOrHistoryJson(text: String): List<WordHistoryEntity> {
        val trimmed = text.trim()
        require(trimmed.isNotEmpty()) { "Empty notebook file" }
        if (trimmed.startsWith("[")) {
            return notebookRepository.parseJsonHistory(trimmed)
        }
        val root = JSONObject(trimmed)
        val historyArray = root.optJSONArray("words") ?: root.optJSONArray("history")
        return notebookRepository.parseJsonHistory(requireNotNull(historyArray).toString())
    }

    /**
     * Reads existing words for a notebook from a registered backup folder.
     * Seamlessly supports both the new `Notebooks/Notebook_<Name>.json` layout and legacy `<Name>.json` files.
     */
    private fun notebookDocument(folder: BackupFolder, fileName: String, create: Boolean): DocumentFile? {
        val root = getDocumentDir(context, folder.uri)
            ?: throw java.io.IOException("Cannot open ${folder.displayName}")
        check(root.exists() && root.canRead()) { "Cannot read ${folder.displayName}" }
        val clean = ExportSharingManager.stripNotebookPrefix(fileName)
        val name = ExportSharingManager.buildNotebookFileName(clean, defaultName = "Notizbuch")
        val legacy = ExportSharingManager.sanitizeFileName(clean, defaultName = "Notizbuch") + ".json"
        val sub = if (root.name.equals(ExportSharingManager.SUBFOLDER_NOTEBOOKS, true)) root
            else root.findFile(ExportSharingManager.SUBFOLDER_NOTEBOOKS)
        for (directory in listOfNotNull(sub, root).distinctBy { it.uri }) {
            for (candidate in listOf(name, legacy).distinct()) {
                directory.findFile(candidate)?.let { return it }
            }
        }
        if (!create) return null
        val directory = sub ?: root.createDirectory(ExportSharingManager.SUBFOLDER_NOTEBOOKS)
        if (directory?.uri?.scheme == "file") {
            val file = java.io.File(requireNotNull(directory.uri.path), name)
            return DocumentFile.fromFile(file)
        }
        return directory?.createFile("application/json", name)
    }

    private fun pendingKey(folder: BackupFolder, fileName: String) =
        "pending:${folder.uriString}:${ExportSharingManager.buildNotebookFileName(fileName)}"

    private fun applyPendingBackup(folder: BackupFolder, fileName: String) {
        val key = pendingKey(folder, fileName)
        val action = prefs.getString(key, null)?.let(::JSONObject) ?: return
        val baseline = action.optString("baseline")
        val doc = notebookDocument(folder, fileName, false)
        val original = if (baseline.isNotEmpty()) baseline else doc?.let {
            context.contentResolver.openInputStream(it.uri)?.bufferedReader()?.use { reader -> reader.readText() }
                ?: throw java.io.IOException("Cannot read ${it.name}")
        }
        if (original != null) {
            val removed = action.optJSONArray("removed")
            val keys = (0 until (removed?.length() ?: 0)).map { removed!!.getString(it) }.toSet()
            val words = parseWordsFromNotebookOrHistoryJson(original).filterNot {
                notebookRepository.normalizeHistoryKey(it.word, it.type) in keys
            }
            val json = if (original.trimStart().startsWith("{")) JSONObject(original) else JSONObject()
            val entries = notebookRepository.serializeHistoryToJson(words)
            json.put("words", entries).put("history", entries)
            check(writeNotebookJsonToFolder(folder, fileName, json.toString()))
        }
        check(prefs.edit().remove(key).commit())
    }

    fun readNotebookWordsFromFolder(folder: BackupFolder, fileName: String): List<WordHistoryEntity>? {
        applyPendingBackup(folder, fileName)
        val doc = notebookDocument(folder, fileName, false) ?: return null
        val text = context.contentResolver.openInputStream(doc.uri)?.bufferedReader()?.use { it.readText() }
            ?: throw java.io.IOException("Cannot read ${doc.name}")
        return parseWordsFromNotebookOrHistoryJson(text)
    }

    fun writeNotebookJsonToFolder(folder: BackupFolder, fileName: String, jsonString: String): Boolean {
        return try {
            val doc = notebookDocument(folder, fileName, true) ?: return false
            if (doc.uri.scheme == "file") {
                val atomic = android.util.AtomicFile(java.io.File(requireNotNull(doc.uri.path)))
                val output = atomic.startWrite()
                try {
                    output.write(jsonString.toByteArray(Charsets.UTF_8))
                    atomic.finishWrite(output)
                } catch (failure: Exception) {
                    atomic.failWrite(output)
                    throw failure
                }
            } else {
                val output = context.contentResolver.openOutputStream(doc.uri, "wt") ?: return false
                output.use { it.write(jsonString.toByteArray(Charsets.UTF_8)) }
            }
            true
        } catch (failure: Exception) {
            Log.e(TAG, "Could not write ${folder.displayName}/$fileName", failure)
            false
        }
    }

    /**
     * Loads the history for a notebook from the designated Primary storage location.
     * Returns null if no reachable primary storage is designated or the file is missing.
     */
    fun commitPrimary(notebookId: String, items: List<WordHistoryEntity>) {
        if (notebookRepository.isPlaceholderId(notebookId)) return
        val primary = _backupFolders.value.firstOrNull { it.isPrimary } ?: return
        val json = notebookRepository.buildNotebookJsonString(notebookId, items)
        val fileName = ExportSharingManager.buildNotebookFileName(JSONObject(json).getString("notebook_name"))
        check(writeNotebookJsonToFolder(primary, fileName, json)) { "Cannot save ${primary.displayName}/$fileName" }
    }

    fun loadHistoryFromPrimary(notebookId: String): List<WordHistoryEntity>? {
        if (notebookRepository.isPlaceholderId(notebookId)) return null
        val folders = _backupFolders.value
        val primaryFolder = folders.find { it.isPrimary } ?: return null
        check(isFolderReachable(primaryFolder)) { "Cannot access ${primaryFolder.displayName}" }

        val nb = notebookRepository.listAllNotebooks().find { it.id == notebookId } ?: return null
        val fileName = ExportSharingManager.buildNotebookFileName(nb.name, defaultName = "Notizbuch")

        return readNotebookWordsFromFolder(primaryFolder, fileName)
    }

    /**
     * Adds a new entry (or updates manual translation in-place):
     * - Primary storage receives the updated active list (preserving existing positions/timestamps).
     * - Backup storages cumulatively merge without overwriting older preserved entries and without duplicating.
     * - If a backup location is unreachable, it is skipped and marked as unreachable.
     */
    fun syncEntryAdded(
        notebookId: String,
        item: WordHistoryEntity,
        fullUpdatedItems: List<WordHistoryEntity>? = null,
        editedTranslationKey: String? = null
    ) {
        if (notebookRepository.isPlaceholderId(notebookId)) return
        writeAddedEntry(notebookId, item, fullUpdatedItems, editedTranslationKey)
    }

    private fun writeAddedEntry(
        notebookId: String,
        item: WordHistoryEntity,
        fullUpdatedItems: List<WordHistoryEntity>?,
        editedTranslationKey: String?
    ) {
        if (notebookRepository.isPlaceholderId(notebookId)) return
        val folders = _backupFolders.value
        if (folders.isEmpty()) return

        val nb = notebookRepository.listAllNotebooks().find { it.id == notebookId } ?: return
        val fileName = ExportSharingManager.buildNotebookFileName(nb.name, defaultName = "Notizbuch")
        val updatedFolders = folders.toMutableList()
        var hasChanges = false

        for (i in updatedFolders.indices) {
            val folder = updatedFolders[i]
            if (folder.isPrimary) continue
            if (!isFolderReachable(folder)) {
                if (folder.isReachable) {
                    updatedFolders[i] = folder.copy(isReachable = false, lastErrorMessage = "Ordner nicht erreichbar")
                    hasChanges = true
                }
                continue
            }

            try {
                val jsonToWrite = if (folder.isPrimary) {
                    if (fullUpdatedItems != null) {
                        notebookRepository.buildNotebookJsonString(notebookId, fullUpdatedItems)
                    } else {
                        val existingWords = readNotebookWordsFromFolder(folder, fileName).orEmpty()
                        val mergedPrimary = notebookRepository.mergeItemsCumulatively(existingWords, listOf(item))
                        notebookRepository.buildNotebookJsonString(notebookId, mergedPrimary)
                    }
                } else {
                    // Backup folder: cumulatively merge without losing older backup items and without duplicating
                    val existingBackupWords = readNotebookWordsFromFolder(folder, fileName).orEmpty()
                    val itemsToMerge = fullUpdatedItems ?: listOf(item)
                    val mergedBackupWords = notebookRepository.mergeItemsCumulatively(existingBackupWords, itemsToMerge, editedTranslationKey)
                    notebookRepository.buildNotebookJsonString(notebookId, mergedBackupWords)
                }

                val success = writeNotebookJsonToFolder(folder, fileName, jsonToWrite)
                if (success) {
                    updatedFolders[i] = folder.copy(
                        isReachable = true,
                        lastBackupTimestamp = System.currentTimeMillis(),
                        lastErrorMessage = null
                    )
                    hasChanges = true
                } else {
                    updatedFolders[i] = folder.copy(isReachable = false, lastErrorMessage = "Schreibfehler")
                    hasChanges = true
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error syncing added entry in ${folder.displayName}", e)
                updatedFolders[i] = folder.copy(isReachable = false, lastErrorMessage = e.localizedMessage)
                hasChanges = true
            }
        }

        if (hasChanges) {
            saveFoldersToPrefs(updatedFolders)
        }
    }

    /**
     * Deletes a single entry: removed from Primary storage AND from all Backups.
     * Ensures consistency across all copies.
     */
    fun syncEntryDeleted(
        notebookId: String,
        itemId: Long,
        word: String? = null,
        type: String? = null,
        fullUpdatedItems: List<WordHistoryEntity>? = null
    ) {
        if (notebookRepository.isPlaceholderId(notebookId)) return
        val folders = _backupFolders.value
        if (folders.isEmpty()) return

        val nb = notebookRepository.listAllNotebooks().find { it.id == notebookId } ?: return
        val fileName = ExportSharingManager.buildNotebookFileName(nb.name, defaultName = "Notizbuch")
        val updatedFolders = folders.toMutableList()
        var hasChanges = false

        for (i in updatedFolders.indices) {
            val folder = updatedFolders[i]
            if (folder.isPrimary) continue
            if (word != null && type != null) {
                val key = pendingKey(folder, fileName)
                val action = prefs.getString(key, null)?.let(::JSONObject) ?: JSONObject()
                val removed = action.optJSONArray("removed") ?: JSONArray()
                removed.put(notebookRepository.normalizeHistoryKey(word, type))
                check(prefs.edit().putString(key, action.put("removed", removed).toString()).commit())
            }
            if (!isFolderReachable(folder)) {
                if (folder.isReachable) {
                    updatedFolders[i] = folder.copy(isReachable = false, lastErrorMessage = "Ordner nicht erreichbar")
                    hasChanges = true
                }
                continue
            }

            try {
                val jsonToWrite = if (folder.isPrimary) {
                    if (fullUpdatedItems != null) {
                        notebookRepository.buildNotebookJsonString(notebookId, fullUpdatedItems)
                    } else {
                        notebookRepository.exportNotebookToJsonString(notebookId)
                    }
                } else {
                    val existingWords = readNotebookWordsFromFolder(folder, fileName)?.toMutableList()
                    if (existingWords != null) {
                        existingWords.removeAll {
                            ((word == null || type == null) && it.id == itemId) || (word != null && type != null &&
                                it.word.trim().equals(word.trim(), ignoreCase = true) &&
                                it.type.trim().equals(type.trim(), ignoreCase = true))
                        }
                        notebookRepository.buildNotebookJsonString(notebookId, existingWords)
                    } else {
                        null
                    }
                }

                if (jsonToWrite != null) {
                    val success = writeNotebookJsonToFolder(folder, fileName, jsonToWrite)
                    if (success) {
                        updatedFolders[i] = folder.copy(
                            isReachable = true,
                            lastBackupTimestamp = System.currentTimeMillis(),
                            lastErrorMessage = null
                        )
                        hasChanges = true
                    } else {
                        updatedFolders[i] = folder.copy(isReachable = false, lastErrorMessage = "Schreibfehler")
                        hasChanges = true
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error syncing deleted entry in ${folder.displayName}", e)
                updatedFolders[i] = folder.copy(isReachable = false, lastErrorMessage = e.localizedMessage)
                hasChanges = true
            }
        }

        if (hasChanges) {
            saveFoldersToPrefs(updatedFolders)
        }
    }

    /**
     * Updates ONLY the designated Primary folder (e.g. during partial type-clear or primary-only clear),
     * leaving all non-primary Backup folders completely untouched.
     */
    fun syncPrimaryOnly(notebookId: String, primaryItems: List<WordHistoryEntity>) {
        if (notebookRepository.isPlaceholderId(notebookId)) return
        val folders = _backupFolders.value
        val primaryIndex = folders.indexOfFirst { it.isPrimary }
        if (primaryIndex < 0) return

        val primaryFolder = folders[primaryIndex]
        if (!isFolderReachable(primaryFolder)) {
            val updatedFolders = folders.toMutableList()
            updatedFolders[primaryIndex] = primaryFolder.copy(isReachable = false, lastErrorMessage = "Ordner nicht erreichbar")
            saveFoldersToPrefs(updatedFolders)
            return
        }

        val nb = notebookRepository.listAllNotebooks().find { it.id == notebookId } ?: return
        val fileName = ExportSharingManager.buildNotebookFileName(nb.name, defaultName = "Notizbuch")
        val updatedFolders = folders.toMutableList()

        try {
            val jsonToWrite = notebookRepository.buildNotebookJsonString(notebookId, primaryItems)
            val success = writeNotebookJsonToFolder(primaryFolder, fileName, jsonToWrite)
            if (success) {
                updatedFolders[primaryIndex] = primaryFolder.copy(
                    isReachable = true,
                    lastBackupTimestamp = System.currentTimeMillis(),
                    lastErrorMessage = null
                )
            } else {
                updatedFolders[primaryIndex] = primaryFolder.copy(isReachable = false, lastErrorMessage = "Schreibfehler")
            }
            saveFoldersToPrefs(updatedFolders)
        } catch (e: Exception) {
            Log.e(TAG, "Error updating primary storage in ${primaryFolder.displayName}", e)
            updatedFolders[primaryIndex] = primaryFolder.copy(isReachable = false, lastErrorMessage = e.localizedMessage)
            saveFoldersToPrefs(updatedFolders)
        }
    }

    /**
     * Syncs a promoted baseline to the Primary folder and cumulatively merges it into all Backup folders.
     */
    fun syncPromotedBaselineToAllFolders(notebookId: String, baselineItems: List<WordHistoryEntity>) {
        if (notebookRepository.isPlaceholderId(notebookId)) return
        val folders = _backupFolders.value
        if (folders.isEmpty()) return

        val nb = notebookRepository.listAllNotebooks().find { it.id == notebookId } ?: return
        val fileName = ExportSharingManager.buildNotebookFileName(nb.name, defaultName = "Notizbuch")
        val updatedFolders = folders.toMutableList()
        var hasChanges = false

        for (i in updatedFolders.indices) {
            val folder = updatedFolders[i]
            val json = notebookRepository.buildNotebookJsonString(notebookId, baselineItems)
            val key = pendingKey(folder, fileName)
            check(prefs.edit().putString(key, JSONObject().put("baseline", json).toString()).commit())
            if (!isFolderReachable(folder)) continue
            try {
                if (writeNotebookJsonToFolder(folder, fileName, json)) {
                    check(prefs.edit().remove(key).commit())
                    updatedFolders[i] = folder.copy(
                        isReachable = true,
                        lastBackupTimestamp = System.currentTimeMillis(),
                        lastErrorMessage = null
                    )
                    hasChanges = true
                }
            } catch (e: Exception) {
                Log.w(TAG, "Error syncing promoted baseline to ${folder.displayName}: ${e.message}")
            }
        }

        if (hasChanges) {
            saveFoldersToPrefs(updatedFolders)
        }
    }

    /**
     * Clears the entire log (Clear All):
     * ONLY the Primary storage is completely emptied.
     * Backups remain UNTOUCHED - they are not deleted, not emptied, not overwritten.
     */
    fun syncClearAllPrimary(notebookId: String) {
        syncPrimaryOnly(notebookId, emptyList())
        // NOTE: ALL BACKUP FOLDERS (isPrimary == false) REMAIN COMPLETELY UNTOUCHED!
    }

    private fun backupSingleNotebookInternal(notebookId: String) = synchronized(notebookRepository) {
        if (notebookRepository.isPlaceholderId(notebookId)) return
        val folders = _backupFolders.value
        if (folders.isEmpty()) return

        val allNotebooks = notebookRepository.listAllNotebooks()
        val nb = allNotebooks.find { it.id == notebookId } ?: return
        val primaryWords = try {
            notebookRepository.loadNotebookHistory(notebookId)
        } catch (e: Exception) {
            Log.e(TAG, "Error loading notebook $notebookId for backup", e)
            return
        }

        val fileName = ExportSharingManager.buildNotebookFileName(nb.name, defaultName = "Notizbuch")
        val updatedFolders = folders.toMutableList()
        var hasChanges = false

        for (i in updatedFolders.indices) {
            val folder = updatedFolders[i]
            if (folder.isPrimary) continue
            try {
                if (!isFolderReachable(folder)) {
                    if (folder.isReachable) {
                        updatedFolders[i] = folder.copy(isReachable = false, lastErrorMessage = "Ordner nicht erreichbar")
                        hasChanges = true
                    }
                    continue
                }
                val docDir = getDocumentDir(context, folder.uri)
                if (docDir == null || !docDir.exists() || !docDir.canWrite()) {
                    if (folder.isReachable) {
                        updatedFolders[i] = folder.copy(isReachable = false, lastErrorMessage = "Ordner nicht erreichbar")
                        hasChanges = true
                    }
                    continue
                }

                // Primary writes primaryWords; Backup cumulatively merges primaryWords into existing backup words
                val wordsForFolder = if (folder.isPrimary) {
                    primaryWords
                } else {
                    val existingBackupWords = readNotebookWordsFromFolder(folder, fileName).orEmpty()
                    notebookRepository.mergeItemsCumulatively(existingBackupWords, primaryWords)
                }
                val jsonString = notebookRepository.buildNotebookJsonString(notebookId, wordsForFolder)

                val success = writeNotebookJsonToFolder(folder, fileName, jsonString)
                if (success) {
                    updatedFolders[i] = folder.copy(
                        isReachable = true,
                        lastBackupTimestamp = System.currentTimeMillis(),
                        lastErrorMessage = null
                    )
                    hasChanges = true
                } else {
                    updatedFolders[i] = folder.copy(isReachable = false, lastErrorMessage = "Datei konnte nicht erstellt werden")
                    hasChanges = true
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error writing to backup folder ${folder.displayName}", e)
                updatedFolders[i] = folder.copy(isReachable = false, lastErrorMessage = e.localizedMessage)
                hasChanges = true
            }
        }

        if (hasChanges) {
            saveFoldersToPrefs(updatedFolders)
        }
    }

    private fun backupFolderInternal(folder: BackupFolder) = synchronized(notebookRepository) {
        val allNotebooks = notebookRepository.listAllNotebooks().filterNot {
            notebookRepository.isPlaceholderId(it.id) || it.isPlaceholder
        }
        val updatedFolders = _backupFolders.value.toMutableList()
        val index = updatedFolders.indexOfFirst { it.uriString == folder.uriString }
        if (index < 0) return

        // 1. Immediately save a separate JSON backup of every saved notebook to internal System_Backups folder
        // (including inactive notebooks and saved notebooks with empty histories)
        for (nb in allNotebooks) {
            val currentWords = notebookRepository.currentNotebookHistory(nb.id)
            val existingSysWords = notebookRepository.loadSystemBackupHistory(nb.id)
            val mergedSysWords = if (existingSysWords.isNotEmpty()) {
                notebookRepository.mergeItemsCumulatively(existingSysWords, currentWords)
            } else {
                currentWords // includes empty histories
            }
            notebookRepository.saveSystemBackupHistory(nb.id, mergedSysWords)
        }

        // 2. Immediately save a separate JSON backup of every saved notebook to the new folder
        try {
            val docDir = getDocumentDir(context, folder.uri)
            if (docDir == null || !docDir.exists() || !docDir.canWrite()) {
                updatedFolders[index] = folder.copy(isReachable = false, lastErrorMessage = "Ordner nicht erreichbar")
                saveFoldersToPrefs(updatedFolders)
                return
            }

            var writtenCount = 0
            for (nb in allNotebooks) {
                val fileName = ExportSharingManager.buildNotebookFileName(nb.name, defaultName = "Notizbuch")
                val currentWords = notebookRepository.currentNotebookHistory(nb.id)
                val existingInFolder = readNotebookWordsFromFolder(folder, fileName)
                val wordsForFolder = if (existingInFolder != null && existingInFolder.isNotEmpty()) {
                    notebookRepository.mergeItemsCumulatively(existingInFolder, currentWords)
                } else {
                    currentWords
                }

                val jsonString = notebookRepository.buildNotebookJsonString(nb.id, wordsForFolder)
                val success = writeNotebookJsonToFolder(folder, fileName, jsonString)
                if (success) writtenCount++
            }

            val complete = writtenCount == allNotebooks.size
            updatedFolders[index] = folder.copy(
                isReachable = complete,
                lastBackupTimestamp = if (complete) System.currentTimeMillis() else folder.lastBackupTimestamp,
                lastErrorMessage = if (complete) null else "Schreibfehler"
            )
            saveFoldersToPrefs(updatedFolders)
        } catch (e: Exception) {
            Log.e(TAG, "Error writing initial backup to ${folder.displayName}", e)
            updatedFolders[index] = folder.copy(isReachable = false, lastErrorMessage = e.localizedMessage ?: "Schreibfehler")
            saveFoldersToPrefs(updatedFolders)
        }
    }

    private fun backupAllNotebooksInternal(replay: Boolean = false): BackupResult = synchronized(notebookRepository) {
        val folders = _backupFolders.value
        val allNotebooks = notebookRepository.listAllNotebooks().filterNot {
            notebookRepository.isPlaceholderId(it.id) || it.isPlaceholder
        }
        val backupFolders = folders.filter { !it.isPrimary }

        if (allNotebooks.isEmpty()) {
            return BackupResult(totalWritten = 0, successfulFolders = 0, totalFolders = backupFolders.size)
        }

        // 1. Back up all currently saved notebooks to System_Backups.
        // Recreate any missing snapshots, including ones the user manually deleted,
        // from the notebook's current saved state, not from a stale copy.
        for (book in allNotebooks) {
            val currentWords = notebookRepository.currentNotebookHistory(book.id)
            val existingSysWords = notebookRepository.loadSystemBackupHistory(book.id)
            val mergedSysWords = if (existingSysWords.isNotEmpty()) {
                notebookRepository.mergeItemsCumulatively(existingSysWords, currentWords)
            } else {
                currentWords // recreates missing snapshot from current saved state!
            }
            notebookRepository.saveSystemBackupHistory(book.id, mergedSysWords)
        }

        // 2. Back up to every registered, writable backup folder.
        // Do not overwrite the folder marked Primär as part of this backup operation.
        var totalWritten = 0
        var successfulFolders = 0
        val updatedFolders = folders.toMutableList()
        var hasChanges = false

        for (i in updatedFolders.indices) {
            val folder = updatedFolders[i]
            if (folder.isPrimary) {
                // Do not overwrite the folder marked Primär as part of this backup operation.
                continue
            }

            try {
                if (!isFolderReachable(folder)) {
                    updatedFolders[i] = folder.copy(isReachable = false, lastErrorMessage = "Ordner nicht erreichbar")
                    hasChanges = true
                    continue
                }
                val docDir = getDocumentDir(context, folder.uri)
                if (docDir == null || !docDir.exists() || !docDir.canWrite()) {
                    updatedFolders[i] = folder.copy(isReachable = false, lastErrorMessage = "Ordner nicht erreichbar")
                    hasChanges = true
                    continue
                }

                var folderWritten = 0
                for (nb in allNotebooks) {
                    val fileName = ExportSharingManager.buildNotebookFileName(nb.name, defaultName = "Notizbuch")
                    val currentWords = notebookRepository.currentNotebookHistory(nb.id)
                    val existingInFolder = readNotebookWordsFromFolder(folder, fileName)
                    val wordsForFolder = if (existingInFolder != null && existingInFolder.isNotEmpty()) {
                        notebookRepository.mergeItemsCumulatively(existingInFolder, currentWords)
                    } else {
                        currentWords
                    }
                    val jsonString = notebookRepository.buildNotebookJsonString(nb.id, wordsForFolder)
                    val success = writeNotebookJsonToFolder(folder, fileName, jsonString)
                    if (success) folderWritten++
                }

                totalWritten += folderWritten
                val complete = folderWritten == allNotebooks.size
                if (complete) {
                    successfulFolders++
                    updatedFolders[i] = folder.copy(
                        isReachable = true,
                        lastBackupTimestamp = System.currentTimeMillis(),
                        lastErrorMessage = null
                    )
                } else {
                    updatedFolders[i] = folder.copy(
                        isReachable = false,
                        lastErrorMessage = "Schreibfehler"
                    )
                }
                hasChanges = true
            } catch (e: Exception) {
                Log.e(TAG, "Error backing up to folder ${folder.displayName}", e)
                updatedFolders[i] = folder.copy(isReachable = false, lastErrorMessage = e.localizedMessage ?: "Schreibfehler")
                hasChanges = true
            }
        }

        if (hasChanges) {
            saveFoldersToPrefs(updatedFolders)
        }

        return BackupResult(
            totalWritten = totalWritten,
            successfulFolders = successfulFolders,
            totalFolders = backupFolders.size
        )
    }

    /**
     * Discovers all notebook snapshots stored across BOTH internal `System_Backups/`
     * and all reachable non-primary registered external Backup folders.
     */
    suspend fun listAllBackupNotebooks(): List<BackupNotebookEntry> = withContext(Dispatchers.IO) {
        val result = mutableListOf<BackupNotebookEntry>()
        try {
            result.addAll(notebookRepository.listSystemBackupNotebooks())
        } catch (e: Exception) {
            Log.w(TAG, "Error listing system backup notebooks: ${e.message}")
        }

        val nonPrimaryFolders = _backupFolders.value.filter { !it.isPrimary }
        for (folder in nonPrimaryFolders) {
            if (!isFolderReachable(folder)) continue
            try {
                val folderEntries = scanExternalBackupFolder(folder)
                result.addAll(folderEntries)
            } catch (e: Exception) {
                Log.w(TAG, "Error scanning backup folder ${folder.displayName}: ${e.message}")
            }
        }

        result.sortedWith(String.CASE_INSENSITIVE_ORDER.let { cmp ->
            Comparator { a, b -> cmp.compare(a.displayName.trim(), b.displayName.trim()) }
        })
    }

    private fun scanExternalBackupFolder(folder: BackupFolder): List<BackupNotebookEntry> {
        val shortFolderLabel = shortenPathMiddle(folder.displayName, 22)
        val rawEntries = mutableListOf<BackupNotebookEntry>()

        if (folder.uri.scheme == "file") {
            val dir = java.io.File(folder.uri.path ?: return emptyList())
            val nbSub = java.io.File(dir, ExportSharingManager.SUBFOLDER_NOTEBOOKS)
            val dirsToScan = listOfNotNull(
                nbSub.takeIf { it.exists() && it.isDirectory },
                dir.takeIf { it.exists() && it.isDirectory }
            )
            for (scanDir in dirsToScan) {
                val files = scanDir.listFiles { f ->
                    f.isFile &&
                        f.name.endsWith(".json", ignoreCase = true) &&
                        !f.name.startsWith(".") &&
                        !f.name.equals(NotebookRepository.HISTORY_FILE_NAME, ignoreCase = true) &&
                        !f.name.equals(NotebookRepository.SETTINGS_FILE_NAME, ignoreCase = true)
                } ?: continue
                for (f in files) {
                    try {
                        val text = f.readText(Charsets.UTF_8).trim()
                        parseBackupEntryMetadata(
                            text = text,
                            fileName = f.name,
                            lastModified = f.lastModified(),
                            folder = folder,
                            folderLabel = shortFolderLabel
                        )?.let { rawEntries.add(it) }
                    } catch (_: Exception) {}
                }
            }
        } else {
            val docDir = getDocumentDir(context, folder.uri) ?: return emptyList()
            val nbSub = docDir.findFile(ExportSharingManager.SUBFOLDER_NOTEBOOKS)
            val dirsToScan = listOfNotNull(nbSub, docDir)
            for (scanDoc in dirsToScan) {
                val docs = try { scanDoc.listFiles() } catch (_: Exception) { emptyArray() }
                for (doc in docs) {
                    val name = doc.name ?: continue
                    if (!doc.isFile ||
                        !name.endsWith(".json", ignoreCase = true) ||
                        name.startsWith(".") ||
                        name.equals(NotebookRepository.HISTORY_FILE_NAME, ignoreCase = true) ||
                        name.equals(NotebookRepository.SETTINGS_FILE_NAME, ignoreCase = true)
                    ) continue
                    try {
                        val text = context.contentResolver.openInputStream(doc.uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }?.trim()
                            ?: continue
                        parseBackupEntryMetadata(
                            text = text,
                            fileName = name,
                            lastModified = doc.lastModified(),
                            folder = folder,
                            folderLabel = shortFolderLabel
                        )?.let { rawEntries.add(it) }
                    } catch (_: Exception) {}
                }
            }
        }

        // Deduplicate within a single external folder (prefer Notebook_<Name>.json over legacy <Name>.json)
        return rawEntries
            .groupBy { it.notebookId.ifBlank { it.displayName.trim().lowercase(Locale.ROOT) } }
            .values
            .mapNotNull { group ->
                group.maxByOrNull { entry ->
                    val prefixScore = if (entry.fileName.startsWith(ExportSharingManager.NOTEBOOK_FILE_PREFIX, ignoreCase = true)) 1_000_000_000L else 0L
                    val wordScore = entry.wordCount.toLong() * 1000L
                    prefixScore + wordScore + (entry.lastModified / 1000L)
                }
            }
    }

    private fun parseBackupEntryMetadata(
        text: String,
        fileName: String,
        lastModified: Long,
        folder: BackupFolder,
        folderLabel: String
    ): BackupNotebookEntry? {
        if (text.isEmpty()) return null
        val fallbackName = ExportSharingManager.stripNotebookPrefix(
            fileName.removeSuffix(".json").removeSuffix(".JSON")
        ).trim().ifBlank { NotebookRepository.PLACEHOLDER_NOTEBOOK_NAME }

        var displayName = fallbackName
        var storedId = ""
        var wordCount = 0
        var themeColorId = "Dunkelblau"

        if (text.startsWith("[")) {
            wordCount = JSONArray(text).length()
        } else if (text.startsWith("{")) {
            val root = JSONObject(text)
            val arr = root.optJSONArray("words") ?: root.optJSONArray("history") ?: return null
            wordCount = arr.length()
            storedId = root.optString("notebook_id").trim()
            val rawName = root.optString("notebook_name").ifBlank { root.optString("notebookName") }.trim()
            if (rawName.isNotBlank()) {
                displayName = ExportSharingManager.stripNotebookPrefix(rawName).trim().ifBlank { fallbackName }
            }
            val settingsObj = root.optJSONObject("settings")
            if (settingsObj != null) {
                themeColorId = NotebookSettings.parseFromExportSettingsJson(settingsObj, displayName).themeColorId
            }
        } else {
            return null
        }

        return BackupNotebookEntry(
            uniqueKey = "folder::${folder.uriString}::$fileName",
            notebookId = storedId.ifBlank { ExportSharingManager.sanitizeFileName(displayName, defaultName = NotebookRepository.PLACEHOLDER_NOTEBOOK_NAME) },
            displayName = displayName,
            wordCount = wordCount,
            lastModified = lastModified,
            themeColorId = themeColorId,
            sourceType = BackupNotebookSourceType.EXTERNAL_FOLDER,
            sourceLabel = folderLabel,
            sourceFolderUri = folder.uriString,
            fileName = fileName
        )
    }

    /**
     * Reads full words and optional settings for a selected [BackupNotebookEntry].
     */
    suspend fun readBackupNotebookSnapshot(entry: BackupNotebookEntry): Pair<List<WordHistoryEntity>, NotebookSettings?> =
        withContext(Dispatchers.IO) {
            val raw = requireNotNull(readBackupNotebookRawJson(entry)) { "Cannot read ${entry.fileName}" }
            parseWordsFromNotebookOrHistoryJson(raw)
            notebookRepository.parseBackupSnapshotContent(raw, entry.fileName)
        }

    /**
     * Reads raw JSON text for a selected [BackupNotebookEntry] for export/promotion.
     */
    suspend fun exportLatestBackupNotebook(entry: BackupNotebookEntry): String? {
        val archivedJson = readBackupNotebookRawJson(entry)
        return synchronized(notebookRepository) {
            val active = notebookRepository.listAllNotebooks()
            val notebook = active.firstOrNull { it.id == entry.notebookId }
                ?: if (!entry.notebookId.startsWith("nb_")) {
                    active.firstOrNull { it.name.equals(entry.displayName, ignoreCase = true) }
                } else {
                    null
                }
                ?: return@synchronized archivedJson
            val archive = archivedJson?.let { parseWordsFromNotebookOrHistoryJson(it) }.orEmpty()
            val latest = notebookRepository.currentNotebookHistory(notebook.id)
            val entries = notebookRepository.mergeItemsCumulatively(archive, latest)
            notebookRepository.buildNotebookJsonString(notebook.id, entries)
        }
    }

    suspend fun readBackupNotebookRawJson(entry: BackupNotebookEntry): String? =
        withContext(Dispatchers.IO) {
            if (entry.sourceType == BackupNotebookSourceType.SYSTEM_BACKUP) {
                return@withContext notebookRepository.readSystemBackupRawJson(entry.fileName)
            }
            val folderUri = entry.sourceFolderUri ?: return@withContext null
            val folder = _backupFolders.value.find { it.uriString == folderUri }
                ?: BackupFolder(uriString = folderUri, displayName = entry.sourceLabel)
            try {
                synchronized(notebookRepository) {
                    applyPendingBackup(folder, entry.fileName)
                    val doc = notebookDocument(folder, entry.fileName, false) ?: return@synchronized null
                    context.contentResolver.openInputStream(doc.uri)?.bufferedReader()?.use { it.readText() }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed reading backup notebook raw JSON for ${entry.displayName}: ${e.message}")
                null
            }
        }

    /**
     * Deletes a specific [BackupNotebookEntry] snapshot from either internal `System_Backups/`
     * (Reserve tab) or a registered external Backup folder (Backup tab).
     */
    suspend fun deleteBackupNotebookEntry(entry: BackupNotebookEntry): Boolean =
        withContext(Dispatchers.IO) {
            if (entry.sourceType == BackupNotebookSourceType.SYSTEM_BACKUP) {
                return@withContext notebookRepository.deleteSystemBackupNotebook(entry.fileName, entry.displayName)
            }

            val folderUri = entry.sourceFolderUri ?: return@withContext false
            val folder = _backupFolders.value.find { it.uriString == folderUri }
                ?: BackupFolder(uriString = folderUri, displayName = entry.sourceLabel)
            val cleanName = ExportSharingManager.stripNotebookPrefix(entry.displayName).ifBlank { "Notizbuch" }
            val prefixedName = ExportSharingManager.buildNotebookFileName(cleanName, defaultName = "Notizbuch")
            val legacyName = "${ExportSharingManager.sanitizeFileName(cleanName, defaultName = "Notizbuch")}.json"

            try {
                if (folder.uri.scheme == "file") {
                    val dir = java.io.File(folder.uri.path ?: return@withContext false)
                    val nbSub = java.io.File(dir, ExportSharingManager.SUBFOLDER_NOTEBOOKS)
                    var deleted = false
                    listOf(
                        java.io.File(nbSub, entry.fileName),
                        java.io.File(nbSub, prefixedName),
                        java.io.File(nbSub, legacyName),
                        java.io.File(dir, entry.fileName),
                        java.io.File(dir, prefixedName),
                        java.io.File(dir, legacyName)
                    ).forEach { target ->
                        if (target.exists() && target.isFile) {
                            if (target.delete()) deleted = true
                        }
                    }
                    deleted
                } else {
                    val docDir = getDocumentDir(context, folder.uri) ?: return@withContext false
                    val nbSub = docDir.findFile(ExportSharingManager.SUBFOLDER_NOTEBOOKS)
                    var deleted = false
                    listOfNotNull(
                        nbSub?.findFile(entry.fileName),
                        nbSub?.findFile(prefixedName),
                        nbSub?.findFile(legacyName),
                        docDir.findFile(entry.fileName),
                        docDir.findFile(prefixedName),
                        docDir.findFile(legacyName)
                    ).forEach { doc ->
                        if (doc.exists()) {
                            if (doc.delete()) deleted = true
                        }
                    }
                    deleted
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed deleting backup notebook entry ${entry.displayName}: ${e.message}")
                false
            }
        }
}

