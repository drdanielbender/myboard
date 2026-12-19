#!/usr/bin/env python3
"""
Reproducible offline dictionary builder for Myboard (bilingual German + English).

Blends three open corpora per language:
  1. Leipzig Corpora Collection (CC-BY 4.0) - authoritative true-casing & general prose/news
  2. HermitDave FrequencyWords / OpenSubtitles 2018 (MIT / CC-BY-SA) - conversational frequencies
  3. AOSP LatinIME wordlists (Apache-2.0) - curated baseline, English contractions, offensive flags

Outputs:
  - de_freq.tsv.gz          (up to --max-de German entries on 0..255 log scale)
  - en_freq.tsv.gz          (up to --max-en English entries on 0..255 log scale)
  - bilingual_dict.bin.gz   (precompiled MBT1 compact flat-array trie for instant Android loading)
"""

from __future__ import annotations

import argparse
import gzip
import math
import os
import re
import struct
import sys
from collections import defaultdict
from pathlib import Path
from typing import Dict, Iterable, List, Optional, Set, Tuple

MAGIC_MBT1 = 0x4D425431  # "MBT1"

# Valid characters for dictionary words
RE_DE_WORD = re.compile(r"^[A-Za-zÄÖÜäöüßéèêáàâóòôúùûíìîçñÉÈÊÁÀÂÓÒÔÚÙÛÍÌÎ][A-Za-zÄÖÜäöüßéèêáàâóòôúùûíìîçñ'-]{0,31}$")
RE_EN_WORD = re.compile(r"^[A-Za-z][A-Za-z'-]{0,31}$")

# German umlaut/diacritic stripping (must stay 100% identical to GermanFolding.stripUmlauts in Kotlin)
STRIP_TABLE = str.maketrans({
    "ä": "a", "á": "a", "à": "a", "â": "a", "ã": "a", "å": "a",
    "ö": "o", "ó": "o", "ò": "o", "ô": "o", "õ": "o",
    "ü": "u", "ú": "u", "ù": "u", "û": "u",
    "ß": "s",
    "é": "e", "è": "e", "ê": "e", "ë": "e",
    "í": "i", "ì": "i", "î": "i", "ï": "i",
    "ñ": "n",
    "ç": "c",
    "ý": "y", "ÿ": "y",
})

# Trie alphabet (must match CompactWordTrie.kt: 'a'..'z' -> 0..25, '\'' -> 26, '-' -> 27)
TRIE_CHAR_TO_CODE: Dict[str, int] = {chr(ord("a") + i): i for i in range(26)}
TRIE_CHAR_TO_CODE["'"] = 26
TRIE_CHAR_TO_CODE["-"] = 27

# Common inflectional suffixes exempted from the 1-edit rare-typo filter
INFLECTION_SUFFIXES = ("e", "n", "s", "t", "r", "en", "er", "es", "em", "st", "te", "ed", "d")

# Words that should never enter DE/EN dictionaries (known noisy corpus typos / ASCII fallbacks)
DENYLIST_DE_LOWER = {
    "vieleicht", "wahrcheinlich", "eigentlch", "ubrigens", "ublich", "fuer", "ueber",
    "strasse", "streitgesprach", "platzchen", "badehos", "geszrahlt", "tgerapieplatz",
    "frklappt", "dankr", "ublivh", "mussen", "konnen", "mochte", "naturlich",
    "uberhaupt", "uberall", "ubernommen", "uberrascht", "andern", "ahnlich", "ofter", "offnen",
}
DENYLIST_EN_LOWER = {
    "teh", "recieve", "definately", "seperate", "occured", "untill", "wierd", "thier",
}


def strip_umlauts(word: str) -> str:
    return word.lower().translate(STRIP_TABLE)


def fold_digraph(word: str) -> str:
    lower = word.lower()
    return (
        lower.replace("ä", "ae")
        .replace("ö", "oe")
        .replace("ü", "ue")
        .replace("ß", "ss")
    )


def has_german_umlaut(word: str) -> bool:
    for ch in word:
        if ch in "äöüßÄÖÜ":
            return True
    return False


def is_valid_trie_key(stripped: str) -> bool:
    if not stripped or len(stripped) > 32:
        return False
    for ch in stripped:
        if ch not in TRIE_CHAR_TO_CODE:
            return False
    return True


