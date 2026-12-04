package com.example.data.notebook

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.os.Environment
import android.util.Log
import com.example.data.local.WordHistoryEntity
import com.example.data.model.extractNounQuickDetails
import com.example.data.model.extractVerbQuickDetails
import com.example.data.model.optSafeString
import com.example.data.model.sanitizeHistoryWord
import com.example.util.ExportSharingManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * Repository managing the "Notizbücher" (Autonomous Learning Workbooks) hierarchy.
 * Organized cleanly on disk under `Documents/Deklination/`:
 *   - `Notebooks/`: Active notebook files named `Notebook_<Name>.json`
 *   - `Exports/`: User PDF & Excel exports (`PDF_<Name>_YYYY-MM-DD.pdf`, `Excel_<Name>_YYYY-MM-DD.xlsx`)
 *   - `System_Backups/`: Internal state (`history.json`, `settings.json`, per-notebook state, and migrated root backups)
 */
class NotebookRepository(private val context: Context) {

    companion object {
        private const val TAG = "NotebookRepository"
        const val BASE_DEKLINATION_FOLDER = "Deklination"
        const val NOTEBOOKS_SUBFOLDER = "Notebooks"
        const val EXPORTS_SUBFOLDER = "Exports"
        const val SYSTEM_BACKUPS_SUBFOLDER = "System_Backups"
        const val INTERNAL_NOTEBOOKS_DIR = "Notizbücher"
        const val RECOVERED_PHANTOMS_SUBFOLDER = "Recovered_Phantoms"
        const val ROOT_FOLDER_NAME = "Deklination/System_Backups/Notizbücher"
        const val LEGACY_ROOT_FOLDER_NAME = "Deklination/Notizbücher"
        const val DEFAULT_NOTEBOOK_ID = "Allgemein"
        const val PLACEHOLDER_NOTEBOOK_ID = "__deklo_placeholder__"
        const val PLACEHOLDER_NOTEBOOK_NAME = "Deklo"
        const val REGISTRY_FILE_NAME = ".notebook_registry.json"
        const val SETTINGS_FILE_NAME = "settings.json"
        const val HISTORY_FILE_NAME = "history.json"
        private const val CURRENT_MIGRATION_VERSION = 2
        private const val PREFS_NAME = "notebook_system_prefs"
        private const val PREF_ACTIVE_NOTEBOOK = "active_notebook_id"
        private const val PREF_ACTIVE_NOTEBOOK_NAME = "active_notebook_display_name"
        private const val PREF_MIGRATION_VERSION = "notebook_migration_version"
        private const val PREF_CLEANED_PHANTOMS = "cleaned_phantom_fingerprints"
    }

    private data class RegistryActiveEntry(
        val id: String,
        val name: String,
        val origin: NotebookOrigin,
        val createdAt: Long
    )

    private data class RegistryPhantomRecord(
        val fingerprint: String,
        val type: String,
        val originalPath: String,
        val quarantinePath: String? = null,
        val cleanedAt: Long = System.currentTimeMillis()
    )

    private data class NotebookRegistry(
        val migrationVersion: Int = CURRENT_MIGRATION_VERSION,
        val active: MutableList<RegistryActiveEntry> = mutableListOf(),
        val cleanedPhantoms: MutableList<RegistryPhantomRecord> = mutableListOf()
    )

    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    val activeIdChanges by lazy {
        kotlinx.coroutines.flow.MutableStateFlow(
            prefs.getString(PREF_ACTIVE_NOTEBOOK, null)?.takeIf { it.isNotBlank() } ?: PLACEHOLDER_NOTEBOOK_ID
        )
    }

    var backupManager: NotebookBackupManager? = null

    internal var deleteNotebookDirOverride: ((File) -> Boolean)? = null

    @Volatile
    private var cachedBaseDir: File? = null

    @Volatile
    private var cachedRootDir: File? = null

    @Volatile
    private var isInitialized: Boolean = false

    private val wordCountCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, Int>>()
    private val fileNameSanitizeRegex = Regex("[\\\\/:*?\"<>|]")

    /**
     * Checks if a directory exists or can be created, and is writable and readable.
     */
    private fun isDirWritableAndReadable(dir: File): Boolean {
        return try {
            if (!dir.exists()) {
                if (!dir.mkdirs()) return false
            }
            if (dir.isDirectory && dir.canRead() && dir.canWrite()) {
                val testProbe = File(dir, ".probe_${System.nanoTime()}")
                testProbe.writeText("ok")
                val readOk = testProbe.readText() == "ok"
                testProbe.delete()
                readOk
            } else {
                false
            }
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Resolves the base `Deklination` directory (`Documents/Deklination/`), falling back to
     * app-specific external or internal storage if public Documents is restricted.
     */
    fun getBaseDeklinationDirectory(): File {
        cachedBaseDir?.let { return it }
        prefs.getString("notebook_base_directory", null)?.let { persisted ->
            return File(persisted).also { cachedBaseDir = it }
        }
        try {
            val publicDocs = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)
            val primaryBase = File(publicDocs, BASE_DEKLINATION_FOLDER)
            if (isDirWritableAndReadable(primaryBase)) {
                prefs.edit().putString("notebook_base_directory", primaryBase.absolutePath).apply()
                cachedBaseDir = primaryBase
                return primaryBase
            }
        } catch (_: Throwable) {}

        try {
            val appExtDocs = context.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS)
            if (appExtDocs != null) {
                val fallbackBase = File(appExtDocs, BASE_DEKLINATION_FOLDER)
                if (isDirWritableAndReadable(fallbackBase)) {
                    prefs.edit().putString("notebook_base_directory", fallbackBase.absolutePath).apply()
                    cachedBaseDir = fallbackBase
                    return fallbackBase
                }
            }
        } catch (_: Throwable) {}

        val internalBase = File(context.filesDir, BASE_DEKLINATION_FOLDER)
        try { internalBase.mkdirs() } catch (_: Throwable) {}
        prefs.edit().putString("notebook_base_directory", internalBase.absolutePath).apply()
        cachedBaseDir = internalBase
        return internalBase
    }

    /**
     * Active notebooks subfolder: `Documents/Deklination/Notebooks/`
     */
    fun getNotebooksDirectory(): File {
        val dir = File(getBaseDeklinationDirectory(), NOTEBOOKS_SUBFOLDER)
        if (!dir.exists()) {
            try { dir.mkdirs() } catch (_: Throwable) {}
        }
        return dir
    }

    /**
     * User exports subfolder: `Documents/Deklination/Exports/`
     */
    fun getExportsDirectory(): File {
        val dir = File(getBaseDeklinationDirectory(), EXPORTS_SUBFOLDER)
        if (!dir.exists()) {
            try { dir.mkdirs() } catch (_: Throwable) {}
        }
        return dir
    }

    /**
     * Internal state and backups subfolder: `Documents/Deklination/System_Backups/`
     */
    fun getSystemBackupsDirectory(): File {
        val dir = File(getBaseDeklinationDirectory(), SYSTEM_BACKUPS_SUBFOLDER)
        if (!dir.exists()) {
            try { dir.mkdirs() } catch (_: Throwable) {}
        }
        return dir
    }

    /**
     * Resolves the internal notebook state root directory: `Documents/Deklination/System_Backups/Notizbücher/`
     */
    fun getRootDirectory(): File {
        cachedRootDir?.let { cached ->
            if (cached.exists() && cached.isDirectory) {
                return cached
            }
        }

        val dir = File(getSystemBackupsDirectory(), INTERNAL_NOTEBOOKS_DIR)
        try { dir.mkdirs() } catch (_: Throwable) {}
        cachedRootDir = dir
        return dir
    }

    fun isPlaceholderId(notebookId: String?): Boolean =
        notebookId == null || notebookId.isBlank() || notebookId == PLACEHOLDER_NOTEBOOK_ID

    fun createPlaceholderNotebook(): Notebook {
        return Notebook(
            id = PLACEHOLDER_NOTEBOOK_ID,
            name = PLACEHOLDER_NOTEBOOK_NAME,
            lastModified = 0L,
            wordCount = 0,
            settings = NotebookSettings(
                notebookName = PLACEHOLDER_NOTEBOOK_NAME,
                origin = NotebookOrigin.APP_PLACEHOLDER
            ),
            isPlaceholder = true,
            origin = NotebookOrigin.APP_PLACEHOLDER
        )
    }

    private fun getRegistryFile(): File = File(getSystemBackupsDirectory(), REGISTRY_FILE_NAME)

    private fun getQuarantineDirectory(): File {
        val dir = File(getSystemBackupsDirectory(), RECOVERED_PHANTOMS_SUBFOLDER)
        if (!dir.exists()) {
            try { dir.mkdirs() } catch (_: Throwable) {}
        }
        return dir
    }

    private fun loadRegistryOrNull(): NotebookRegistry? {
        val regFile = getRegistryFile()
        if (!regFile.exists() || !regFile.isFile) return null
        return try {
            val raw = regFile.readText(Charsets.UTF_8).trim()
            if (raw.isEmpty()) return null
            val root = JSONObject(raw)
            val version = root.optInt("migrationVersion", 1)
            val activeArr = root.optJSONArray("active") ?: JSONArray()
            val activeList = mutableListOf<RegistryActiveEntry>()
            for (i in 0 until activeArr.length()) {
                val obj = activeArr.optJSONObject(i) ?: continue
                val id = obj.optString("id").trim()
                val name = obj.optString("name").trim()
                if (id.isNotBlank() && id != PLACEHOLDER_NOTEBOOK_ID) {
                    activeList.add(
                        RegistryActiveEntry(
                            id = id,
                            name = name.ifBlank { id },
                            origin = NotebookOrigin.fromString(obj.optString("origin")) ?: NotebookOrigin.LEGACY_PRESERVED,
                            createdAt = obj.optLong("createdAt", System.currentTimeMillis())
                        )
                    )
                }
            }
            val phantomArr = root.optJSONArray("cleanedPhantoms") ?: JSONArray()
            val phantomList = mutableListOf<RegistryPhantomRecord>()
            for (i in 0 until phantomArr.length()) {
                val obj = phantomArr.optJSONObject(i) ?: continue
                val fp = obj.optString("fingerprint").trim()
                if (fp.isNotBlank()) {
                    phantomList.add(
                        RegistryPhantomRecord(
                            fingerprint = fp,
                            type = obj.optString("type", "dir"),
                            originalPath = obj.optString("originalPath", ""),
                            quarantinePath = obj.optString("quarantinePath").takeIf { it.isNotBlank() },
                            cleanedAt = obj.optLong("cleanedAt", 0L)
                        )
                    )
                }
            }
            NotebookRegistry(
                migrationVersion = version,
                active = activeList,
                cleanedPhantoms = phantomList
            )
        } catch (e: Exception) {
            Log.w(TAG, "Error reading notebook registry: ${e.message}")
            null
        }
    }

    private fun loadOrCreateRegistryLocked(): NotebookRegistry {
        val existing = loadRegistryOrNull()
        if (existing != null) {
            val persistedSet = prefs.getStringSet(PREF_CLEANED_PHANTOMS, emptySet()).orEmpty()
            val knownFps = existing.cleanedPhantoms.mapTo(HashSet()) { it.fingerprint }
            var added = false
            for (fp in persistedSet) {
                if (knownFps.add(fp)) {
                    existing.cleanedPhantoms.add(
                        RegistryPhantomRecord(fingerprint = fp, type = "persisted", originalPath = "")
                    )
                    added = true
                }
            }
            if (added) saveRegistryLocked(existing)
            return existing
        }
        val persistedSet = prefs.getStringSet(PREF_CLEANED_PHANTOMS, emptySet()).orEmpty()
        return NotebookRegistry(
            migrationVersion = prefs.getInt(PREF_MIGRATION_VERSION, 1),
            active = mutableListOf(),
            cleanedPhantoms = persistedSet.mapTo(mutableListOf()) {
                RegistryPhantomRecord(fingerprint = it, type = "persisted", originalPath = "")
            }
        )
    }

    private fun saveRegistryLocked(registry: NotebookRegistry) {
        try {
            val root = JSONObject().apply {
                put("migrationVersion", registry.migrationVersion)
                val activeArr = JSONArray()
                registry.active.forEach { entry ->
                    activeArr.put(
                        JSONObject().apply {
                            put("id", entry.id)
                            put("name", entry.name)
                            put("origin", entry.origin.name)
                            put("createdAt", entry.createdAt)
                        }
                    )
                }
                put("active", activeArr)
                val phantomArr = JSONArray()
                registry.cleanedPhantoms.distinctBy { it.fingerprint }.forEach { rec ->
                    phantomArr.put(
                        JSONObject().apply {
                            put("fingerprint", rec.fingerprint)
                            put("type", rec.type)
                            put("originalPath", rec.originalPath)
                            if (!rec.quarantinePath.isNullOrBlank()) put("quarantinePath", rec.quarantinePath)
                            put("cleanedAt", rec.cleanedAt)
                        }
                    )
                }
                put("cleanedPhantoms", phantomArr)
            }
            writeAtomic(getRegistryFile(), root.toString(2))
            prefs.edit()
                .putInt(PREF_MIGRATION_VERSION, registry.migrationVersion)
                .putStringSet(PREF_CLEANED_PHANTOMS, registry.cleanedPhantoms.map { it.fingerprint }.toSet())
                .commit()
        } catch (e: Exception) {
            Log.w(TAG, "Failed saving notebook registry: ${e.message}")
        }
    }

    private fun wordSignature(item: WordHistoryEntity): String {
        val key = normalizeHistoryKey(item.word, item.type)
        val payload = item.data.ifBlank { item.rawJsonResult }.trim()
        return "$key|${payload.hashCode()}|${item.meaningEnglish.trim()}|${item.manualTranslation.trim()}"
    }

