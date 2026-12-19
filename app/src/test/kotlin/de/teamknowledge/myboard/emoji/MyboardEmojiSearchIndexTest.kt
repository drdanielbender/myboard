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

package de.teamknowledge.myboard.emoji

import dev.patrickgold.florisboard.ime.media.emoji.Emoji
import dev.patrickgold.florisboard.ime.media.emoji.EmojiCategory
import dev.patrickgold.florisboard.ime.media.emoji.EmojiData
import dev.patrickgold.florisboard.ime.media.emoji.EmojiSet
import dev.patrickgold.florisboard.ime.media.emoji.EmojiSkinTone
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe

class MyboardEmojiSearchIndexTest : FunSpec({
    fun emojiData(entries: Map<EmojiCategory, List<EmojiSet>>): EmojiData {
        return EmojiData(
            byCategory = entries,
            bySkinTone = emptyMap(),
        )
    }

    val thumbsUpDe = EmojiSet(
        listOf(
            Emoji("👍", "Daumen hoch", listOf("Daumen", "Daumen hoch", "gut", "super", "ok", "top")),
            Emoji("👍🏻", "Daumen hoch", listOf("helle Hautfarbe")),
            Emoji("👍🏽", "Daumen hoch", listOf("mittlere Hautfarbe")),
        )
    )
    val thumbsUpEn = EmojiSet(
        listOf(
            Emoji("👍", "thumbs up", listOf("+1", "good", "hand", "like", "thumb", "up", "yes")),
            Emoji("👍🏻", "thumbs up", listOf("light skin tone")),
            Emoji("👍🏽", "thumbs up", listOf("medium skin tone")),
        )
    )

    val redHeartDe = EmojiSet(listOf(Emoji("❤️", "rotes Herz", listOf("Herz", "rotes Herz"))))
    val redHeartEn = EmojiSet(listOf(Emoji("❤️", "red heart", listOf("emotion", "heart", "love", "red"))))

    val heartOnFireDe = EmojiSet(listOf(Emoji("❤️‍🔥", "Herz in Flammen", listOf("brennendes Herz", "Leidenschaft", "Liebe"))))
    val heartOnFireEn = EmojiSet(listOf(Emoji("❤️‍🔥", "heart on fire", listOf(""))))

    val grinningDe = EmojiSet(listOf(Emoji("😀", "grinsendes Gesicht", listOf("froh", "fröhlich", "grinsen", "lachen", "lächeln", "Smiley"))))
    val grinningEn = EmojiSet(listOf(Emoji("😀", "grinning face", listOf("cheerful", "face", "grin", "happy", "laugh", "smile"))))

    val sweatDe = EmojiSet(listOf(Emoji("😅", "grinsendes Gesicht mit Schweißtropfen", listOf("Schweiß", "schwitzen", "lächeln", "nervös"))))
    val sweatEn = EmojiSet(listOf(Emoji("😅", "grinning face with sweat", listOf("nervous", "sweat", "smile"))))

    val catDe = EmojiSet(listOf(Emoji("🐱", "Katzengesicht", listOf("Katze", "Tier"))))
    val catEn = EmojiSet(listOf(Emoji("🐱", "cat face", listOf("cat", "pet"))))

    val caterpillarDe = EmojiSet(listOf(Emoji("🐛", "Raupe", listOf("Insekt", "Raupe"))))
    val caterpillarEn = EmojiSet(listOf(Emoji("🐛", "bug", listOf("caterpillar", "insect"))))

    val soccerDe = EmojiSet(listOf(Emoji("⚽", "Fußball", listOf("Ball", "Fußball", "Sport"))))
    val soccerEn = EmojiSet(listOf(Emoji("⚽", "soccer ball", listOf("ball", "football", "soccer"))))

    val kissDe = EmojiSet(listOf(Emoji("😘", "Kuss zuwerfendes Gesicht", listOf("Kuss", "küssen", "Küsschen", "lieb"))))
    val kissEn = EmojiSet(listOf(Emoji("😘", "face blowing a kiss", listOf("kiss", "love", "romantic"))))

    val bilingualIndex = MyboardEmojiSearchIndex.buildFrom(
        listOf(
            emojiData(
                mapOf(
                    EmojiCategory.SMILEYS_EMOTION to listOf(grinningDe, sweatDe, kissDe, redHeartDe, heartOnFireDe),
                    EmojiCategory.PEOPLE_BODY to listOf(thumbsUpDe),
                    EmojiCategory.ANIMALS_NATURE to listOf(catDe, caterpillarDe),
                    EmojiCategory.ACTIVITIES to listOf(soccerDe),
                )
            ),
            emojiData(
                mapOf(
                    EmojiCategory.SMILEYS_EMOTION to listOf(grinningEn, sweatEn, kissEn, redHeartEn, heartOnFireEn),
                    EmojiCategory.PEOPLE_BODY to listOf(thumbsUpEn),
                    EmojiCategory.ANIMALS_NATURE to listOf(catEn, caterpillarEn),
                    EmojiCategory.ACTIVITIES to listOf(soccerEn),
                )
            ),
        )
    )

    test("searches seamlessly in both German and English") {
        bilingualIndex.search("Daumen").map { it.emojis.first().value } shouldContain "👍"
        bilingualIndex.search("thumbs").map { it.emojis.first().value } shouldContain "👍"
        bilingualIndex.search("herz").first().emojis.first().value shouldBe "❤️"
        bilingualIndex.search("heart").first().emojis.first().value shouldBe "❤️"
        bilingualIndex.search("Katze").first().emojis.first().value shouldBe "🐱"
        bilingualIndex.search("cat").first().emojis.first().value shouldBe "🐱"
    }

    test("folds German umlauts and eszett for both ASCII digraphs and stripped base letters") {
        // lächeln -> laecheln / lacheln
        bilingualIndex.search("lächeln").map { it.emojis.first().value } shouldContain "😀"
        bilingualIndex.search("laecheln").map { it.emojis.first().value } shouldContain "😀"
        bilingualIndex.search("lacheln").map { it.emojis.first().value } shouldContain "😀"

        // Fußball -> fussball / fusball
        bilingualIndex.search("Fußball").first().emojis.first().value shouldBe "⚽"
        bilingualIndex.search("fussball").first().emojis.first().value shouldBe "⚽"

        // Schweiß -> schweiss
        bilingualIndex.search("schweiss").first().emojis.first().value shouldBe "😅"

        // küssen -> kuessen / kussen
        bilingualIndex.search("kuessen").first().emojis.first().value shouldBe "😘"
        bilingualIndex.search("kussen").first().emojis.first().value shouldBe "😘"
    }

    test("handles multi-word queries across names and keywords including empty-keyword entries") {
        // ❤️‍🔥 has empty keywords in English ("heart on fire;")
        bilingualIndex.search("heart fire").first().emojis.first().value shouldBe "❤️‍🔥"
        bilingualIndex.search("rotes herz").first().emojis.first().value shouldBe "❤️"
        bilingualIndex.search("red heart").first().emojis.first().value shouldBe "❤️"
        bilingualIndex.search("thumbs up").first().emojis.first().value shouldBe "👍"
        bilingualIndex.search("daumen hoch").first().emojis.first().value shouldBe "👍"
    }

    test("ranks exact keyword and name-word matches ahead of prefix and substring matches") {
        val results = bilingualIndex.search("cat").map { it.emojis.first().value }
        results.first() shouldBe "🐱"
        // caterpillar still matches as prefix, ranked after exact "cat"
        results shouldContain "🐛"
    }

    test("tolerates single-character typos via Damerau-Levenshtein fallback for terms of length >= 4") {
        // Adjacent transposition: "herzt" or "thubms" / "thums" / "smily" / "laeche"
        bilingualIndex.search("thums").map { it.emojis.first().value } shouldContain "👍"
        bilingualIndex.search("herzt").map { it.emojis.first().value } shouldContain "❤️"
        bilingualIndex.search("fusball").map { it.emojis.first().value } shouldContain "⚽"
    }

    test("preserves full EmojiSet skin-tone variations in search results") {
        val thumbsSet = bilingualIndex.search("thumbs up").first()
        thumbsSet.emojis.size shouldBe 3
        thumbsSet.base(withSkinTone = EmojiSkinTone.MEDIUM_SKIN_TONE).value shouldBe "👍🏽"
        thumbsSet.variations(withoutSkinTone = EmojiSkinTone.DEFAULT).map { it.value } shouldBe listOf("👍🏻", "👍🏽")
    }

    test("boosts pinned and recently used emojis when relevance ties") {
        // Both 😀 and 😅 have keyword "smile" in English; pinning 😅 lifts it ahead of 😀
        val withoutBoost = bilingualIndex.search("smile").map { it.emojis.first().value }
        withoutBoost.first() shouldBe "😀"

        val withPinned = bilingualIndex.search("smile", pinnedValues = setOf("😅")).map { it.emojis.first().value }
        withPinned.first() shouldBe "😅"
    }

    test("supports direct emoji glyph lookup and filters unsupported glyphs") {
        bilingualIndex.search("👍🏽").first().emojis.first().value shouldBe "👍"

        val filtered = MyboardEmojiSearchIndex.buildFrom(
            listOf(emojiData(mapOf(EmojiCategory.SMILEYS_EMOTION to listOf(grinningEn, redHeartEn)))),
            isEmojiSupported = { it != "❤️" },
        )
        filtered.search("heart").shouldBeEmpty()
        filtered.search("grin").map { it.emojis.first().value } shouldBe listOf("😀")
    }

    test("returns empty list for blank query and respects result limit") {
        bilingualIndex.search("").shouldBeEmpty()
        bilingualIndex.search("   ").shouldBeEmpty()
        bilingualIndex.search("g", limit = 2).size shouldBe 2
        bilingualIndex.search("zzzzunlikely").shouldBeEmpty()
    }

    test("findSetForValue resolves both base and skin-tone variant glyphs") {
        bilingualIndex.findSetForValue("👍")?.emojis?.size shouldBe 3
        bilingualIndex.findSetForValue("👍🏽")?.emojis?.first()?.value shouldBe "👍"
        bilingualIndex.findSetForValue("🦄") shouldBe null
    }

    test("edit distance 1 helper handles substitution, insertion, deletion, and transposition") {
        MyboardEmojiSearchIndex.isWithinEditDistanceOne("heart", "herat") shouldBe true
        MyboardEmojiSearchIndex.isWithinEditDistanceOne("heart", "heaxt") shouldBe true
        MyboardEmojiSearchIndex.isWithinEditDistanceOne("heart", "hart") shouldBe true
        MyboardEmojiSearchIndex.isWithinEditDistanceOne("heart", "hearts") shouldBe true
        MyboardEmojiSearchIndex.isWithinEditDistanceOne("heart", "hexxt") shouldBe false
        MyboardEmojiSearchIndex.isWithinEditDistanceOne("heart", "hearthstone") shouldBe false
    }

    test("popularFallback returns emojis in category order and omits filtered entries") {
        val popular = bilingualIndex.popularFallback(limit = 3).map { it.emojis.first().value }
        popular shouldBe listOf("😀", "😅", "😘")
        popular shouldNotContain "⚽"
    }
})