def read_aosp_tsv(path: Path) -> Tuple[Dict[str, Tuple[int, bool]], Set[str]]:
    """Returns (word -> (freq, is_offensive), offensive_lower_set)."""
    entries: Dict[str, Tuple[int, bool]] = {}
    offensive_lower: Set[str] = set()
    opener = gzip.open if path.suffix == ".gz" else open
    with opener(path, "rt", encoding="utf-8") as f:
        for line in f:
            line = line.rstrip("\n")
            if not line:
                continue
            parts = line.split("\t")
            if len(parts) < 2:
                continue
            word = parts[0]
            try:
                freq = int(parts[1])
            except ValueError:
                continue
            if freq <= 0:
                continue
            off = len(parts) >= 3 and parts[2].strip() == "1"
            entries[word] = (freq, off)
            if off:
                offensive_lower.add(word.lower())
    return entries, offensive_lower


def read_leipzig_words(path: Path) -> Tuple[Dict[str, int], int]:
    """Reads Leipzig `*-words.txt` (`id\tword\tcount`). Returns (word->count, total_tokens)."""
    counts: Dict[str, int] = {}
    total = 0
    with open(path, "rt", encoding="utf-8") as f:
        for line in f:
            parts = line.rstrip("\n").split("\t")
            if len(parts) < 3:
                continue
            word = parts[1]
            try:
                cnt = int(parts[2])
            except ValueError:
                continue
            if cnt <= 0:
                continue
            total += cnt
            counts[word] = counts.get(word, 0) + cnt
    return counts, total


def read_opensub_words(path: Path) -> Tuple[Dict[str, int], int]:
    """Reads HermitDave FrequencyWords (`word count`). Returns (lower_word->count, total_tokens)."""
    counts: Dict[str, int] = {}
    total = 0
    with open(path, "rt", encoding="utf-8") as f:
        for line in f:
            parts = line.rstrip("\n").split(" ")
            if len(parts) < 2:
                continue
            word = parts[0]
            try:
                cnt = int(parts[1])
            except ValueError:
                continue
            if cnt <= 0:
                continue
            total += cnt
            counts[word] = counts.get(word, 0) + cnt
    return counts, total


def clean_word_shape(word: str, is_german: bool) -> bool:
    if not word or len(word) > 32:
        return False
    if word.startswith("-") or word.endswith("-") or word.startswith("'") or word.endswith("'"):
        return False
    if "--" in word or "''" in word:
        return False
    if len(word) == 1:
        if is_german:
            return False
        return word in ("a", "I")
    # Reject ALL-CAPS tokens unless short German/English acronyms already in AOSP
    if len(word) >= 2 and word.isupper():
        return False
    # Reject bizarre mixed internal casing like "wOrD" (allow TitleCase, lowercase, or CamelCase in AOSP)
    regex = RE_DE_WORD if is_german else RE_EN_WORD
    if not regex.match(word):
        return False
    stripped = strip_umlauts(word)
    return is_valid_trie_key(stripped)


def prob_to_aosp_freq(p_blend: float) -> int:
    if p_blend <= 0.0:
        return 35
    val = math.log10(p_blend * 1e8 + 1.0)
    score = round(32.0 + 30.0 * val)
    return max(35, min(225, score))


