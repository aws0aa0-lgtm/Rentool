"""
Placeholder and tag protector for Ren'Py dialogue and UI strings.

Protects:
- Escaped braces/brackets: {{, }}, [[, ]]
- Ren'Py text tags: {b}, {/b}, {color=#fff}, {w=0.5}, {size=+4}, {image=...}, etc.
- Ren'Py interpolations (including nested brackets & format flags): [player], [d['k']!t], [a[b]]
- printf-style placeholders: %(name)s, %s, %d, %.1f, %%
- Control escapes: \\n, \\t, \\r, \\"
"""

import re
from typing import Dict, List, Tuple

_TOKEN_PREFIX = "@@P"
_TOKEN_SUFFIX = "@@"

# Matches printf placeholders like %(key)s, %.2f, %s, %d, %%
_PRINTF_RE = re.compile(r"%%|%\([^)]+\)[#0\- +]?\d*(?:\.\d+)?[diouxXeEfFgGcrs]|%[#0\- +]?\d*(?:\.\d+)?[diouxXeEfFgGcrs]")

# Matches escape sequences stored literally in .rpy string literals
_ESCAPE_RE = re.compile(r"\\[ntr\"'\\]")

# Matches fuzzy token variants returned by LLMs (e.g. "@@ P0 @@" or "@@p0@@")
_FUZZY_TOKEN_RE = re.compile(r"@@\s*[Pp]\s*(\d+)\s*@@")


def _extract_balanced(text: str, start: int, open_ch: str, close_ch: str) -> int:
    """Return index right after matching close_ch, or -1 if unmatched."""
    depth = 0
    i = start
    n = len(text)
    in_quote = None
    while i < n:
        ch = text[i]
        if in_quote:
            if ch == "\\" and i + 1 < n:
                i += 2
                continue
            if ch == in_quote:
                in_quote = None
            i += 1
            continue
        if ch in ("'", '"'):
            in_quote = ch
        elif ch == open_ch:
            depth += 1
        elif ch == close_ch:
            depth -= 1
            if depth == 0:
                return i + 1
        i += 1
    return -1


def protect(text: str) -> Tuple[str, Dict[str, str]]:
    """
    Replace Ren'Py tags, interpolations, escapes, and printf specifiers with tokens.

    Returns:
        (protected_text, token_map)
    """
    tokens: Dict[str, str] = {}
    out: List[str] = []
    i = 0
    n = len(text)

    def add_token(raw: str) -> str:
        tok = f"{_TOKEN_PREFIX}{len(tokens)}{_TOKEN_SUFFIX}"
        tokens[tok] = raw
        return tok

    while i < n:
        # Escaped double delimiters in Ren'Py strings
        if i + 1 < n and text[i:i + 2] in ("{{", "}}", "[[", "]]"):
            out.append(add_token(text[i:i + 2]))
            i += 2
            continue

        # Backslash escape sequence (literal \n, \t, \", \\ etc.)
        if text[i] == "\\" and i + 1 < n and text[i + 1] in ("n", "t", "r", '"', "'", "\\"):
            out.append(add_token(text[i:i + 2]))
            i += 2
            continue

        # Ren'Py text tag { ... }
        if text[i] == "{":
            end = _extract_balanced(text, i, "{", "}")
            if end != -1:
                out.append(add_token(text[i:end]))
                i = end
                continue

        # Ren'Py interpolation [ ... ]
        if text[i] == "[":
            end = _extract_balanced(text, i, "[", "]")
            if end != -1:
                out.append(add_token(text[i:end]))
                i = end
                continue

        # printf placeholder
        if text[i] == "%":
            m = _PRINTF_RE.match(text, i)
            if m:
                out.append(add_token(m.group(0)))
                i = m.end()
                continue

        out.append(text[i])
        i += 1

    return "".join(out), tokens


def normalize_tokens(translated: str) -> str:
    """Fix minor whitespace/case drift LLMs sometimes introduce in placeholder tokens."""
    return _FUZZY_TOKEN_RE.sub(lambda m: f"{_TOKEN_PREFIX}{m.group(1)}{_TOKEN_SUFFIX}", translated)


def validate_tokens(translated: str, tokens: Dict[str, str]) -> Tuple[bool, str]:
    """
    Verify that every protected token appears the exact same number of times (once)
    in the translated text.
    """
    if not tokens:
        return True, ""

    normalized = normalize_tokens(translated)
    missing = []
    duplicated = []

    for tok in tokens:
        count = normalized.count(tok)
        if count == 0:
            missing.append(tok)
        elif count > 1:
            duplicated.append(tok)

    if missing or duplicated:
        parts = []
        if missing:
            parts.append("missing=" + ",".join(missing))
        if duplicated:
            parts.append("duplicated=" + ",".join(duplicated))
        return False, "; ".join(parts)

    return True, ""


def restore(translated: str, tokens: Dict[str, str]) -> str:
    """Restore original Ren'Py tags and variables from protected tokens."""
    if not tokens:
        return translated
    result = normalize_tokens(translated)
    for tok, raw in tokens.items():
        result = result.replace(tok, raw)
    return result


def has_translatable_content(text: str) -> bool:
    """
    Return True if the string contains actual translatable letters after stripping
    Ren'Py tags, interpolations, escapes, and punctuation.
    """
    protected, tokens = protect(text)
    cleaned = protected
    for tok in tokens:
        cleaned = cleaned.replace(tok, " ")
    # Must contain at least one letter (Latin/CJK/Cyrillic/etc., not just numbers/symbols)
    return any(ch.isalpha() for ch in cleaned)
