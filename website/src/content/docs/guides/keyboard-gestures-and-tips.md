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

### Top-Row Number Popups (`1–0`) (`W4`)
When the dedicated number row is hidden, long-pressing the top letter row (`Q W E R T Z U I O P`) defaults to digits **`1` through `0`** ahead of umlauts/accents—with `7` anchored bottom-right on `U` so `ü`/`Ü` sits cleanly to its left.

### Long-Press Shift for Caps Lock (`W8`)
Hold the **Shift** key uninterruptedly to engage **Caps Lock** with haptic feedback (instead of having to double-tap). A subtle Caps Lock corner hint appears on the Shift key while unlocked and hides once Caps Lock is active. Dragging from Shift into a letter still performs a normal Shift+letter chord without triggering Caps Lock.

### Persistent Smartbar Collapse (`W6`)
If you collapse the Smartbar quick-action icons, Myboard remembers your choice across suggestion updates rather than re-expanding the icons every time suggestions clear.

### Neutral Enter Key Styling
All bundled day, night, and pure-night themes (bordered and borderless) use neutral key styling for the **Enter** key without bright accent overrides—giving a cleaner, distraction-free look on both OLED and E Ink screens.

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