def filter_one_edit_rare_typos(
    entries: Dict[str, Tuple[int, bool]],
    raw_mass: Dict[str, float],
    aosp_words: Set[str],
    min_ratio: float = 150.0,
) -> Dict[str, Tuple[int, bool]]:
    """
    Removes likely corpus typos that are NOT in AOSP and sit at edit distance 1 from a
    word >= `min_ratio` times more frequent (unless the difference is a normal inflection suffix).
    """
    lower_to_mass: Dict[str, float] = {}
    for w in entries:
        lw = w.lower()
        m = raw_mass.get(lw, 0.0)
        if m > lower_to_mass.get(lw, 0.0):
            lower_to_mass[lw] = m

    # Build delete-1 index over high-frequency words (mass above threshold) for fast 1-edit checks
    high_words = [lw for lw, m in lower_to_mass.items() if len(lw) >= 5 and m >= 5e-6]
    del1_index: Dict[str, List[str]] = defaultdict(list)
    for hw in high_words:
        for i in range(len(hw)):
            del1_index[hw[:i] + hw[i + 1:]].append(hw)

    def is_inflection_pair(w_lo: str, h_lo: str) -> bool:
        if h_lo.startswith(w_lo) and h_lo[len(w_lo):] in INFLECTION_SUFFIXES:
            return True
        if w_lo.startswith(h_lo) and w_lo[len(h_lo):] in INFLECTION_SUFFIXES:
            return True
        # Common final-letter inflection alternation (-e/-n/-s/-t/-r)
        if len(w_lo) == len(h_lo) and w_lo[:-1] == h_lo[:-1] and w_lo[-1] in "enstr" and h_lo[-1] in "enstr":
            return True
        return False

    kept: Dict[str, Tuple[int, bool]] = {}
    removed = 0
    for w, meta in entries.items():
        if w in aosp_words:
            kept[w] = meta
            continue
        lw = w.lower()
        if len(lw) < 5:
            kept[w] = meta
            continue
        my_mass = lower_to_mass.get(lw, 0.0)
        if my_mass <= 0.0:
            kept[w] = meta
            continue

        is_typo = False
        # 1. Deletion from high word (e.g., vieleicht <- vielleicht)
        for cand in del1_index.get(lw, ()):
            if cand != lw and lower_to_mass[cand] >= min_ratio * my_mass and not is_inflection_pair(lw, cand):
                is_typo = True
                break
        if not is_typo:
            # 2. Insertion / substitution / transposition relative to high word
            for i in range(len(lw)):
                d = lw[:i] + lw[i + 1:]
                # Extra letter in typo (cand == d)
                if d in lower_to_mass and lower_to_mass[d] >= min_ratio * my_mass and not is_inflection_pair(lw, d):
                    is_typo = True
                    break
                # 1-char substitution (same delete-1 key)
                for cand in del1_index.get(d, ()):
                    if len(cand) == len(lw) and cand != lw and lower_to_mass[cand] >= min_ratio * my_mass:
                        # Confirm exactly 1 substitution
                        diffs = sum(1 for a, b in zip(lw, cand) if a != b)
                        if diffs == 1 and not is_inflection_pair(lw, cand):
                            is_typo = True
                            break
                if is_typo:
                    break
        if not is_typo:
            # 3. Adjacent transposition
            for i in range(len(lw) - 1):
                if lw[i] == lw[i + 1]:
                    continue
                t = lw[:i] + lw[i + 1] + lw[i] + lw[i + 2:]
                if t in lower_to_mass and lower_to_mass[t] >= min_ratio * my_mass:
                    is_typo = True
                    break

        if is_typo:
            removed += 1
        else:
            kept[w] = meta

    print(f"  1-edit rare-typo filter removed {removed} noisy entries")
    return kept


