/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.data.clipboard

import android.content.ClipData
import org.fcitx.fcitx5.android.ifboard.clipsync.PinDoc
import org.fcitx.fcitx5.android.ifboard.clipsync.PinSync
import org.fcitx.fcitx5.android.utils.timestamp
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.annotation.Keep
import androidx.paging.PagingSource
import androidx.paging.PagingState
import android.os.SystemClock
import androidx.room.Room
import androidx.room.withTransaction
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.clipboard.db.ClipboardDao
import org.fcitx.fcitx5.android.data.clipboard.db.ClipboardDatabase
import org.fcitx.fcitx5.android.data.clipboard.db.ClipboardEntry
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.prefs.ManagedPreference
import org.fcitx.fcitx5.android.data.secureclipboard.CaptureRequest
import org.fcitx.fcitx5.android.data.secureclipboard.CaptureSource
import org.fcitx.fcitx5.android.data.secureclipboard.ClipboardSecurityStatus
import org.fcitx.fcitx5.android.data.secureclipboard.ClipboardSecurityStatusHolder
import org.fcitx.fcitx5.android.data.secureclipboard.LegacyClipboardRow
import org.fcitx.fcitx5.android.data.secureclipboard.MigrationResult
import org.fcitx.fcitx5.android.data.secureclipboard.SaveResult
import org.fcitx.fcitx5.android.data.secureclipboard.SecureClipboardEntry
import org.fcitx.fcitx5.android.data.secureclipboard.SecureClipboardError
import org.fcitx.fcitx5.android.data.secureclipboard.SecureClipboardRecord
import org.fcitx.fcitx5.android.data.secureclipboard.SecureClipboardVault
import org.fcitx.fcitx5.android.ifboard.PrivateMode
import org.fcitx.fcitx5.android.utils.WeakHashSet
import org.fcitx.fcitx5.android.utils.appContext
import org.fcitx.fcitx5.android.utils.clipboardManager
import timber.log.Timber

/**
 * Facade over both clipboard storage backends.
 *
 * - Legacy mode (default): the original plaintext Room database "clbdb" is used and a normal
 *   system clipboard listener copies text into it. Behaviour is unchanged from upstream.
 * - Secure mode (opt-in in settings): history lives in the AES-256-GCM encrypted database
 *   owned by [SecureClipboardVault]. The system clipboard listener is replaced by
 *   [SecureClipboardController] which encrypts, persists and then clears the system clipboard.
 *
 * The facade never decrypts history in bulk. Secure rows are exposed to the clipboard panel as
 * masked [ClipboardEntry] items (secure = true); plaintext is only obtained through
 * [readText]/[readEntry] for a single record on demand.
 */