    /**
     * Synchronizes a single notebook's unified JSON (`Notebook_<Name>.json`) into `Notebooks/`.
     */
    @Synchronized
    fun syncNotebookFileToNotebooksSubfolder(notebookId: String) {
        if (isPlaceholderId(notebookId)) return
        try {
            val root = getRootDirectory()
            val folder = File(root, notebookId)
            if (!folder.exists() || !folder.isDirectory) return

            val settingsFile = File(folder, SETTINGS_FILE_NAME)
            val rawSettings = if (settingsFile.exists()) {
                NotebookSettings.fromJson(settingsFile.readText(), fallbackName = notebookId)
            } else {
                NotebookSettings(notebookName = notebookId)
            }
            val cleanName = rawSettings.notebookName.trim().ifBlank { notebookId }
            val settings = rawSettings.copy(notebookName = cleanName)

            val historyFile = File(folder, HISTORY_FILE_NAME)
            val items = if (historyFile.exists()) {
                parseJsonHistory(historyFile.readText())
            } else {
                emptyList()
            }

            val jsonObj = JSONObject().apply {
                put("version", 2)
                put("notebook_id", notebookId)
                put("notebook_name", cleanName)
                put("notebookName", cleanName)
                put("exported_at", System.currentTimeMillis())
                put("settings", settings.toExportSettingsJson())
                val serializedWords = serializeHistoryToJson(items)
                put("words", serializedWords)
                put("history", serializedWords)
            }

            val notebooksDir = getNotebooksDirectory()
            val targetFileName = ExportSharingManager.buildNotebookFileName(cleanName, defaultName = PLACEHOLDER_NOTEBOOK_NAME)
            val targetFile = File(notebooksDir, targetFileName)
            writeAtomic(targetFile, jsonObj.toString(2))
        } catch (e: Exception) {
            Log.w(TAG, "Failed syncing notebook $notebookId to Notebooks/ subfolder: ${e.message}")
        }
    }

    private fun isUnmodifiedAppAllgemeinPlaceholder(
        dir: File,
        settingsOrNull: NotebookSettings?,
        explicitOrigin: NotebookOrigin?,
        words: List<WordHistoryEntity>,
        systemBackupsDir: File
    ): Boolean {
        val settingsName = settingsOrNull?.notebookName?.trim().orEmpty()
        val isNamedAllgemein = dir.name.equals(DEFAULT_NOTEBOOK_ID, ignoreCase = true) ||
            settingsName.equals(DEFAULT_NOTEBOOK_ID, ignoreCase = true)
        if (!isNamedAllgemein) return false
        if (words.isNotEmpty()) return false
        if (explicitOrigin == NotebookOrigin.USER_CREATED ||
            explicitOrigin == NotebookOrigin.IMPORTED ||
            explicitOrigin == NotebookOrigin.BACKUP_PROMOTED ||
            explicitOrigin == NotebookOrigin.LEGACY_PRESERVED
        ) {
            return false
        }
        if (explicitOrigin == NotebookOrigin.APP_PLACEHOLDER) return true

        // Check whether a non-empty System_Backups snapshot exists for Allgemein -> uncertain origin, preserve!
        val sysBackupWords = loadSystemBackupHistoryByName(DEFAULT_NOTEBOOK_ID)
        if (sysBackupWords.isNotEmpty()) return false

        // Check whether Notebooks/Notebook_Allgemein.json has words -> preserve!
        val nbFile = File(getNotebooksDirectory(), ExportSharingManager.buildNotebookFileName(DEFAULT_NOTEBOOK_ID, defaultName = DEFAULT_NOTEBOOK_ID))
        if (nbFile.exists() && nbFile.isFile) {
            val nbWords = runCatching {
                val root = JSONObject(nbFile.readText(Charsets.UTF_8))
                val arr = root.optJSONArray("words") ?: root.optJSONArray("history")
                if (arr != null) parseJsonHistory(arr.toString()) else emptyList()
            }.getOrDefault(emptyList())
            if (nbWords.isNotEmpty()) return false
        }

        val s = settingsOrNull ?: return true
        val hasCustomizedSettings = s.customApiKey.isNotBlank() ||
            s.openRouterApiKey.isNotBlank() ||
            s.storageFolderUri.isNotBlank() ||
            s.selectedModel.isNotBlank() ||
            !s.selectedProvider.equals("GEMINI", ignoreCase = true) ||
            (s.themeColorId !in listOf("Dunkelblau", "Schiefer", "")) ||
            s.themeMode != "auto" ||
            s.appLanguage != "de" ||
            s.translationLanguage != "en" ||
            s.ttsSpeed != 1.0f ||
            s.bodyFontSize != 9.0f ||
            s.headerFontSize != 10.5f

        return !hasCustomizedSettings
    }

