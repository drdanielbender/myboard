package de.teamknowledge.myboard.nlp

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.teamknowledge.myboard.llm.MyboardLlmEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.system.measureTimeMillis

@RunWith(AndroidJUnit4::class)
class MyboardRealModelDiagnosticTest {
    @Test
    fun probeRealModelScoresAndTimings() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val repo = MyboardModelRepository(context)
        val model = repo.listModels().firstOrNull()
        assumeTrue("No imported GGUF model on device", model != null)

        val engine = MyboardLlmEngine()
        val loadMs = measureTimeMillis {
            val ok = engine.loadModel(model!!.filePath, nCtx = 256, nThreads = 2, useMmap = true)
            require(ok) { "Failed to load model ${model.filePath}" }
        }
        Log.i(TAG, "Loaded ${model!!.fileName} in ${loadMs}ms: ${engine.getModelInfoRaw()}")

        val deStream = runCatching { context.assets.open(MyboardTransformerSuggestionProvider.ASSET_DE_DICT) }.getOrNull()
            ?: context.assets.open(MyboardTransformerSuggestionProvider.ASSET_DE_DICT_PLAIN)
        val enStream = runCatching { context.assets.open(MyboardTransformerSuggestionProvider.ASSET_EN_DICT) }.getOrNull()
            ?: context.assets.open(MyboardTransformerSuggestionProvider.ASSET_EN_DICT_PLAIN)
        val dict = BilingualDictionaryEngine.fromGzipTsvStreams(deStream, enStream)

        val positives = listOf(
            Triple("now I want ", "then", "them"),
            Triple("Now I want ", "then", "them"),
            Triple("I want ", "then", "them"),
            Triple("I told ", "then", "them"),
            Triple("Would ", "live", "love"),
            Triple("would ", "live", "love"),
            Triple("I would ", "live", "love"),
            Triple("I'd ", "live", "love"),
            Triple("Sehr ", "schon", "schön"),
            Triple("Sounds ", "food", "good"),
            Triple("Very ", "food", "good"),
            Triple("Das Wetter ist sehr ", "schon", "schön"),
            Triple("Please send the ", "from", "form"),
            Triple("Let's go to ", "out", "our"),
            Triple("I think ", "its", "it's"),
        )
        val negatives = listOf(
            "I went home and " to "then",
            "If I want, " to "then",
            "now I want " to "him",
            "I " to "live",
            "I " to "gave",
            "I " to "sent",
            "We " to "live",
            "We " to "gave",
            "They " to "live",
            "They " to "gave",
            "You " to "live",
            "He " to "gave",
            "She " to "gave",
            "To " to "live",
            "The " to "live",
            "A " to "live",
            "The " to "food",
            "My " to "cat",
            "Ich bin " to "mit",
            "Ich bin " to "schon",
            "This is a great " to "gift",
            "I want to go " to "out",
            "I went home. " to "Then",
            "I got a letter " to "from",
        )

        val failures = mutableListOf<String>()
        try {
            val tracker = AutoCommitRevertTracker()
            for ((ctx, typed, expected) in positives) {
                val bias = SentenceLanguageDetector.detect(ctx, dict)
                val dictCands = dict.suggest(
                    typedWord = typed,
                    maxCandidates = 16,
                    allowPossiblyOffensive = false,
                    layout = KeyProximity.Layout.QWERTZ,
                    sentenceStart = false,
                    languageBias = bias,
                )
                val isValid = dict.isProtectedValidWord(typed, bias, false)
                val slice = dictCands.take(10)
                val scores = engine.scoreCandidates(ctx, slice.map { it.word }.toTypedArray())
                val fused = CandidateScoreFusion.fuseMidWordCandidates(
                    typedWord = typed,
                    dictCandidates = slice,
                    lmLogProbs = scores,
                    isTypedWordValidInDict = isValid,
                    sourceProvider = null,
                    maxCandidates = 5,
                    precedingContext = ctx,
                )
                val top = fused.first()
                val chosen = tracker.selectAutoCommitCandidate(
                    typedWord = typed,
                    candidates = fused,
                    isTypedWordValidInDict = isValid,
                    autoCommitEnabled = true,
                    mode = AutoCommitMode.HIGH_CONFIDENCE_FIXES,
                )
                val scoreSummary = slice.indices.joinToString(", ") { i ->
                    "${slice[i].word}(c=${"%.2f".format(slice[i].editCost)},lp=${"%.2f".format(scores[i])})"
                }
                Log.i(TAG, "POS '$ctx'+'$typed' -> top=${top.text} (ac=${top.isEligibleForAutoCommit}, chosen=${chosen?.text}) | $scoreSummary")
                if (top.text.toString() != expected || !top.isEligibleForAutoCommit || chosen?.text?.toString() != expected) {
                    failures.add("POS '$ctx'+'$typed': expected $expected, got top=${top.text} ac=${top.isEligibleForAutoCommit} chosen=${chosen?.text}")
                }
            }
            for ((ctx, typed) in negatives) {
                val bias = SentenceLanguageDetector.detect(ctx, dict)
                val dictCands = dict.suggest(
                    typedWord = typed,
                    maxCandidates = 16,
                    allowPossiblyOffensive = false,
                    layout = KeyProximity.Layout.QWERTZ,
                    sentenceStart = ctx.trimEnd().endsWith("."),
                    languageBias = bias,
                )
                val isValid = dict.isProtectedValidWord(typed, bias, false)
                val slice = dictCands.take(10)
                val scores = engine.scoreCandidates(ctx, slice.map { it.word }.toTypedArray())
                val fused = CandidateScoreFusion.fuseMidWordCandidates(
                    typedWord = typed,
                    dictCandidates = slice,
                    lmLogProbs = scores,
                    isTypedWordValidInDict = isValid,
                    sourceProvider = null,
                    maxCandidates = 5,
                    precedingContext = ctx,
                )
                val chosen = tracker.selectAutoCommitCandidate(
                    typedWord = typed,
                    candidates = fused,
                    isTypedWordValidInDict = isValid,
                    autoCommitEnabled = true,
                    mode = AutoCommitMode.HIGH_CONFIDENCE_FIXES,
                )
                val scoreSummary = slice.indices.joinToString(", ") { i ->
                    "${slice[i].word}(c=${"%.2f".format(slice[i].editCost)},lp=${"%.2f".format(scores[i])})"
                }
                Log.i(TAG, "NEG '$ctx'+'$typed' -> top=${fused.first().text} (chosen=${chosen?.text}) | $scoreSummary")
                if (chosen != null) {
                    failures.add("NEG '$ctx'+'$typed': must NOT auto-commit, got ${chosen.text}")
                }
            }
        } finally {
            engine.unloadModel()
        }
        assertTrue("Failures:\n${failures.joinToString("\n")}", failures.isEmpty())
    }

    companion object {
        private const val TAG = "MyboardRealModelDiag"
    }
}
