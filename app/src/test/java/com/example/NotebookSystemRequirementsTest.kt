package com.example

import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.Looper
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import com.example.data.ApiKeyManager
import com.example.data.GeminiClock
import com.example.data.local.AppDatabase
import com.example.data.local.WordHistoryEntity
import com.example.data.model.GrammarType
import com.example.data.notebook.BackupFolder
import com.example.data.notebook.DeleteNotebookResult
import com.example.data.notebook.Notebook
import com.example.data.notebook.NotebookBackupManager
import com.example.data.notebook.NotebookOrigin
import com.example.data.notebook.NotebookRepository
import com.example.data.notebook.NotebookSettings
import com.example.data.notebook.RenameNotebookResult
import com.example.data.remote.GeminiDeclensionService
import com.example.ui.MainViewModel
import com.example.ui.components.FirstSearchNameNotebookDialog
import com.example.ui.components.NotebookManagerDialog
import com.example.ui.components.NotebookSwitcher
import com.example.ui.theme.MyApplicationTheme
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w411dp-h915dp")
class NotebookSystemRequirementsTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private lateinit var application: Application

    private class FakeClock(private val now: Long = 1_700_000_000_000L) : GeminiClock {
        override fun nowMillis(): Long = now
    }

    @Before
    fun setUpCleanSandbox() = runBlocking {
        application = ApplicationProvider.getApplicationContext()
        val tempRepo = NotebookRepository(application)
        tempRepo.getBaseDeklinationDirectory().deleteRecursively()

        listOf(
            "notebook_system_prefs",
            "notebook_backup_folders_prefs",
            "api_key_preferences",
            "deklo_ai_prefs",
            "app_theme_prefs"
        ).forEach { prefName ->
            application.getSharedPreferences(prefName, Context.MODE_PRIVATE).edit().clear().commit()
        }

        val db = AppDatabase.getDatabase(application)
        db.wordHistoryDao().clearAll()
        db.searchQueryDao().clearAllQueries()
    }

    private fun buildMockGeminiService(word: String = "Tisch"): GeminiDeclensionService {
        val innerJson = """
            {
              "word": "$word",
              "gender": "Maskulin",
              "genderArticle": "der",
              "pluralNoun": "die ${word}e",
              "meaningEnglish": "table",
              "singular": [
                {"caseName":"Nominativ","question":"Wer/Was?","definiteArticleForm":"der $word","indefiniteArticleForm":"ein $word","noArticleForm":"$word"}
              ],
              "plural": [
                {"caseName":"Nominativ","question":"Wer/Was?","definiteArticleForm":"die ${word}e","indefiniteArticleForm":"${word}e","noArticleForm":"${word}e"}
              ]
            }
        """.trimIndent()
        val bodyJson = JSONObject().apply {
            put("candidates", JSONArray().apply {
                put(JSONObject().apply {
                    put("finishReason", "STOP")
                    put("content", JSONObject().apply {
                        put("role", "model")
                        put("parts", JSONArray().apply {
                            put(JSONObject().put("text", innerJson))
                        })
                    })
                })
            })
        }.toString()

        val modelsCatalogJson = JSONObject().put(
            "models",
            JSONArray().put(
                JSONObject()
                    .put("name", "models/gemini-2.5-flash-lite")
                    .put("displayName", "Gemini 2.5 Flash-Lite")
                    .put("supportedGenerationMethods", JSONArray().put("generateContent"))
            )
        ).toString()

        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                val responsePayload = if (req.url.encodedPath.endsWith("/models")) {
                    modelsCatalogJson
                } else {
                    bodyJson
                }
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("HTTP 200")
                    .body(responsePayload.toResponseBody("application/json; charset=utf-8".toMediaType()))
                    .build()
            })
            .build()

        return GeminiDeclensionService(
            context = application,
            client = client,
            clock = FakeClock(),
            geminiBaseUrl = "https://generativelanguage.googleapis.com",
            ioDispatcher = UnconfinedTestDispatcher(),
            networkCheckOverride = { true }
        )
    }

    private fun configureTestGeminiKeyAndCatalog() {
        val clock = FakeClock()
        val km = ApiKeyManager(application, clock)
        km.saveGeminiApiKey("test-key-12345")
        val catalogJson = JSONObject().put(
            "models",
            JSONArray().put(
                JSONObject()
                    .put("name", "models/gemini-2.5-flash-lite")
                    .put("displayName", "Gemini 2.5 Flash-Lite")
                    .put("supportedGenerationMethods", JSONArray().put("generateContent"))
            )
        ).toString()
        km.saveGeminiCatalogSnapshot(catalogJson, "test-key-12345", clock.nowMillis())
        km.selectUserDefaultModel("gemini-2.5-flash-lite", com.example.data.ModelProvider.GEMINI)
    }

    private fun waitUntilCondition(
        timeoutMs: Long = 5_000L,
        diagnostic: () -> String = { "" },
        predicate: () -> Boolean
    ) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!predicate() && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(15)
        }
        shadowOf(Looper.getMainLooper()).idle()
        val extra = diagnostic().takeIf { it.isNotBlank() }?.let { " | $it" }.orEmpty()
        assertTrue("Condition timed out after ${timeoutMs}ms$extra", predicate())
    }

    private fun registerExternalBackupDir(dir: File, isPrimary: Boolean = false): BackupFolder {
        val folder = BackupFolder(
            uriString = Uri.fromFile(dir).toString(),
            displayName = "/ExtBackup",
            isPrimary = isPrimary,
            isReachable = true
        )
        val prefs = application.getSharedPreferences("notebook_backup_folders_prefs", Context.MODE_PRIVATE)
        val existingArr = prefs.getString("registered_backup_folders_json", null)
            ?.takeIf { it.isNotBlank() }
            ?.let { JSONArray(it) }
            ?: JSONArray()
        existingArr.put(
            JSONObject()
                .put("uriString", folder.uriString)
                .put("displayName", folder.displayName)
                .put("isPrimary", isPrimary)
                .put("isReachable", true)
        )
        prefs.edit().putString("registered_backup_folders_json", existingArr.toString()).commit()
        return folder
    }

    private fun legacySettingsJson(name: String): String =
        JSONObject(NotebookSettings(notebookName = name).toJson()).apply {
            remove("origin")
        }.toString(2)

    // =========================================================================
    // Requirement 1: Remove existing phantom notebooks and prevent return
    // =========================================================================

    @Test
    fun req1_upgradeCleansPhantomsQuarantinesUniqueDataAndIsIdempotent() = runBlocking {
        val preRepo = NotebookRepository(application)
        val baseDir = preRepo.getBaseDeklinationDirectory()
        val internalRoot = preRepo.getRootDirectory()
        val notebooksDir = preRepo.getNotebooksDirectory()
        val sysBackupsDir = preRepo.getSystemBackupsDirectory()

        // 1. Confirmed user notebook with a number in its name ("kapitel 2") — MUST be preserved!
        val kapitel2Dir = File(internalRoot, "kapitel_2_id").apply { mkdirs() }
        File(kapitel2Dir, NotebookRepository.SETTINGS_FILE_NAME).writeText(
            NotebookSettings(notebookName = "kapitel 2", origin = NotebookOrigin.USER_CREATED).toJson()
        )
        File(kapitel2Dir, NotebookRepository.HISTORY_FILE_NAME).writeText(
            """[{"id":10,"word":"Wolke","type":"Nomen","data":"{}","timestamp":1000}]"""
        )

        // 2. Empty uncustomized app-generated "Allgemein" — MUST be removed!
        val appAllgemeinDir = File(internalRoot, "Allgemein").apply { mkdirs() }
        File(appAllgemeinDir, NotebookRepository.SETTINGS_FILE_NAME).writeText(
            legacySettingsJson("Allgemein")
        )
        File(appAllgemeinDir, NotebookRepository.HISTORY_FILE_NAME).writeText("[]")
        File(notebooksDir, "Notebook_Allgemein.json").writeText(
            """{"version":2,"notebook_name":"Allgemein","words":[]}"""
        )

        // 3. Redundant mirror dir "Notebook_kapitel 2" (only contains Wolke) — safe to permanently delete
        val redundantMirrorDir = File(internalRoot, "Notebook_kapitel 2").apply { mkdirs() }
        File(redundantMirrorDir, NotebookRepository.SETTINGS_FILE_NAME).writeText(
            legacySettingsJson("Notebook_kapitel 2")
        )
        File(redundantMirrorDir, NotebookRepository.HISTORY_FILE_NAME).writeText(
            """[{"id":11,"word":"Wolke","type":"Nomen","data":"{}","timestamp":1000}]"""
        )

        // 4. Leftover no-settings dir with unique entry "Brücke" — MUST be quarantined, NEVER silently deleted or activated
        val noSettingsDir = File(internalRoot, "Leftover_Unknown").apply { mkdirs() }
        File(noSettingsDir, NotebookRepository.HISTORY_FILE_NAME).writeText(
            """[{"id":12,"word":"Brücke","type":"Nomen","data":"{}","timestamp":2000}]"""
        )

        // 5. Empty leftover no-settings dir — permanently deleted
        val emptyLeftoverDir = File(internalRoot, "Empty_Leftover").apply { mkdirs() }

        // 6. Stale root JSON file with unique entry "Fluss" & unlinked Notebooks/ file with unique entry "Stern"
        val staleRootJson = File(baseDir, "StaleRoot.json").apply {
            writeText("""{"version":2,"notebook_name":"StaleRoot","words":[{"id":13,"word":"Fluss","type":"Nomen","data":"{}"}]}""")
        }
        val staleNotebooksJson = File(notebooksDir, "Notebook_Orphan.json").apply {
            writeText("""{"version":2,"notebook_name":"Orphan","words":[{"id":14,"word":"Stern","type":"Nomen","data":"{}"}]}""")
        }

        // 7. Backup snapshot in System_Backups — MUST stay separate from active list!
        val sysBackupOnly = File(sysBackupsDir, "Notebook_BackupOnly.json").apply {
            writeText("""{"version":2,"notebook_name":"BackupOnly","words":[{"id":15,"word":"Mond","type":"Nomen","data":"{}"}]}""")
        }

        // Point active pref at the old empty Allgemein before upgrade
        application.getSharedPreferences("notebook_system_prefs", Context.MODE_PRIVATE)
            .edit().putString("active_notebook_id", "Allgemein").commit()

        val upgradedRepo = NotebookRepository(application)
        val activeAfterUpgrade = upgradedRepo.listAllNotebooks()

        // Active list contains ONLY the confirmed user notebook "kapitel 2"
        assertEquals(listOf("kapitel 2"), activeAfterUpgrade.map { it.name })
        assertEquals("kapitel_2_id", upgradedRepo.getActiveNotebook().id)
        assertEquals(listOf("Wolke"), upgradedRepo.loadNotebookHistoryLocalOnly("kapitel_2_id").map { it.word })

        // Empty app phantom artifacts were permanently deleted
        assertFalse(appAllgemeinDir.exists())
        assertFalse(File(notebooksDir, "Notebook_Allgemein.json").exists())
        assertFalse(redundantMirrorDir.exists())
        assertFalse(emptyLeftoverDir.exists())

        // Stale root & orphan Notebooks/ JSON were moved out and NOT turned into active notebooks
        assertFalse(staleRootJson.exists())
        assertFalse(staleNotebooksJson.exists())
        assertFalse(noSettingsDir.exists())

        // Unique data from uncertain/suspected phantoms is safely preserved in Recovered_Phantoms/
        val quarantineDir = File(sysBackupsDir, NotebookRepository.RECOVERED_PHANTOMS_SUBFOLDER)
        val quarantinedText = quarantineDir.walkTopDown().filter { it.isFile }.joinToString("\n") { it.readText() }
        assertTrue("Unique entry 'Brücke' must be recoverable in quarantine", quarantinedText.contains("Brücke"))
        assertTrue("Unique entry 'Fluss' must be recoverable in quarantine", quarantinedText.contains("Fluss"))
        assertTrue("Unique entry 'Stern' must be recoverable in quarantine", quarantinedText.contains("Stern"))

        // Backup file stays in System_Backups/ untouched and not activated
        assertTrue(sysBackupOnly.exists())
        assertFalse(activeAfterUpgrade.any { it.name == "BackupOnly" })

        // Repeatability & reconnecting an external backup folder containing a stale backup copy must NOT resurrect phantoms
        val primaryDir = File(application.cacheDir, "ext_primary_${System.nanoTime()}").apply { mkdirs() }
        registerExternalBackupDir(primaryDir, isPrimary = true)
        val extDir = File(application.cacheDir, "ext_reconnect_${System.nanoTime()}").apply { mkdirs() }
        File(extDir, "Notebooks").apply { mkdirs() }.let { sub ->
            File(sub, "Notebook_StaleRoot.json").writeText(
                """{"version":2,"notebook_name":"StaleRoot","words":[{"id":13,"word":"Fluss","type":"Nomen","data":"{}"}]}"""
            )
        }
        registerExternalBackupDir(extDir, isPrimary = false)

        val repoRestarted = NotebookRepository(application)
        val backupMgr = NotebookBackupManager(application, repoRestarted)
        repoRestarted.backupManager = backupMgr
        val discoveredBackups = backupMgr.listAllBackupNotebooks()
        assertTrue(discoveredBackups.any { it.displayName == "StaleRoot" })
        assertEquals(listOf("kapitel 2"), repoRestarted.listAllNotebooks().map { it.name })
    }

    @Test
    fun req1_req2_preservesUserOrNonEmptyAllgemeinAndReplacesEmptyAppAllgemeinWithDeklo() {
        // Case A: Non-empty legacy Allgemein must be preserved
        run {
            val preRepo = NotebookRepository(application)
            val dir = File(preRepo.getRootDirectory(), "Allgemein").apply { mkdirs() }
            File(dir, NotebookRepository.SETTINGS_FILE_NAME).writeText(
                legacySettingsJson("Allgemein")
            )
            File(dir, NotebookRepository.HISTORY_FILE_NAME).writeText(
                """[{"id":1,"word":"Baum","type":"Nomen","data":"{}","timestamp":1000}]"""
            )

            val repo = NotebookRepository(application)
            val list = repo.listAllNotebooks()
            assertEquals(1, list.size)
            assertEquals("Allgemein", list.single().name)
            assertFalse(repo.getActiveNotebook().isPlaceholder)
        }

        setUpCleanSandbox()

        // Case B: Empty USER_CREATED Allgemein must be preserved
        run {
            val preRepo = NotebookRepository(application)
            val dir = File(preRepo.getRootDirectory(), "user_allg_1").apply { mkdirs() }
            File(dir, NotebookRepository.SETTINGS_FILE_NAME).writeText(
                NotebookSettings(notebookName = "Allgemein", origin = NotebookOrigin.USER_CREATED).toJson()
            )
            File(dir, NotebookRepository.HISTORY_FILE_NAME).writeText("[]")

            val repo = NotebookRepository(application)
            val list = repo.listAllNotebooks()
            assertEquals(1, list.size)
            assertEquals("Allgemein", list.single().name)
            assertEquals(NotebookOrigin.USER_CREATED, list.single().origin)
        }

        setUpCleanSandbox()

        // Case C: Empty uncustomized app Allgemein is replaced by Deklo placeholder (and keeps no file on disk)
        run {
            val preRepo = NotebookRepository(application)
            val dir = File(preRepo.getRootDirectory(), "Allgemein").apply { mkdirs() }
            File(dir, NotebookRepository.SETTINGS_FILE_NAME).writeText(
                legacySettingsJson("Allgemein")
            )
            File(dir, NotebookRepository.HISTORY_FILE_NAME).writeText("[]")

            val repo = NotebookRepository(application)
            assertTrue(repo.listAllNotebooks().isEmpty())
            val active = repo.getActiveNotebook()
            assertTrue(active.isPlaceholder)
            assertEquals("Deklo", active.name)
            assertFalse(dir.exists())
        }
    }

    // =========================================================================
    // Requirement 2: Empty default placeholder named "Deklo"
    // =========================================================================

    @Test
    fun req2_freshInstallShowsDekloPlaceholderWithZeroFilesAndHidesOnceSavedNotebookCreated() {
        val viewModel = MainViewModel(application, ioDispatcher = UnconfinedTestDispatcher())
        waitUntilCondition { viewModel.uiState.value.isStartupSettingsLoaded }

        val state = viewModel.uiState.value
        assertTrue(state.allNotebooks.isEmpty())
        assertNotNull(state.activeNotebook)
        assertTrue(state.activeNotebook!!.isPlaceholder)
        assertEquals("Deklo", state.activeNotebook!!.name)

        // Opening the app must NOT write any notebook directory, mirror JSON, or backup file for Deklo or Allgemein
        val repo = viewModel.notebookRepository
        assertEquals(0, repo.getRootDirectory().listFiles { f -> f.isDirectory }?.size ?: 0)
        assertEquals(0, repo.getNotebooksDirectory().listFiles { f -> f.isFile && !f.name.startsWith(".") }?.size ?: 0)
        assertEquals(
            0,
            repo.getSystemBackupsDirectory().listFiles { f ->
                f.isFile && f.name.endsWith(".json", ignoreCase = true) && !f.name.startsWith(".")
            }?.size ?: 0
        )

        // Render NotebookManagerDialog when empty -> shows one active "Deklo" placeholder with NO 3-dot action menu
        composeTestRule.setContent {
            MyApplicationTheme {
                NotebookManagerDialog(
                    notebooks = state.allNotebooks,
                    activeNotebookId = state.activeNotebook?.id.orEmpty(),
                    onDismiss = {},
                    onSelectNotebook = {},
                    onCreateNotebook = {},
                    onRenameNotebook = { _, _, onSuccess -> onSuccess() },
                    onDeleteNotebook = {},
                    onExportJson = {},
                    onImportJson = {},
                    onExportAllCombined = {},
                    onExportAllSeparate = {},
                    onExportSelectedClick = {},
                    appLanguage = "en"
                )
            }
        }
        composeTestRule.onNodeWithTag("primary_notebook_card_${NotebookRepository.PLACEHOLDER_NOTEBOOK_ID}").assertIsDisplayed()
        composeTestRule.onNodeWithText("Deklo").assertIsDisplayed()
        composeTestRule.onNodeWithTag("primary_notebook_menu_${NotebookRepository.PLACEHOLDER_NOTEBOOK_ID}").assertDoesNotExist()

        // Create first saved notebook -> placeholder disappears and first notebook activates
        viewModel.createNotebook("Vokabeln")
        waitUntilCondition { viewModel.uiState.value.allNotebooks.size == 1 }

        val updatedState = viewModel.uiState.value
        assertEquals(listOf("Vokabeln"), updatedState.allNotebooks.map { it.name })
        assertFalse(updatedState.activeNotebook!!.isPlaceholder)
        assertEquals("Vokabeln", updatedState.activeNotebook!!.name)
    }

    // =========================================================================
    // Requirement 3: Ask for a notebook name before saving first search
    // =========================================================================

    @Test
    fun req3_firstSearchPromptsForName_CancelDiscardsAll_ErrorRollsBack_SavePersistsOnce() = runBlocking {
        configureTestGeminiKeyAndCatalog()
        val extBackupDir = File(application.cacheDir, "req3_backup_${System.nanoTime()}").apply { mkdirs() }
        registerExternalBackupDir(extBackupDir)

        val mockService = buildMockGeminiService(word = "Tisch")
        val viewModel = MainViewModel(
            application = application,
            clock = FakeClock(),
            customGeminiService = mockService,
            ioDispatcher = UnconfinedTestDispatcher()
        )
        waitUntilCondition { viewModel.uiState.value.isStartupSettingsLoaded }

        // 1. Trigger first search from empty "Deklo" placeholder
        viewModel.onSearch("Tisch")
        waitUntilCondition(diagnostic = {
            val s = viewModel.uiState.value
            "isSearching=${s.isSearching}, err=${s.errorMessage}, genErr=${s.generationErrorState}, model=${s.selectedModel}, defaultModel=${s.defaultModel}, hasKey=${s.hasApiKey}, pending=${s.pendingFirstSearchSave}"
        }) { viewModel.uiState.value.pendingFirstSearchSave != null }

        // Before confirmation: nothing saved to notebooks, Room history, recent queries, or backup folders
        assertTrue(viewModel.notebookRepository.listAllNotebooks().isEmpty())
        assertTrue(AppDatabase.getDatabase(application).wordHistoryDao().getAllHistoryList().isEmpty())
        assertTrue(AppDatabase.getDatabase(application).searchQueryDao().getAllRecentQueries().first().isEmpty())
        assertEquals(0, extBackupDir.walkTopDown().filter { it.isFile }.count())

        // 2. Cancel/dismiss via Back -> pending result discarded, placeholder stays empty, 0 artifacts written
        assertTrue(viewModel.handleBackPress())
        val afterCancel = viewModel.uiState.value
        assertNull(afterCancel.pendingFirstSearchSave)
        assertNull(afterCancel.currentResult)
        assertTrue(afterCancel.activeNotebook!!.isPlaceholder)
        assertEquals("Deklo", afterCancel.activeNotebook!!.name)
        assertTrue(viewModel.notebookRepository.listAllNotebooks().isEmpty())
        assertTrue(AppDatabase.getDatabase(application).wordHistoryDao().getAllHistoryList().isEmpty())
        assertTrue(AppDatabase.getDatabase(application).searchQueryDao().getAllRecentQueries().first().isEmpty())
        assertEquals(0, extBackupDir.walkTopDown().filter { it.isFile }.count())

        // 3. Re-run search, then simulate a storage failure when saving notebook -> error shown, no partial notebook left!
        viewModel.onSearch("Tisch")
        waitUntilCondition { viewModel.uiState.value.pendingFirstSearchSave != null }

        val internalRoot = viewModel.notebookRepository.getRootDirectory()
        internalRoot.deleteRecursively()
        assertTrue("Replace root dir with a regular file to force mkdirs() failure", internalRoot.createNewFile())

        viewModel.confirmFirstSearchNotebookName("Mein Buch")
        waitUntilCondition { viewModel.uiState.value.firstSearchSaveError != null && !viewModel.uiState.value.isSavingFirstSearchNotebook }

        assertNotNull(viewModel.uiState.value.pendingFirstSearchSave)
        assertTrue(viewModel.notebookRepository.listAllNotebooks().isEmpty())
        assertTrue(AppDatabase.getDatabase(application).wordHistoryDao().getAllHistoryList().isEmpty())
        assertTrue(AppDatabase.getDatabase(application).searchQueryDao().getAllRecentQueries().first().isEmpty())

        // Restore root dir so Save can succeed cleanly
        assertTrue(internalRoot.delete())
        assertTrue(internalRoot.mkdirs())

        // 4. Confirm Save -> creates 1 notebook, hides placeholder, commits entry once + applies backup for that notebook only
        viewModel.confirmFirstSearchNotebookName("Mein Buch")
        waitUntilCondition {
            viewModel.uiState.value.pendingFirstSearchSave == null &&
                viewModel.uiState.value.allNotebooks.size == 1 &&
                viewModel.uiState.value.currentResult != null
        }

        val afterSave = viewModel.uiState.value
        val savedNb = afterSave.allNotebooks.single()
        assertEquals("Mein Buch", savedNb.name)
        assertFalse(afterSave.activeNotebook!!.isPlaceholder)
        assertEquals("Tisch", afterSave.currentResult!!.word)

        val primaryEntries = viewModel.notebookRepository.loadNotebookHistoryLocalOnly(savedNb.id)
        assertEquals(listOf("Tisch"), primaryEntries.map { it.word })

        val queries = viewModel.getWordRepository().recentSearchQueries.first()
        assertEquals(listOf("Tisch"), queries.map { it.query })

        val backupFiles = File(extBackupDir, "Notebooks").listFiles()?.map { it.name }.orEmpty()
        assertEquals(listOf("Notebook_Mein Buch.json"), backupFiles)
        assertFalse(backupFiles.any { it.contains("Deklo") || it.contains("Allgemein") })
    }

    @Test
    fun req3_firstSearchDialogUiUsesLocalizedSaveCancelAndBlocksBlankSubmission() {
        var savedName: String? = null
        var dismissed = false
        composeTestRule.setContent {
            MyApplicationTheme {
                FirstSearchNameNotebookDialog(
                    onDismiss = { dismissed = true },
                    onSave = { savedName = it },
                    appLanguage = "en"
                )
            }
        }

        composeTestRule.onNodeWithTag("first_search_notebook_name_input").assertIsDisplayed()
        composeTestRule.onNodeWithText("Save").assertIsDisplayed()
        composeTestRule.onNodeWithText("Cancel").assertIsDisplayed()

        // Tapping Save while empty should NOT invoke onSave
        composeTestRule.onNodeWithText("Save").performClick()
        assertNull(savedName)

        // Entering a name and clicking Save passes trimmed name
        composeTestRule.onNodeWithTag("first_search_notebook_name_input").performTextInput("  Travel Vocab  ")
        composeTestRule.onNodeWithText("Save").performClick()
        assertEquals("Travel Vocab", savedName)

        // Clicking Cancel triggers onDismiss
        composeTestRule.onNodeWithText("Cancel").performClick()
        assertTrue(dismissed)
    }

    // =========================================================================
    // Requirement 4: Leading numeric prefix for duplicates & strict rename check
    // =========================================================================

    @Test
    fun req4_duplicateNamesGetLeadingPrefix_IgnoreStaleArtifacts_RejectConflictRename_AllowManualPrefixRemoval() {
        val repo = NotebookRepository(application)

        // Create stale folder/export/backup for "B1.1" — must NOT cause "2 · B1.1" on fresh creation!
        File(repo.getNotebooksDirectory(), "Notebook_B1.1.json").writeText("{}")
        File(repo.getExportsDirectory(), "PDF_B1.1_2026-01-01.pdf").writeText("pdf")
        File(repo.getSystemBackupsDirectory(), "Notebook_B1.1.json").writeText(
            """{"version":2,"notebook_name":"B1.1","words":[]}"""
        )
        File(repo.getRootDirectory(), "stale_b11_no_settings").mkdirs()

        val freshB11 = repo.createNotebook("B1.1")
        assertEquals("B1.1", freshB11.name)

        // Duplicate name creation (trimmed & case-insensitive) gets leading numeric prefix on new notebook only
        val a1 = repo.createNotebook("A1.1")
        val a2 = repo.createNotebook("  a1.1 ")
        val a3 = repo.createNotebook("A1.1")

        assertEquals("A1.1", a1.name)
        assertEquals("2 · a1.1", a2.name)
        assertEquals("3 · A1.1", a3.name)

        // Add isolated entries to both A1.1 and 2 · a1.1 to ensure rename never overwrites/merges
        assertTrue(
            repo.appendOrUpdateItemInNotebook(
                a1.id,
                WordHistoryEntity(id = 1, word = "Apfel", type = "Nomen")
            )
        )
        assertTrue(
            repo.appendOrUpdateItemInNotebook(
                a2.id,
                WordHistoryEntity(id = 2, word = "Birne", type = "Nomen")
            )
        )

        // Attempt to rename "2 · a1.1" to "a1.1" while original "A1.1" exists -> must reject with DuplicateExists!
        val conflictResult = repo.renameNotebookWithResult(a2.id, "  a1.1  ")
        assertTrue(conflictResult is RenameNotebookResult.DuplicateExists)
        assertEquals("2 · a1.1", repo.listAllNotebooks().first { it.id == a2.id }.name)
        assertEquals(listOf("Apfel"), repo.loadNotebookHistoryLocalOnly(a1.id).map { it.word })
        assertEquals(listOf("Birne"), repo.loadNotebookHistoryLocalOnly(a2.id).map { it.word })

        // Delete original A1.1 -> "2 · a1.1" must keep its prefix automatically until manually renamed
        assertTrue(repo.deleteNotebook(a1.id))
        assertEquals("2 · a1.1", repo.listAllNotebooks().first { it.id == a2.id }.name)

        // Now manual rename of "2 · A1.1" -> "A1.1" succeeds and preserves ID, entry, settings, and backup!
        val manualRename = repo.renameNotebookWithResult(a2.id, "A1.1")
        assertTrue(manualRename is RenameNotebookResult.Success)
        val renamedNb = (manualRename as RenameNotebookResult.Success).notebook
        assertEquals(a2.id, renamedNb.id)
        assertEquals("A1.1", renamedNb.name)
        assertEquals(listOf("Birne"), repo.loadNotebookHistoryLocalOnly(a2.id).map { it.word })
        assertEquals(listOf("Birne"), repo.loadSystemBackupHistory(a2.id).map { it.word })
    }

    @Test
    fun req4_uiRenameConflictShowsLocalizedErrorAndKeepsDialogOpen() {
        val viewModel = MainViewModel(application, ioDispatcher = UnconfinedTestDispatcher())
        waitUntilCondition { viewModel.uiState.value.isStartupSettingsLoaded }

        viewModel.onAppLanguageSelected("en")
        viewModel.createNotebook("A1.1")
        viewModel.createNotebook("A1.1")
        waitUntilCondition { viewModel.uiState.value.allNotebooks.size == 2 }

        val secondId = viewModel.uiState.value.allNotebooks.first { it.name == "2 · A1.1" }.id

        composeTestRule.setContent {
            val state by viewModel.uiState.collectAsState()
            MyApplicationTheme {
                NotebookManagerDialog(
                    notebooks = state.allNotebooks,
                    activeNotebookId = state.activeNotebook?.id.orEmpty(),
                    onDismiss = {},
                    onSelectNotebook = {},
                    onCreateNotebook = {},
                    onRenameNotebook = { id, newName, onSuccess ->
                        viewModel.renameNotebook(id, newName, onSuccess)
                    },
                    onDeleteNotebook = {},
                    onExportJson = {},
                    onImportJson = {},
                    onExportAllCombined = {},
                    onExportAllSeparate = {},
                    onExportSelectedClick = {},
                    renameErrorMessage = state.renameNotebookError,
                    onClearRenameError = { viewModel.clearRenameNotebookError() },
                    appLanguage = "en"
                )
            }
        }

        composeTestRule.onNodeWithTag("primary_notebook_menu_$secondId").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("Rename").performClick()
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag("rename_notebook_name_input").performTextClearance()
        composeTestRule.onNodeWithTag("rename_notebook_name_input").performTextInput("A1.1")
        composeTestRule.onNodeWithText("Confirm").performClick()

        waitUntilCondition { viewModel.uiState.value.renameNotebookError != null }

        composeTestRule.onNodeWithTag("rename_notebook_error_text")
            .assertIsDisplayed()
            .assertTextContains("A notebook named A1.1 already exists.")
        // Dialog remains open for correction
        composeTestRule.onNodeWithTag("rename_notebook_name_input").assertIsDisplayed()
    }

    // =========================================================================
    // Requirement 5: ID isolation, safe active deletion, storage errors, Clear vs Delete
    // =========================================================================

    @Test
    fun req5_isolationSafeDeletionErrorReportingAndClearHistorySeparation() = runBlocking {
        configureTestGeminiKeyAndCatalog()
        val extBackupDir = File(application.cacheDir, "req5_backup_${System.nanoTime()}").apply { mkdirs() }
        registerExternalBackupDir(extBackupDir)

        val viewModel = MainViewModel(
            application = application,
            clock = FakeClock(),
            customGeminiService = buildMockGeminiService(word = "Sonne"),
            ioDispatcher = UnconfinedTestDispatcher()
        )
        waitUntilCondition { viewModel.uiState.value.isStartupSettingsLoaded }

        // Create two notebooks with distinct themes & isolated data + search queries
        viewModel.createNotebook("Deutsch", themeColorId = "Smaragd")
        waitUntilCondition { viewModel.uiState.value.allNotebooks.size == 1 }
        val nbDeutsch = viewModel.uiState.value.activeNotebook!!

        viewModel.onSearch("Sonne")
        waitUntilCondition(diagnostic = {
            val s = viewModel.uiState.value
            "isSearching=${s.isSearching}, err=${s.errorMessage}, genErr=${s.generationErrorState}, model=${s.selectedModel}, result=${s.currentResult?.word}"
        }) { viewModel.uiState.value.currentResult?.word == "Sonne" }

        viewModel.createNotebook("Mathe", themeColorId = "Rubin")
        waitUntilCondition { viewModel.uiState.value.allNotebooks.size == 2 }
        val nbMathe = viewModel.uiState.value.activeNotebook!!

        assertTrue(
            viewModel.notebookRepository.appendOrUpdateItemInNotebook(
                nbMathe.id,
                WordHistoryEntity(id = 200, word = "Zahl", type = "Nomen")
            )
        )
        val searchDao = AppDatabase.getDatabase(application).searchQueryDao()
        searchDao.insertOrUpdate(
            com.example.data.local.SearchQueryEntity(
                query = "Zahl",
                grammarType = "${nbMathe.id.length}:${nbMathe.id}:${GrammarType.NOMEN.displayName}",
                timestamp = 2000L
            )
        )
        viewModel.selectNotebook(nbMathe.id)
        waitUntilCondition { viewModel.uiState.value.activeNotebook?.id == nbMathe.id }

        // 1. Clear search history on active Mathe: empties Mathe's primary history ONLY, leaves Mathe notebook active,
        // keeps Mathe external backup (Rule 2), and leaves Deutsch's entries/queries/theme completely untouched!
        viewModel.onClearHistory()
        waitUntilCondition { viewModel.notebookRepository.loadNotebookHistoryLocalOnly(nbMathe.id).isEmpty() }
        assertEquals(nbMathe.id, viewModel.uiState.value.activeNotebook?.id)
        assertEquals(listOf("Sonne"), viewModel.notebookRepository.loadNotebookHistoryLocalOnly(nbDeutsch.id).map { it.word })

        // 2. Delete active notebook (Mathe): switches safely to remaining Deutsch, cleans only Mathe's SearchQueryEntity rows!
        viewModel.deleteNotebook(nbMathe.id)
        waitUntilCondition {
            viewModel.uiState.value.allNotebooks.size == 1 &&
                viewModel.uiState.value.activeNotebook?.id == nbDeutsch.id
        }
        val allQueriesAfterDeleteMathe = searchDao.getAllRecentQueries().first()
        assertFalse(allQueriesAfterDeleteMathe.any { it.grammarType.contains(nbMathe.id) })
        assertTrue(allQueriesAfterDeleteMathe.any { it.grammarType.contains(nbDeutsch.id) })

        // 3. Delete active Deutsch with simulated storage error -> MUST report explicit error AND STILL transition cleanly to Deklo placeholder!
        viewModel.onAppLanguageSelected("en")
        viewModel.notebookRepository.deleteNotebookDirOverride = { false }

        viewModel.deleteNotebook(nbDeutsch.id)
        waitUntilCondition {
            viewModel.uiState.value.activeNotebook?.isPlaceholder == true &&
                viewModel.uiState.value.notebookOperationError != null
        }

        val afterFailedDeleteState = viewModel.uiState.value
        assertEquals("Could not delete the notebook from storage.", afterFailedDeleteState.notebookOperationError)
        assertTrue(afterFailedDeleteState.allNotebooks.isEmpty())
        assertEquals("Deklo", afterFailedDeleteState.activeNotebook?.name)
        assertTrue(afterFailedDeleteState.allNotebooks.none { it.id == nbDeutsch.id })

        // And restarting the repository must NOT bring back nbDeutsch even if the failed directory remained on disk!
        val repoRestarted = NotebookRepository(application)
        assertTrue(repoRestarted.listAllNotebooks().isEmpty())
        assertTrue(repoRestarted.getActiveNotebook().isPlaceholder)
    }
}
