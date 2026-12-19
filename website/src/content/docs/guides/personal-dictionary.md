---
title: Personal Learned Dictionary
description: Opt-in local learning of custom words, Smartbar blocking, and offline TSV import/export.
---

Myboard includes an **opt-in, strictly local personal lexicon** that learns your names, jargon, brands, and custom compounds without modifying the read-only base dictionary or touching cloud servers.

## Enabling Personal Learning

Personal learning is **off by default** so nothing is written to disk unless you choose it.

You can enable it from either:
- **Settings → Word Predictions → Learn personal words**, or
- **Settings → Dictionary → Myboard Learned Words → Learn personal words**.

## How Words Are Learned (Without Learning Typos)

To avoid the common keyboard problem of one-off typos getting permanently saved, Myboard uses a two-tier promotion model:

1. **Immediate save (explicit intent)**:
   - Tapping the **`keep`** chip in the Smartbar on a word that is *not* in the base dictionary commits your word and immediately saves it as a confirmed personal word.
   - Manually adding a word in **Manage Learned Words** confirms it immediately.
   - *(If you tap `keep` on an already-valid base dictionary word—for example overriding a contextual suggestion—Myboard only suppresses the override for the current text field and does not clutter your personal list.)*
2. **Two-session confirmation (implicit typing)**:
   - Committing an unknown word with Space/punctuation, or reverting an auto-commit with immediate Backspace, stages it as *pending* (`count = 1`).
   - Only when you deliberately type the exact same word again in a **separate input session** (`count >= 2`) does it promote to your active personal dictionary.
3. **Personal frequency boost**:
   - Words you regularly accept that are already in the base dictionary receive a modest bounded frequency boost (`+0..+25`) so your own vocabulary ranks naturally higher.

### Automatic Word-Shape & Privacy Filters
Myboard **never** learns:
- Anything typed in a **password field**, **Incognito mode**, or any editor with `flagNoPersonalizedLearning`.
- Tokens containing digits, `@`, `/`, `_`, URLs, email addresses, single letters, ALL-CAPS codes (like `IBAN` or `HTTPS`), or strings longer than 32 characters.

## Managing Learned & Blocked Words

Open **Manage Learned Words** from **Settings → Word Predictions** or **Settings → Dictionary → Myboard Learned Words**:

- **Learned tab**: Browse and search confirmed personal words with their usage counts, manually **Add word**, or delete individual entries.
- **Blocked tab**: View words you have hidden from suggestions and unblock them at any time.
- **Long-press in the Smartbar**: Long-press any suggestion chip while typing:
  - If it is a personal learned word, it is **deleted** immediately.
  - If it is a base-dictionary word you never want suggested, it is added to your **Blocked** list and suppressed from both Stage 1 and Stage 2.
- **Offline Import / Export TSV**: Back up or transfer your learned and blocked words using Android's file picker (`word<TAB>count<TAB>status`).
- **Clear all**: Permanently wipes all locally learned and blocked entries.

## Integration with FlorisBoard & Android User Dictionary

In addition to Myboard's own local SQLite store (`myboard_personal_lexicon.db`), Myboard automatically reads entries from FlorisBoard's **Internal User Dictionary** and **System User Dictionary** (when enabled in **Settings → Dictionary**) as a read-only overlay—so any manual words you already added there work seamlessly with prefix completion and typo correction.