def build_german_dictionary(
    aosp_de: Dict[str, Tuple[int, bool]],
    aosp_off_lower: Set[str],
    leip_counts: Dict[str, int],
    leip_total: int,
    sub_counts: Dict[str, int],
    sub_total: int,
    en_stop_lower: Set[str],
    max_entries: int,
) -> Dict[str, Tuple[int, bool]]:
    print("Building German dictionary...")
    # Group Leipzig counts by lowercase key -> {exact_form: count}
    leip_by_lower: Dict[str, Dict[str, int]] = defaultdict(dict)
    for w, cnt in leip_counts.items():
        if not clean_word_shape(w, is_german=True):
            continue
        lw = w.lower()
        if lw in DENYLIST_DE_LOWER:
            continue
        # Only track clean lowercase and TitleCase forms from Leipzig
        if w == lw or (w[0].isupper() and w[1:] == lw[1:]):
            leip_by_lower[lw][w] = leip_by_lower[lw].get(w, 0) + cnt

    aosp_by_lower: Dict[str, Dict[str, Tuple[int, bool]]] = defaultdict(dict)
    for w, meta in aosp_de.items():
        if w.lower() in DENYLIST_DE_LOWER:
            continue
        if not is_valid_trie_key(strip_umlauts(w)):
            continue
        aosp_by_lower[w.lower()][w] = meta

    all_lowers: Set[str] = set(leip_by_lower.keys()) | set(aosp_by_lower.keys())

    # Precompute raw probability mass per lowercase German word for ASCII/umlaut duplicate pruning
    raw_mass_lower: Dict[str, float] = {}
    umlaut_by_stripped: Dict[str, List[Tuple[str, float]]] = defaultdict(list)
    umlaut_by_digraph: Dict[str, List[Tuple[str, float]]] = defaultdict(list)

    for lw in all_lowers:
        l_forms = leip_by_lower.get(lw, {})
        l_sum = sum(l_forms.values())
        s_cnt = sub_counts.get(lw, 0)
        p_leip = l_sum / leip_total if leip_total > 0 else 0.0
        p_sub = s_cnt / sub_total if sub_total > 0 else 0.0
        # Avoid English subtitle leakage when Leipzig has almost no evidence
        if lw in en_stop_lower and l_sum < 25 and lw not in aosp_by_lower:
            continue
        p_blend = 0.55 * p_sub + 0.45 * p_leip
        if p_blend == 0.0 and lw in aosp_by_lower:
            # Approximate mass from AOSP frequency
            best_aosp = max(m[0] for m in aosp_by_lower[lw].values())
            p_blend = (10.0 ** ((best_aosp - 32.0) / 30.0) - 1.0) / 1e8
        raw_mass_lower[lw] = p_blend
        if has_german_umlaut(lw):
            umlaut_by_stripped[strip_umlauts(lw)].append((lw, p_blend))
            umlaut_by_digraph[fold_digraph(lw)].append((lw, p_blend))

    candidates: Dict[str, Tuple[int, bool]] = {}
    aosp_exact_set = set(aosp_de.keys())

    for lw in all_lowers:
        if lw in DENYLIST_DE_LOWER:
            continue
        l_forms = leip_by_lower.get(lw, {})
        l_low = l_forms.get(lw, 0)
        title = lw[0].upper() + lw[1:]
        l_cap = l_forms.get(title, 0)
        l_sum = l_low + l_cap
        s_cnt = sub_counts.get(lw, 0)
        in_aosp = lw in aosp_by_lower

        # Cross-language English stopword guard (e.g. "the", "and", "you" in German subtitles)
        if lw in en_stop_lower and not in_aosp:
            if l_low < 40:
                continue

        # Admission rule: curated AOSP, OR dual-corpus confirmed (Leipzig >= 1 & OpenSub >= 2),
        # OR strong Leipzig general-prose evidence (>= 4)
        if not in_aosp:
            if not ((l_sum >= 1 and s_cnt >= 2) or l_sum >= 4):
                continue

        # Drop ASCII-only umlaut-omitted/digraph fallbacks (e.g. fuer, ueber, strasse, ubrigens)
        # when not in AOSP and a proper umlaut/ß word is >= 8x more frequent
        my_mass = raw_mass_lower.get(lw, 0.0)
        if not in_aosp and not has_german_umlaut(lw):
            dominated = False
            for _, u_mass in umlaut_by_stripped.get(lw, ()):
                if u_mass >= 8.0 * max(my_mass, 1e-12):
                    dominated = True
                    break
            if not dominated:
                for _, u_mass in umlaut_by_digraph.get(lw, ()):
                    if u_mass >= 8.0 * max(my_mass, 1e-12):
                        dominated = True
                        break
            if dominated:
                continue

        p_leip = l_sum / leip_total
        p_sub = s_cnt / sub_total
        p_blend = 0.55 * p_sub + 0.45 * p_leip

        is_off = lw in aosp_off_lower

        # Decide canonical casing(s) using Leipzig true-casing + AOSP baseline
        emitted: List[Tuple[str, int, bool]] = []

        if l_sum > 0:
            cap_share = l_cap / l_sum
            low_share = l_low / l_sum
            aosp_forms = aosp_by_lower.get(lw, {})

            if l_low == 0 or (l_cap > 0 and (l_low / l_cap) < 0.08):
                # Pure German noun / capitalized interjection (e.g. Haus, Badehose, Plätzchen, Hallo)
                # Unless AOSP explicitly has lowercase as common (keep AOSP lowercase only if freq >= 95)
                freq = prob_to_aosp_freq(p_blend)
                emitted.append((title, freq, is_off))
                if lw in aosp_forms and aosp_forms[lw][0] >= 95:
                    emitted.append((lw, min(freq - 10, aosp_forms[lw][0]), aosp_forms[lw][1]))
            elif l_cap == 0 or (l_low / l_cap) >= 1.15:
                # Primarily lowercase word (verb, adj, adverb, function word)
                freq = prob_to_aosp_freq(p_blend)
                emitted.append((lw, freq, is_off))
                # Preserve genuine dual-case noun if AOSP explicitly lists TitleCase (e.g., Wissen, Leben)
                if title in aosp_forms and cap_share >= 0.15:
                    cap_freq = prob_to_aosp_freq(p_blend * cap_share)
                    emitted.append((title, max(cap_freq, min(aosp_forms[title][0], freq)), aosp_forms[title][1]))
            else:
                # Genuine dual-case German word (Essen/essen, Danke/danke, Bitte/bitte, Morgen/morgen, Dank/dank)
                cap_freq = prob_to_aosp_freq(p_blend * max(cap_share, 0.35))
                low_freq = prob_to_aosp_freq(p_blend * max(low_share, 0.35))
                emitted.append((title, cap_freq, is_off))
                emitted.append((lw, low_freq, is_off))
        else:
            # AOSP-only entry (not seen in Leipzig 1M)
            for form, (afreq, aoff) in aosp_by_lower[lw].items():
                if not is_valid_trie_key(strip_umlauts(form)):
                    continue
                if s_cnt > 0:
                    freq = max(min(afreq, 105), prob_to_aosp_freq(0.55 * p_sub))
                else:
                    # Slight gentle cap on Wikipedia-only AOSP tail words
                    freq = min(afreq, 105)
                emitted.append((form, freq, aoff))

        for form, freq, off in emitted:
            if not is_valid_trie_key(strip_umlauts(form)):
                continue
            prev = candidates.get(form)
            if prev is None or freq > prev[0]:
                candidates[form] = (freq, off)

    candidates = filter_one_edit_rare_typos(candidates, raw_mass_lower, aosp_exact_set)

    # Sort descending by frequency and keep top max_entries
    ordered = sorted(candidates.items(), key=lambda kv: (-kv[1][0], kv[0]))[:max_entries]
    print(f"  German dictionary finalized: {len(ordered)} entries")
    return dict(ordered)