object ClipboardManager : ClipboardManager.OnPrimaryClipChangedListener,
    CoroutineScope by CoroutineScope(SupervisorJob() + Dispatchers.Default) {

    private lateinit var clbDb: ClipboardDatabase
    private lateinit var clbDao: ClipboardDao
    private lateinit var secureController: SecureClipboardController

    fun interface OnClipboardUpdateListener {
        fun onUpdate(entry: ClipboardEntry)
    }

    private val clipboardManager = appContext.clipboardManager

    private val clipboardPrefs get() = AppPrefs.getInstance().clipboard
    private val securityPrefs get() = AppPrefs.getInstance().security

    private val mutex = Mutex()
    private val enabledPref get() = clipboardPrefs.clipboardListening
    private val limitPref get() = clipboardPrefs.clipboardHistoryLimit

    private val maskedLabel: String by lazy { appContext.getString(R.string.secure_entry_masked) }

    var itemCount: Int = 0
        private set

    private suspend fun updateItemCount() {
        itemCount = if (isSecureMode) {
            if (SecureClipboardVault.isInitialized) SecureClipboardVault.repository.itemCount() else 0
        } else {
            clbDao.itemCount()
        }
    }

    private val onUpdateListeners = WeakHashSet<OnClipboardUpdateListener>()

    /**
     * Legacy clipboard transformer hook. Third-party plugins register through
     * [org.fcitx.fcitx5.android.FcitxRemoteService]. In secure mode raw text is only handed to it
     * when the user explicitly allowed plugins in the security settings.
     */
    var transformer: ((String) -> String)? = null

    /** Whether the encrypted secure clipboard mode is currently enabled. */
    val isSecureMode: Boolean
        get() = securityPrefs.secureClipboardEnabled.getValue()

    fun interface OnClipboardImageListener {
        fun onImage(uri: android.net.Uri, mime: String, timestamp: Long)
    }

    @Volatile
    var lastImageUri: android.net.Uri? = null
        private set

    @Volatile
    var lastImageMime: String? = null
        private set

    @Volatile
    var lastImageTimestamp: Long = 0L
        private set

    private val onImageListeners = WeakHashSet<OnClipboardImageListener>()

    private val listenerLock = Any()

    fun addOnUpdateListener(listener: OnClipboardUpdateListener) {
        synchronized(listenerLock) { onUpdateListeners.add(listener) }
    }

    fun removeOnUpdateListener(listener: OnClipboardUpdateListener) {
        synchronized(listenerLock) { onUpdateListeners.remove(listener) }
    }

    fun addOnImageListener(listener: OnClipboardImageListener) {
        synchronized(listenerLock) { onImageListeners.add(listener) }
    }

    fun removeOnImageListener(listener: OnClipboardImageListener) {
        synchronized(listenerLock) { onImageListeners.remove(listener) }
    }

    /** SQLite 一条语句最多带 999 个参数：记录很多时分批处理 */
    private suspend fun inBatches(ids: IntArray, action: suspend (IntArray) -> Unit) {
        for (start in ids.indices step 500) action(ids.copyOfRange(start, minOf(start + 500, ids.size)))
    }

    private val manualCopyTracker = ManualCopyTracker()

    fun copyPlainText(label: String, text: String) {
        runCatching {
            clipboardManager.setPrimaryClip(ClipData.newPlainText(label, text))
        }.onFailure { Timber.w(it, "copyPlainText failed") }
    }

    /**
     * 将剪贴板历史条目写入系统剪贴板并主动触发剪贴板同步（用于长按菜单「复制」）。
     * - 保留原条目的敏感标记（Android 7+）。
     * - 即使内容与上一条相同或刚从其他设备收到，也强制同步一次，同时消费随后到来的监听事件避免双发。
     */
    fun copyEntry(entry: ClipboardEntry): Boolean {
        if (entry.secure || isSecureMode) return false
        val clip = ClipboardEntry.createClipData("Ifboard", entry.text, entry.sensitive)
        manualCopyTracker.record(cleaned(entry.text), SystemClock.elapsedRealtime())
        val copied = runCatching {
            clipboardManager.setPrimaryClip(clip)
        }.onFailure {
            manualCopyTracker.clear()
            Timber.w(it, "copyEntry failed")
        }.isSuccess
        if (!copied) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ts = runCatching { clipboardManager.primaryClipDescription?.timestamp }.getOrNull()
            manualCopyTracker.attachClipTimestamp(ts)
        }
        org.fcitx.fcitx5.android.ifboard.clipsync.ClipSync.onLocalText(entry.text, force = true)
        return true
    }

    private val keepPref = AppPrefs.getInstance().clipboard.clipboardKeep

    @Keep
    private val keepListener = ManagedPreference.OnChangeListener<ClipboardKeep> { _, _ -> pruneExpired() }

    /** 按「剪贴板记录保留多久」清理过期的记录（已固定的不动）；打开键盘剪贴板时也会调用 */
    fun pruneExpired() {
        if (isSecureMode || !::clbDao.isInitialized) return
        launch {
            mutex.withLock {
                runCatching {
                    removeOutdated()
                    updateItemCount()
                }.onFailure { Timber.w(it, "clipboard prune failed") }
            }
        }
    }

    var lastEntry: ClipboardEntry? = null

    private fun updateLastEntry(entry: ClipboardEntry) {
        lastEntry = entry
        synchronized(listenerLock) { onUpdateListeners.toList() }.forEach { it.onUpdate(entry) }
    }

    private fun clearLastEntry(predicate: (ClipboardEntry) -> Boolean) {
        val current = lastEntry ?: return
        if (predicate(current)) {
            lastEntry = null
        }
    }

    @Keep
    private val listeningListener = ManagedPreference.OnChangeListener<Boolean> { _, _ ->
        updateListenerRegistration()
    }

    @Keep
    private val limitListener = ManagedPreference.OnChangeListener<Int> { _, _ ->
        launch {
            if (isSecureMode) {
                if (SecureClipboardVault.isInitialized) {
                    SecureClipboardVault.repository.enforceLimit(
                        securityPrefs.secureClipboardHistoryLimit.getValue()
                    )
                }
            } else {
                removeOutdated()
            }
            updateItemCount()
        }
    }

    @Keep
    private val secureModeListener = ManagedPreference.OnChangeListener<Boolean> { _, enabled ->
        onSecureModeChanged(enabled)
    }

    fun init(context: Context) {
        clbDb = Room.databaseBuilder(context, ClipboardDatabase::class.java, "clbdb")
            // allow wipe the database instead of crashing when downgrade
            .fallbackToDestructiveMigrationOnDowngrade(dropAllTables = true)
            .build()
        clbDao = clbDb.clipboardDao()
        // Zero freed pages of the legacy plaintext table on a best-effort basis. This cannot
        // erase data already written to flash, but it limits what stays in the SQLite file.
        runCatching {
            clbDb.openHelper.writableDatabase.execPragma("PRAGMA secure_delete=ON")
        }.onFailure {
            Timber.w("Cannot enable secure_delete on legacy clipboard db: ${it.javaClass.simpleName}")
        }

        // Never touch the credential-protected encrypted vault before first unlock.
        val directBoot = FcitxApplication.getInstance().isDirectBootMode
        if (!directBoot) {
            SecureClipboardVault.init(context)
        } else {
            Timber.i("Direct boot mode: secure clipboard vault is not initialized")
        }

        secureController = SecureClipboardController(
            context = context.applicationContext,
            scope = this,
            repositoryProvider = { SecureClipboardVault.repository },
            onEntryPersisted = ::onSecureEntryPersisted,
            transformText = ::transformForSecureCaptureResult
        )

        keepPref.registerOnChangeListener(keepListener)
        securityPrefs.secureClipboardHistoryLimit.registerOnChangeListener(limitListener)
        clipboardPrefs.clipboardListening.registerOnChangeListener(listeningListener)
        clipboardPrefs.clipboardHistoryLimit.registerOnChangeListener(limitListener)
        securityPrefs.secureClipboardEnabled.registerOnChangeListener(secureModeListener)
        updateListenerRegistration()
        launch {
            updateItemCount()
            if (isSecureMode) migrateLegacyIfNeeded()
        }
    }

    /**
     * Registers exactly one system clipboard listener: either the legacy plaintext listener or
     * the encrypted secure controller. Never both.
     */
    private fun updateListenerRegistration() {
        val listening = clipboardPrefs.clipboardListening.getValue()
        if (isSecureMode) {
            clipboardManager.removePrimaryClipChangedListener(this)
            secureController.setListening(listening && SecureClipboardVault.isInitialized)
        } else {
            secureController.setListening(false)
            if (listening) {
                clipboardManager.addPrimaryClipChangedListener(this)
            } else {
                clipboardManager.removePrimaryClipChangedListener(this)
            }
        }
    }

    private fun onSecureModeChanged(enabled: Boolean) {
        Timber.i("Secure clipboard mode changed: enabled=$enabled")
        updateListenerRegistration()
        lastEntry = null
        lastImageUri = null
        lastImageTimestamp = 0L
        if (!enabled) launch { updateItemCount() }
        if (enabled) {
            launch {
                migrateLegacyIfNeeded()
                updateItemCount()
            }
        }
    }

    /**
     * Apply third-party clipboard transformers to channel B captures.
     * Channel A captures (secure capture / share / IME selection) never go through plugins.
     */
    fun transformForSecureCaptureResult(text: String): String {
        if (!securityPrefs.secureClipboardAllowPlugins.getValue()) return text
        return try {
            transformer?.invoke(text) ?: text
        } catch (e: Exception) {
            Timber.w("Clipboard transformer failed: ${e.javaClass.simpleName}")
            text
        }
    }

    /** Called by [SecureClipboardController] after a record has been committed to the vault. */
    fun onSecureEntryPersisted(id: Int, timestamp: Long, source: CaptureSource) {
        updateLastEntry(
            ClipboardEntry(
                id = id,
                text = maskedLabel,
                pinned = false,
                timestamp = timestamp,
                type = "text/plain"
            ).apply { secure = true }
        )
        launch {
            updateItemCount()
            if (SecureClipboardVault.isInitialized) {
                SecureClipboardVault.repository.enforceLimit(
                    securityPrefs.secureClipboardHistoryLimit.getValue()
                )
            }
        }
    }

    /* =================== capturing (channel A) =================== */

    /**
     * Re-read the system clipboard once, e.g. when the clipboard panel opens. This recovers a
     * copy that happened while the IME process was not listening (or a rich-text clip that also
     * carries text/plain). No-op outside secure mode or when auto-capture is disabled.
     */
    suspend fun syncSecureClipboard() {
        if (!isSecureMode) return
        if (!SecureClipboardVault.isInitialized) return
        if (!::secureController.isInitialized) return
        if (!securityPrefs.secureClipboardAutoCapture.getValue()) return
        try {
            secureController.captureCurrentClipboard()
        } catch (e: Exception) {
            Timber.w("Secure clipboard: manual sync failed (${e.javaClass.simpleName})")
        }
    }

    /** Unified entry point for all safe-capture channels (PROCESS_TEXT, SEND, IME selection). */
    suspend fun saveSecureCapture(request: CaptureRequest): SaveResult {
        if (!isSecureMode) return SaveResult.Failure(SecureClipboardError.Disabled)
        if (!SecureClipboardVault.isInitialized) {
            return SaveResult.Failure(SecureClipboardError.NotReady)
        }
        val result = SecureClipboardVault.repository.save(request)
        if (result is SaveResult.Success) {
            onSecureEntryPersisted(result.id, request.timestamp, request.source)
        }
        return result
    }

    /* =================== reading =================== */

    /** Display item without decrypting its content. */
    suspend fun get(id: Int): ClipboardEntry? =
        if (isSecureMode) {
            if (!SecureClipboardVault.isInitialized) null
            else SecureClipboardVault.repository.getRow(id)?.toDisplayEntry(maskedLabel)
        } else {
            clbDao.get(id)
        }

    /** Single record with plaintext in memory. Callers must not retain or log the text. */
    suspend fun readEntry(id: Int): ClipboardEntry? =
        if (isSecureMode) {
            if (!SecureClipboardVault.isInitialized) null
            else SecureClipboardVault.repository.read(id)?.toDisplayEntry()
        } else {
            clbDao.get(id)
        }

    suspend fun readText(id: Int): String? =
        if (isSecureMode && SecureClipboardVault.isInitialized) SecureClipboardVault.repository.read(id)?.text else null

    /* =================== listing =================== */

    fun recentEntries() = if (isSecureMode) allEntries(false) else clbDao.recentEntries()

    fun pinnedEntries() = if (isSecureMode) allEntries(true) else clbDao.pinnedEntries()

    fun allEntries(pinned: Boolean? = null): PagingSource<Int, ClipboardEntry> =
        if (isSecureMode) {
            if (!SecureClipboardVault.isInitialized) EmptyPagingSource()
            else SecureDisplayPagingSource(
                SecureClipboardVault.repository.allRows(pinned),
                appContext.getString(R.string.secure_entry_masked),
                // Show real text in the panel by default; masking stays available as an option.
                if (securityPrefs.secureClipboardMaskHistory.getValue() || securityPrefs.secureClipboardRequireAuth.getValue()) null else { id ->
                    SecureClipboardVault.repository.read(id)?.text
                }
            )
        } else {
            clbDao.allEntries()
        }

    /* =================== pin / edit / delete =================== */

    suspend fun haveUnpinned(): Boolean =
        if (isSecureMode) {
            if (!SecureClipboardVault.isInitialized) false
            else SecureClipboardVault.repository.haveUnpinned()
        } else {
            clbDao.haveUnpinned()
        }

    fun searchEntries(query: String): PagingSource<Int, ClipboardEntry> {
        if (isSecureMode) return EmptyPagingSource()
        val patterns = ClipboardSearchQuery.buildLikePatterns(query)
        if (patterns.isEmpty()) return clbDao.allEntries()
        return clbDao.searchEntries(
            p1 = patterns[0],
            p2 = patterns.getOrNull(1),
            p3 = patterns.getOrNull(2),
            p4 = patterns.getOrNull(3)
        )
    }

    suspend fun pin(id: Int) {
        if (isSecureMode) {
            if (!SecureClipboardVault.isInitialized) return
            SecureClipboardVault.repository.pin(id, true)
            return
        }
        clbDao.updatePinStatus(id, true)
        syncedTexts(id).let { if (it.isNotEmpty()) PinSync.pinned(it) }
    }

    suspend fun unpin(id: Int) {
        if (isSecureMode) {
            if (!SecureClipboardVault.isInitialized) return
            SecureClipboardVault.repository.pin(id, false)
            return
        }
        clbDao.updatePinStatus(id, false)
        clbDao.get(id)?.takeIf { !it.sensitive }?.let { PinSync.unpinned(listOf(it.text), deleted = false) }
    }

    /** 这些记录里固定着、可以同步的文字（应用标为敏感的不同步） */
    private suspend fun syncedTexts(vararg ids: Int): List<String> {
        val wanted = ids.toHashSet()
        return pinnedForSync().filter { it.id in wanted }.map { it.text }
    }

    suspend fun pinnedForSync(): List<ClipboardEntry> =
        if (!isSecureMode && ::clbDao.isInitialized) clbDao.allPinned().filter { !it.sensitive } else emptyList()

    /** 历史里存的样子（开了去跟踪参数时和复制的原文不一样） */
    fun cleaned(text: String): String = if (isSecureMode) text else transformer?.invoke(text) ?: text

    /** [since] 以后复制的几条文字，从新到旧；应用标为敏感的不算 */
    suspend fun recentTexts(since: Long, limit: Int): List<ClipboardEntry> =
        if (!isSecureMode && ::clbDao.isInitialized) clbDao.recentTexts(since, limit) else emptyList()

    /** 别的设备更早复制的文字：只进历史，不动剪贴板 */
    suspend fun addText(text: String, timestamp: Long) = mutex.withLock {
        if (isSecureMode) return@withLock
        val t = cleaned(text)
        if (t.isBlank() || !::clbDao.isInitialized || clbDao.find(t, false) != null) return@withLock
        clbDb.withTransaction {
            clbDao.insert(ClipboardEntry(text = t, timestamp = timestamp))
            removeOutdated()
        }
        updateItemCount()
    }

    /** 按同步来的文档更新本机：别处固定的加进来，别处取消或删掉的跟着变 */
    suspend fun applyPins(doc: PinDoc) = mutex.withLock {
        if (isSecureMode) return@withLock
        val have = HashSet<String>()
        for (e in pinnedForSync()) {
            val key = PinDoc.key(e.text)
            val r = doc.items[key]
            when {
                r == null || r.pinned -> have += key
                r.deleted -> {
                    clearLastEntry { it.id == e.id }
                    clbDao.markAsDeleted(e.id)
                }
                else -> clbDao.updatePinStatus(e.id, false)
            }
        }
        for ((key, r) in doc.items) {
            val text = r.text ?: continue
            if (!r.pinned || key in have) continue
            val old = clbDao.find(text, false)
            if (old != null) clbDao.updatePinStatus(old.id, true)
            else clbDao.insert(ClipboardEntry(text = text, pinned = true, timestamp = r.ts))
        }
        updateItemCount()
    }

    suspend fun updateText(id: Int, text: String) {
        if (isSecureMode) {
            if (!SecureClipboardVault.isInitialized) return
            SecureClipboardVault.repository.replaceText(
                id,
                CaptureRequest(
                    text = text,
                    source = CaptureSource.ImeSelection,
                    timestamp = System.currentTimeMillis()
                )
            )
            return
        }
        val before = syncedTexts(id)
        lastEntry?.let {
            if (id == it.id) updateLastEntry(it.copy(text = text))
        }
        clbDao.updateText(id, text)
        if (before.isNotEmpty() && before[0] != text) {
            PinSync.unpinned(before, deleted = true)
            PinSync.pinned(listOf(text))
        }
    }

    /** 彻底删掉内容为 [text] 的记录（令牌之类用完就不该留下的东西） */
    suspend fun forget(text: String) {
        val ids = listOfNotNull(clbDao.find(text, false), clbDao.find(text, true)).map { it.id }
        if (ids.isEmpty()) return
        val pinned = syncedTexts(*ids.toIntArray())
        clearLastEntry { it.id in ids }
        clbDao.markAsDeleted(*ids.toIntArray())
        if (pinned.isNotEmpty()) PinSync.unpinned(pinned, deleted = true)
        clbDao.realDelete()
        updateItemCount()
    }

    suspend fun delete(id: Int) {
        if (isSecureMode) {
            if (!SecureClipboardVault.isInitialized) return
            clearLastEntry { it.secure && it.id == id }
            SecureClipboardVault.repository.delete(id)
            updateItemCount()
            return
        }
        val pinned = syncedTexts(id)
        clearLastEntry { it.id == id }
        clbDao.markAsDeleted(id)
        updateItemCount()
        if (pinned.isNotEmpty()) PinSync.unpinned(pinned, deleted = true)
    }

    suspend fun deleteAll(skipPinned: Boolean = true): IntArray {
        if (isSecureMode) {
            if (!SecureClipboardVault.isInitialized) return intArrayOf()
            return SecureClipboardVault.repository.deleteAll(skipPinned).also { ids ->
                clearLastEntry { it.secure && it.id in ids }
                updateItemCount()
            }
        }
        clearLastEntry { !skipPinned || !it.pinned }
        val pinned = if (skipPinned) emptyList() else pinnedForSync().map { it.text }
        val ids = if (skipPinned) {
            clbDao.findUnpinnedIds()
        } else {
            clbDao.findAllIds()
        }
        inBatches(ids) { clbDao.markAsDeleted(*it) }
        updateItemCount()
        if (pinned.isNotEmpty()) PinSync.unpinned(pinned, deleted = true)
        return ids
    }

    suspend fun undoDelete(vararg ids: Int) {
        if (isSecureMode) {
            if (!SecureClipboardVault.isInitialized) return
            SecureClipboardVault.repository.undoDelete(*ids)
            updateItemCount()
            return
        }
        inBatches(ids) { clbDao.undoDelete(*it) }
        updateItemCount()
        syncedTexts(*ids).let { if (it.isNotEmpty()) PinSync.pinned(it) }
    }

    suspend fun realDelete() {
        if (isSecureMode) {
            if (!SecureClipboardVault.isInitialized) return
            SecureClipboardVault.repository.realDelete()
            return
        }
        clbDao.realDelete()
    }



    suspend fun nukeTable() {
        if (isSecureMode) {
            if (!SecureClipboardVault.isInitialized) return
            lastEntry = null
            SecureClipboardVault.repository.clearAll()
            updateItemCount()
            return
        }
        withContext(coroutineContext) {
            val pinned = pinnedForSync().map { it.text }
            lastEntry = null
            clbDb.clearAllTables()
            updateItemCount()
            if (pinned.isNotEmpty()) PinSync.unpinned(pinned, deleted = true)
        }
    }

    /* =================== migration =================== */

    /**
     * One-shot migration of the legacy plaintext clipboard history into the encrypted vault.
     * The legacy table is only wiped after a fully verified migration. Returns null when there
     * is nothing to do.
     */
    suspend fun migrateLegacyIfNeeded(force: Boolean = false): MigrationResult? =
        withContext(Dispatchers.IO) {
            if (!isSecureMode || !SecureClipboardVault.isInitialized) return@withContext null
            val migrated = AppPrefs.getInstance().internal.secureClipboardLegacyMigrated
            mutex.withLock {
                // Always look at the actual table instead of trusting the preference flag: a
                // restored backup can bring plaintext rows back together with an already-set
                // flag, and a partial wipe can leave rows behind. Migration is idempotent.
                val rows = clbDao.allActiveRows().map {
                    LegacyClipboardRow(
                        id = it.id,
                        text = it.text,
                        pinned = it.pinned,
                        timestamp = it.timestamp,
                        type = it.type,
                        sensitive = it.sensitive
                    )
                }
                if (rows.isEmpty() && clbDao.rawRowCount() == 0) {
                    migrated.setValue(true)
                    return@withLock if (force) MigrationResult(0, 0, 0) else null
                }
                val result = SecureClipboardVault.repository.migrateLegacy(rows)
                if (result.success) {
                    try {
                        val db = clbDb.openHelper.writableDatabase
                        // Overwrite deleted content with zeros before freeing pages, then
                        // shrink the file and truncate the WAL. Physical flash residue on
                        // SSD/UFS cannot be guaranteed to be erased by this.
                        // NOTE: execSQL() rejects PRAGMA statements that return a row
                        // ("Queries can be performed using ... rawQuery only"), which is why
                        // pragmas go through rawQuery(). The DELETE must run even if setting
                        // the pragma is not supported, hence the independent runCatching.
                        runCatching { db.execPragma("PRAGMA secure_delete=ON") }
                            .onFailure {
                                Timber.w("secure_delete pragma unsupported: ${it.javaClass.simpleName}")
                            }
                        db.execSQL("DELETE FROM ${ClipboardEntry.TABLE_NAME}")
                        runCatching { db.execSQL("VACUUM") }
                            .onFailure {
                                Timber.w("legacy clipboard VACUUM failed: ${it.javaClass.simpleName}")
                            }
                        runCatching { db.execPragma("PRAGMA wal_checkpoint(TRUNCATE)") }
                            .onFailure {
                                Timber.w("legacy clipboard checkpoint failed: ${it.javaClass.simpleName}")
                            }
                        val remaining = clbDao.rawRowCount()
                        check(remaining == 0)
                    } catch (e: Exception) {
                        Timber.w("Legacy plaintext table wipe incomplete: ${e.javaClass.simpleName}")
                        ClipboardSecurityStatusHolder.update { it.copy(state = org.fcitx.fcitx5.android.data.secureclipboard.ClipboardProtectionState.Degraded, lastError = SecureClipboardError.LegacyMigrationFailed) }
                        migrated.setValue(false)
                        return@withLock null
                    }
                    migrated.setValue(true)
                    updateItemCount()
                } else {
                    ClipboardSecurityStatusHolder.update {
                        it.copy(
                            lastError = SecureClipboardError.LegacyMigrationFailed,
                            lastErrorTime = System.currentTimeMillis()
                        )
                    }
                    Timber.w("Legacy clipboard migration incomplete: migrated=${result.migrated}/${result.total}")
                }
                result
            }
        }

    private val processStartTime = System.currentTimeMillis()
    private var lastClipTimestamp = -1L

    /** 上面那一次是系统通知来的（true），还是弹键盘时自己补读的 */
    private var lastClipHeard = false
    private var lastClipHash = 0

    override fun onPrimaryClipChanged() {
        if (isSecureMode) return
        val clip = runCatching { clipboardManager.primaryClip }.getOrNull() ?: return
        handlePrimaryClip(clip, fromListener = true)
    }

    /**
     * 主动从系统剪贴板同步一次当前内容，避免在输入法尚未唤醒时漏记系统复制事件。
     */
    fun syncFromSystemClipboard() {
        if (isSecureMode) {
            launch { syncSecureClipboard() }
            return
        }
        if (!::clbDao.isInitialized || !enabledPref.getValue()) return
        val clip = runCatching { clipboardManager.primaryClip }.getOrNull() ?: return
        handlePrimaryClip(clip, fromListener = false)
    }

    private fun handlePrimaryClip(clip: ClipData, fromListener: Boolean) {
        /**
         * skip duplicate ClipData
         * https://developer.android.com/reference/android/content/ClipboardManager.OnPrimaryClipChangedListener#onPrimaryClipChanged()
         */
        val clipTimestamp = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val timestamp = clip.description.timestamp
            // 弹键盘时的补读可能抢在系统通知前面：补读过的，通知到了仍要处理一次，否则不会同步给别的设备
            if (timestamp == lastClipTimestamp && (lastClipHeard || !fromListener)) return
            lastClipHeard = fromListener
            lastClipTimestamp = timestamp
            timestamp
        } else {
            val timestamp = System.currentTimeMillis()
            val hash = clip.hashCode()
            if (timestamp - lastClipTimestamp < 100L && hash == lastClipHash) return
            lastClipTimestamp = timestamp
            lastClipHash = hash
            null
        }
        // 隐私模式里复制的不记、不同步；关掉以后弹键盘补读时也认得出来
        if (PrivateMode.active || clipTimestamp != null && PrivateMode.covers(clipTimestamp)) return
        launch {
            mutex.withLock {
                if (isSecureMode) return@withLock
                val entry = ClipboardEntry.fromClipData(clip, transformer, appContext)
                if (entry == null) {
                    val imageClip = extractReadableImage(clip)
                    if (imageClip != null) {
                        val (uri, mime) = imageClip
                        // 按复制的时间算：键盘重启后补读到很久以前的图，不能当成刚复制的又弹出来
                        val ts = clip.timestamp()
                        lastImageUri = uri
                        lastImageMime = mime
                        lastImageTimestamp = ts
                        if (fromListener || ts >= processStartTime - 60_000L) {
                            synchronized(listenerLock) { onImageListeners.toList() }.forEach { it.onImage(uri, mime, ts) }
                        }
                        if (fromListener) org.fcitx.fcitx5.android.ifboard.clipsync.ClipSync.onLocalImage(uri, mime)
                    } else if (fromListener) {
                        // 不是文字也不是图片：可能是文件管理器复制的文件
                        org.fcitx.fcitx5.android.ifboard.clipsync.ClipSync.onLocalFile(clip)
                    }
                    return@withLock
                }
                if (entry.text.isBlank()) return@withLock
                lastImageTimestamp = 0L
                // 剪贴板同步：本机真实的复制事件才发送（主动补读不算）
                if (fromListener) {
                    val first = clip.getItemAt(0)
                    // 文件管理器复制的文件：只有 content:// 链接、没有文字，按文件同步而不是发链接字符串
                    if (first?.text == null && first?.uri?.scheme == "content")
                        org.fcitx.fcitx5.android.ifboard.clipsync.ClipSync.onLocalFile(clip)
                    else if (!manualCopyTracker.consumeIfMatches(entry.text, clipTimestamp, SystemClock.elapsedRealtime()))
                        org.fcitx.fcitx5.android.ifboard.clipsync.ClipSync.onLocalText(entry.text)
                }
                try {
                    clbDao.find(entry.text, entry.sensitive)?.let {
                        // 主动同步发现库中已存在时，不覆盖原时间戳或重复弹出工具栏提示
                        if (fromListener) {
                            updateLastEntry(it.copy(timestamp = entry.timestamp))
                            clbDao.updateTime(it.id, entry.timestamp)
                        }
                        return@withLock
                    }
                    val insertedEntry = clbDb.withTransaction {
                        val rowId = clbDao.insert(entry)
                        removeOutdated()
                        // new entry can be deleted immediately if clipboard limit == 0
                        clbDao.get(rowId) ?: entry
                    }
                    if (fromListener || entry.timestamp >= processStartTime - 60_000L) {
                        updateLastEntry(insertedEntry)
                    }
                    updateItemCount()
                } catch (exception: Exception) {
                    Timber.w("Failed to update clipboard database: $exception")
                    if (fromListener) updateLastEntry(entry)
                }
            }
        }
    }

    private suspend fun removeOutdated() {
        keepPref.getValue().cutoff(System.currentTimeMillis())?.let { clbDao.markUnpinnedAsDeletedEarlierThan(it) }
        val toDelete = ClipboardEntry.selectOutdatedIds(clbDao.getAllUnpinned(), limitPref.getValue())
        if (toDelete.isNotEmpty()) {
            inBatches(toDelete) { clbDao.markAsDeleted(*it) }
        }
    }

    private fun extractReadableImage(clip: ClipData): Pair<android.net.Uri, String>? {
        val ownAuthority = "${appContext.packageName}.clipimage"
        val descMimes = clip.description.let { d -> (0 until d.mimeTypeCount).map { d.getMimeType(it) } }
        for (i in 0 until clip.itemCount) {
            val uri = clip.getItemAt(i).uri ?: continue
            // 自己兜底复制回剪贴板的图不再提醒，免得循环；别的设备同步来的图照常提醒
            if (uri.authority == ownAuthority && !org.fcitx.fcitx5.android.ifboard.clipsync.ClipSync.isSyncedImage(uri)) continue
            val mime = appContext.contentResolver.getType(uri)
                ?: descMimes.firstOrNull { it.startsWith("image/") }
                ?: continue
            if (!mime.startsWith("image/")) continue
            val readable = runCatching {
                appContext.contentResolver.openAssetFileDescriptor(uri, "r")?.use { true } ?: false
            }.getOrDefault(false)
            if (readable) return uri to mime
        }
        return null
    }

}
private fun SecureClipboardEntry.toDisplayEntry(label: String): ClipboardEntry = ClipboardEntry(
    id = id,
    text = label,
    pinned = isPinned,
    timestamp = createdAt,
    type = "text/plain",
    deleted = isDeleted,
    sensitive = false
).apply { secure = true }

