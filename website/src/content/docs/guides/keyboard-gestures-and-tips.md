---
title: Gestures, Popups & Ergonomics
description: Typing shortcuts, long-press popups, spacebar cursor swipe, Smartbar controls, and E Ink optimizations.
---

Myboard adds several ergonomic and visual refinements on top of FlorisBoard's `keyboard3` engine to make everyday mobile typing fast and predictable.

## Built-In Typing Gestures & Shortcuts

### Spacebar Horizontal Cursor Swipe (`W1`)
Slide your finger left or right across the **Spacebar** to move the text cursor character-by-character without leaving the keyboard. When a swipe activates, normal space insertion is suppressed automatically on release.

### Long-Press `.` for Punctuation (`W4`)
Long-press the period key (`.`) to open a bounded multi-row punctuation popup anchored to the bottom-right:
- **`?`** is the default (directly under your thumb on release).
- **`!`** sits directly to the left of `?` for instant one-flick access.
- Common symbols `, : ; - / " ' ( ) < > @ # % & € $` fill the rows cleanly without overflowing off the screen edge.

### Spacing Before Punctuation

In ordinary text fields, typing `.`, `,`, `?`, `!`, `;`, or `:` removes the run of regular spaces between the preceding word and the new mark. This also removes the space added when a suggestion is tapped or accepted with Space. For example, after accepting `Hallo`, type `?` and then `!` to get `Hallo?!`.

Myboard checks the live cursor and text before trimming spaces. Explicit message fields can use this shortcut with dictionary suggestions disabled.

The shortcut preserves indentation, line breaks, tabs, and nonbreaking spaces. It also leaves punctuation spacing alone when replacing selected text, when pasting, and in private or specialized fields such as passwords, URLs, and email addresses.

### Top-Row Number Popups (`1–0`) (`W4`)
When the dedicated number row is hidden, long-pressing the top letter row (`Q W E R T Z U I O P`) defaults to digits **`1` through `0`** ahead of umlauts/accents—with `7` anchored bottom-right on `U` so `ü`/`Ü` sits cleanly to its left.

### Long-Press Shift for Caps Lock (`W8`)
Hold the **Shift** key uninterruptedly to engage **Caps Lock** with haptic feedback (instead of having to double-tap). A subtle Caps Lock corner hint appears on the Shift key while unlocked and hides once Caps Lock is active. Dragging from Shift into a letter still performs a normal Shift+letter chord without triggering Caps Lock.

### Persistent Smartbar Collapse (`W6`)
If you collapse the Smartbar quick-action icons, Myboard remembers your choice across suggestion updates rather than re-expanding the icons every time suggestions clear.

### Neutral Enter Key Styling
All bundled day, night, and pure-night themes (bordered and borderless) use neutral key styling for the **Enter** key without bright accent overrides—giving a cleaner, distraction-free look on both OLED and E Ink screens.

### Offline Bilingual Emoji Search (`W11`)
Tap **Search** (**Suchen**) in the bottom row of the emoji picker to search emojis live using your full QWERTZ/QWERTY keyboard without leaving the current app or disturbing its text focus:
- **Simultaneous German + English**: Searches bundled CLDR v48 emoji names and keywords in both German and English (plus any active subtype locale), with German umlaut/eszett folding (`lächeln` / `laecheln` / `lacheln`, `Fußball` / `fussball`, `Schweiß` / `schweiss`).
- **Smart ranking**: Supports multi-word queries (`rotes herz`, `thumbs up`, `heart fire`), exact/prefix/substring ranking, 1-edit typo tolerance (for words of 4+ characters), and subtle tie-breaking boosts for pinned and recently used emojis.
- **Full ergonomics**: Supports tap-to-place cursor and spacebar cursor swipe inside the search bar, long-press skin-tone variation popups on search results, 1-tap `ABC` return directly to the text keyboard, and ephemeral RAM-only query state (history updates are suppressed in password/incognito sessions).

---

## Reliability Fixes in Everyday Apps

- **Consecutive emojis (`W2`)**: Minimal-diff commits trim unchanged UTF-16 prefixes and suffixes on surrogate-safe boundaries so typing multiple emojis in apps like WhatsApp does not stretch `ReplacementSpan`s or hide emojis until Send.
- **Continuous Backspace & URL bars (`W3`, `W9`)**: Refreshes editor surrounding text during long backspacing past the initial context window and reconciles optimistic backspace/selection state on inline-autocomplete editors such as Firefox and Chromium address bars.
- **Emoji-picker Backspace tolerance (`W3`)**: Adds touch-slop tolerance so slight thumb drift on the compact emoji-picker Backspace button does not cancel the tap.

---

## E Ink Device Optimizations

Myboard is explicitly tuned to stay crisp and battery-friendly on E Ink Android phones and tablets:

- **Top-3 Smartbar diff suppression**: Stage 2 LLM refinements skip redrawing the Smartbar unless the visible top-3 labels or auto-commit highlight actually changed.
- **Debounced ML inference**: Configurable debounce (`105 ms` default) avoids firing background work on every keystroke.
- **Low-refresh voice visualizer**: Uses a 4 FPS (`250 ms` minimum frame interval) E Ink preset during active speech and drops to **0 FPS** (static flat dotted line) during silence or when hidden.
- **High-contrast clean UI**: Clear pill highlights for auto-commit candidates, neutral Enter key styling, and clean Material 3 settings screens.