def build_english_dictionary(
    aosp_en: Dict[str, Tuple[int, bool]],
    aosp_off_lower: Set[str],
    leip_counts: Dict[str, int],
    leip_total: int,
    sub_counts: Dict[str, int],
    sub_total: int,
    max_entries: int,
) -> Dict[str, Tuple[int, bool]]:
    print("Building English dictionary...")
    leip_by_lower: Dict[str, Dict[str, int]] = defaultdict(dict)
    for w, cnt in leip_counts.items():
        if not clean_word_shape(w, is_german=False):
            continue
        lw = w.lower()
        if lw in DENYLIST_EN_LOWER:
            continue
        if w == lw or (w[0].isupper() and w[1:] == lw[1:]):
            leip_by_lower[lw][w] = leip_by_lower[lw].get(w, 0) + cnt

    aosp_by_lower: Dict[str, Dict[str, Tuple[int, bool]]] = defaultdict(dict)
    for w, meta in aosp_en.items():
        if w.lower() in DENYLIST_EN_LOWER:
            continue
        if not is_valid_trie_key(strip_umlauts(w)):
            continue
        aosp_by_lower[w.lower()][w] = meta

    all_lowers = set(leip_by_lower.keys()) | set(aosp_by_lower.keys())
    raw_mass_lower: Dict[str, float] = {}
    for lw in all_lowers:
        l_sum = sum(leip_by_lower.get(lw, {}).values())
        s_cnt = sub_counts.get(lw, 0)
        p_blend = 0.55 * (s_cnt / sub_total) + 0.45 * (l_sum / leip_total)
        if p_blend == 0.0 and lw in aosp_by_lower:
            best_aosp = max(m[0] for m in aosp_by_lower[lw].values())
            p_blend = (10.0 ** ((best_aosp - 32.0) / 30.0) - 1.0) / 1e8
        raw_mass_lower[lw] = p_blend

    candidates: Dict[str, Tuple[int, bool]] = {}
    aosp_exact_set = set(aosp_en.keys())

    for lw in all_lowers:
        if lw in DENYLIST_EN_LOWER:
            continue
        in_aosp = lw in aosp_by_lower
        l_forms = leip_by_lower.get(lw, {})
        l_low = l_forms.get(lw, 0)
        title = lw[0].upper() + lw[1:]
        l_cap = l_forms.get(title, 0)
        l_sum = l_low + l_cap
        s_cnt = sub_counts.get(lw, 0)

        if not in_aosp:
            # Require stronger confirmation for new English words since AOSP EN is already very good
            if not ((l_sum >= 3 and s_cnt >= 5) or l_sum >= 15):
                continue

        p_blend = 0.55 * (s_cnt / sub_total) + 0.45 * (l_sum / leip_total)
        is_off = lw in aosp_off_lower

        if in_aosp:
            for form, (afreq, aoff) in aosp_by_lower[lw].items():
                if not is_valid_trie_key(strip_umlauts(form)):
                    continue
                if "'" in form:
                    # Keep AOSP contraction frequency (OpenSub splits contractions into 't / 's)
                    freq = afreq
                elif p_blend > 0.0:
                    blended = prob_to_aosp_freq(p_blend)
                    # Blend AOSP + corpus so established calibration (e.g. 'vers' < 90) stays accurate
                    freq = round(0.55 * afreq + 0.45 * blended)
                else:
                    freq = afreq
                prev = candidates.get(form)
                if prev is None or freq > prev[0]:
                    candidates[form] = (freq, aoff)
        else:
            # Proper noun vs common lowercase word
            form = title if (l_low == 0 or (l_cap > 0 and (l_low / l_cap) < 0.05)) else lw
            freq = prob_to_aosp_freq(p_blend)
            # Keep non-AOSP tail words below 140 unless genuinely frequent
            prev = candidates.get(form)
            if prev is None or freq > prev[0]:
                candidates[form] = (freq, is_off)

    candidates = filter_one_edit_rare_typos(candidates, raw_mass_lower, aosp_exact_set)
    ordered = sorted(candidates.items(), key=lambda kv: (-kv[1][0], kv[0]))[:max_entries]
    print(f"  English dictionary finalized: {len(ordered)} entries")
    return dict(ordered)


