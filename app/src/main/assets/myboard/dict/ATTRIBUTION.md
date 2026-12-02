# Bundled Offline Wordlists Attribution

The compressed German (`de_freq.tsv.gz`) and English (`en_freq.tsv.gz`) frequency wordlists in this directory are derived from the Android Open Source Project (AOSP) `LatinIME` dictionaries:

- Source repository: `https://android.googlesource.com/platform/packages/inputmethods/LatinIME`
- Source files:
  - `dictionaries/de_wordlist.combined.gz` (top 75,000 entries by frequency, excluding non-word entries)
  - `dictionaries/en_US_wordlist.combined.gz` (top 75,000 entries by frequency, excluding non-word entries)
- License: **Apache License, Version 2.0** (https://www.apache.org/licenses/LICENSE-2.0)

Each `.tsv.gz` file contains UTF-8 tab-separated records (`word<TAB>freq[<TAB>1]` where an optional third column `1` marks `possibly_offensive` entries) sorted by descending frequency.
