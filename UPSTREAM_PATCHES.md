# Myboard Upstream Patches & Sync Guide

Tracks all Myboard modifications inside upstream FlorisBoard files so merges/rebases from upstream `main` stay predictable and temporary `keyboard3` workarounds can be retired cleanly once upstream fixes them.

---

## Upstream Sync Checklist

Whenever merging or rebasing upstream FlorisBoard `main`:

1. **Audit temporary hooks**: Run `rg -n "MYBOARD-TEMP:" app/ lib/` and compare against the **Temporary Workarounds** table below.
2. **Retire fixed workarounds**: If an entry's removal condition is met in upstream, remove both its upstream hook lines and the corresponding Myboard helper/test files (and delete its row from this file).
3. **Verify permanent invariants**:
   - `<uses-permission android:name="android.permission.INTERNET" tools:node="remove"/>` is still present in `app/src/main/AndroidManifest.xml`.
   - `applicationId = "de.teamknowledge.myboard"` in `app/build.gradle.kts` and `Myboard` branding in `strings_dont_translate.xml` / debug & beta `strings.xml` are intact.
   - `arm64-v8a` ABI filter in `lib/native/build.gradle.kts` is intact for local builds.
4. **Verify build & tests**:
   - Run `./gradlew :app:testDebugUnitTest --tests "de.teamknowledge.myboard.*"`
   - Build with `ANDROID_USER_HOME=$HOME/.android ./gradlew :app:assembleDebug` so debug signing matches installed devices.

---

## Temporary Workarounds (`// MYBOARD-TEMP:`)