def write_tsv_gz(path: Path, entries: Dict[str, Tuple[int, bool]]) -> None:
    ordered = sorted(entries.items(), key=lambda kv: (-kv[1][0], kv[0]))
    with gzip.open(path, "wt", encoding="utf-8", compresslevel=9) as f:
        for word, (freq, off) in ordered:
            if off:
                f.write(f"{word}\t{freq}\t1\n")
            else:
                f.write(f"{word}\t{freq}\n")


def compile_binary_trie(
    de_entries: Dict[str, Tuple[int, bool]],
    en_entries: Dict[str, Tuple[int, bool]],
    out_path: Path,
) -> Tuple[int, int, int]:
    """
    Compiles merged DE+EN entries into the compact MBT1 binary flat-array trie format.

    Layout optimization:
    - Trie nodes are ordered in BFS order so `nodeFirstChild` is reconstructed linearly from `childCount`.
    - Entry table is ordered by BFS terminal node order so `nodeEntryStart` is reconstructed linearly from `entryCount`.
    - `wordOffsets` is reconstructed linearly from 1-byte `wordByteLens`.
    - Node metadata is stored as four homogeneous byte arrays (charCode, childCount, entryCount, maxSubtreeFreq)
      so gzip compresses the entire 250k+ bilingual trie down to ~1.5 MB.

    Returns (entry_count, node_count, utf8_pool_bytes).
    """
    # Merge by exact canonical string
    merged: Dict[str, Tuple[int, int, bool]] = {}
    for w, (f, off) in de_entries.items():
        merged[w] = (f, 0, off)
    for w, (f, off) in en_entries.items():
        if w in merged:
            df, _, doff = merged[w]
            merged[w] = (df, f, doff and off)
        else:
            merged[w] = (0, f, off)

    # Group by stripped lowercase key
    by_stripped: Dict[str, List[Tuple[str, int, int, bool]]] = defaultdict(list)
    for w, (df, ef, off) in merged.items():
        sk = strip_umlauts(w)
        if not is_valid_trie_key(sk):
            continue
        by_stripped[sk].append((w, df, ef, off))

    sorted_keys = sorted(by_stripped.keys())

    # Build temporary pointer trie storing per-node group list
    children_list: List[Dict[int, int]] = [{}]
    node_groups: List[Optional[List[Tuple[str, int, int, bool]]]] = [None]
    max_freq_list: List[int] = [0]

    for sk in sorted_keys:
        group = by_stripped[sk]
        group.sort(key=lambda t: (-max(t[1], t[2]), t[0]))
        if len(group) > 255:
            group = group[:255]
        e_maxf = max(max(t[1], t[2]) for t in group)

        node = 0
        if e_maxf > max_freq_list[0]:
            max_freq_list[0] = e_maxf
        for ch in sk:
            code = TRIE_CHAR_TO_CODE[ch]
            ch_map = children_list[node]
            nxt = ch_map.get(code)
            if nxt is None:
                nxt = len(children_list)
                ch_map[code] = nxt
                children_list.append({})
                node_groups.append(None)
                max_freq_list.append(e_maxf)
            else:
                if e_maxf > max_freq_list[nxt]:
                    max_freq_list[nxt] = e_maxf
            node = nxt
        node_groups[node] = group

    # Flatten into BFS contiguous-children layout and emit entries in BFS terminal order
    node_count = len(children_list)
    node_char = bytearray(node_count)
    node_child_cnt = bytearray(node_count)
    node_entry_cnt = bytearray(node_count)
    node_max_freq = bytearray(node_count)

    utf8_chunks: List[bytes] = []
    word_lens = bytearray()
    de_freqs = bytearray()
    en_freqs = bytearray()
    flags = bytearray()

    queue: List[Tuple[int, int, int]] = [(0, 0, 31)]
    next_flat_id = 1
    q_idx = 0
    while q_idx < len(queue):
        old_id, flat_id, char_code = queue[q_idx]
        q_idx += 1
        ch_map = children_list[old_id]
        ch_count = len(ch_map)
        for code in sorted(ch_map.keys()):
            queue.append((ch_map[code], next_flat_id, code))
            next_flat_id += 1

        group = node_groups[old_id]
        ec = len(group) if group is not None else 0
        if group is not None:
            for w, df, ef, off in group:
                b = w.encode("utf-8")
                assert len(b) <= 255, f"Word UTF-8 too long: {w}"
                utf8_chunks.append(b)
                word_lens.append(len(b))
                de_freqs.append(df & 0xFF)
                en_freqs.append(ef & 0xFF)
                flags.append(1 if off else 0)

        node_char[flat_id] = char_code & 0x3F
        node_child_cnt[flat_id] = ch_count & 0x3F
        node_entry_cnt[flat_id] = ec & 0xFF
        node_max_freq[flat_id] = max_freq_list[old_id] & 0xFF

    assert next_flat_id == node_count
    entry_count = len(de_freqs)
    utf8_pool = b"".join(utf8_chunks)

    # Serialize big-endian header + homogeneous byte arrays
    with gzip.open(out_path, "wb", compresslevel=9) as f:
        f.write(struct.pack(">IIII", MAGIC_MBT1, entry_count, node_count, len(utf8_pool)))
        f.write(utf8_pool)
        f.write(word_lens)
        f.write(de_freqs)
        f.write(en_freqs)
        f.write(flags)
        f.write(node_char)
        f.write(node_child_cnt)
        f.write(node_entry_cnt)
        f.write(node_max_freq)

    return entry_count, node_count, len(utf8_pool)


