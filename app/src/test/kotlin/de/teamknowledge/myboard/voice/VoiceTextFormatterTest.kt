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

package de.teamknowledge.myboard.voice

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class VoiceTextFormatterTest {
    @Test
    fun `inserts leading space only when preceded by non-whitespace word text`() {
        VoiceTextFormatter.formatForInsertion("", "Hallo Welt.") shouldBe "Hallo Welt."
        VoiceTextFormatter.formatForInsertion("Hallo ", "Welt.") shouldBe "Welt."
        VoiceTextFormatter.formatForInsertion("Hallo", "Welt.") shouldBe " Welt."
        VoiceTextFormatter.formatForInsertion("Hallo.", "Wie geht's?") shouldBe " Wie geht's?"
        VoiceTextFormatter.formatForInsertion("(", "Deutsch") shouldBe "Deutsch"
        VoiceTextFormatter.formatForInsertion("„", "Zitat") shouldBe "Zitat"
        VoiceTextFormatter.formatForInsertion("Line 1\n", "Line 2") shouldBe "Line 2"
        VoiceTextFormatter.formatForInsertion("Hallo", ", Welt") shouldBe ", Welt"
    }

    @Test
    fun `normalizes internal repeated whitespace and trims preview tail`() {
        VoiceTextFormatter.formatForInsertion("", "  Hallo   Welt  ") shouldBe "Hallo Welt"
        VoiceTextFormatter.formatSmartbarPreview("Short text", maxChars = 20) shouldBe "Short text"
        val preview = VoiceTextFormatter.formatSmartbarPreview("Dies ist ein sehr langer diktierter Satz auf Deutsch", maxChars = 20)
        preview.startsWith("…") shouldBe true
        (preview.length <= 20) shouldBe true
    }
}
