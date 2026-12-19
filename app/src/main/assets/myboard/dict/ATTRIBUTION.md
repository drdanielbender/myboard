# Bundled Offline Wordlists & Binary Trie Attribution

The bundled German (`de_freq.tsv.gz`), English (`en_freq.tsv.gz`), and precompiled bilingual trie (`bilingual_dict.bin.gz`, MBT1 format) assets in this directory are generated offline by `utils/build_myboard_dict.py` from three open corpora:

1. **Leipzig Corpora Collection (Wortschatz Universität Leipzig)**
   - Source files: `deu_mixed-typical_2011_1M`, `eng_news_2023_1M`
   - URL: `https://wortschatz.uni-leipzig.de/en/download`
   - Contribution: Authoritative true-casing (German noun capitalization) and general prose/news frequency coverage.
   - License: **CC-BY 4.0** (https://creativecommons.org/licenses/by/4.0/)

2. **HermitDave FrequencyWords (OpenSubtitles 2018)**
   - Source repository: `https://github.com/hermitdave/FrequencyWords` (`content/2018/de/de_full.txt`, `content/2018/en/en_full.txt`)
   - Contribution: Conversational/everyday frequency calibration so spoken words (`Danke`, `Hallo`, `übrigens`, `üblich`, `geklappt`, `Plätzchen`, `Badehose`, etc.) rank realistically against formal/encyclopedic vocabulary.
   - License: **MIT** (repository) / **CC-BY-SA 4.0** (OpenSubtitles word counts)

3. **Android Open Source Project (AOSP) `LatinIME` Dictionaries**
   - Source repository: `https://android.googlesource.com/platform/packages/inputmethods/LatinIME` (`dictionaries/de_wordlist.combined.gz`, `dictionaries/en_US_wordlist.combined.gz`)
   - Contribution: Curated baseline entries, English contractions (`don't`, `it's`, etc.), and `possibly_offensive` flags.
   - License: **Apache License, Version 2.0** (https://www.apache.org/licenses/LICENSE-2.0)

Each `.tsv.gz` file contains UTF-8 tab-separated records (`word<TAB>freq[<TAB>1]` where an optional third column `1` marks `possibly_offensive` entries) sorted by descending frequency on the AOSP `0..255` log-frequency scale. `bilingual_dict.bin.gz` is the precompiled flat-array trie built directly from those exact `.tsv.gz` files for sub-50 ms cold loading on Android.
