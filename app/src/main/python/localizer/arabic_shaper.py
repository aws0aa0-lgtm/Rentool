"""
Pure-Python Arabic text reshaper and BiDi visual reordering helper for legacy
Ren'Py versions (pre-HarfBuzz, e.g., Ren'Py < 7.5 / < 8.0).

Zero external dependencies so it runs natively on Chaquopy Android AND can be
embedded directly inside injected game/00_arabic_support.rpy scripts.
"""

import re
from typing import Dict, List, Tuple

# Unicode Arabic Presentation Forms-B mapping:
# char -> (isolated, final, initial, medial)
# None means the letter does not have that connected form.
ARABIC_FORMS: Dict[str, Tuple[str, str, str, str]] = {
    "\u0621": ("\uFE80", "\uFE80", None, None),        # HAMZA
    "\u0622": ("\uFE81", "\uFE82", None, None),        # ALEF WITH MADDA ABOVE
    "\u0623": ("\uFE83", "\uFE84", None, None),        # ALEF WITH HAMZA ABOVE
    "\u0624": ("\uFE85", "\uFE86", None, None),        # WAW WITH HAMZA ABOVE
    "\u0625": ("\uFE87", "\uFE88", None, None),        # ALEF WITH HAMZA BELOW
    "\u0626": ("\uFE89", "\uFE8A", "\uFE8B", "\uFE8C"),  # YEH WITH HAMZA ABOVE
    "\u0627": ("\uFE8D", "\uFE8E", None, None),        # ALEF
    "\u0628": ("\uFE8F", "\uFE90", "\uFE91", "\uFE92"),  # BEH
    "\u0629": ("\uFE93", "\uFE94", None, None),        # TEH MARBUTA
    "\u062A": ("\uFE95", "\uFE96", "\uFE97", "\uFE98"),  # TEH
    "\u062B": ("\uFE99", "\uFE9A", "\uFE9B", "\uFE9C"),  # THEH
    "\u062C": ("\uFE9D", "\uFE9E", "\uFE9F", "\uFEA0"),  # JEEM
    "\u062D": ("\uFEA1", "\uFEA2", "\uFEA3", "\uFEA4"),  # HAH
    "\u062E": ("\uFEA5", "\uFEA6", "\uFEA7", "\uFEA8"),  # KHAH
    "\u062F": ("\uFEA9", "\uFEAA", None, None),        # DAL
    "\u0630": ("\uFEAB", "\uFEAC", None, None),        # THAL
    "\u0631": ("\uFEAD", "\uFEAE", None, None),        # REH
    "\u0632": ("\uFEAF", "\uFEB0", None, None),        # ZAIN
    "\u0633": ("\uFEB1", "\uFEB2", "\uFEB3", "\uFEB4"),  # SEEN
    "\u0634": ("\uFEB5", "\uFEB6", "\uFEB7", "\uFEB8"),  # SHEEN
    "\u0635": ("\uFEB9", "\uFEBA", "\uFEBB", "\uFEBC"),  # SAD
    "\u0636": ("\uFEBD", "\uFEBE", "\uFEBF", "\uFEC0"),  # DAD
    "\u0637": ("\uFEC1", "\uFEC2", "\uFEC3", "\uFEC4"),  # TAH
    "\u0638": ("\uFEC5", "\uFEC6", "\uFEC7", "\uFEC8"),  # ZAH
    "\u0639": ("\uFEC9", "\uFECA", "\uFECB", "\uFECC"),  # AIN
    "\u063A": ("\uFECD", "\uFECE", "\uFECF", "\uFED0"),  # GHAIN
    "\u0640": ("\u0640", "\u0640", "\u0640", "\u0640"),  # TATWEEL
    "\u0641": ("\uFED1", "\uFED2", "\uFED3", "\uFED4"),  # FEH
    "\u0642": ("\uFED5", "\uFED6", "\uFED7", "\uFED8"),  # QAF
    "\u0643": ("\uFED9", "\uFEDA", "\uFEDB", "\uFEDC"),  # KAF
    "\u0644": ("\uFEDD", "\uFEDE", "\uFEDF", "\uFEE0"),  # LAM
    "\u0645": ("\uFEE1", "\uFEE2", "\uFEE3", "\uFEE4"),  # MEEM
    "\u0646": ("\uFEE5", "\uFEE6", "\uFEE7", "\uFEE8"),  # NOON
    "\u0647": ("\uFEE9", "\uFEEA", "\uFEEB", "\uFEEC"),  # HEH
    "\u0648": ("\uFEED", "\uFEEE", None, None),        # WAW
    "\u0649": ("\uFEEF", "\uFEF0", None, None),        # ALEF MAKSURA
    "\u064A": ("\uFEF1", "\uFEF2", "\uFEF3", "\uFEF4"),  # YEH
    # Extended Persian/Arabic letters commonly used in localized text
    "\u067E": ("\uFB56", "\uFB57", "\uFB58", "\uFB59"),  # PEH
    "\u0686": ("\uFB7A", "\uFB7B", "\uFB7C", "\uFB7D"),  # TCHEH
    "\u0698": ("\uFB8A", "\uFB8B", None, None),        # JEH
    "\u06A9": ("\uFB8E", "\uFB8F", "\uFB90", "\uFB91"),  # KEHEH
    "\u06AF": ("\uFB92", "\uFB93", "\uFB94", "\uFB95"),  # GAF
    "\u06CC": ("\uFBFC", "\uFBFD", "\uFBFE", "\uFBFF"),  # FARSI YEH
}