private fun SecureClipboardRecord.toDisplayEntry(): ClipboardEntry = ClipboardEntry(
    id = id,
    text = text,
    pinned = pinned,
    timestamp = timestamp,
    type = "text/plain"
).apply { secure = true }

/**
 * Paging source that maps encrypted rows to display items. Decrypts a single visible row on
 * demand unless the user opted into masked history; the encrypted database is never bulk-decrypted
 * outside of the current page.
 */
private class SecureDisplayPagingSource(
    private val delegate: PagingSource<Int, SecureClipboardEntry>,
    private val label: String,
    private val decrypt: (suspend (Int) -> String?)? = null
) : PagingSource<Int, ClipboardEntry>() {

    init {
        delegate.registerInvalidatedCallback { invalidate() }
    }

    override fun getRefreshKey(state: PagingState<Int, ClipboardEntry>): Int? = null

    override suspend fun load(params: LoadParams<Int>): LoadResult<Int, ClipboardEntry> =
        when (val result = delegate.load(params)) {
            is LoadResult.Page -> LoadResult.Page(
                data = result.data.map { entry ->
                    val text = if (decrypt == null) {
                        label
                    } else {
                        try {
                            decrypt(entry.id) ?: label
                        } catch (e: Exception) {
                            label
                        }
                    }
                    entry.toDisplayEntry(text)
                },
                prevKey = result.prevKey,
                nextKey = result.nextKey
            )

            is LoadResult.Error -> LoadResult.Error(result.throwable)
            is LoadResult.Invalid -> LoadResult.Invalid()
        }
}