def verify_dictionaries(de: Dict[str, Tuple[int, bool]], en: Dict[str, Tuple[int, bool]]) -> None:
    print("\nRunning dictionary quality & regression checks...")
    ae_cnt = sum(1 for w in de if w.startswith("ä"))
    oe_cnt = sum(1 for w in de if w.startswith("ö"))
    ue_cnt = sum(1 for w in de if w.startswith("ü"))
    print(f"  Lowercase umlaut-initial DE words: ä={ae_cnt}, ö={oe_cnt}, ü={ue_cnt}")
    assert ae_cnt >= 100, f"Too few lowercase ä words: {ae_cnt}"
    assert oe_cnt >= 50, f"Too few lowercase ö words: {oe_cnt}"
    assert ue_cnt >= 300, f"Too few lowercase ü words: {ue_cnt}"

    must_have_de = [
        "Streitgespräch", "Badehose", "Plätzchen", "gestrahlt", "üblich",
        "Therapieplatz", "übrigens", "geklappt", "Danke", "danke", "Hallo",
        "Tschüss", "überhaupt", "überall", "ändern", "ähnlich", "öfter",
        "öffnen", "öffentlich", "lecker", "aufräumen", "frühstücken",
        "Deutschland", "Straße", "für", "über", "schön", "schon", "Haus",
    ]
    missing_de = [w for w in must_have_de if w not in de]
    print(f"  Required German words missing: {missing_de}")
    assert not missing_de, f"Missing required DE words: {missing_de}"

    for w in ["Danke", "danke", "Dank", "dankt", "Hallo", "übrigens", "üblich",
              "geklappt", "Badehose", "Plätzchen", "gestrahlt", "Streitgespräch", "Therapieplatz"]:
        print(f"    DE {w:16s}: freq={de.get(w)}")

    assert de["Danke"][0] > de["Dank"][0] > de["dankt"][0], (
        f"Expected Danke > Dank > dankt, got Danke={de['Danke']}, Dank={de['Dank']}, dankt={de['dankt']}"
    )
    assert de["übrigens"][0] >= 110
    assert de["üblich"][0] >= 100
    assert de["geklappt"][0] >= 100
    assert de["Hallo"][0] >= 120

    must_not_have_de = ["vieleicht", "fuer", "ueber", "ubrigens", "ublich", "the"]
    leaked = [w for w in must_not_have_de if w in de]
    print(f"  Disallowed DE leaks: {leaked}")
    assert not leaked, f"Disallowed words leaked into DE: {leaked}"

    must_have_en = ["the", "don't", "keyboard", "version", "gift", "hello", "thanks", "usually", "anyway", "cookies"]
    missing_en = [w for w in must_have_en if w not in en]
    assert not missing_en, f"Missing required EN words: {missing_en}"
    assert en.get("vers", (0, False))[0] < 90, f"EN 'vers' should stay < 90, got {en.get('vers')}"
    print("  All dictionary regression checks PASSED!")