# Lam-Alef ligatures: alef_variant -> (isolated, final)
LAM_ALEF_LIGATURES: Dict[str, Tuple[str, str]] = {
    "\u0622": ("\uFEF5", "\uFEF6"),  # LAM + ALEF WITH MADDA
    "\u0623": ("\uFEF7", "\uFEF8"),  # LAM + ALEF WITH HAMZA ABOVE
    "\u0625": ("\uFEF9", "\uFEFA"),  # LAM + ALEF WITH HAMZA BELOW
    "\u0627": ("\uFEFB", "\uFEFC"),  # LAM + ALEF
}

# Harakat / diacritics (transparent for joining)
_HARAKAT = set("\u064B\u064C\u064D\u064E\u064F\u0650\u0651\u0652\u0653\u0654\u0655\u0670")

_BRACKET_MIRROR = {
    "(": ")", ")": "(",
    "[": "]", "]": "[",
    "{": "}", "}": "{",
    "<": ">", ">": "<",
    "\u00AB": "\u00BB", "\u00BB": "\u00AB",
}

_ARABIC_RANGE_RE = re.compile(r"[\u0600-\u06FF\u0750-\u077F\u08A0-\u08FF\uFB50-\uFDFF\uFE70-\uFEFF]")
_TAG_OR_VAR_RE = re.compile(r"(\{\{|\}\}|\[\[|\]\]|\{[^{}]*\}|\[[^\[\]]*\]|\\[ntr\"'\\])")


def contains_arabic(text: str) -> bool:
    return bool(_ARABIC_RANGE_RE.search(text))


def _is_rtl_char(ch: str) -> bool:
    code = ord(ch)
    return (
        0x0600 <= code <= 0x06FF
        or 0x0750 <= code <= 0x077F
        or 0x08A0 <= code <= 0x08FF
        or 0xFB50 <= code <= 0xFDFF
        or 0xFE70 <= code <= 0xFEFF
    )


def _can_connect_after(ch: str) -> bool:
    forms = ARABIC_FORMS.get(ch)
    return forms is not None and forms[2] is not None


def _can_connect_before(ch: str) -> bool:
    forms = ARABIC_FORMS.get(ch)
    return forms is not None and forms[1] is not None


def reshape_segment(text: str) -> str:
    """Reshape a plain Arabic text segment (no Ren'Py tags/variables)."""
    if not contains_arabic(text):
        return text

    # Build list of (base_char, [attached_harakat])
    items: List[Tuple[str, List[str]]] = []
    for ch in text:
        if ch in _HARAKAT and items:
            items[-1][1].append(ch)
        else:
            items.append((ch, []))

    # Apply Lam-Alef ligatures
    merged: List[Tuple[str, List[str], bool]] = []  # (char, harakat, is_ligature)
    idx = 0
    while idx < len(items):
        ch, marks = items[idx]
        if ch == "\u0644" and idx + 1 < len(items) and items[idx + 1][0] in LAM_ALEF_LIGATURES:
            next_ch, next_marks = items[idx + 1]
            merged.append((next_ch, marks + next_marks, True))
            idx += 2
        else:
            merged.append((ch, marks, False))
            idx += 1

    out: List[str] = []
    total = len(merged)
    for i, (ch, marks, is_lig) in enumerate(merged):
        prev_ch = None
        if i > 0:
            p_ch, _, p_lig = merged[i - 1]
            if not p_lig and _can_connect_after(p_ch):
                prev_ch = p_ch

        next_ch = None
        if i + 1 < total:
            n_ch, _, n_lig = merged[i + 1]
            if n_lig or _can_connect_before(n_ch):
                next_ch = n_ch

        if is_lig:
            iso, fin = LAM_ALEF_LIGATURES[ch]
            shaped = fin if prev_ch is not None else iso
        else:
            forms = ARABIC_FORMS.get(ch)
            if forms is None:
                shaped = ch
            else:
                iso, fin, ini, med = forms
                conn_prev = prev_ch is not None and fin is not None
                conn_next = next_ch is not None and ini is not None
                if conn_prev and conn_next and med is not None:
                    shaped = med
                elif conn_prev and fin is not None:
                    shaped = fin
                elif conn_next and ini is not None:
                    shaped = ini
                else:
                    shaped = iso

        out.append(shaped)
        if marks:
            out.extend(marks)

    return "".join(out)


