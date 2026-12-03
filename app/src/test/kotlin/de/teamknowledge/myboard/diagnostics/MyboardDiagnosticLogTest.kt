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

import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path

class MyboardDiagnosticLogTest {
    @Test
    fun `persists bounded ring buffer across restarts and supports clear`(@TempDir tempDir: Path) {
        val logFile = File(tempDir.toFile(), "diag.log")
        var now = 1_700_000_000_000L
        val log = MyboardDiagnosticLog(
            logFile = logFile,
            maxEntries = 3,
            mirrorToLogcat = false,
            clockMs = { now.also { now += 100L } },
        )

        log.info("VOICE", "event 1")
        log.warn("AUDIO", "event 2\nwith newline")
        log.error("ASR", "event 3")
        log.info("IPC", "event 4")

        log.entries.value shouldHaveSize 3
        log.entries.value.map { it.message } shouldBe listOf("event 2 with newline", "event 3", "event 4")
        log.latestError()?.message shouldBe "event 3"

        // Reloading from disk keeps only the bounded tail.
        val reloaded = MyboardDiagnosticLog(
            logFile = logFile,
            maxEntries = 3,
            mirrorToLogcat = false,
        )
        reloaded.entries.value shouldHaveSize 3
        reloaded.entries.value.map { it.tag } shouldBe listOf("AUDIO", "ASR", "IPC")
        reloaded.exportAsText() shouldContain "E/ASR: event 3"

        reloaded.clear()
        reloaded.entries.value shouldHaveSize 0
        reloaded.latestError().shouldBeNull()
        logFile.readText() shouldBe ""
    }

    @Test
    fun `suppresses all writes while privacy flag is active`(@TempDir tempDir: Path) {
        val logFile = File(tempDir.toFile(), "diag_private.log")
        var privateMode = true
        val log = MyboardDiagnosticLog(
            logFile = logFile,
            maxEntries = 10,
            mirrorToLogcat = false,
            isPrivacySuppressed = { privateMode },
        )

        log.error("VOICE", "should not be persisted in incognito")
        log.entries.value shouldHaveSize 0
        logFile.exists() shouldBe false

        privateMode = false
        log.info("VOICE", "normal metadata event")
        log.entries.value shouldHaveSize 1
        log.entries.value[0].message shouldBe "normal metadata event"
    }
}