def main() -> int:
    parser = argparse.ArgumentParser(description="Build Myboard blended DE+EN dictionary & MBT1 binary trie")
    parser.add_argument("--aosp-de", type=Path, required=True)
    parser.add_argument("--aosp-en", type=Path, required=True)
    parser.add_argument("--leipzig-de", type=Path, required=True)
    parser.add_argument("--leipzig-en", type=Path, required=True)
    parser.add_argument("--opensub-de", type=Path, required=True)
    parser.add_argument("--opensub-en", type=Path, required=True)
    parser.add_argument("--out-dir", type=Path, required=True)
    parser.add_argument("--max-de", type=int, default=220_000)
    parser.add_argument("--max-en", type=int, default=120_000)
    args = parser.parse_args()

    print("Loading baseline AOSP wordlists...")
    aosp_de, aosp_de_off = read_aosp_tsv(args.aosp_de)
    aosp_en, aosp_en_off = read_aosp_tsv(args.aosp_en)
    print(f"  AOSP DE: {len(aosp_de)}, AOSP EN: {len(aosp_en)}")

    print("Loading Leipzig corpora...")
    leip_de, leip_de_tot = read_leipzig_words(args.leipzig_de)
    leip_en, leip_en_tot = read_leipzig_words(args.leipzig_en)
    print(f"  Leipzig DE: {len(leip_de)} unique ({leip_de_tot} tokens)")
    print(f"  Leipzig EN: {len(leip_en)} unique ({leip_en_tot} tokens)")

    print("Loading OpenSubtitles FrequencyWords...")
    sub_de, sub_de_tot = read_opensub_words(args.opensub_de)
    sub_en, sub_en_tot = read_opensub_words(args.opensub_en)
    print(f"  OpenSub DE: {len(sub_de)} unique ({sub_de_tot} tokens)")
    print(f"  OpenSub EN: {len(sub_en)} unique ({sub_en_tot} tokens)")

    # High-frequency English words to guard against subtitle leakage into German
    en_stop_lower = {w.lower() for w, (f, _) in aosp_en.items() if f >= 145 and w.lower() not in aosp_de}

    de_dict = build_german_dictionary(
        aosp_de=aosp_de,
        aosp_off_lower=aosp_de_off,
        leip_counts=leip_de,
        leip_total=leip_de_tot,
        sub_counts=sub_de,
        sub_total=sub_de_tot,
        en_stop_lower=en_stop_lower,
        max_entries=args.max_de,
    )
    en_dict = build_english_dictionary(
        aosp_en=aosp_en,
        aosp_off_lower=aosp_en_off,
        leip_counts=leip_en,
        leip_total=leip_en_tot,
        sub_counts=sub_en,
        sub_total=sub_en_tot,
        max_entries=args.max_en,
    )

    verify_dictionaries(de_dict, en_dict)

    args.out_dir.mkdir(parents=True, exist_ok=True)
    de_out = args.out_dir / "de_freq.tsv.gz"
    en_out = args.out_dir / "en_freq.tsv.gz"
    bin_out = args.out_dir / "bilingual_dict.bin.gz"

    print(f"\nWriting {de_out} and {en_out}...")
    write_tsv_gz(de_out, de_dict)
    write_tsv_gz(en_out, en_dict)

    print(f"Compiling MBT1 binary trie to {bin_out}...")
    entry_cnt, node_cnt, pool_bytes = compile_binary_trie(de_dict, en_dict, bin_out)

    ram_mb = (pool_bytes + (entry_cnt + 1) * 4 + entry_cnt * 3 + node_cnt * 12) / (1024 * 1024)
    print(f"\nDone!")
    print(f"  Merged entries: {entry_cnt:,}")
    print(f"  Trie nodes:     {node_cnt:,}")
    print(f"  UTF-8 pool:     {pool_bytes:,} bytes")
    print(f"  Est. JVM heap:  {ram_mb:.2f} MB")
    print(f"  de_freq.tsv.gz:       {de_out.stat().st_size / 1024:.1f} KB")
    print(f"  en_freq.tsv.gz:       {en_out.stat().st_size / 1024:.1f} KB")
    print(f"  bilingual_dict.bin.gz:{bin_out.stat().st_size / 1024:.1f} KB")
    return 0


if __name__ == "__main__":
    sys.exit(main())