def _bidi_reorder_line(line: str) -> str:
    """
    Reorder a reshaped Arabic line for visual LTR rendering while keeping:
    - Ren'Py tags ({b}, {/b}, {color=#...}, etc.) intact
    - Variables ([player]) intact
    - Latin words and numbers in natural LTR order
    """
    if not contains_arabic(line):
        return line

    # Tokenize into protected tags/vars and plain runs
    raw_parts = _TAG_OR_VAR_RE.split(line)
    tokens: List[Tuple[str, str]] = []  # (kind, value): 'tag' | 'ltr' | 'rtl' | 'neutral'

    for part in raw_parts:
        if not part:
            continue
        if _TAG_OR_VAR_RE.fullmatch(part):
            tokens.append(("tag", part))
            continue

        # Split plain text into LTR (Latin/digits), RTL (Arabic), and neutral chunks
        buf = []
        buf_kind = None

        def flush():
            if buf:
                tokens.append((buf_kind, "".join(buf)))
                buf.clear()

        for ch in part:
            if ch in _HARAKAT:
                if buf_kind == "rtl":
                    buf.append(ch)
                else:
                    flush()
                    buf_kind = "rtl"
                    buf.append(ch)
            elif _is_rtl_char(ch):
                if buf_kind != "rtl":
                    flush()
                    buf_kind = "rtl"
                buf.append(ch)
            elif ch.isalnum():  # ASCII/Latin letters & digits
                if buf_kind != "ltr":
                    flush()
                    buf_kind = "ltr"
                buf.append(ch)
            else:
                if buf_kind != "neutral":
                    flush()
                    buf_kind = "neutral"
                buf.append(ch)
        flush()

    # Keep numbers/LTR words + internal spaces/hyphens grouped properly
    merged_tokens: List[Tuple[str, str]] = []
    for kind, val in tokens:
        if (
            kind == "neutral"
            and len(merged_tokens) >= 1
            and merged_tokens[-1][0] == "ltr"
            and all(c in ".,:/+-_ " for c in val)
            and any(c in ".,:/+-_" for c in val)
        ):
            merged_tokens[-1] = ("ltr", merged_tokens[-1][1] + val)
        elif (
            kind == "ltr"
            and len(merged_tokens) >= 1
            and merged_tokens[-1][0] == "ltr"
        ):
            merged_tokens[-1] = ("ltr", merged_tokens[-1][1] + val)
        else:
            merged_tokens.append((kind, val))

    # Reverse token sequence for RTL base direction
    visual_parts: List[str] = []
    for kind, val in reversed(merged_tokens):
        if kind == "rtl":
            # Reverse characters while keeping harakat attached after their base glyph
            clusters: List[str] = []
            for ch in val:
                if ch in _HARAKAT and clusters:
                    clusters[-1] += ch
                else:
                    clusters.append(ch)
            visual_parts.append("".join(reversed(clusters)))
        elif kind == "neutral":
            # Mirror brackets and reverse neutral punctuation order
            mirrored = "".join(_BRACKET_MIRROR.get(c, c) for c in reversed(val))
            visual_parts.append(mirrored)
        else:
            # Keep 'ltr' words, numbers, tags, and [variables] untouched
            visual_parts.append(val)

    return "".join(visual_parts)


def shape_and_bidi(text: str) -> str:
    """
    Reshape Arabic letters and apply visual RTL reordering per line,
    safely preserving Ren'Py tags, variables, and literal \\n breaks.
    """
    if not text or not contains_arabic(text):
        return text

    # Split on literal escaped \n or real newlines to preserve line breaks
    parts = re.split(r"(\\n|\n)", text)
    out: List[str] = []
    for part in parts:
        if part in ("\\n", "\n"):
            out.append(part)
        elif contains_arabic(part):
            # Reshape only non-tag segments
            subparts = _TAG_OR_VAR_RE.split(part)
            reshaped = "".join(
                sp if _TAG_OR_VAR_RE.fullmatch(sp) else reshape_segment(sp)
                for sp in subparts
                if sp
            )
            out.append(_bidi_reorder_line(reshaped))
        else:
            out.append(part)
    return "".join(out)
