/*
 * Copyright (C) 2026 Myboard Contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package de.teamknowledge.myboard.nlp

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import dev.patrickgold.florisboard.app.FlorisPreferenceStore
import dev.patrickgold.florisboard.ime.dictionary.DictionaryManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class PersonalLexiconSnapshot(
    val confirmedWords: List<PersonalWordEntry> = emptyList(),
    val blockedWords: List<PersonalWordEntry> = emptyList(),
    val externalUserDictCount: Int = 0,
    val loaded: Boolean = false,
)

/**
 * Isolated, strictly local SQLite persistence for Myboard's personal learned & blocked lexicon.
 *
 * Keeps zero modifications to upstream FlorisBoard Room schemas (`app/schemas/`), loads in <5 ms
 * into [PersonalLexiconOverlay], persists writes asynchronously on [Dispatchers.IO], and merges
 * FlorisBoard's existing System/Internal User Dictionary as a read-only overlay.
 */
class PersonalLexiconStore(
    context: Context,
) {
    private val appContext = context.applicationContext ?: context
    private val dbHelper = LexiconDbHelper(appContext)
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val dbLock = Any()

    val overlay: PersonalLexiconOverlay = PersonalLexiconOverlay()

    private val _snapshotFlow = MutableStateFlow(PersonalLexiconSnapshot())
    val snapshotFlow: StateFlow<PersonalLexiconSnapshot> = _snapshotFlow.asStateFlow()

    @Volatile
    private var initialized = false
    @Volatile
    private var externalCount = 0

    suspend fun ensureLoaded() {
        if (initialized) return
        withContext(Dispatchers.IO) {
            if (initialized) return@withContext
            val entries = readAllFromDb()
            overlay.loadEntries(entries)
            refreshExternalUserDictionariesLocked()
            initialized = true
            emitSnapshot()
        }
    }

    fun refreshExternalUserDictionariesAsync() {
        scope.launch {
            refreshExternalUserDictionariesLocked()
            emitSnapshot()
        }
    }

    private fun refreshExternalUserDictionariesLocked() {
        val merged = ArrayList<Pair<String, Int>>()
        runCatching {
            val prefs by FlorisPreferenceStore
            val dm = DictionaryManager.default()
            if (prefs.dictionary.enableFlorisUserDictionary.get()) {
                dm.florisUserDictionaryDao()?.queryAll()?.forEach { entry ->
                    merged.add(entry.word to entry.freq)
                }
            }
            if (prefs.dictionary.enableSystemUserDictionary.get()) {
                dm.systemUserDictionaryDao()?.queryAll()?.forEach { entry ->
                    merged.add(entry.word to entry.freq)
                }
            }
        }
        externalCount = merged.size
        overlay.setExternalUserDictionaryWords(merged)
    }

    fun recordExplicitKeep(word: String, alreadyInBaseDict: Boolean, sessionId: Int) {
        val entry = overlay.recordExplicitKeep(word, alreadyInBaseDict, sessionId = sessionId) ?: return
        persistUpsertAsync(entry)
        emitSnapshot()
    }

    fun recordWordCommitted(word: String, alreadyInBaseDict: Boolean, sessionId: Int) {
        val entry = overlay.recordWordCommitted(word, alreadyInBaseDict, sessionId = sessionId) ?: return
        persistUpsertAsync(entry)
        if (entry.confirmed) emitSnapshot()
    }

    fun recordAutoCommitReverted(originalWord: String, alreadyInBaseDict: Boolean, sessionId: Int) {
        val entry = overlay.recordAutoCommitReverted(originalWord, alreadyInBaseDict, sessionId = sessionId) ?: return
        persistUpsertAsync(entry)
        if (entry.confirmed) emitSnapshot()
    }

    fun addManualWord(word: String): Boolean {
        val entry = overlay.addManualWord(word) ?: return false
        persistUpsertAsync(entry)
        emitSnapshot()
        return true
    }

    fun deleteWord(word: String): Boolean {
        val removed = overlay.deleteWord(word)
        if (removed) {
            persistDeleteAsync(word)
            emitSnapshot()
        }
        return removed
    }

    fun blockWord(word: String): Boolean {
        val entry = overlay.blockWord(word) ?: return false
        persistUpsertAsync(entry)
        emitSnapshot()
        return true
    }

    fun unblockWord(word: String): Boolean {
        val removed = overlay.unblockWord(word)
        if (removed) {
            persistDeleteAsync(word)
            emitSnapshot()
        }
        return removed
    }

    fun clearAll() {
        overlay.clearAll()
        scope.launch {
            synchronized(dbLock) {
                runCatching {
                    dbHelper.writableDatabase.delete(TABLE_NAME, null, null)
                }
            }
        }
        emitSnapshot()
    }

    fun exportTsv(): String = overlay.exportTsv()

    suspend fun importTsv(tsv: String): Int = withContext(Dispatchers.IO) {
        ensureLoaded()
        val count = overlay.importTsv(tsv)
        if (count > 0) {
            val all = overlay.snapshotAllPersisted()
            synchronized(dbLock) {
                runCatching {
                    val db = dbHelper.writableDatabase
                    db.beginTransaction()
                    try {
                        for (e in all) {
                            db.insertWithOnConflict(TABLE_NAME, null, toContentValues(e), SQLiteDatabase.CONFLICT_REPLACE)
                        }
                        db.setTransactionSuccessful()
                    } finally {
                        db.endTransaction()
                    }
                }
            }
            emitSnapshot()
        }
        count
    }

    private fun emitSnapshot() {
        _snapshotFlow.value = PersonalLexiconSnapshot(
            confirmedWords = overlay.snapshotConfirmedWords(),
            blockedWords = overlay.snapshotBlockedWords(),
            externalUserDictCount = externalCount,
            loaded = true,
        )
    }

    private fun persistUpsertAsync(entry: PersonalWordEntry) {
        scope.launch {
            synchronized(dbLock) {
                runCatching {
                    dbHelper.writableDatabase.insertWithOnConflict(
                        TABLE_NAME,
                        null,
                        toContentValues(entry),
                        SQLiteDatabase.CONFLICT_REPLACE,
                    )
                }
            }
        }
    }

    private fun persistDeleteAsync(word: String) {
        scope.launch {
            synchronized(dbLock) {
                runCatching {
                    dbHelper.writableDatabase.delete(TABLE_NAME, "$COL_WORD = ?", arrayOf(word))
                }
            }
        }
    }

    private fun readAllFromDb(): List<PersonalWordEntry> = synchronized(dbLock) {
        val out = ArrayList<PersonalWordEntry>(128)
        runCatching {
            val db = dbHelper.readableDatabase
            db.query(
                TABLE_NAME,
                arrayOf(COL_WORD, COL_STRIPPED, COL_COUNT, COL_CONFIRMED, COL_BLOCKED, COL_LAST_USED_MS, COL_LAST_SESSION, COL_IN_BASE_DICT),
                null,
                null,
                null,
                null,
                null,
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    out.add(
                        PersonalWordEntry(
                            word = cursor.getString(0),
                            stripped = cursor.getString(1),
                            count = cursor.getInt(2),
                            confirmed = cursor.getInt(3) != 0,
                            blocked = cursor.getInt(4) != 0,
                            lastUsedMs = cursor.getLong(5),
                            lastSessionId = cursor.getInt(6),
                            inBaseDict = cursor.getInt(7) != 0,
                        )
                    )
                }
            }
        }
        out
    }

    private fun toContentValues(entry: PersonalWordEntry): ContentValues = ContentValues().apply {
        put(COL_WORD, entry.word)
        put(COL_STRIPPED, entry.stripped)
        put(COL_COUNT, entry.count)
        put(COL_CONFIRMED, if (entry.confirmed) 1 else 0)
        put(COL_BLOCKED, if (entry.blocked) 1 else 0)
        put(COL_LAST_USED_MS, entry.lastUsedMs)
        put(COL_LAST_SESSION, entry.lastSessionId)
        put(COL_IN_BASE_DICT, if (entry.inBaseDict) 1 else 0)
    }

    private class LexiconDbHelper(context: Context) : SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE $TABLE_NAME (
                    $COL_WORD TEXT PRIMARY KEY NOT NULL,
                    $COL_STRIPPED TEXT NOT NULL,
                    $COL_COUNT INTEGER NOT NULL DEFAULT 1,
                    $COL_CONFIRMED INTEGER NOT NULL DEFAULT 0,
                    $COL_BLOCKED INTEGER NOT NULL DEFAULT 0,
                    $COL_LAST_USED_MS INTEGER NOT NULL DEFAULT 0,
                    $COL_LAST_SESSION INTEGER NOT NULL DEFAULT 0,
                    $COL_IN_BASE_DICT INTEGER NOT NULL DEFAULT 0
                )
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX idx_personal_stripped ON $TABLE_NAME($COL_STRIPPED)")
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            // Version 1 initial schema
        }
    }

    companion object {
        private const val DB_NAME = "myboard_personal_lexicon.db"
        private const val DB_VERSION = 1
        private const val TABLE_NAME = "personal_words"
        private const val COL_WORD = "word"
        private const val COL_STRIPPED = "stripped"
        private const val COL_COUNT = "count"
        private const val COL_CONFIRMED = "confirmed"
        private const val COL_BLOCKED = "blocked"
        private const val COL_LAST_USED_MS = "last_used_ms"
        private const val COL_LAST_SESSION = "last_session_id"
        private const val COL_IN_BASE_DICT = "in_base_dict"
    }
}
