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

package de.teamknowledge.myboard.diagnostics

import android.content.Context
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class DiagnosticLevel(val code: Char) {
    INFO('I'),
    WARN('W'),
    ERROR('E'),
    ;

    companion object {
        fun fromCode(code: Char): DiagnosticLevel = when (code.uppercaseChar()) {
            'E' -> ERROR
            'W' -> WARN
            else -> INFO
        }
    }
}

data class DiagnosticEntry(
    val timestamp: String,
    val level: DiagnosticLevel,
    val tag: String,
    val message: String,
) {
    fun formatLine(): String = "$timestamp ${level.code}/$tag: $message"

    companion object {
        private val LINE_REGEX = Regex("""^(\d{2}-\d{2}\s+\d{2}:\d{2}:\d{2}\.\d{3})\s+([IWE])/([^:]+):\s*(.*)$""")

        fun parseLine(line: String): DiagnosticEntry? {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) return null
            val match = LINE_REGEX.matchEntire(trimmed) ?: return DiagnosticEntry(
                timestamp = "--",
                level = DiagnosticLevel.INFO,
                tag = "LOG",
                message = trimmed,
            )
            return DiagnosticEntry(
                timestamp = match.groupValues[1],
                level = DiagnosticLevel.fromCode(match.groupValues[2].first()),
                tag = match.groupValues[3],
                message = match.groupValues[4],
            )
        }
    }
}

/**
 * Lightweight sink for strictly metadata-only voice/ML lifecycle diagnostics.
 *
 * Privacy contract: callers must NEVER pass user text, transcripts, editor content, or audio data.
 */
interface MyboardDiagnosticSink {
    fun record(level: DiagnosticLevel, tag: String, message: String)

    fun info(tag: String, message: String) = record(DiagnosticLevel.INFO, tag, message)
    fun warn(tag: String, message: String) = record(DiagnosticLevel.WARN, tag, message)
    fun error(tag: String, message: String) = record(DiagnosticLevel.ERROR, tag, message)

    object NoOp : MyboardDiagnosticSink {
        override fun record(level: DiagnosticLevel, tag: String, message: String) = Unit
    }
}

/**
 * Persistent, bounded ring-buffer diagnostic log stored locally in `noBackupFilesDir`.
 *
 * - Strictly metadata-only (timings, audio RMS/peak, VAD counts, IPC/load errors).
 * - Automatically suppressed during incognito or password sessions via [isPrivacySuppressed].
 * - Rotated to at most [maxEntries] lines on disk so storage stays bounded (~25 KB max).
 */
class MyboardDiagnosticLog internal constructor(
    private val logFile: File?,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val mirrorToLogcat: Boolean = true,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val isPrivacySuppressed: () -> Boolean = { false },
) : MyboardDiagnosticSink {

    constructor(
        context: Context,
        isPrivacySuppressed: () -> Boolean = { false },
    ) : this(
        logFile = File(context.noBackupFilesDir, LOG_FILE_NAME),
        maxEntries = DEFAULT_MAX_ENTRIES,
        mirrorToLogcat = true,
        isPrivacySuppressed = isPrivacySuppressed,
    )

    private val lock = Any()
    private val ring = ArrayDeque<DiagnosticEntry>(maxEntries + 1)
    private var writesSinceCompact = 0

    private val _entries = MutableStateFlow<List<DiagnosticEntry>>(emptyList())
    val entries: StateFlow<List<DiagnosticEntry>> = _entries.asStateFlow()

    init {
        loadExistingEntries()
    }

    override fun record(level: DiagnosticLevel, tag: String, message: String) {
        val cleanTag = sanitizeToken(tag).ifEmpty { "MYBOARD" }
        val cleanMessage = sanitizeMessage(message)
        if (cleanMessage.isEmpty()) return

        if (isPrivacySuppressed()) {
            return
        }

        val entry = DiagnosticEntry(
            timestamp = formatTimestamp(clockMs()),
            level = level,
            tag = cleanTag,
            message = cleanMessage,
        )

        if (mirrorToLogcat) {
            mirrorToAndroidLog(entry)
        }

        val snapshot: List<DiagnosticEntry>
        synchronized(lock) {
            ring.addLast(entry)
            while (ring.size > maxEntries) {
                ring.removeFirst()
            }
            snapshot = ring.toList()
            persistLocked(entry)
        }
        _entries.value = snapshot
    }

    fun recordRaw(levelCode: Char, tag: String, message: String) {
        record(DiagnosticLevel.fromCode(levelCode), tag, message)
    }

    fun clear() {
        synchronized(lock) {
            ring.clear()
            writesSinceCompact = 0
            val file = logFile
            if (file != null) {
                runCatching {
                    if (file.exists()) {
                        file.writeText("")
                    }
                }
            }
        }
        _entries.value = emptyList()
    }

    fun exportAsText(): String {
        val snapshot = synchronized(lock) { ring.toList() }
        if (snapshot.isEmpty()) {
            return "Myboard Voice & ML Diagnostic Log (empty)"
        }
        return buildString {
            appendLine("# Myboard Voice & ML Diagnostic Log (metadata only; no transcripts or audio)")
            appendLine("# Entries: ${snapshot.size}")
            for (entry in snapshot) {
                appendLine(entry.formatLine())
            }
        }.trimEnd()
    }

    fun latestError(): DiagnosticEntry? {
        return synchronized(lock) {
            ring.lastOrNull { it.level == DiagnosticLevel.ERROR }
        }
    }

    private fun loadExistingEntries() {
        val file = logFile ?: return
        if (!file.exists()) return
        val loaded = runCatching {
            file.readLines()
                .mapNotNull { DiagnosticEntry.parseLine(it) }
                .takeLast(maxEntries)
        }.getOrDefault(emptyList())

        synchronized(lock) {
            ring.clear()
            ring.addAll(loaded)
        }
        _entries.value = loaded
    }

    private fun persistLocked(entry: DiagnosticEntry) {
        val file = logFile ?: return
        runCatching {
            file.parentFile?.mkdirs()
            writesSinceCompact++
            if (writesSinceCompact >= COMPACT_INTERVAL) {
                writesSinceCompact = 0
                rewriteFileLocked(file)
            } else {
                file.appendText(entry.formatLine() + "\n")
            }
        }
    }

    private fun rewriteFileLocked(file: File) {
        val content = buildString {
            for (item in ring) {
                appendLine(item.formatLine())
            }
        }
        file.writeText(content)
    }

    private fun mirrorToAndroidLog(entry: DiagnosticEntry) {
        runCatching {
            val androidTag = "MyboardDiag/${entry.tag}"
            when (entry.level) {
                DiagnosticLevel.INFO -> Log.i(androidTag, entry.message)
                DiagnosticLevel.WARN -> Log.w(androidTag, entry.message)
                DiagnosticLevel.ERROR -> Log.e(androidTag, entry.message)
            }
        }
    }

    companion object {
        const val LOG_FILE_NAME = "myboard_diagnostics.log"
        const val DEFAULT_MAX_ENTRIES = 250
        private const val COMPACT_INTERVAL = 40
        private const val MAX_MESSAGE_LENGTH = 260

        private fun formatTimestamp(epochMs: Long): String {
            val sdf = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
            return sdf.format(Date(epochMs))
        }

        private fun sanitizeToken(raw: String): String =
            raw.trim().replace(Regex("[^A-Za-z0-9_.-]"), "").take(24)

        private fun sanitizeMessage(raw: String): String =
            raw.replace('\r', ' ')
                .replace('\n', ' ')
                .trim()
                .take(MAX_MESSAGE_LENGTH)
    }
}