| ID | Summary & Why | Upstream Touchpoints | Myboard Files (delete when retired) | Removal Condition (check on upstream sync) |
| :--- | :--- | :--- | :--- | :--- |
| **W1** | **Spacebar horizontal cursor swipe**: Upstream `keyboard3` has not re-implemented gesture/swipe handlers yet. | `app/src/main/kotlin/dev/patrickgold/florisboard/ime/keyboard3/interaction/PointerTracker.kt` | `app/src/main/kotlin/de/teamknowledge/myboard/ime/SpacebarSwipeHandler.kt`<br>`app/src/test/kotlin/de/teamknowledge/myboard/ime/SpacebarSwipeHandlerTest.kt` | Upstream FlorisBoard implements spacebar cursor-swipe gestures natively in `keyboard3` (`PointerTracker` / gesture engine). |
| **W2** | **Minimal-diff `replaceText` (fixes consecutive emojis disappearing)**: `k3lp` calls `ImeEditor.replaceText` over the full `textBefore` prefix on every keystroke (`setComposingRegion(0, N)` + `commitText`). In Android `SpannableStringBuilder`, replacing `[0, 2)` with `"😀😂"` stretches an existing `SPAN_EXCLUSIVE_EXCLUSIVE` `ReplacementSpan`/`ImageSpan` from `[0, 2)` to `[0, 4)`, hiding subsequent emojis until Send. Trimming unchanged UTF-16 prefix/suffix (on surrogate-safe boundaries) converts pure appends/deletes to `finishComposingText()` + `commitText()` / `deleteSurroundingText()`. | `app/src/main/kotlin/dev/patrickgold/florisboard/ime/keyboard3/ImeEditor.kt`<br>`app/src/main/kotlin/dev/patrickgold/florisboard/ime/keyboard3/ImeController.kt` (`emitText`, `emitBackspace`) | `app/src/main/kotlin/de/teamknowledge/myboard/ime/MinimalTextEdit.kt`<br>`app/src/test/kotlin/de/teamknowledge/myboard/ime/MinimalTextEditTest.kt` | Upstream `k3lp` adds incremental editor APIs (`insertAtSelection()` / `deleteAroundSelection()`, see `ImeEditor.kt` TODO) and `ImeEditor` uses them instead of full-prefix `replaceText()`. |
| **W3** | **Backspace context refresh & emoji-picker Backspace tap tolerance**: (a) `ImeController` only fetches 20/50 chars into `textBefore` and deduplicates selection updates during backspacing, causing backspace to stall permanently once `textBefore` empties while `offset > 0` (and risking mid-surrogate truncation at the slice boundary). (b) `ImeKeyButton` uses `waitForUpOrCancellation()` with 0dp out-of-bounds tolerance, silently cancelling taps on the compact emoji-picker Backspace button on slight thumb drift. | `app/src/main/kotlin/dev/patrickgold/florisboard/ime/keyboard3/ImeController.kt` (`emitBackspace`)<br>`app/src/main/kotlin/dev/patrickgold/florisboard/ime/keyboard3/ui/ImeKeyButton.kt` | `app/src/main/kotlin/de/teamknowledge/myboard/ime/BackspaceContextHelper.kt`<br>`app/src/test/kotlin/de/teamknowledge/myboard/ime/BackspaceContextHelperTest.kt` | (a) Upstream `ImeController.emitBackspace()` refreshes `surroundingText` when `textBefore` runs low while `offset > 0` (and handles empty-buffer fallback). (b) Upstream `ImeKeyButton` adds touch-slop / out-of-bounds tolerance (or replaces `waitForUpOrCancellation()`). Can be retired independently if only one part is fixed upstream. |
| **W4** | **Period punctuation popups, top-row 1–0 default popups & extended popup layouts**: Upstream `keyboard3` (`qwertz.xml`) has no long-press symbols on `.` and no hinted/long-press numbers (`1–0`) on the top `QWERTZ` row; `layoutExtendedLongPressKeys` also only supports 2 rows (overflowing horizontally for >18 keys near the right edge) and centers `7` on `u`/`U` instead of bottom-right anchoring like `9` on `o`. Injects `?` (default) + `!,:;-/"'()<>@#%&€$` on `.`, prepends `1–0` as default ahead of umlauts on the top 10-key alpha row (when `showNumberRow` is off), lays out >10-key popups in a bounded 7-column multi-row grid, and anchors `7` on `u`/`U` at bottom-right so `ü`/`Ü` sits directly left of `7`. | `app/src/main/kotlin/dev/patrickgold/florisboard/ime/keyboard3/touch/TouchModel.kt`<br>`app/src/main/kotlin/dev/patrickgold/florisboard/ime/keyboard3/interaction/LongPress.kt` | `app/src/main/kotlin/de/teamknowledge/myboard/ime/LongPressPopupAugmenter.kt`<br>`app/src/test/kotlin/de/teamknowledge/myboard/ime/LongPressPopupAugmenterTest.kt` | Upstream `keyboard3` supports configurable punctuation popups on `.`, hinted top-row number popups with number-first default priority (and consistent bottom-right anchoring), and multi-row (>2) extended popup layout without horizontal overflow (or full `Keyboard3Extension` layout selection + multi-row popup layout). |

---

## Permanent Fork Touchpoints

These changes are intentional and must be preserved across upstream merges:

- **Offline invariant**: `app/src/main/AndroidManifest.xml` (`<uses-permission android:name="android.permission.INTERNET" tools:node="remove"/>`).
- **Package ID & branding**: `app/build.gradle.kts` (`applicationId = "de.teamknowledge.myboard"`), `app/src/main/res/values/strings_dont_translate.xml`, `app/src/main/res/values/strings.xml`, `app/src/debug/res/values/strings.xml`, `app/src/beta/res/values/strings.xml`, plus minimal `Myboard` UI/backup naming in `FlorisAppActivity.kt`, `BackupDefaults.kt`, `FlorisCopyToClipboardActivity.kt`, `ExtractedInputRootView.kt`, `ImeRootView.kt`.
- **Local build config**: `lib/native/build.gradle.kts` (`arm64-v8a` ABI filter), `gradle/tools.versions.toml` (local CMake version if applicable).