/**
 * Android's `execSQL()` refuses statements that return rows, which some PRAGMAs do
 * (`secure_delete`, `wal_checkpoint`). They must be executed as queries instead.
 */
private fun SupportSQLiteDatabase.execPragma(pragma: String) {
    query(pragma).use { it.moveToFirst() }
}

/** Used before the vault is available (direct boot) so the panel simply stays empty. */
private class EmptyPagingSource : PagingSource<Int, ClipboardEntry>() {
    override fun getRefreshKey(state: PagingState<Int, ClipboardEntry>): Int? = null
    override suspend fun load(params: LoadParams<Int>): LoadResult<Int, ClipboardEntry> =
        LoadResult.Page(emptyList(), null, null)
}

/**
 * 协调「面板内主动点击复制」与紧随其后的系统剪贴板监听回调，
 * 避免主动触发同步后监听器再重复发送一次，同时不拦截后续其他复制操作。
 */
internal class ManualCopyTracker(private val dedupWindowMs: Long = 2_000L) {
    private data class Pending(
        val text: String,
        val createdAtElapsedMs: Long,
        val clipTimestamp: Long? = null
    )

    private var pending: Pending? = null

    @Synchronized
    fun record(text: String, elapsedMs: Long) {
        pending = Pending(text = text, createdAtElapsedMs = elapsedMs)
    }

    @Synchronized
    fun attachClipTimestamp(clipTimestamp: Long?) {
        val current = pending ?: return
        pending = current.copy(clipTimestamp = clipTimestamp)
    }

    @Synchronized
    fun clear() {
        pending = null
    }

    @Synchronized
    fun consumeIfMatches(text: String, clipTimestamp: Long?, nowElapsedMs: Long): Boolean {
        val current = pending ?: return false
        if (nowElapsedMs - current.createdAtElapsedMs > dedupWindowMs) {
            pending = null
            return false
        }
        val tsMatches = current.clipTimestamp == null || clipTimestamp == null || current.clipTimestamp == clipTimestamp
        if (current.text == text && tsMatches) {
            pending = null
            return true
        }
        return false
    }
}