    private fun quarantineDirectorySafely(sourceDir: File, prefix: String): File? {
        return try {
            val quarantineRoot = getQuarantineDirectory()
            val targetDir = File(quarantineRoot, "${System.currentTimeMillis()}_${prefix}_${sourceDir.name}")
            if (sourceDir.copyRecursively(targetDir, overwrite = true)) {
                sourceDir.deleteRecursively()
                targetDir
            } else {
                null
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed quarantining dir ${sourceDir.name}: ${e.message}")
            null
        }
    }

    private fun quarantineFileSafely(sourceFile: File, prefix: String): File? {
        return try {
            val quarantineRoot = getQuarantineDirectory()
            val targetFile = File(quarantineRoot, "${System.currentTimeMillis()}_${prefix}_${sourceFile.name}")
            val raw = sourceFile.readText(Charsets.UTF_8)
            writeAtomic(targetFile, raw)
            if (targetFile.exists() && targetFile.length() == sourceFile.length()) {
                sourceFile.delete()
                targetFile
            } else {
                null
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed quarantining file ${sourceFile.name}: ${e.message}")
            null
        }
    }

    /**
     * Safely migrates legacy storage layout, cleans up phantom notebooks from pre-v2 state
     * without promoting leftover directories, stale JSONs, exports, or backups into active notebooks,
     * and persists the authoritative notebook registry. Idempotent and safe to repeat.
     */
    @Synchronized
    fun migrateLegacyStorageIfNeeded() {
        runUpgradeAndPhantomCleanupIfNeeded()
    }

    @Synchronized
    private fun runUpgradeAndPhantomCleanupIfNeeded() {
        try {
            val baseDir = getBaseDeklinationDirectory()
            val notebooksDir = getNotebooksDirectory()
            val exportsDir = getExportsDirectory()
            val systemBackupsDir = getSystemBackupsDirectory()
            val internalRoot = getRootDirectory()

            notebooksDir.mkdirs()
            exportsDir.mkdirs()
            systemBackupsDir.mkdirs()
            internalRoot.mkdirs()

            val existingRegistry = loadRegistryOrNull()
            val isUpgradePass = existingRegistry == null || existingRegistry.migrationVersion < CURRENT_MIGRATION_VERSION
            val registry = loadOrCreateRegistryLocked()

            if (!isUpgradePass) {
                // Repeat safety: remove any known cleaned phantom directory that may have reappeared (if empty)
                val knownPhantoms = registry.cleanedPhantoms.mapTo(HashSet()) { it.fingerprint }
                val currentDirs = internalRoot.listFiles { f -> f.isDirectory } ?: emptyArray()
                for (dir in currentDirs) {
                    val activeIds = registry.active.map { it.id }.toSet()
                    if (dir.name !in activeIds && "dir:${dir.name}" in knownPhantoms) {
                        val words = readWordsDirectlyFromDir(dir)
                        if (words.isEmpty()) {
                            dir.deleteRecursively()
                        } else {
                            quarantineDirectorySafely(dir, "phantom_reappeared")
                        }
                    }
                }
                return
            }

            // 1. Move any legacy `Deklination/Notizbücher/` folders into `System_Backups/Notizbücher/`
            // without rewriting names or auto-activating stale copies
            val legacyNotizbuecherDir = File(baseDir, INTERNAL_NOTEBOOKS_DIR)
            if (legacyNotizbuecherDir.exists() && legacyNotizbuecherDir.isDirectory &&
                legacyNotizbuecherDir.absolutePath != internalRoot.absolutePath
            ) {
                val legacySubDirs = legacyNotizbuecherDir.listFiles { f -> f.isDirectory } ?: emptyArray()
                var allMoved = true
                for (subDir in legacySubDirs) {
                    try {
                        val targetSubDir = File(internalRoot, subDir.name)
                        if (!targetSubDir.exists()) {
                            if (!subDir.copyRecursively(targetSubDir, overwrite = false)) {
                                allMoved = false
                            }
                        } else {
                            val legacySettings = File(subDir, SETTINGS_FILE_NAME)
                            val targetSettings = File(targetSubDir, SETTINGS_FILE_NAME)
                            if (legacySettings.exists() && (!targetSettings.exists() || targetSettings.length() == 0L)) {
                                legacySettings.copyTo(targetSettings, overwrite = true)
                            }
                            val legacyHistory = File(subDir, HISTORY_FILE_NAME)
                            val targetHistory = File(targetSubDir, HISTORY_FILE_NAME)
                            if (legacyHistory.exists() && (!targetHistory.exists() || targetHistory.readText().trim().isEmpty())) {
                                legacyHistory.copyTo(targetHistory, overwrite = true)
                            }
                        }
                    } catch (e: Exception) {
                        allMoved = false
                        Log.w(TAG, "Error copying legacy dir ${subDir.name}: ${e.message}")
                    }
                }
                if (allMoved) {
                    legacyNotizbuecherDir.deleteRecursively()
                }
            }

            // 2. Archive internal `history.json` / `settings.json` from root & handle leftover root `.json` files
            // NEVER turn stale root JSON files into active notebooks!
            val rootJsonFiles = baseDir.listFiles { f ->
                f.isFile && f.name.endsWith(".json", ignoreCase = true)
            } ?: emptyArray()

            val staleRootSnapshots = mutableListOf<Pair<File, List<WordHistoryEntity>>>()
            for (rootFile in rootJsonFiles) {
                try {
                    val fileName = rootFile.name
                    val rawText = rootFile.readText(Charsets.UTF_8).trim()
                    if (rawText.isEmpty()) {
                        rootFile.delete()
                        continue
                    }

                    val isValidJson = runCatching {
                        when {
                            rawText.startsWith("[") -> { JSONArray(rawText); true }
                            rawText.startsWith("{") -> { JSONObject(rawText); true }
                            else -> false
                        }
                    }.getOrDefault(false)
                    if (!isValidJson) continue

                    if (fileName.equals(HISTORY_FILE_NAME, ignoreCase = true) ||
                        fileName.equals(SETTINGS_FILE_NAME, ignoreCase = true)
                    ) {
                        val targetSysFile = File(systemBackupsDir, fileName)
                        val archiveDest = if (!targetSysFile.exists() || targetSysFile.length() == 0L) {
                            targetSysFile
                        } else {
                            val existingText = runCatching { targetSysFile.readText(Charsets.UTF_8).trim() }.getOrDefault("")
                            if ((existingText.isEmpty() || existingText == "[]") && rawText != "[]") {
                                targetSysFile
                            } else {
                                File(systemBackupsDir, "legacy_root_$fileName")
                            }
                        }
                        writeAtomic(archiveDest, rawText)
                        if (archiveDest.exists() && archiveDest.length() > 0L) {
                            rootFile.delete()
                        }
                    } else {
                        val parsedWords = when (val parsed = parseImportedJson(rawText, fileName)) {
                            is ImportedJsonResult.SingleNotebook -> parsed.words
                            is ImportedJsonResult.MultipleNotebooks -> parsed.packages.flatMap { it.words }
                            ImportedJsonResult.EmptyOrInvalid -> emptyList()
                        }
                        staleRootSnapshots.add(rootFile to parsedWords)
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Error handling root file ${rootFile.name}: ${e.message}")
                }
            }

            // 3. Classify existing directories in `internalRoot` by origin and artifact nature (never by user display name/number)
            val dirs = internalRoot.listFiles { f -> f.isDirectory } ?: emptyArray()
            val cleanedPhantomSet = registry.cleanedPhantoms.mapTo(HashSet()) { it.fingerprint }

            data class InspectedDir(
                val dir: File,
                val settingsFileExists: Boolean,
                val settings: NotebookSettings?,
                val explicitOrigin: NotebookOrigin?,
                val words: List<WordHistoryEntity>,
                val isPhantom: Boolean,
                val isEmptyAppAllgemein: Boolean
            )

            val inspected = dirs.map { dir ->
                val settingsFile = File(dir, SETTINGS_FILE_NAME)
                val settingsExists = settingsFile.exists() && settingsFile.isFile
                val settingsRaw = if (settingsExists) runCatching { settingsFile.readText(Charsets.UTF_8) }.getOrNull() else null
                val explicitOrigin = settingsRaw?.let { NotebookSettings.parseExplicitOrigin(it) }
                val settings = settingsRaw?.let { NotebookSettings.fromJson(it, fallbackName = dir.name) }
                val words = readWordsDirectlyFromDir(dir)

                val isEmptyAllgemein = isUnmodifiedAppAllgemeinPlaceholder(
                    dir = dir,
                    settingsOrNull = settings,
                    explicitOrigin = explicitOrigin,
                    words = words,
                    systemBackupsDir = systemBackupsDir
                )
                val isKnownCleaned = "dir:${dir.name}" in cleanedPhantomSet
                val isExplicitPlaceholder = explicitOrigin == NotebookOrigin.APP_PLACEHOLDER
                val isMirrorDir = dir.name.startsWith(ExportSharingManager.NOTEBOOK_FILE_PREFIX, ignoreCase = true) ||
                    dir.name.equals(SYSTEM_BACKUPS_SUBFOLDER, ignoreCase = true)
                val isNoSettingsLeftover = !settingsExists

                val isPhantom = isKnownCleaned || isEmptyAllgemein || isExplicitPlaceholder || isMirrorDir || isNoSettingsLeftover
                InspectedDir(
                    dir = dir,
                    settingsFileExists = settingsExists,
                    settings = settings,
                    explicitOrigin = explicitOrigin,
                    words = words,
                    isPhantom = isPhantom,
                    isEmptyAppAllgemein = isEmptyAllgemein
                )
            }

            val confirmedDirs = inspected.filter { !it.isPhantom }
            val phantomDirs = inspected.filter { it.isPhantom }

            val confirmedWordSignatures = HashSet<String>()
            val existingActiveIds = registry.active.mapTo(HashSet()) { it.id }

            for (item in confirmedDirs) {
                val id = item.dir.name
                val s = item.settings ?: NotebookSettings(notebookName = id, origin = NotebookOrigin.LEGACY_PRESERVED)
                val resolvedOrigin = item.explicitOrigin ?: NotebookOrigin.LEGACY_PRESERVED
                val resolvedName = ExportSharingManager.stripNotebookPrefix(s.notebookName.ifBlank { id }).trim().ifBlank { id }
                val updatedSettings = s.copy(notebookName = resolvedName, origin = resolvedOrigin)
                if (item.explicitOrigin == null || s.notebookName != resolvedName) {
                    runCatching {
                        writeAtomic(File(item.dir, SETTINGS_FILE_NAME), updatedSettings.toJson())
                    }
                }
                item.words.forEach { confirmedWordSignatures.add(wordSignature(it)) }

                if (id !in existingActiveIds) {
                    registry.active.add(
                        RegistryActiveEntry(
                            id = id,
                            name = resolvedName,
                            origin = resolvedOrigin,
                            createdAt = item.dir.lastModified().takeIf { it > 0L } ?: System.currentTimeMillis()
                        )
                    )
                    existingActiveIds.add(id)
                }
                syncNotebookFileToNotebooksSubfolder(id)
            }

            // Clean or quarantine phantom directories
            for (phantom in phantomDirs) {
                val fp = "dir:${phantom.dir.name}"
                val isRedundantOrEmpty = phantom.words.isEmpty() ||
                    (confirmedDirs.isNotEmpty() && phantom.words.all { wordSignature(it) in confirmedWordSignatures })

                if (phantom.isEmptyAppAllgemein || isRedundantOrEmpty) {
                    val origPath = phantom.dir.absolutePath
                    phantom.dir.deleteRecursively()
                    if (phantom.isEmptyAppAllgemein) {
                        val nbFile = File(notebooksDir, ExportSharingManager.buildNotebookFileName(DEFAULT_NOTEBOOK_ID, defaultName = DEFAULT_NOTEBOOK_ID))
                        if (nbFile.exists()) nbFile.delete()
                        val sysFile = File(systemBackupsDir, ExportSharingManager.buildNotebookFileName(DEFAULT_NOTEBOOK_ID, defaultName = DEFAULT_NOTEBOOK_ID))
                        if (sysFile.exists()) {
                            val sysWords = loadSystemBackupHistoryByName(DEFAULT_NOTEBOOK_ID)
                            if (sysWords.isEmpty()) sysFile.delete()
                        }
                        val legacySys = File(systemBackupsDir, "$DEFAULT_NOTEBOOK_ID.json")
                        if (legacySys.exists() && loadSystemBackupHistoryByName(DEFAULT_NOTEBOOK_ID).isEmpty()) {
                            legacySys.delete()
                        }
                    }
                    if (fp !in cleanedPhantomSet) {
                        registry.cleanedPhantoms.add(
                            RegistryPhantomRecord(
                                fingerprint = fp,
                                type = "dir",
                                originalPath = origPath
                            )
                        )
                        cleanedPhantomSet.add(fp)
                    }
                    registry.active.removeAll { it.id == phantom.dir.name }
                } else {
                    // Unique entries present OR uncertain origin: preserve in Recoverable_Phantoms, never silently delete!
                    val origPath = phantom.dir.absolutePath
                    val quarantined = quarantineDirectorySafely(phantom.dir, "phantom_dir")
                    if (fp !in cleanedPhantomSet) {
                        registry.cleanedPhantoms.add(
                            RegistryPhantomRecord(
                                fingerprint = fp,
                                type = "dir",
                                originalPath = origPath,
                                quarantinePath = quarantined?.absolutePath
                            )
                        )
                        cleanedPhantomSet.add(fp)
                    }
                    registry.active.removeAll { it.id == phantom.dir.name }
                }
            }

            // Finish handling stale root JSON files (after confirmedWordSignatures are collected)
            for ((rootFile, words) in staleRootSnapshots) {
                val fp = "root_json:${rootFile.name}"
                val isEmptyOrRedundant = words.isEmpty() ||
                    (confirmedWordSignatures.isNotEmpty() && words.all { wordSignature(it) in confirmedWordSignatures })
                val origPath = rootFile.absolutePath
                var quarantinePath: String? = null
                if (isEmptyOrRedundant) {
                    val backupCopy = File(systemBackupsDir, rootFile.name)
                    if (words.isNotEmpty() && !backupCopy.exists()) {
                        writeAtomic(backupCopy, rootFile.readText(Charsets.UTF_8))
                    }
                    rootFile.delete()
                } else {
                    // Preserve unique entries safely in System_Backups & Recovered_Phantoms, NEVER activate as notebook!
                    val quarantineFile = quarantineFileSafely(rootFile, "root")
                    quarantinePath = quarantineFile?.absolutePath
                }
                if (fp !in cleanedPhantomSet) {
                    registry.cleanedPhantoms.add(
                        RegistryPhantomRecord(
                            fingerprint = fp,
                            type = "json",
                            originalPath = origPath,
                            quarantinePath = quarantinePath
                        )
                    )
                    cleanedPhantomSet.add(fp)
                }
            }

            // 4. Clean stale/unlinked JSON files inside `Notebooks/` subfolder (never turn them into active notebooks!)
            val activeMirrorFileNames = registry.active.map {
                ExportSharingManager.buildNotebookFileName(it.name, defaultName = PLACEHOLDER_NOTEBOOK_NAME).lowercase(Locale.ROOT)
            }.toSet()

            val notebookJsonFiles = notebooksDir.listFiles { f ->
                f.isFile && f.name.endsWith(".json", ignoreCase = true) && !f.name.startsWith(".")
            } ?: emptyArray()

            for (nbFile in notebookJsonFiles) {
                try {
                    if (nbFile.name.lowercase(Locale.ROOT) in activeMirrorFileNames) continue
                    val rawText = nbFile.readText(Charsets.UTF_8).trim()
                    val words = if (rawText.isEmpty()) emptyList() else {
                        when (val parsed = parseImportedJson(rawText, nbFile.name)) {
                            is ImportedJsonResult.SingleNotebook -> parsed.words
                            is ImportedJsonResult.MultipleNotebooks -> parsed.packages.flatMap { it.words }
                            ImportedJsonResult.EmptyOrInvalid -> emptyList()
                        }
                    }
                    val fp = "notebooks_json:${nbFile.name}"
                    val origPath = nbFile.absolutePath
                    var qPath: String? = null
                    val isEmptyOrRedundant = words.isEmpty() ||
                        (confirmedWordSignatures.isNotEmpty() && words.all { wordSignature(it) in confirmedWordSignatures })
                    if (isEmptyOrRedundant) {
                        nbFile.delete()
                    } else {
                        qPath = quarantineFileSafely(nbFile, "notebooks_stale")?.absolutePath
                    }
                    if (fp !in cleanedPhantomSet) {
                        registry.cleanedPhantoms.add(
                            RegistryPhantomRecord(
                                fingerprint = fp,
                                type = "json",
                                originalPath = origPath,
                                quarantinePath = qPath
                            )
                        )
                        cleanedPhantomSet.add(fp)
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Error inspecting stale Notebooks/ file ${nbFile.name}: ${e.message}")
                }
            }

            val updatedRegistry = registry.copy(migrationVersion = CURRENT_MIGRATION_VERSION)
            saveRegistryLocked(updatedRegistry)

            // Reconcile active preference: keep previously selected valid notebook if it exists;
            // clear if it pointed to a removed phantom or empty Allgemein placeholder.
            val savedActive = prefs.getString(PREF_ACTIVE_NOTEBOOK, null)?.trim()
            val validActiveEntry = updatedRegistry.active.firstOrNull { entry ->
                entry.id == savedActive && File(internalRoot, entry.id).let { it.exists() && it.isDirectory }
            }
            if (validActiveEntry != null) {
                prefs.edit()
                    .putString(PREF_ACTIVE_NOTEBOOK, validActiveEntry.id)
                    .putString(PREF_ACTIVE_NOTEBOOK_NAME, validActiveEntry.name)
                    .commit()
                activeIdChanges.value = validActiveEntry.id
            } else {
                val fallbackEntry = updatedRegistry.active.firstOrNull { entry ->
                    File(internalRoot, entry.id).let { it.exists() && it.isDirectory }
                }
                if (fallbackEntry != null) {
                    prefs.edit()
                        .putString(PREF_ACTIVE_NOTEBOOK, fallbackEntry.id)
                        .putString(PREF_ACTIVE_NOTEBOOK_NAME, fallbackEntry.name)
                        .commit()
                    activeIdChanges.value = fallbackEntry.id
                } else {
                    prefs.edit()
                        .remove(PREF_ACTIVE_NOTEBOOK)
                        .remove(PREF_ACTIVE_NOTEBOOK_NAME)
                        .commit()
                    activeIdChanges.value = PLACEHOLDER_NOTEBOOK_ID
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Storage upgrade cleanup note: ${e.message}")
        }
    }

    private fun readWordsDirectlyFromDir(dir: File): List<WordHistoryEntity> {
        val historyFile = File(dir, HISTORY_FILE_NAME)
        if (!historyFile.exists() && !File(historyFile.path + ".bak").exists()) return emptyList()
        return try {
            val content = android.util.AtomicFile(historyFile).readFully().toString(Charsets.UTF_8).trim()
            parseJsonHistory(content)
        } catch (_: Exception) {
            emptyList()
        }
    }

    // Preserved helper for external callers (only strips Notebook_ prefix, never strips numbers or suffixes)
    fun stripDuplicateNotebookSuffix(rawName: String): String =
        ExportSharingManager.stripNotebookPrefix(rawName).trim()

    /**
     * Initializes storage & runs one-time upgrade/phantom cleanup without creating any
     * automatic `"Allgemein"` or `"Deklo"` notebook file on disk.
     */
    @Synchronized
    fun ensureInitialized() {
        if (isInitialized) return
        runUpgradeAndPhantomCleanupIfNeeded()
        isInitialized = true
    }

    @Synchronized
    fun hasSavedNotebooks(): Boolean = listAllNotebooks().isNotEmpty()

    fun getActiveNotebookId(): String {
        ensureInitialized()
        val saved = prefs.getString(PREF_ACTIVE_NOTEBOOK, null)
        val savedList = listAllNotebooks()
        if (!saved.isNullOrBlank() && saved != PLACEHOLDER_NOTEBOOK_ID) {
            val matched = savedList.find { it.id == saved }
            if (matched != null) return matched.id
        }
        val firstAvailable = savedList.firstOrNull()
        if (firstAvailable != null) {
            prefs.edit()
                .putString(PREF_ACTIVE_NOTEBOOK, firstAvailable.id)
                .putString(PREF_ACTIVE_NOTEBOOK_NAME, firstAvailable.name)
                .apply()
            activeIdChanges.value = firstAvailable.id
            return firstAvailable.id
        }
        prefs.edit()
            .remove(PREF_ACTIVE_NOTEBOOK)
            .remove(PREF_ACTIVE_NOTEBOOK_NAME)
            .apply()
        activeIdChanges.value = PLACEHOLDER_NOTEBOOK_ID
        return PLACEHOLDER_NOTEBOOK_ID
    }

    fun setActiveNotebookId(id: String) {
        if (isPlaceholderId(id)) {
            prefs.edit()
                .remove(PREF_ACTIVE_NOTEBOOK)
                .remove(PREF_ACTIVE_NOTEBOOK_NAME)
                .apply()
            activeIdChanges.value = PLACEHOLDER_NOTEBOOK_ID
            return
        }
        ensureInitialized()
        val all = listAllNotebooks()
        val target = all.find { it.id == id } ?: return
        val folder = File(getRootDirectory(), target.id)
        if (folder.exists() && folder.isDirectory) {
            prefs.edit()
                .putString(PREF_ACTIVE_NOTEBOOK, target.id)
                .putString(PREF_ACTIVE_NOTEBOOK_NAME, target.name)
                .apply()
            activeIdChanges.value = target.id
        }
    }

    /**
     * Synchronously resolves the persisted active [Notebook] on cold start without triggering
     * migrations or word-count scans, or returns the unpersisted [PLACEHOLDER_NOTEBOOK_NAME]
     * ("Deklo") placeholder if no saved notebooks exist.
     */
    fun getQuickInitialActiveNotebook(): Notebook {
        val savedId = prefs.getString(PREF_ACTIVE_NOTEBOOK, null)?.trim()
        val savedName = prefs.getString(PREF_ACTIVE_NOTEBOOK_NAME, null)?.trim()

        val candidateRoots = buildList {
            cachedRootDir?.let { add(it) }
            try {
                val pub = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)
                add(File(pub, ROOT_FOLDER_NAME))
            } catch (_: Throwable) {}
            try {
                context.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS)?.let { ext ->
                    add(File(ext, ROOT_FOLDER_NAME))
                }
            } catch (_: Throwable) {}
            add(File(context.filesDir, ROOT_FOLDER_NAME))
        }

        val existingRoot = candidateRoots.firstOrNull { it.exists() && it.isDirectory }
        val registry = loadRegistryOrNull()

        if (!savedId.isNullOrBlank() && savedId != PLACEHOLDER_NOTEBOOK_ID) {
            val matchedDir = existingRoot?.let { root ->
                File(root, savedId).takeIf { it.exists() && it.isDirectory }
            }
            val inRegistry = registry == null || registry.active.any { it.id == savedId }
            if (matchedDir != null && inRegistry) {
                val settingsFile = File(matchedDir, SETTINGS_FILE_NAME)
                val fallbackDisplay = savedName?.ifBlank { matchedDir.name } ?: matchedDir.name
                val rawSettings = if (settingsFile.exists()) {
                    try {
                        NotebookSettings.fromJson(settingsFile.readText(), fallbackName = fallbackDisplay)
                    } catch (_: Throwable) {
                        NotebookSettings(notebookName = fallbackDisplay)
                    }
                } else {
                    NotebookSettings(notebookName = fallbackDisplay)
                }
                val cleanDisplayName = rawSettings.notebookName.ifBlank { fallbackDisplay }
                return Notebook(
                    id = matchedDir.name,
                    name = cleanDisplayName,
                    lastModified = matchedDir.lastModified(),
                    wordCount = 0,
                    settings = rawSettings.copy(notebookName = cleanDisplayName),
                    isPlaceholder = false,
                    origin = rawSettings.origin
                )
            }
        }

        if (registry != null && existingRoot != null) {
            val firstValid = registry.active.firstOrNull { entry ->
                File(existingRoot, entry.id).let { it.exists() && it.isDirectory }
            }
            if (firstValid != null) {
                val dir = File(existingRoot, firstValid.id)
                val sf = File(dir, SETTINGS_FILE_NAME)
                val rawSettings = if (sf.exists()) {
                    runCatching { NotebookSettings.fromJson(sf.readText(), fallbackName = firstValid.name) }
                        .getOrElse { NotebookSettings(notebookName = firstValid.name, origin = firstValid.origin) }
                } else {
                    NotebookSettings(notebookName = firstValid.name, origin = firstValid.origin)
                }
                return Notebook(
                    id = firstValid.id,
                    name = rawSettings.notebookName.ifBlank { firstValid.name },
                    lastModified = dir.lastModified(),
                    wordCount = 0,
                    settings = rawSettings,
                    isPlaceholder = false,
                    origin = firstValid.origin
                )
            }
        }

        return createPlaceholderNotebook()
    }

    /**
     * Lists ONLY saved active notebooks tracked in the authoritative registry whose directories exist.
     * Leftover directories, stale JSONs, exports, and backups never become active notebooks.
     * Returns an empty list when no saved notebooks exist (UI shows the empty "Deklo" placeholder).
     */
    @Synchronized
    fun listAllNotebooks(): List<Notebook> {
        ensureInitialized()
        val root = getRootDirectory()
        val registry = loadOrCreateRegistryLocked()
        val activePrefId = prefs.getString(PREF_ACTIVE_NOTEBOOK, null)

        val validEntries = mutableListOf<RegistryActiveEntry>()
        var registryDirty = false
        for (entry in registry.active) {
            val folder = File(root, entry.id)
            if (folder.exists() && folder.isDirectory) {
                validEntries.add(entry)
            } else {
                registryDirty = true
            }
        }
        if (registryDirty) {
            registry.active.clear()
            registry.active.addAll(validEntries)
            saveRegistryLocked(registry)
        }

        return validEntries.mapNotNull { entry ->
            try {
                val dir = File(root, entry.id)
                val settingsFile = File(dir, SETTINGS_FILE_NAME)
                val rawSettings = if (settingsFile.exists()) {
                    NotebookSettings.fromJson(settingsFile.readText(), fallbackName = entry.name)
                } else {
                    NotebookSettings(notebookName = entry.name, origin = entry.origin)
                }
                val displayName = rawSettings.notebookName.trim().ifBlank { entry.name }
                val settings = rawSettings.copy(notebookName = displayName, origin = entry.origin)

                val historyFile = File(dir, HISTORY_FILE_NAME)
                val wordCount = if (historyFile.exists()) {
                    val stamp = historyFile.lastModified() xor (historyFile.length() shl 16)
                    val cacheKey = historyFile.absolutePath
                    val cachedEntry = wordCountCache[cacheKey]
                    if (cachedEntry != null && cachedEntry.first == stamp) {
                        cachedEntry.second
                    } else {
                        val content = historyFile.readText().trim()
                        val count = if (content.isNotEmpty() && content != "[]") {
                            try {
                                JSONArray(content).length()
                            } catch (e: Exception) {
                                0
                            }
                        } else 0
                        wordCountCache[cacheKey] = stamp to count
                        count
                    }
                } else 0

                Notebook(
                    id = entry.id,
                    name = displayName,
                    lastModified = maxOf(dir.lastModified(), settingsFile.lastModified(), historyFile.lastModified()),
                    wordCount = wordCount,
                    settings = settings,
                    isPlaceholder = false,
                    origin = entry.origin
                )
            } catch (e: Exception) {
                Log.e(TAG, "Error reading notebook ${entry.id}", e)
                null
            }
        }.sortedWith(
            compareByDescending<Notebook> { it.id == activePrefId }
                .thenBy(String.CASE_INSENSITIVE_ORDER) { it.name.trim() }
        )
    }

    @Synchronized
    fun getActiveNotebookOrNull(): Notebook? {
        ensureInitialized()
        val all = listAllNotebooks()
        if (all.isEmpty()) {
            prefs.edit()
                .remove(PREF_ACTIVE_NOTEBOOK)
                .remove(PREF_ACTIVE_NOTEBOOK_NAME)
                .apply()
            activeIdChanges.value = PLACEHOLDER_NOTEBOOK_ID
            return null
        }
        val activeId = prefs.getString(PREF_ACTIVE_NOTEBOOK, null)
        val resolved = all.find { it.id == activeId } ?: all.first()
        prefs.edit()
            .putString(PREF_ACTIVE_NOTEBOOK, resolved.id)
            .putString(PREF_ACTIVE_NOTEBOOK_NAME, resolved.name)
            .apply()
        activeIdChanges.value = resolved.id
        return resolved
    }

    @Synchronized
    fun getDisplayActiveNotebook(): Notebook = getActiveNotebookOrNull() ?: createPlaceholderNotebook()

    @Synchronized
    fun getActiveNotebook(): Notebook = getDisplayActiveNotebook()

    /**
     * Resolves duplicate display names by adding the first available leading numeric prefix
     * (e.g., "2 · A1.1", "3 · A1.1") compared after trimming whitespace and ignoring case.
     */
    fun formatDuplicateNotebookName(
        requestedName: String,
        activeNotebooks: List<Notebook> = listAllNotebooks()
    ): String {
        val base = ExportSharingManager.stripNotebookPrefix(requestedName.trim()).trim().ifBlank { "Neues Notizbuch" }
        val existingLower = activeNotebooks.map { it.name.trim().lowercase(Locale.ROOT) }.toSet()
        if (!existingLower.contains(base.lowercase(Locale.ROOT))) {
            return base
        }
        var counter = 2
        while (true) {
            val candidate = "$counter · $base"
            if (!existingLower.contains(candidate.lowercase(Locale.ROOT))) {
                return candidate
            }
            counter++
        }
    }

    private fun generateImmutableNotebookId(): String {
        val root = getRootDirectory()
        val registry = loadOrCreateRegistryLocked()
        val existingIds = registry.active.map { it.id }.toSet()
        while (true) {
            val candidate = "nb_${java.util.UUID.randomUUID().toString().replace("-", "").take(12)}"
            if (candidate !in existingIds && !File(root, candidate).exists()) {
                return candidate
            }
        }
    }

    /**
     * Creates a new notebook with a stable internal ID and isolated directory,
     * applying the leading numeric prefix rule if another active notebook shares the name.
     */
    @Synchronized
    fun createNotebook(
        name: String,
        initialThemeColorId: String = "Schiefer",
        themeMode: String = "auto",
        baseSettings: NotebookSettings? = null,
        origin: NotebookOrigin = NotebookOrigin.USER_CREATED
    ): Notebook {
        ensureInitialized()
        val root = getRootDirectory()
        val existingActive = listAllNotebooks()
        val inheritedSettings = baseSettings ?: runCatching {
            val currentActiveId = prefs.getString(PREF_ACTIVE_NOTEBOOK, null)
            if (!isPlaceholderId(currentActiveId) && existingActive.any { it.id == currentActiveId }) {
                loadNotebookSettings(currentActiveId!!)
            } else null
        }.getOrNull()

        val finalDisplay = formatDuplicateNotebookName(name, existingActive)
        val notebookId = generateImmutableNotebookId()
        val folder = File(root, notebookId)
        if (!folder.mkdirs() && !folder.isDirectory) {
            throw java.io.IOException("Could not create notebook directory for $finalDisplay")
        }

        val effectiveThemeColor = initialThemeColorId.ifBlank { inheritedSettings?.themeColorId ?: "Dunkelblau" }
        val effectiveThemeMode = themeMode.ifBlank { inheritedSettings?.themeMode ?: "auto" }
        val settings = (inheritedSettings ?: NotebookSettings()).copy(
            notebookName = finalDisplay,
            themeColorId = effectiveThemeColor,
            themeMode = effectiveThemeMode,
            origin = origin
        )

        try {
            writeAtomic(File(folder, SETTINGS_FILE_NAME), settings.toJson())
            writeAtomic(File(folder, HISTORY_FILE_NAME), "[]")

            val registry = loadOrCreateRegistryLocked()
            val now = System.currentTimeMillis()
            registry.active.add(
                RegistryActiveEntry(
                    id = notebookId,
                    name = finalDisplay,
                    origin = origin,
                    createdAt = now
                )
            )
            saveRegistryLocked(registry)

            setActiveNotebookId(notebookId)
            syncNotebookFileToNotebooksSubfolder(notebookId)
            saveSystemBackupHistory(notebookId, emptyList())

            val notebook = Notebook(
                id = notebookId,
                name = settings.notebookName,
                lastModified = now,
                wordCount = 0,
                settings = settings,
                isPlaceholder = false,
                origin = origin
            )

            backupManager?.backupSingleNotebookNow(notebookId)
            return notebook
        } catch (e: Exception) {
            runCatching { folder.deleteRecursively() }
            val registry = loadOrCreateRegistryLocked()
            if (registry.active.removeAll { it.id == notebookId }) {
                saveRegistryLocked(registry)
            }
            throw e
        }
    }

    /**
     * Renames a notebook strictly by stable internal ID, rejecting duplicates (trimmed, case-insensitive)
     * and preserving the notebook's ID, entries, settings, recent search queries, and backup association.
     */
    @Synchronized
    fun renameNotebookWithResult(notebookId: String, newName: String): RenameNotebookResult {
        ensureInitialized()
        if (isPlaceholderId(notebookId)) {
            return RenameNotebookResult.NotFound(notebookId)
        }
        val trimmedNew = ExportSharingManager.stripNotebookPrefix(newName.trim()).trim()
        if (trimmedNew.isBlank()) {
            return RenameNotebookResult.InvalidName
        }

        val allNotebooks = listAllNotebooks()
        val target = allNotebooks.find { it.id == notebookId }
            ?: return RenameNotebookResult.NotFound(notebookId)

        val conflict = allNotebooks.firstOrNull {
            it.id != target.id && it.name.trim().equals(trimmedNew, ignoreCase = true)
        }
        if (conflict != null) {
            return RenameNotebookResult.DuplicateExists(trimmedNew)
        }

        return try {
            val root = getRootDirectory()
            val folder = File(root, target.id)
            if (!folder.exists() || !folder.isDirectory) {
                return RenameNotebookResult.StorageError("Notebook directory missing for ${target.id}")
            }

            val oldDisplayName = target.name
            val settingsFile = File(folder, SETTINGS_FILE_NAME)
            val currentSettings = if (settingsFile.exists()) {
                runCatching { NotebookSettings.fromJson(settingsFile.readText(), fallbackName = oldDisplayName) }
                    .getOrElse { NotebookSettings(notebookName = oldDisplayName, origin = target.origin) }
            } else {
                NotebookSettings(notebookName = oldDisplayName, origin = target.origin)
            }
            val updatedSettings = currentSettings.copy(notebookName = trimmedNew, origin = target.origin)
            writeAtomic(settingsFile, updatedSettings.toJson())

            val registry = loadOrCreateRegistryLocked()
            val idx = registry.active.indexOfFirst { it.id == target.id }
            if (idx >= 0) {
                registry.active[idx] = registry.active[idx].copy(name = trimmedNew)
                saveRegistryLocked(registry)
            }

            if (prefs.getString(PREF_ACTIVE_NOTEBOOK, null) == target.id) {
                prefs.edit().putString(PREF_ACTIVE_NOTEBOOK_NAME, trimmedNew).apply()
            }

            val notebooksDir = getNotebooksDirectory()
            val systemBackupsDir = getSystemBackupsDirectory()
            val oldNotebookFileName = ExportSharingManager.buildNotebookFileName(oldDisplayName, defaultName = PLACEHOLDER_NOTEBOOK_NAME)
            val newNotebookFileName = ExportSharingManager.buildNotebookFileName(trimmedNew, defaultName = PLACEHOLDER_NOTEBOOK_NAME)
            val oldLegacyBackupName = "${ExportSharingManager.sanitizeFileName(oldDisplayName, defaultName = PLACEHOLDER_NOTEBOOK_NAME)}.json"

            val existingBackupWords = loadSystemBackupHistory(target.id)
            val currentPrimaryWords = loadNotebookHistoryLocalOnly(target.id)
            val mergedBackupWords = mergeItemsCumulatively(existingBackupWords, currentPrimaryWords)

            syncNotebookFileToNotebooksSubfolder(target.id)
            saveSystemBackupHistory(target.id, mergedBackupWords)

            if (!oldNotebookFileName.equals(newNotebookFileName, ignoreCase = true)) {
                deleteJsonArtifactIfOwnedBy(notebooksDir, oldNotebookFileName, target.id, registry.active, trimmedNew)
                deleteJsonArtifactIfOwnedBy(systemBackupsDir, oldNotebookFileName, target.id, registry.active, trimmedNew)
            }
            if (!oldLegacyBackupName.equals(newNotebookFileName, ignoreCase = true)) {
                deleteJsonArtifactIfOwnedBy(systemBackupsDir, oldLegacyBackupName, target.id, registry.active, trimmedNew)
            }

            runCatching {
                backupManager?.onNotebookRenamed(oldDisplayName, target.id)
            }

            val updatedNotebook = listAllNotebooks().find { it.id == target.id } ?: target.copy(
                name = trimmedNew,
                settings = updatedSettings
            )
            RenameNotebookResult.Success(updatedNotebook)
        } catch (e: Exception) {
            Log.e(TAG, "Error renaming notebook $notebookId to '$trimmedNew'", e)
            RenameNotebookResult.StorageError(e.localizedMessage ?: "Rename failed", e)
        }
    }

    /**
     * Compatibility wrapper preserving existing callers: on blank or duplicate names, leaves unchanged.
     */
    @Synchronized
    fun renameNotebook(notebookId: String, newName: String): Notebook {
        return when (val result = renameNotebookWithResult(notebookId, newName)) {
            is RenameNotebookResult.Success -> result.notebook
            else -> listAllNotebooks().find { it.id == notebookId } ?: getDisplayActiveNotebook()
        }
    }

    private fun deleteJsonArtifactIfOwnedBy(
        dir: File,
        fileName: String,
        ownerNotebookId: String,
        remainingActive: List<RegistryActiveEntry>,
        excludeDisplayName: String? = null
    ): Boolean {
        val file = File(dir, fileName)
        if (!file.exists() || !file.isFile) return true
        return try {
            val text = file.readText(Charsets.UTF_8).trim()
            if (text.startsWith("{")) {
                val obj = JSONObject(text)
                val fileOwnerId = obj.optString("notebook_id").trim()
                if (fileOwnerId.isNotBlank() && fileOwnerId != ownerNotebookId) {
                    return true // Belongs to a different notebook, do NOT delete!
                }
            }
            val usedByAnother = remainingActive.any {
                it.id != ownerNotebookId &&
                    (excludeDisplayName == null || !it.name.trim().equals(excludeDisplayName.trim(), ignoreCase = true)) &&
                    (ExportSharingManager.buildNotebookFileName(it.name, defaultName = PLACEHOLDER_NOTEBOOK_NAME).equals(fileName, ignoreCase = true) ||
                        "${ExportSharingManager.sanitizeFileName(it.name, defaultName = PLACEHOLDER_NOTEBOOK_NAME)}.json".equals(fileName, ignoreCase = true))
            }
            if (usedByAnother) return true
            file.delete()
        } catch (e: Exception) {
            Log.w(TAG, "Failed deleting JSON artifact ${file.name}: ${e.message}")
            false
        }
    }

    /**
     * Safely deletes a notebook strictly by its stable internal ID.
     * Never modifies another notebook's entries, settings, or backups.
     * On active deletion, activates the next valid notebook or transitions cleanly to null
     * (shown by UI as empty "Deklo" placeholder), even if a storage operation fails.
     * Reports explicit [DeleteNotebookResult.StorageError] if deletion fails.
     */
    @Synchronized
    fun deleteNotebookWithResult(notebookId: String): DeleteNotebookResult {
        ensureInitialized()
        if (isPlaceholderId(notebookId)) {
            return DeleteNotebookResult.Success(notebookId, getActiveNotebookOrNull())
        }

        val registry = loadOrCreateRegistryLocked()
        val entry = registry.active.find { it.id == notebookId }
        val root = getRootDirectory()

        if (entry == null) {
            val next = reconcileActiveSelectionAfterDeleteLocked(notebookId, registry)
            return DeleteNotebookResult.Success(notebookId, next)
        }

        val folder = File(root, entry.id)
        val historyCacheKey = File(folder, HISTORY_FILE_NAME).absolutePath
        wordCountCache.remove(historyCacheKey)

        var storageErrorCause: Throwable? = null
        var storageErrorMessage: String? = null

        val primaryDeleted = if (folder.exists()) {
            try {
                val custom = deleteNotebookDirOverride
                val ok = if (custom != null) custom(folder) else (folder.deleteRecursively() && !folder.exists())
                if (!ok) {
                    storageErrorMessage = "Failed to delete notebook directory for ${entry.name}"
                }
                ok
            } catch (t: Throwable) {
                storageErrorCause = t
                storageErrorMessage = t.localizedMessage ?: "Failed to delete notebook directory"
                false
            }
        } else {
            true
        }

        val remainingActive = registry.active.filterNot { it.id == entry.id }

        if (primaryDeleted) {
            val notebooksDir = getNotebooksDirectory()
            val nbFileName = ExportSharingManager.buildNotebookFileName(entry.name, defaultName = PLACEHOLDER_NOTEBOOK_NAME)
            val legacyFileName = "${ExportSharingManager.sanitizeFileName(entry.name, defaultName = PLACEHOLDER_NOTEBOOK_NAME)}.json"
            val mirrorDeleted = deleteJsonArtifactIfOwnedBy(notebooksDir, nbFileName, entry.id, remainingActive) &&
                deleteJsonArtifactIfOwnedBy(notebooksDir, legacyFileName, entry.id, remainingActive)
            if (!mirrorDeleted && storageErrorMessage == null) {
                storageErrorMessage = "Deleted notebook folder but failed cleaning mirror file"
            }

            // Clean internal system backup copy ONLY for this deleted notebook ID, without touching others
            val systemBackupsDir = getSystemBackupsDirectory()
            deleteJsonArtifactIfOwnedBy(systemBackupsDir, nbFileName, entry.id, remainingActive)
            deleteJsonArtifactIfOwnedBy(systemBackupsDir, legacyFileName, entry.id, remainingActive)

            runCatching {
                backupManager?.onNotebookDeleted(entry.name, entry.id)
            }
        }

        // Remove deleted entry from active registry and ensure it can never reappear as a phantom
        // even if the underlying directory failed to delete cleanly on disk.
        registry.active.removeAll { it.id == entry.id }
        val fp = "dir:${entry.id}"
        if (!primaryDeleted && registry.cleanedPhantoms.none { it.fingerprint == fp }) {
            registry.cleanedPhantoms.add(
                RegistryPhantomRecord(
                    fingerprint = fp,
                    type = "failed_delete_dir",
                    originalPath = folder.absolutePath
                )
            )
        }
        saveRegistryLocked(registry)

        val nextActive = reconcileActiveSelectionAfterDeleteLocked(entry.id, registry)

        return if (storageErrorMessage == null) {
            DeleteNotebookResult.Success(deletedId = entry.id, nextActiveNotebook = nextActive)
        } else {
            DeleteNotebookResult.StorageError(
                deletedId = entry.id,
                nextActiveNotebook = nextActive,
                message = storageErrorMessage,
                cause = storageErrorCause
            )
        }
    }

    private fun reconcileActiveSelectionAfterDeleteLocked(
        deletedId: String,
        registry: NotebookRegistry
    ): Notebook? {
        val root = getRootDirectory()
        val currentActivePref = prefs.getString(PREF_ACTIVE_NOTEBOOK, null)
        val remaining = listAllNotebooks()

        if (remaining.isEmpty()) {
            prefs.edit()
                .remove(PREF_ACTIVE_NOTEBOOK)
                .remove(PREF_ACTIVE_NOTEBOOK_NAME)
                .commit()
            activeIdChanges.value = PLACEHOLDER_NOTEBOOK_ID
            return null
        }

        val currentStillValid = remaining.find {
            it.id == currentActivePref && it.id != deletedId && File(root, it.id).let { f -> f.exists() && f.isDirectory }
        }
        val chosen = currentStillValid ?: remaining.first()
        prefs.edit()
            .putString(PREF_ACTIVE_NOTEBOOK, chosen.id)
            .putString(PREF_ACTIVE_NOTEBOOK_NAME, chosen.name)
            .commit()
        activeIdChanges.value = chosen.id
        return chosen
    }

    /**
     * Deletes a notebook and its directory completely.
     * Supports deleting any notebook (even the last remaining one, transitioning cleanly to null / empty "Deklo" placeholder).
     */
    @Synchronized
    fun deleteNotebook(notebookId: String): Boolean {
        return deleteNotebookWithResult(notebookId) is DeleteNotebookResult.Success
    }

    /**
     * Deletes a notebook backup snapshot from internal `System_Backups/` (Reserve tab).
     */
    @Synchronized
    fun deleteSystemBackupNotebook(fileName: String, displayName: String): Boolean {
        return try {
            val sysDir = getSystemBackupsDirectory()
            val cleanName = ExportSharingManager.stripNotebookPrefix(displayName).ifBlank { DEFAULT_NOTEBOOK_ID }
            val prefixedName = ExportSharingManager.buildNotebookFileName(cleanName, defaultName = DEFAULT_NOTEBOOK_ID)
            val legacyName = "${ExportSharingManager.sanitizeFileName(cleanName, defaultName = DEFAULT_NOTEBOOK_ID)}.json"
            var deleted = false
            listOf(
                File(sysDir, fileName),
                File(sysDir, "$fileName.bak"),
                File(sysDir, prefixedName),
                File(sysDir, "$prefixedName.bak"),
                File(sysDir, legacyName),
                File(sysDir, "$legacyName.bak")
            ).forEach { target ->
                if (target.exists() && target.isFile) {
                    if (target.delete()) deleted = true
                }
            }
            deleted
        } catch (e: Exception) {
            Log.w(TAG, "Error deleting system backup notebook $fileName: ${e.message}")
            false
        }
    }

    /**
     * Saves settings for the currently active notebook (no-op if placeholder is active).
     */
    @Synchronized
    fun saveActiveSettings(settings: NotebookSettings): Boolean {
        val activeId = getActiveNotebookId()
        if (isPlaceholderId(activeId)) return false
        return saveNotebookSettings(activeId, settings)
    }

    @Synchronized
    fun loadNotebookSettings(notebookId: String): NotebookSettings {
        if (isPlaceholderId(notebookId)) return NotebookSettings(notebookName = PLACEHOLDER_NOTEBOOK_NAME, origin = NotebookOrigin.APP_PLACEHOLDER)
        val cleanFallback = ExportSharingManager.stripNotebookPrefix(notebookId).ifBlank { notebookId }
        val folder = File(getRootDirectory(), notebookId)
        val file = File(folder, SETTINGS_FILE_NAME)
        if (!file.exists()) return NotebookSettings(notebookName = cleanFallback)
        return try {
            val parsed = NotebookSettings.fromJson(file.readText(), fallbackName = cleanFallback)
            parsed.copy(
                notebookName = parsed.notebookName.trim().ifBlank { cleanFallback }
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error loading notebook settings for $notebookId", e)
            NotebookSettings(notebookName = cleanFallback)
        }
    }

    @Synchronized
    fun saveNotebookSettings(notebookId: String, settings: NotebookSettings): Boolean {
        if (isPlaceholderId(notebookId)) return false
        val existingEntry = loadOrCreateRegistryLocked().active.find { it.id == notebookId } ?: return false
        return try {
            val cleanName = settings.notebookName.trim().ifBlank { existingEntry.name }
            val cleanSettings = settings.copy(notebookName = cleanName, origin = existingEntry.origin)
            val folder = File(getRootDirectory(), notebookId)
            if (!folder.exists() || !folder.isDirectory) return false
            val file = File(folder, SETTINGS_FILE_NAME)
            writeAtomic(file, cleanSettings.toJson())
            syncNotebookFileToNotebooksSubfolder(notebookId)
            backupManager?.scheduleBackup(notebookId)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Error saving notebook settings", e)
            false
        }
    }

    /**
     * Normalized deduplication key for comparing history entries by word/sentence and grammatical type.
     */
    fun normalizeHistoryKey(word: String, type: String): String {
        return "${word.trim().lowercase()}_${type.trim().lowercase()}"
    }

    /**
     * Cumulatively merges `incomingItems` into `existingItems` without losing or reordering
     * any existing entries, and without creating duplicate entries.
     * Existing entries keep their original position and timestamp as their content is updated.
     */
    fun mergeItemsCumulatively(
        existingItems: List<WordHistoryEntity>,
        incomingItems: List<WordHistoryEntity>,
        editedTranslationKey: String? = null
    ): List<WordHistoryEntity> {
        val retained = existingItems.associateByTo(LinkedHashMap()) { normalizeHistoryKey(it.word, it.type) }
        val added = LinkedHashMap<String, WordHistoryEntity>()
        val usedIds = retained.values.mapTo(HashSet()) { it.id }
        var nextId = usedIds.maxOrNull() ?: 0L
        for (item in incomingItems) {
            if (item.word.isBlank() || item.word.trim().equals("null", ignoreCase = true)) continue
            val key = normalizeHistoryKey(item.word, item.type)
            val previous = retained[key] ?: added[key]
            if (previous == null) {
                val id = if (item.id > 0 && usedIds.add(item.id)) item.id else {
                    do { nextId++ } while (!usedIds.add(nextId))
                    nextId
                }
                added[key] = item.copy(id = id)
            } else {
                val updated = item.copy(
                    id = previous.id,
                    timestamp = previous.timestamp,
                    data = item.data.ifBlank { previous.data },
                    rawJsonResult = item.rawJsonResult.ifBlank { previous.rawJsonResult },
                    meaningEnglish = item.meaningEnglish.ifBlank { previous.meaningEnglish },
                    manualTranslation = if (key == editedTranslationKey) item.manualTranslation else item.manualTranslation.ifBlank { previous.manualTranslation },
                    gender = item.gender.ifBlank { previous.gender },
                    genderArticle = item.genderArticle.ifBlank { previous.genderArticle }
                )
                if (key in retained) retained[key] = updated else added[key] = updated
            }
        }
        return added.values + retained.values
    }

    @Synchronized
    internal fun currentNotebookHistory(id: String): List<WordHistoryEntity> = loadNotebookHistory(id)

    internal fun mergeImportedHistory(entries: List<WordHistoryEntity>): List<WordHistoryEntity> =
        mergeItemsCumulatively(emptyList(), entries.sortedBy { it.timestamp })
            .sortedByDescending { it.timestamp }

    private fun writeAtomic(file: File, content: String) {
        val atomicFile = android.util.AtomicFile(file)
        val stream = atomicFile.startWrite()
        try {
            stream.write(content.toByteArray(Charsets.UTF_8))
            atomicFile.finishWrite(stream)
        } catch (e: Exception) {
            atomicFile.failWrite(stream)
            throw e
        }
    }

    /**
     * Resolves the display name of a notebook by ID without triggering full recursive initialization.
     */
    private fun resolveCleanNotebookDisplayName(notebookId: String): String {
        if (isPlaceholderId(notebookId)) return PLACEHOLDER_NOTEBOOK_NAME
        val folder = File(getRootDirectory(), notebookId)
        val settingsFile = File(folder, SETTINGS_FILE_NAME)
        val rawName = if (settingsFile.exists()) {
            try {
                NotebookSettings.fromJson(settingsFile.readText(), fallbackName = notebookId).notebookName
            } catch (_: Throwable) {
                notebookId
            }
        } else {
            notebookId
        }
        return rawName.trim().ifBlank { PLACEHOLDER_NOTEBOOK_NAME }
    }

    private fun loadSystemBackupHistoryByName(displayName: String): List<WordHistoryEntity> {
        val cleanName = ExportSharingManager.stripNotebookPrefix(displayName).ifBlank { PLACEHOLDER_NOTEBOOK_NAME }
        val sysDir = getSystemBackupsDirectory()
        val prefixedFile = File(sysDir, ExportSharingManager.buildNotebookFileName(cleanName, defaultName = PLACEHOLDER_NOTEBOOK_NAME))
        val legacyFile = File(sysDir, "${ExportSharingManager.sanitizeFileName(cleanName, defaultName = PLACEHOLDER_NOTEBOOK_NAME)}.json")
        val targetFile = when {
            prefixedFile.exists() && prefixedFile.length() > 0L -> prefixedFile
            legacyFile.exists() && legacyFile.length() > 0L -> legacyFile
            else -> return emptyList()
        }
        return try {
            val text = targetFile.readText(Charsets.UTF_8).trim()
            if (text.startsWith("[")) {
                parseJsonHistory(text)
            } else if (text.startsWith("{")) {
                val root = JSONObject(text)
                val arr = root.optJSONArray("words") ?: root.optJSONArray("history")
                if (arr != null) parseJsonHistory(arr.toString()) else emptyList()
            } else {
                emptyList()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error loading system backup history for $cleanName: ${e.message}")
            emptyList()
        }
    }

    /**
     * Loads the cumulative internal backup history for a notebook from `System_Backups/Notebook_<Name>.json`
     * (matching by notebook_id when available, with fallback to display name).
     */
    @Synchronized
    fun loadSystemBackupHistory(notebookId: String = getActiveNotebookId()): List<WordHistoryEntity> {
        if (isPlaceholderId(notebookId)) return emptyList()
        val cleanName = resolveCleanNotebookDisplayName(notebookId)
        val sysDir = getSystemBackupsDirectory()
        val expectedById = runCatching {
            sysDir.listFiles { f -> f.isFile && f.name.endsWith(".json", ignoreCase = true) && !f.name.startsWith(".") }
                ?.firstOrNull { file ->
                    val txt = runCatching { file.readText(Charsets.UTF_8).trim() }.getOrDefault("")
                    txt.startsWith("{") && runCatching { JSONObject(txt).optString("notebook_id") == notebookId }.getOrDefault(false)
                }
        }.getOrNull()
        if (expectedById != null) {
            return runCatching {
                val root = JSONObject(expectedById.readText(Charsets.UTF_8))
                val arr = root.optJSONArray("words") ?: root.optJSONArray("history")
                if (arr != null) parseJsonHistory(arr.toString()) else emptyList()
            }.getOrElse { emptyList() }
        }
        return loadSystemBackupHistoryByName(cleanName)
    }

    /**
     * Writes the cumulative internal backup file `System_Backups/Notebook_<Name>.json` for a notebook.
     */
    @Synchronized
    fun saveSystemBackupHistory(notebookId: String, items: List<WordHistoryEntity>): Boolean {
        if (isPlaceholderId(notebookId)) return false
        return try {
            val cleanName = resolveCleanNotebookDisplayName(notebookId)
            val settings = loadNotebookSettings(notebookId).copy(notebookName = cleanName)
            val serializedWords = serializeHistoryToJson(items)
            val jsonObj = JSONObject().apply {
                put("version", 2)
                put("notebook_id", notebookId)
                put("notebook_name", cleanName)
                put("notebookName", cleanName)
                put("exported_at", System.currentTimeMillis())
                put("settings", settings.toExportSettingsJson())
                put("words", serializedWords)
                put("history", serializedWords)
            }
            val sysDir = getSystemBackupsDirectory()
            val fileName = ExportSharingManager.buildNotebookFileName(cleanName, defaultName = PLACEHOLDER_NOTEBOOK_NAME)
            val targetFile = File(sysDir, fileName)
            writeAtomic(targetFile, jsonObj.toString(2))
            true
        } catch (e: Exception) {
            Log.w(TAG, "Failed saving system backup history for $notebookId: ${e.message}")
            false
        }
    }

    /**
     * Cumulatively merges `incomingItems` into the internal system backup `System_Backups/Notebook_<Name>.json`.
     */
    @Synchronized
    fun syncInternalBackupCumulatively(notebookId: String, incomingItems: List<WordHistoryEntity>, editedTranslationKey: String? = null) {
        if (isPlaceholderId(notebookId) || incomingItems.isEmpty()) return
        val existingBackup = loadSystemBackupHistory(notebookId)
        val merged = mergeItemsCumulatively(existingBackup, incomingItems, editedTranslationKey)
        saveSystemBackupHistory(notebookId, merged)
    }

    /**
     * Deletes a single specific entry from the internal system backup `System_Backups/Notebook_<Name>.json`.
     */
    @Synchronized
    private fun deleteFromInternalSystemBackup(
        notebookId: String,
        id: Long,
        word: String? = null,
        type: String? = null
    ) {
        if (isPlaceholderId(notebookId)) return
        try {
            val existingBackup = loadSystemBackupHistory(notebookId).toMutableList()
            if (existingBackup.isEmpty()) return
            val removed = existingBackup.removeAll {
                ((word == null || type == null) && it.id == id) || (word != null && type != null &&
                    it.word.trim().equals(word.trim(), ignoreCase = true) &&
                    it.type.trim().equals(type.trim(), ignoreCase = true))
            }
            if (removed) {
                saveSystemBackupHistory(notebookId, existingBackup)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error deleting item from internal system backup: ${e.message}")
        }
    }

    /**
     * Loads the search history items for the active notebook (empty when placeholder is active).
     */
    @Synchronized
    fun loadActiveHistory(): List<WordHistoryEntity> {
        val activeId = getActiveNotebookId()
        if (isPlaceholderId(activeId)) return emptyList()
        return loadNotebookHistory(activeId)
    }

    /**
     * Loads the local Primary storage history for a notebook without querying external SAF folders.
     */
    @Synchronized
    fun loadNotebookHistoryLocalOnly(notebookId: String): List<WordHistoryEntity> {
        if (isPlaceholderId(notebookId)) return emptyList()
        val folder = File(getRootDirectory(), notebookId)
        val file = File(folder, HISTORY_FILE_NAME)
        if (file.exists() || File(file.path + ".bak").exists()) {
            return try {
                val content = android.util.AtomicFile(file).readFully().toString(Charsets.UTF_8).trim()
                parseJsonHistory(content)
            } catch (e: Exception) {
                Log.e(TAG, "Error loading notebook history for $notebookId", e)
                emptyList()
            }
        }
        return emptyList()
    }

    /**
     * Saves history items directly to local Primary storage (`System_Backups/Notizbücher/<id>/history.json`
     * and `Notebooks/Notebook_<Name>.json`) without triggering external backup jobs.
     */
    @Synchronized
    fun saveNotebookHistoryLocalOnly(notebookId: String, items: List<WordHistoryEntity>): Boolean {
        if (isPlaceholderId(notebookId)) return false
        val folder = File(getRootDirectory(), notebookId)
        if (!folder.exists() || !folder.isDirectory) return false
        val file = File(folder, HISTORY_FILE_NAME)
        return try {
            val jsonArray = serializeHistoryToJson(items)
            writeAtomic(file, jsonArray.toString(2))
            val stamp = file.lastModified() xor (file.length() shl 16)
            wordCountCache[file.absolutePath] = stamp to items.size
            syncNotebookFileToNotebooksSubfolder(notebookId)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Error saving local notebook history for $notebookId", e)
            false
        }
    }

    private fun commitHistory(notebookId: String, items: List<WordHistoryEntity>): Boolean {
        if (isPlaceholderId(notebookId)) return false
        backupManager?.commitPrimary(notebookId, items)
        return saveNotebookHistoryLocalOnly(notebookId, items)
    }

    @Synchronized
    fun loadNotebookHistory(notebookId: String): List<WordHistoryEntity> {
        if (isPlaceholderId(notebookId)) return emptyList()
        val external = backupManager?.loadHistoryFromPrimary(notebookId) ?: return loadNotebookHistoryLocalOnly(notebookId)
        if (loadNotebookHistoryLocalOnly(notebookId) != external) {
            val cache = File(File(getRootDirectory(), notebookId), HISTORY_FILE_NAME)
            writeAtomic(cache, serializeHistoryToJson(external).toString())
            wordCountCache.remove(cache.absolutePath)
        }
        return external
    }

    /**
     * Saves the search history items to the active notebook.
     */
    @Synchronized
    fun saveActiveHistory(items: List<WordHistoryEntity>, triggerBackup: Boolean = true): Boolean {
        val activeId = getActiveNotebookId()
        if (isPlaceholderId(activeId)) return false
        val savedLocal = commitHistory(activeId, items)
        if (!savedLocal) return false
        if (triggerBackup && items.isNotEmpty()) {
            syncInternalBackupCumulatively(activeId, items)
            backupManager?.scheduleBackup(activeId)
        }
        return savedLocal
    }

    /**
     * Updates ONLY the Primary Storage for the active notebook (used by `clearHistoryByType` / partial primary clear),
     * leaving all Backup Storages untouched.
     */
    @Synchronized
    fun saveActiveHistoryPrimaryOnly(items: List<WordHistoryEntity>): Boolean {
        val activeId = getActiveNotebookId()
        if (isPlaceholderId(activeId)) return false
        return commitHistory(activeId, items)
    }

    @Synchronized
    fun appendOrUpdateItemInActiveHistory(item: WordHistoryEntity, translationEdited: Boolean = false): Boolean {
        val activeId = getActiveNotebookId()
        if (isPlaceholderId(activeId)) return false
        return appendOrUpdateItemInNotebook(activeId, item, translationEdited)
    }

    @Synchronized
    fun appendOrUpdateItemInNotebook(notebookId: String, item: WordHistoryEntity, translationEdited: Boolean = false): Boolean {
        if (isPlaceholderId(notebookId)) return false
        if (listAllNotebooks().none { it.id == notebookId }) return false
        val activeId = notebookId
        val items = loadNotebookHistory(notebookId).toMutableList()
        val targetKey = normalizeHistoryKey(item.word, item.type)
        val existingIndex = items.indexOfFirst {
            normalizeHistoryKey(it.word, it.type) == targetKey
        }

        val effectiveItem: WordHistoryEntity
        val saved: Boolean
        if (existingIndex >= 0) {
            val existing = items[existingIndex]
            val effectiveManual = if (translationEdited || item.manualTranslation.isNotBlank()) {
                item.manualTranslation
            } else {
                existing.manualTranslation
            }
            effectiveItem = existing.copy(
                meaningEnglish = item.meaningEnglish.ifBlank { existing.meaningEnglish },
                data = item.data.ifBlank { existing.data },
                rawJsonResult = item.rawJsonResult.ifBlank { existing.rawJsonResult },
                gender = item.gender.ifBlank { existing.gender },
                genderArticle = item.genderArticle.ifBlank { existing.genderArticle },
                manualTranslation = effectiveManual
            )
            if (effectiveItem != existing) {
                items[existingIndex] = effectiveItem
                saved = commitHistory(activeId, items)
            } else {
                saved = true
            }
        } else {
            val updated = mergeItemsCumulatively(items, listOf(item))
            effectiveItem = updated.first()
            items.clear()
            items.addAll(updated)
            saved = commitHistory(activeId, items)
        }

        if (!saved) return false

        try {
            syncInternalBackupCumulatively(activeId, items, targetKey.takeIf { translationEdited })
        } catch (e: Exception) {
            Log.e(TAG, "Error syncing internal system backup", e)
        }

        try {
            backupManager?.syncEntryAdded(activeId, effectiveItem, fullUpdatedItems = items, editedTranslationKey = targetKey.takeIf { translationEdited })
        } catch (e: Exception) {
            Log.e(TAG, "Error syncing added entry to backups", e)
        }
        return saved
    }

    @Synchronized
    fun deleteItemInActiveHistory(id: Long, word: String? = null, type: String? = null): Boolean {
        val activeId = getActiveNotebookId()
        if (isPlaceholderId(activeId)) return false
        val items = loadActiveHistory().toMutableList()
        val removed = items.removeAll {
            ((word == null || type == null) && it.id == id) || (word != null && type != null &&
                it.word.trim().equals(word.trim(), ignoreCase = true) &&
                it.type.trim().equals(type.trim(), ignoreCase = true))
        }
        if (removed) {
            commitHistory(activeId, items)
        }
        deleteFromInternalSystemBackup(activeId, id, word, type)
        try {
            backupManager?.syncEntryDeleted(activeId, id, word, type, fullUpdatedItems = items)
        } catch (e: Exception) {
            Log.e(TAG, "Error syncing deleted entry to backups", e)
        }
        return true
    }

    @Synchronized
    fun clearActiveHistory(): Boolean {
        val activeId = getActiveNotebookId()
        if (isPlaceholderId(activeId)) return true
        return commitHistory(activeId, emptyList())
    }

    @Synchronized
    fun promoteSystemBackupToPrimary(notebookId: String = getActiveNotebookId()): List<WordHistoryEntity> {
        if (isPlaceholderId(notebookId)) return emptyList()
        val backupBaseline = loadSystemBackupHistory(notebookId)
        commitHistory(notebookId, backupBaseline)
        saveSystemBackupHistory(notebookId, backupBaseline)
        try {
            backupManager?.syncPromotedBaselineToAllFolders(notebookId, backupBaseline)
        } catch (e: Exception) {
            Log.w(TAG, "Error syncing promoted system backup baseline to folders: ${e.message}")
        }
        return backupBaseline
    }

    /**
     * Scans `Documents/Deklination/System_Backups/` for notebook backup `.json` files
     * (excluding raw internal state/archive files like `history.json`, `settings.json`,
     * `legacy_root_*`, and `archived_*`).
     */
    @Synchronized
    fun listSystemBackupNotebooks(): List<BackupNotebookEntry> {
        val sysDir = getSystemBackupsDirectory()
        val files = try {
            sysDir.listFiles { f ->
                f.isFile &&
                    f.name.endsWith(".json", ignoreCase = true) &&
                    !f.name.startsWith(".") &&
                    !f.name.equals(HISTORY_FILE_NAME, ignoreCase = true) &&
                    !f.name.equals(SETTINGS_FILE_NAME, ignoreCase = true) &&
                    !f.name.startsWith("legacy_root_", ignoreCase = true) &&
                    !f.name.startsWith("archived_", ignoreCase = true)
            } ?: emptyArray()
        } catch (_: Throwable) {
            emptyArray()
        }

        val entries = files.mapNotNull { file ->
            try {
                val text = file.readText(Charsets.UTF_8).trim()
                if (text.isEmpty()) return@mapNotNull null

                val fallbackName = ExportSharingManager.stripNotebookPrefix(
                    file.name.removeSuffix(".json").removeSuffix(".JSON")
                ).trim().ifBlank { DEFAULT_NOTEBOOK_ID }

                var displayName = fallbackName
                var storedId = ""
                var wordCount = 0
                var themeColorId = "Dunkelblau"

                if (text.startsWith("[")) {
                    val arr = JSONArray(text)
                    wordCount = arr.length()
                } else if (text.startsWith("{")) {
                    val root = JSONObject(text)
                    val arr = root.optJSONArray("words") ?: root.optJSONArray("history") ?: return@mapNotNull null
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
                    return@mapNotNull null
                }

                BackupNotebookEntry(
                    uniqueKey = "system::${file.name}",
                    notebookId = storedId.ifBlank { sanitizeFileName(displayName).ifBlank { DEFAULT_NOTEBOOK_ID } },
                    displayName = displayName,
                    wordCount = wordCount,
                    lastModified = file.lastModified(),
                    themeColorId = themeColorId,
                    sourceType = BackupNotebookSourceType.SYSTEM_BACKUP,
                    sourceLabel = SYSTEM_BACKUPS_SUBFOLDER,
                    sourceFolderUri = null,
                    fileName = file.name
                )
            } catch (e: Exception) {
                Log.w(TAG, "Error inspecting system backup file ${file.name}: ${e.message}")
                null
            }
        }

        // Prefer prefixed `Notebook_<Name>.json` over legacy `<Name>.json` if both exist in System_Backups
        return entries
            .groupBy { it.notebookId.ifBlank { it.displayName.trim().lowercase(Locale.ROOT) } }
            .values
            .mapNotNull { group ->
                group.maxByOrNull { entry ->
                    val prefixScore = if (entry.fileName.startsWith(ExportSharingManager.NOTEBOOK_FILE_PREFIX, ignoreCase = true)) 1_000_000_000L else 0L
                    val wordScore = entry.wordCount.toLong() * 1000L
                    prefixScore + wordScore + (entry.lastModified / 1000L)
                }
            }
            .sortedWith(String.CASE_INSENSITIVE_ORDER.let { cmp ->
                Comparator { a, b -> cmp.compare(a.displayName.trim(), b.displayName.trim()) }
            })
    }

    /**
     * Reads full words and optional settings from an internal `System_Backups/` JSON file.
     */
    fun readSystemBackupSnapshot(fileName: String): Pair<List<WordHistoryEntity>, NotebookSettings?> {
        return try {
            val file = File(getSystemBackupsDirectory(), fileName)
            if (!file.exists() || !file.isFile) return emptyList<WordHistoryEntity>() to null
            val text = file.readText(Charsets.UTF_8).trim()
            parseBackupSnapshotContent(text, fileName)
        } catch (e: Exception) {
            Log.w(TAG, "Failed reading system backup snapshot $fileName: ${e.message}")
            emptyList<WordHistoryEntity>() to null
        }
    }

    /**
     * Parses a JSON snapshot string into (words, optional settings).
     */
    fun parseBackupSnapshotContent(text: String, fallbackFileName: String): Pair<List<WordHistoryEntity>, NotebookSettings?> {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return emptyList<WordHistoryEntity>() to null
        return when (val parsed = parseImportedJson(trimmed, fallbackFileName)) {
            is ImportedJsonResult.SingleNotebook -> parsed.words to parsed.settings
            is ImportedJsonResult.MultipleNotebooks -> {
                val first = parsed.packages.firstOrNull()
                if (first != null) first.words to first.settings else emptyList<WordHistoryEntity>() to null
            }
            ImportedJsonResult.EmptyOrInvalid -> emptyList<WordHistoryEntity>() to null
        }
    }

    /**
     * Returns raw JSON text for a backup snapshot stored in `System_Backups/`.
     */
    fun readSystemBackupRawJson(fileName: String): String? {
        return try {
            val file = File(getSystemBackupsDirectory(), fileName)
            if (file.exists() && file.isFile) file.readText(Charsets.UTF_8) else null
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Promotes a backup notebook snapshot to become an active Primary notebook using a stable ID.
     * Matches existing active notebook ONLY by explicit [targetNotebookId], never overwriting another
     * notebook solely by display name. If no matching active ID exists, creates a new isolated notebook
     * with origin = BACKUP_PROMOTED (applying the duplicate-name prefix rule if needed).
     */
    @Synchronized
    fun promoteBackupSnapshot(
        displayName: String,
        words: List<WordHistoryEntity>,
        importedSettings: NotebookSettings? = null,
        targetNotebookId: String? = null
    ): Notebook {
        ensureInitialized()
        val allActive = listAllNotebooks()
        val existingMatch = targetNotebookId?.let { id -> allActive.find { it.id == id } }

        val finalTargetId: String
        if (existingMatch != null) {
            finalTargetId = existingMatch.id
            val localSettings = loadNotebookSettings(finalTargetId)
            val cleanDisplay = existingMatch.name
            val effectiveSettings = if (importedSettings != null) {
                localSettings.copy(
                    notebookName = cleanDisplay,
                    themeColorId = importedSettings.themeColorId.ifBlank { localSettings.themeColorId },
                    themeMode = importedSettings.themeMode.ifBlank { localSettings.themeMode }
                )
            } else {
                localSettings.copy(notebookName = cleanDisplay)
            }
            val folder = File(getRootDirectory(), finalTargetId)
            writeAtomic(File(folder, SETTINGS_FILE_NAME), effectiveSettings.toJson())
        } else {
            val uniqueDisplay = formatDuplicateNotebookName(displayName, allActive)
            finalTargetId = generateImmutableNotebookId()
            val folder = File(getRootDirectory(), finalTargetId).apply { mkdirs() }
            val effectiveSettings = (importedSettings ?: NotebookSettings(notebookName = uniqueDisplay)).copy(
                notebookName = uniqueDisplay,
                customApiKey = "",
                openRouterApiKey = "",
                storageFolderUri = "",
                origin = NotebookOrigin.BACKUP_PROMOTED
            )
            writeAtomic(File(folder, SETTINGS_FILE_NAME), effectiveSettings.toJson())
            writeAtomic(File(folder, HISTORY_FILE_NAME), "[]")

            val registry = loadOrCreateRegistryLocked()
            registry.active.add(
                RegistryActiveEntry(
                    id = finalTargetId,
                    name = uniqueDisplay,
                    origin = NotebookOrigin.BACKUP_PROMOTED,
                    createdAt = System.currentTimeMillis()
                )
            )
            saveRegistryLocked(registry)
        }

        commitHistory(finalTargetId, words)
        saveSystemBackupHistory(finalTargetId, words)
        setActiveNotebookId(finalTargetId)

        try {
            backupManager?.syncPromotedBaselineToAllFolders(finalTargetId, words)
        } catch (e: Exception) {
            Log.w(TAG, "Error syncing promoted backup snapshot to folders: ${e.message}")
        }

        return getActiveNotebook()
    }

    // =========================================================================
    // Direct JSON Export and Import (Direct JSON, zero ZIP compression)
    // =========================================================================

    /**
     * Builds a formatted JSON string for a notebook with the given words list.
     */
    fun buildNotebookJsonString(notebookId: String, items: List<WordHistoryEntity>): String {
        val notebook = listAllNotebooks().find { it.id == notebookId }
        val name = (notebook?.name ?: resolveCleanNotebookDisplayName(notebookId)).trim().ifBlank { PLACEHOLDER_NOTEBOOK_NAME }
        val settings = loadNotebookSettings(notebookId)

        val obj = JSONObject().apply {
            put("version", 2)
            put("notebook_id", notebookId)
            put("notebook_name", name)
            put("notebookName", name)
            put("exported_at", System.currentTimeMillis())
            put("settings", settings.toExportSettingsJson())
            put("words", serializeHistoryToJson(items))
            put("history", serializeHistoryToJson(items))
        }
        return obj.toString(2)
    }

    /**
     * Exports a single notebook to a formatted JSON string.
     */
    fun exportNotebookToJsonString(notebookId: String): String {
        if (isPlaceholderId(notebookId)) return "{}"
        return buildNotebookJsonString(notebookId, currentNotebookHistory(notebookId))
    }

    /**
     * Exports all or selected notebooks into a single combined JSON string.
     */
    @Synchronized
    fun exportNotebooksCombinedJsonString(notebookIds: List<String> = emptyList()): String {
        val all = listAllNotebooks()
        val targets = if (notebookIds.isEmpty()) all else all.filter { it.id in notebookIds }
        val rootObj = JSONObject().apply {
            put("version", 2)
            put("exported_at", System.currentTimeMillis())
        }

        val notebooksArray = JSONArray()
        for (nb in targets) {
            val cleanName = nb.name.trim().ifBlank { nb.id }
            val items = currentNotebookHistory(nb.id)
            val settings = loadNotebookSettings(nb.id)
            val sectionObj = JSONObject().apply {
                put("notebook_id", nb.id)
                put("notebook_name", cleanName)
                put("notebookName", cleanName)
                put("settings", settings.toExportSettingsJson())
                put("words", serializeHistoryToJson(items))
                put("history", serializeHistoryToJson(items))
            }
            notebooksArray.put(sectionObj)
            rootObj.put(cleanName, sectionObj)
        }
        rootObj.put("notebooks", notebooksArray)
        return rootObj.toString(2)
    }

    /**
     * Exports all or selected notebooks as individual JSON files (`Notebook_<Name>.json`)
     * into the `Notebooks/` subfolder of a SAF folder (treeUri).
     */
    fun exportNotebooksToTreeUri(context: Context, treeUri: Uri, notebookIds: List<String> = emptyList()): Int {
        val all = listAllNotebooks()
        val targets = if (notebookIds.isEmpty()) all else all.filter { it.id in notebookIds }
        val documentDir = androidx.documentfile.provider.DocumentFile.fromTreeUri(context, treeUri) ?: return 0
        if (!documentDir.canWrite()) return 0

        val targetSubDir = if (documentDir.name?.equals(NOTEBOOKS_SUBFOLDER, ignoreCase = true) == true) {
            documentDir
        } else {
            try {
                if (documentDir.findFile(EXPORTS_SUBFOLDER) == null) {
                    documentDir.createDirectory(EXPORTS_SUBFOLDER)
                }
                if (documentDir.findFile(SYSTEM_BACKUPS_SUBFOLDER) == null) {
                    documentDir.createDirectory(SYSTEM_BACKUPS_SUBFOLDER)
                }
            } catch (_: Exception) {}
            documentDir.findFile(NOTEBOOKS_SUBFOLDER)
                ?: documentDir.createDirectory(NOTEBOOKS_SUBFOLDER)
                ?: documentDir
        }

        var count = 0
        for (nb in targets) {
            try {
                val cleanName = nb.name.trim().ifBlank { DEFAULT_NOTEBOOK_ID }
                val items = currentNotebookHistory(nb.id)
                val settings = loadNotebookSettings(nb.id)
                val jsonString = JSONObject().apply {
                    put("version", 2)
                    put("notebook_id", nb.id)
                    put("notebook_name", cleanName)
                    put("notebookName", cleanName)
                    put("exported_at", System.currentTimeMillis())
                    put("settings", settings.toExportSettingsJson())
                    put("words", serializeHistoryToJson(items))
                    put("history", serializeHistoryToJson(items))
                }.toString(2)

                val fileName = ExportSharingManager.buildNotebookFileName(cleanName, defaultName = "Notizbuch")

                val target = targetSubDir.findFile(fileName)
                    ?: targetSubDir.createFile("application/json", fileName)
                if (target != null && ExportSharingManager.saveJsonToUri(context, target.uri, jsonString)) count++
            } catch (e: Exception) {
                Log.e(TAG, "Error writing notebook ${nb.name} to tree URI", e)
            }
        }
        return count
    }

    /**
     * Resolves a non-conflicting notebook name using a leading numeric prefix (`2 · Name`).
     */
    fun resolveUniqueNotebookName(baseName: String): String {
        return formatDuplicateNotebookName(baseName, listAllNotebooks())
    }

    /**
     * Parses an arbitrary JSON string into either a single notebook or multiple notebooks representation.
     */
    fun parseImportedJson(jsonString: String, fallbackFileName: String = "Importiertes_Notizbuch"): ImportedJsonResult {
        val trimmed = jsonString.trim()
        if (trimmed.isEmpty()) return ImportedJsonResult.EmptyOrInvalid

        val cleanFallback = ExportSharingManager.stripNotebookPrefix(
            fallbackFileName.removeSuffix(".json").removeSuffix(".JSON").trim()
        ).ifBlank { "Importiertes_Notizbuch" }

        try {
            if (trimmed.startsWith("[")) {
                val items = parseJsonHistory(trimmed)
                return if (items.isNotEmpty()) {
                    ImportedJsonResult.SingleNotebook(cleanFallback, items, null)
                } else {
                    ImportedJsonResult.EmptyOrInvalid
                }
            }

            val rootObj = JSONObject(trimmed)

            if (rootObj.has("words") || rootObj.has("history")) {
                val wordsArray = rootObj.optJSONArray("words") ?: rootObj.optJSONArray("history")
                val rawName = rootObj.optString("notebook_name").ifBlank { rootObj.optString("notebookName") }.trim()
                val name = ExportSharingManager.stripNotebookPrefix(rawName).ifBlank { cleanFallback }
                val items = if (wordsArray != null) parseJsonHistory(wordsArray.toString()) else emptyList()
                val settingsObj = rootObj.optJSONObject("settings")
                val settings = if (settingsObj != null) NotebookSettings.parseFromExportSettingsJson(settingsObj, name) else null
                return if (items.isNotEmpty() || settings != null) {
                    ImportedJsonResult.SingleNotebook(name, items, settings)
                } else {
                    ImportedJsonResult.EmptyOrInvalid
                }
            }

            val notebooksArray = rootObj.optJSONArray("notebooks")
            if (notebooksArray != null && notebooksArray.length() > 0) {
                val packages = mutableListOf<ImportedNotebookPackage>()
                for (i in 0 until notebooksArray.length()) {
                    val itemObj = notebooksArray.getJSONObject(i)
                    val rawName = itemObj.optString("notebook_name").ifBlank { itemObj.optString("notebookName", "Notizbuch ${i + 1}") }
                    val name = ExportSharingManager.stripNotebookPrefix(rawName).ifBlank { "Notizbuch ${i + 1}" }
                    val wordsArray = itemObj.optJSONArray("words") ?: itemObj.optJSONArray("history")
                    val items = if (wordsArray != null) parseJsonHistory(wordsArray.toString()) else emptyList()
                    val settingsObj = itemObj.optJSONObject("settings")
                    val settings = if (settingsObj != null) NotebookSettings.parseFromExportSettingsJson(settingsObj, name) else null
                    packages.add(ImportedNotebookPackage(name, items, settings))
                }
                return when {
                    packages.size == 1 -> ImportedJsonResult.SingleNotebook(packages[0].name, packages[0].words, packages[0].settings)
                    packages.size > 1 -> ImportedJsonResult.MultipleNotebooks(packages)
                    else -> ImportedJsonResult.EmptyOrInvalid
                }
            }

            val packages = mutableListOf<ImportedNotebookPackage>()
            val keys = rootObj.keys()
            val metadataKeys = setOf("version", "exported_at", "type", "description")

            while (keys.hasNext()) {
                val key = keys.next()
                if (key in metadataKeys) continue
                val cleanKey = ExportSharingManager.stripNotebookPrefix(key).ifBlank { key }

                val value = rootObj.opt(key)
                if (value is JSONObject) {
                    val wordsArray = value.optJSONArray("words") ?: value.optJSONArray("history")
                    val items = if (wordsArray != null) parseJsonHistory(wordsArray.toString()) else emptyList()
                    val settingsObj = value.optJSONObject("settings")
                    val settings = if (settingsObj != null) NotebookSettings.parseFromExportSettingsJson(settingsObj, cleanKey) else null
                    if (items.isNotEmpty() || settings != null) {
                        packages.add(ImportedNotebookPackage(cleanKey, items, settings))
                    }
                } else if (value is JSONArray) {
                    val items = parseJsonHistory(value.toString())
                    if (items.isNotEmpty()) {
                        packages.add(ImportedNotebookPackage(cleanKey, items, null))
                    }
                }
            }

            return when {
                packages.size > 1 -> ImportedJsonResult.MultipleNotebooks(packages)
                packages.size == 1 -> ImportedJsonResult.SingleNotebook(packages[0].name, packages[0].words, packages[0].settings)
                else -> ImportedJsonResult.EmptyOrInvalid
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error parsing imported JSON", e)
        }

        return ImportedJsonResult.EmptyOrInvalid
    }

    /**
     * Imports a single notebook as a new isolated notebook with full settings restoration.
     * Applies the leading numeric prefix rule if an active notebook already uses the same name,
     * never overwriting or merging into another notebook.
     */
    @Synchronized
    fun importSingleNotebookAsNew(
        name: String,
        words: List<WordHistoryEntity>,
        importedSettings: NotebookSettings? = null
    ): Notebook {
        ensureInitialized()
        val root = getRootDirectory()
        val existingActive = listAllNotebooks()
        val uniqueDisplayName = formatDuplicateNotebookName(name.ifBlank { "Importiertes Notizbuch" }, existingActive)
        val notebookId = generateImmutableNotebookId()
        val targetDir = File(root, notebookId).apply { mkdirs() }

        val finalSettings = (importedSettings?.copy(
            notebookName = uniqueDisplayName,
            customApiKey = "",
            openRouterApiKey = "",
            storageFolderUri = "",
            origin = NotebookOrigin.IMPORTED
        ) ?: NotebookSettings(
            notebookName = uniqueDisplayName,
            origin = NotebookOrigin.IMPORTED
        ))

        try {
            writeAtomic(File(targetDir, SETTINGS_FILE_NAME), finalSettings.toJson())
            writeAtomic(File(targetDir, HISTORY_FILE_NAME), "[]")

            val registry = loadOrCreateRegistryLocked()
            val now = System.currentTimeMillis()
            registry.active.add(
                RegistryActiveEntry(
                    id = notebookId,
                    name = uniqueDisplayName,
                    origin = NotebookOrigin.IMPORTED,
                    createdAt = now
                )
            )
            saveRegistryLocked(registry)

            check(commitHistory(notebookId, words))
            saveSystemBackupHistory(notebookId, words)
            setActiveNotebookId(notebookId)
            backupManager?.scheduleBackup(notebookId)

            return Notebook(
                id = notebookId,
                name = finalSettings.notebookName,
                lastModified = now,
                wordCount = words.size,
                settings = finalSettings,
                isPlaceholder = false,
                origin = NotebookOrigin.IMPORTED
            )
        } catch (e: Exception) {
            runCatching { targetDir.deleteRecursively() }
            val registry = loadOrCreateRegistryLocked()
            if (registry.active.removeAll { it.id == notebookId }) {
                saveRegistryLocked(registry)
            }
            throw e
        }
    }

    /**
     * Merges imported words into the currently active notebook without losing existing items.
     */
    @Synchronized
    fun importSingleNotebookMergeActive(newWords: List<WordHistoryEntity>): List<WordHistoryEntity> {
        val activeId = getActiveNotebookId()
        if (isPlaceholderId(activeId)) {
            val created = importSingleNotebookAsNew("Importiertes Notizbuch", newWords)
            return loadNotebookHistory(created.id)
        }
        val current = loadActiveHistory()
        val merged = mergeItemsCumulatively(current, newWords.sortedBy { it.timestamp })
        check(saveActiveHistory(merged)) { "Could not save imported history" }
        return merged
    }

    /**
     * Imports multiple notebooks as separate individual notebooks.
     */
    fun importMultipleNotebooksSeparate(packages: List<ImportedNotebookPackage>): List<Notebook> {
        val importedList = mutableListOf<Notebook>()
        for (pkg in packages) {
            val nb = importSingleNotebookAsNew(pkg.name, pkg.words, pkg.settings)
            importedList.add(nb)
        }
        if (importedList.isNotEmpty()) {
            setActiveNotebookId(importedList.first().id)
        }
        return importedList
    }

    /**
     * Imports multiple notebooks combined as a single notebook.
     */
    fun importMultipleNotebooksAsSingle(
        name: String,
        allWords: List<WordHistoryEntity>,
        firstSettings: NotebookSettings? = null
    ): Notebook {
        return importSingleNotebookAsNew(name, mergeImportedHistory(allWords), firstSettings)
    }

    private fun sanitizeFileName(name: String): String {
        return name.replace(fileNameSanitizeRegex, "_").trim()
    }

    fun serializeHistoryToJson(items: List<WordHistoryEntity>): JSONArray {
        val jsonArray = JSONArray()
        for (item in items) {
            val obj = JSONObject().apply {
                put("id", item.id)
                put("word", item.word)
                put("type", item.type)
                put("data", item.data)
                put("timestamp", item.timestamp)
                put("gender", item.gender)
                put("genderArticle", item.genderArticle)
                put("meaningEnglish", item.meaningEnglish)
                put("rawJsonResult", item.rawJsonResult)
                put("translationLanguage", item.translationLanguage)
                put("manualTranslation", item.manualTranslation)
                put("manual_translation", item.manualTranslation)
                put("subtitles", item.manualTranslation)
                put("custom_translation", item.manualTranslation)
                if (item.type.equals("Verb", ignoreCase = true)) {
                    val details = extractVerbQuickDetails(item)
                    put("verb", details.verb.ifBlank { item.word })
                    put("auxiliary", details.auxiliary.removeSurrounding("(", ")"))
                    put("praeteritum", details.praeteritum)
                    put("partizip1", details.partizip1)
                    put("partizip2", details.partizip2)
                    put("verb_type", details.verbType)
                    put("separable", details.separable)
                    put("case_object", details.caseObject)
                    put("english", details.englishMeaning)
                } else {
                    val details = extractNounQuickDetails(item)
                    put("singular", details.singular)
                    put("plural", details.plural)
                    put("pluralNoun", details.plural)
                    put("genitive", details.genitiveSingular)
                    put("genitiveSingular", details.genitiveSingular)
                    put("dativePlural", details.dativePlural)
                    put("english", details.englishMeaning)
                }
            }
            jsonArray.put(obj)
        }
        return jsonArray
    }

    fun parseJsonHistory(jsonString: String): List<WordHistoryEntity> {
        val result = mutableListOf<WordHistoryEntity>()
        val trimmed = jsonString.trim()
        if (trimmed.isEmpty() || trimmed == "[]") return result

        try {
            val jsonArray = JSONArray(trimmed)
            val usedIds = HashSet<Long>(jsonArray.length())
            var nextFallbackId = 1L
            for (i in 0 until jsonArray.length()) {
                val obj = jsonArray.optJSONObject(i) ?: continue
                val rawWord = obj.optSafeString("word").ifBlank {
                    obj.optSafeString("verb").ifBlank {
                        obj.optSafeString("infinitiv")
                    }
                }
                val explicitData = obj.optSafeString("data")
                val explicitRaw = obj.optSafeString("rawJsonResult")
                val baseJson = explicitData.ifBlank { explicitRaw }.ifBlank {
                    val clone = JSONObject(obj.toString())
                    clone.remove("data")
                    clone.remove("rawJsonResult")
                    clone.toString()
                }
                val data = explicitData.ifBlank { baseJson }
                val rawJsonResult = explicitRaw.ifBlank { data }
                val type = obj.optSafeString("type", "Nomen")
                val cleanWord = sanitizeHistoryWord(rawWord, data.ifBlank { rawJsonResult }, type)
                if (cleanWord.isBlank() || cleanWord.equals("null", ignoreCase = true)) {
                    continue // Skip and remove corrupted null records
                }
                val meaningEnglish = obj.optSafeString("meaningEnglish").ifBlank {
                    obj.optSafeString("english")
                }
                val gender = obj.optSafeString("gender").ifBlank {
                    obj.optSafeString("auxiliary")
                }
                val genderArticle = obj.optSafeString("genderArticle").ifBlank {
                    obj.optSafeString("partizip2")
                }
                val translationLanguage = obj.optSafeString("translationLanguage", "en")
                val manualTranslation = obj.optSafeString("manualTranslation")
                    .ifBlank { obj.optSafeString("manual_translation") }
                    .ifBlank { obj.optSafeString("subtitles") }
                    .ifBlank { obj.optSafeString("custom_translation") }

                var parsedId = obj.optLong("id", 0L)
                if (parsedId <= 0L || !usedIds.add(parsedId)) {
                    while (!usedIds.add(nextFallbackId)) {
                        nextFallbackId++
                    }
                    parsedId = nextFallbackId
                }

                result.add(
                    WordHistoryEntity(
                        id = parsedId,
                        word = cleanWord,
                        type = type,
                        data = data,
                        timestamp = obj.optLong("timestamp", System.currentTimeMillis()),
                        gender = gender,
                        genderArticle = genderArticle,
                        meaningEnglish = meaningEnglish,
                        rawJsonResult = rawJsonResult,
                        translationLanguage = translationLanguage,
                        manualTranslation = manualTranslation
                    )
                )
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error parsing history json", e)
        }
        return result
    }
}

sealed class ImportedJsonResult {
    data class SingleNotebook(
        val detectedName: String,
        val words: List<WordHistoryEntity>,
        val settings: NotebookSettings? = null
    ) : ImportedJsonResult()

    data class MultipleNotebooks(
        val packages: List<ImportedNotebookPackage>
    ) : ImportedJsonResult() {
        val notebooks: Map<String, List<WordHistoryEntity>>
            get() = packages.associate { it.name to it.words }
    }

    object EmptyOrInvalid : ImportedJsonResult()
}
