"""
Ren'Py script dialogue and UI string extractor + safe writer.

Accurately distinguishes translatable player-facing strings from Ren'Py/Python
code, asset paths, style properties, and interpolations.

Supports two output modes:
1. 'in_place': Replaces exact string-literal spans inside the original .rpy files
   (preserving all indentation, clauses, tags, and code), making localization work
   reliably on both Ren'Py 7.x and 8.x APKs after removing stale .rpyc files.
2. 'tl_arabic': Generates native game/tl/arabic/<rel_path>.rpy translation files
   with `translate arabic strings:` blocks and preserves original .rpy files.
"""

import os
import re
from dataclasses import dataclass
from typing import Callable, Dict, List, Optional, Set, Tuple

from . import tag_protector

# Extensions indicating file paths rather than translatable text
_ASSET_EXTENSIONS = (
    ".png", ".jpg", ".jpeg", ".webp", ".gif", ".bmp", ".svg",
    ".ogg", ".opus", ".mp3", ".wav", ".flac", ".m4a",
    ".mp4", ".webm", ".ogv", ".avi", ".mkv", ".mov",
    ".ttf", ".otf", ".woff", ".woff2",
    ".rpy", ".rpyc", ".rpym", ".rpymc", ".rpa", ".arc", ".rpyb",
    ".json", ".xml", ".txt", ".csv", ".py", ".pyc", ".so", ".dll",
)

# Ren'Py/script keywords that introduce code/non-dialogue lines when followed by a string
_SKIP_LINE_PREFIXES = (
    "image ", "define ", "default ", "transform ", "style ", "init ",
    "label ", "call ", "jump ", "return", "scene ", "show ", "hide ",
    "play ", "queue ", "stop ", "voice ", "sound ", "music ",
    "window ", "pause ", "with ", "if ", "elif ", "else:", "while ", "for ",
    "import ", "from ", "def ", "class ", "pass", "assert ", "raise ",
    "use ", "action ", "hovered ", "unhovered ", "clicked ", "selected ",
    "background ", "foreground ", "hover_background ", "idle_background ",
    "selected_background ", "insensitive_background ", "thumb ", "base_bar ",
    "left_bar ", "right_bar ", "top_bar ", "bottom_bar ", "bar ", "add ",
    "font ", "color ", "hover_color ", "idle_color ", "selected_color ",
    "insensitive_color ", "outlines ", "id ", "tag ", "key ", "mouse ",
    "config.", "gui.", "preferences.", "renpy.", "persistent.", "build.",
    "audio.", "images/", "audio/", "gui/", "fonts/", "music/", "sfx/",
)

# Regex to find a single-line or triple-quoted Python/Ren'Py string literal
_STRING_LITERAL_RE = re.compile(
    r'(?P<prefix>[rRuUbBfF]{0,2})'
    r'(?P<quote>"""|\'\'\'|"|\')'
    r'(?P<body>(?:\\.|(?!(?P=quote)).)*)'
    r'(?P=quote)',
    re.DOTALL,
)

# Dialogue: optional speaker identifier(s) then quoted string
_DIALOGUE_LINE_RE = re.compile(
    r'^(?P<indent>[ \t]*)'
    r'(?:(?P<speaker>(?:extend|[A-Za-z_][A-Za-z0-9_.]*)(?:[ \t]+[A-Za-z_][A-Za-z0-9_.]*){0,3})[ \t]+)?'
    r'(?P<quote>"""|\'\'\'|"|\')'
    r'(?P<body>(?:\\.|(?!(?P=quote)).)*)'
    r'(?P=quote)'
    r'(?P<tail>.*)$'
)

# Menu choice: "Choice text" [if cond]:
_MENU_CHOICE_RE = re.compile(
    r'^(?P<indent>[ \t]*)'
    r'(?P<quote>"|\')'
    r'(?P<body>(?:\\.|(?!(?P=quote)).)*)'
    r'(?P=quote)'
    r'(?:[ \t]+if[ \t]+[^:#]+)?[ \t]*:[ \t]*(?:#.*)?$'
)

# Translatable marker: _("text"), _('text'), __("text")
_UNDERSCORE_CALL_RE = re.compile(
    r'(?<![A-Za-z0-9_])(?:__|_|p_)\(\s*'
    r'(?P<quote>"|\')'
    r'(?P<body>(?:\\.|(?!(?P=quote)).)*)'
    r'(?P=quote)'
    r'\s*(?:,|\))'
)

# Screen text / textbutton / tooltip statements
_SCREEN_TEXT_RE = re.compile(
    r'^(?P<indent>[ \t]*)(?:text|textbutton|tooltip|notify|label)\s+'
    r'(?:_\(\s*)?'
    r'(?P<quote>"|\')'
    r'(?P<body>(?:\\.|(?!(?P=quote)).)*)'
    r'(?P=quote)'
)

# Character("Name", ...)
_CHARACTER_DEF_RE = re.compile(
    r'^(?P<indent>[ \t]*)(?:define|default)[ \t]+[A-Za-z_][A-Za-z0-9_.]*[ \t]*=[ \t]*'
    r'(?:Dynamic)?Character\(\s*'
    r'(?:_\(\s*)?'
    r'(?P<quote>"|\')'
    r'(?P<body>(?:\\.|(?!(?P=quote)).)*)'
    r'(?P=quote)'
)

# Translatable config/gui assignments
_CONFIG_TEXT_RE = re.compile(
    r'^(?P<indent>[ \t]*)(?:define[ \t]+)?(?:config\.name|gui\.about|config\.version_name|build\.name)[ \t]*=[ \t]*'
    r'(?:_\(\s*)?'
    r'(?P<quote>"""|\'\'\'|"|\')'
    r'(?P<body>(?:\\.|(?!(?P=quote)).)*)'
    r'(?P=quote)'
)

# Lines that indicate a bare `speaker "text"` is actually a Ren'Py statement/property, NOT dialogue
_NON_SPEAKER_KEYWORDS: Set[str] = {
    "add", "action", "align", "alpha", "anchor", "area", "at", "auto", "background",
    "bar", "base_bar", "bottom_bar", "bottom_gutter", "bottom_margin", "bottom_padding",
    "box_layout", "box_reverse", "box_wrap", "button", "call", "caption", "class",
    "clicked", "color", "cols", "default", "def", "define", "drag", "draggable", "elif",
    "else", "eval", "exec", "fixed", "font", "for", "foreground", "frame", "from",
    "grid", "group", "has", "hbox", "height", "hide", "hovered", "hover", "hover_background",
    "hover_color", "hover_sound", "icon", "id", "idle", "idle_background", "idle_color",
    "if", "image", "imagebutton", "import", "init", "input", "insensitive", "jump",
    "key", "label", "layout", "left_bar", "left_margin", "left_padding", "margin",
    "menu", "modal", "mouse", "music", "name", "notify", "null", "offset", "on", "outlines",
    "padding", "pass", "pause", "play", "pos", "prefix", "properties", "python", "queue",
    "raise", "range", "return", "right_bar", "right_margin", "right_padding", "rows",
    "scene", "screen", "scrollbars", "scrollbar", "selected", "selected_color", "set",
    "show", "side", "size", "sound", "spacing", "stop", "style", "style_group",
    "style_prefix", "suffix", "tag", "text", "text_align", "text_color", "text_font",
    "text_size", "textbutton", "thumb", "timer", "tooltip", "top_bar", "top_margin",
    "top_padding", "transform", "translate", "try", "unhovered", "use", "value", "variant",
    "vbox", "viewport", "voice", "vpgrid", "while", "width", "window", "with", "xalign",
    "xanchor", "xcenter", "xfill", "xfit", "xmargin", "xmaximum", "xminimum", "xoffset",
    "xpadding", "xpos", "xsize", "xysize", "yalign", "yanchor", "ycenter", "yfill", "yfit",
    "ymargin", "ymaximum", "yminimum", "yoffset", "ypadding", "ypos", "ysize", "zoom",
    "alt", "text_outlines", "activate_sound", "insensitive_background", "insensitive_color",
    "selected_background", "selected_hover_color", "selected_idle_color", "selected_font",
    "hover_font", "idle_font", "insensitive_font", "focus_mask", "child", "tile", "order",
    "predict", "layer", "zorder", "as", "behind", "expression", "nvl", "old", "new",
    "rename", "include", "exclude", "classify", "archive", "package", "file_list",
}

_URL_RE = re.compile(r"^(?:https?|ftp|mailto)://", re.IGNORECASE)
_HEX_COLOR_RE = re.compile(r"^#[0-9A-Fa-f]{3,8}$")
_INTERNAL_ID_RE = re.compile(r"^[a-z0-9_./\\-]+$")


@dataclass
class ExtractedEntry:
    file_path: str
    rel_path: str
    start: int       # Start offset of string BODY (inside quotes)
    end: int         # End offset of string BODY (inside quotes)
    quote: str       # ", ', """, or '''
    text: str        # Raw literal body as stored in .rpy
    kind: str        # 'dialogue' | 'menu' | 'ui' | 'character' | 'config'
    line_no: int


def is_translatable_string(text: str, kind: str = "dialogue") -> bool:
    """Heuristically filter out file paths, URLs, colors, code IDs, and empty/var-only text."""
    s = text.strip()
    if not s:
        return False
    lower = s.lower()

    # URLs and hex colors
    if _URL_RE.match(s) or _HEX_COLOR_RE.match(s):
        return False

    # Asset / file paths
    if any(lower.endswith(ext) for ext in _ASSET_EXTENSIONS):
        return False
    if ("/" in s or "\\" in s) and " " not in s:
        return False

    # Looks like a snake_case internal key for UI/config
    if kind in ("ui", "config") and "_" in s and " " not in s and s.isascii() and _INTERNAL_ID_RE.match(s):
        return False

    # Must contain actual translatable letters outside tags/variables
    if not tag_protector.has_translatable_content(s):
        return False

    return True


def _leading_indent(line: str) -> int:
    count = 0
    for ch in line:
        if ch == " ":
            count += 1
        elif ch == "\t":
            count += 4
        else:
            break
    return count


def _escape_for_quote(text: str, quote: str) -> str:
    """Ensure translated string won't break the enclosing Ren'Py quote style."""
    if quote in ('"""', "'''"):
        q_ch = quote[0]
        # Escape accidental triple quotes
        return text.replace(quote, "\\" + q_ch + "\\" + q_ch + "\\" + q_ch)
    # Single-line quote: replace raw newlines with \n and escape unescaped quote chars
    s = text.replace("\r\n", "\\n").replace("\n", "\\n")
    out = []
    i = 0
    n = len(s)
    while i < n:
        ch = s[i]
        if ch == "\\" and i + 1 < n:
            out.append(ch)
            out.append(s[i + 1])
            i += 2
            continue
        if ch == quote:
            out.append("\\" + quote)
        else:
            out.append(ch)
        i += 1
    return "".join(out)


def _escape_rpy_double_quoted(text: str) -> str:
    return _escape_for_quote(text, '"')


def extract_from_file(
    file_path: str,
    rel_path: str,
    translate_ui: bool = True,
    translate_character_names: bool = True,
) -> List[ExtractedEntry]:
    """Extract all translatable entries (with exact body offsets) from one .rpy file."""
    with open(file_path, "r", encoding="utf-8-sig", errors="replace") as f:
        content = f.read()

    entries: List[ExtractedEntry] = []
    seen_spans: Set[Tuple[int, int]] = set()

    def record(start: int, end: int, quote: str, body: str, kind: str, line_no: int):
        if (start, end) in seen_spans:
            return
        if not is_translatable_string(body, kind=kind):
            return
        seen_spans.add((start, end))
        entries.append(
            ExtractedEntry(
                file_path=file_path,
                rel_path=rel_path,
                start=start,
                end=end,
                quote=quote,
                text=body,
                kind=kind,
                line_no=line_no,
            )
        )

    lines = content.splitlines(keepends=True)
    offset = 0
    python_block_indent: Optional[int] = None
    in_menu_indent: Optional[int] = None
    in_translate_block_indent: Optional[int] = None
    in_screen_indent: Optional[int] = None

    for line_idx, raw_line in enumerate(lines, start=1):
        line_start = offset
        offset += len(raw_line)
        line = raw_line.rstrip("\r\n")
        stripped = line.strip()

        if not stripped or stripped.startswith("#"):
            continue

        indent = _leading_indent(line)

        # Track leaving indented blocks
        if python_block_indent is not None and indent <= python_block_indent:
            python_block_indent = None
        if in_menu_indent is not None and indent <= in_menu_indent:
            in_menu_indent = None
        if in_translate_block_indent is not None and indent <= in_translate_block_indent:
            in_translate_block_indent = None
        if in_screen_indent is not None and indent <= in_screen_indent:
            in_screen_indent = None

        # Skip python blocks except explicit _("...") markers if translate_ui
        if re.match(r"^(?:init(?:\s+-?\d+)?\s+)?python(?:\s+[A-Za-z_][A-Za-z0-9_]*)?\s*:", stripped):
            python_block_indent = indent
            continue

        # Skip existing `translate arabic ...:` blocks so we don't re-translate Arabic output
        if re.match(r"^translate\s+arabic\b", stripped, flags=re.IGNORECASE):
            in_translate_block_indent = indent
            continue
        if in_translate_block_indent is not None:
            continue

        # Track menu blocks
        if re.match(r"^menu(?:\s+[A-Za-z_][A-Za-z0-9_.]*)?\s*:", stripped):
            in_menu_indent = indent
            continue

        # Track screen blocks
        if re.match(r"^screen\s+[A-Za-z_][A-Za-z0-9_]*", stripped):
            in_screen_indent = indent
            continue

        # Single-line python statement (`$ ...`): only extract explicit _("...") markers
        if stripped.startswith("$") or python_block_indent is not None:
            if translate_ui:
                for m in _UNDERSCORE_CALL_RE.finditer(line):
                    record(
                        line_start + m.start("body"),
                        line_start + m.end("body"),
                        m.group("quote"),
                        m.group("body"),
                        "ui",
                        line_idx,
                    )
            continue

        # Character display names
        if translate_character_names:
            cm = _CHARACTER_DEF_RE.match(line)
            if cm:
                record(
                    line_start + cm.start("body"),
                    line_start + cm.end("body"),
                    cm.group("quote"),
                    cm.group("body"),
                    "character",
                    line_idx,
                )
                continue

        # Config/GUI display strings (config.name, gui.about, etc.)
        if translate_ui:
            cfg = _CONFIG_TEXT_RE.match(line)
            if cfg:
                record(
                    line_start + cfg.start("body"),
                    line_start + cfg.end("body"),
                    cfg.group("quote"),
                    cfg.group("body"),
                    "config",
                    line_idx,
                )
                continue

        # Explicit _("...") markers on any Ren'Py line
        if translate_ui and ("_(" in line or "__(" in line or "p_(" in line):
            matched_marker = False
            for m in _UNDERSCORE_CALL_RE.finditer(line):
                record(
                    line_start + m.start("body"),
                    line_start + m.end("body"),
                    m.group("quote"),
                    m.group("body"),
                    "ui",
                    line_idx,
                )
                matched_marker = True
            if matched_marker and not re.match(r'^(?:[A-Za-z_][A-Za-z0-9_.]*\s+)?"', stripped):
                continue

        # Menu choice line: "Choice":
        if in_menu_indent is not None:
            mm = _MENU_CHOICE_RE.match(line)
            if mm:
                record(
                    line_start + mm.start("body"),
                    line_start + mm.end("body"),
                    mm.group("quote"),
                    mm.group("body"),
                    "menu",
                    line_idx,
                )
                continue

        # Screen text / textbutton / tooltip
        if translate_ui and in_screen_indent is not None:
            sm = _SCREEN_TEXT_RE.match(line)
            if sm:
                record(
                    line_start + sm.start("body"),
                    line_start + sm.end("body"),
                    sm.group("quote"),
                    sm.group("body"),
                    "ui",
                    line_idx,
                )
                continue

        # Skip obvious non-dialogue statements
        lower_stripped = stripped.lower()
        if any(lower_stripped.startswith(p) for p in _SKIP_LINE_PREFIXES):
            continue

        # Skip screen block non-text lines (don't treat screen properties as dialogue)
        if in_screen_indent is not None:
            continue

        # Dialogue / narration line: `speaker "text"` or `"text"`
        dm = _DIALOGUE_LINE_RE.match(line)
        if dm:
            speaker = dm.group("speaker")
            if speaker:
                first_word = speaker.split()[0].lower()
                if first_word in _NON_SPEAKER_KEYWORDS:
                    continue
                # Ignore assignments/calls/expressions
                if "." in speaker and first_word in ("config", "gui", "persistent", "renpy", "preferences", "store"):
                    continue
            tail = (dm.group("tail") or "").strip()
            # Ignore dict/label colons like `"key": value` (unless it was already caught as menu choice)
            if tail.startswith(":") and in_menu_indent is None:
                continue
            # Ignore string concatenation or method calls directly following the literal
            if tail.startswith((".", "%", "+", ",")):
                continue
            # Ignore if quote is triple-quote not closed on this line (rare, skip safely rather than corrupting)
            if dm.group("quote") in ('"""', "'''") and tail == "" and not raw_line.rstrip("\r\n").endswith(dm.group("quote")):
                continue
            record(
                line_start + dm.start("body"),
                line_start + dm.end("body"),
                dm.group("quote"),
                dm.group("body"),
                "dialogue",
                line_idx,
            )

    return entries


def find_rpy_files(game_dir: str) -> List[Tuple[str, str]]:
    """
    Find translatable .rpy files inside game_dir, skipping existing tl/arabic/
    and injected 00_arabic_support.rpy files.
    """
    results: List[Tuple[str, str]] = []
    for root, dirs, files in os.walk(game_dir):
        # Skip cache, backup, and arabic tl output directories
        dirs[:] = [
            d for d in sorted(dirs)
            if d.lower() not in ("cache", "saves", "__pycache__", ".rentool_backup")
            and not (os.path.basename(root).lower() == "tl" and d.lower() == "arabic")
        ]
        for fname in sorted(files):
            fl = fname.lower()
            if not fl.endswith(".rpy") and not fl.endswith(".rpym"):
                continue
            if fl == "00_arabic_support.rpy":
                continue
            full_path = os.path.join(root, fname)
            rel_path = os.path.relpath(full_path, game_dir).replace(os.sep, "/")
            results.append((full_path, rel_path))
    return results


def apply_in_place(
    entries_by_file: Dict[str, List[ExtractedEntry]],
    translations: Dict[str, str],
    transform_fn: Optional[Callable[[str], str]] = None,
    remove_stale_rpyc: bool = True,
    backup_dir: Optional[str] = None,
    game_dir: Optional[str] = None,
) -> Tuple[int, int]:
    """
    Write translated strings directly into original .rpy files using exact body offsets.
    Returns (files_modified, lines_replaced).
    """
    files_modified = 0
    lines_replaced = 0

    for file_path, file_entries in entries_by_file.items():
        if not file_entries:
            continue
        with open(file_path, "r", encoding="utf-8-sig", errors="replace") as f:
            content = f.read()

        # Apply replacements from end -> start so earlier offsets remain exact
        sorted_entries = sorted(file_entries, key=lambda e: e.start, reverse=True)
        changed = False
        new_content = content

        for entry in sorted_entries:
            translated = translations.get(entry.text)
            if not translated or translated == entry.text:
                continue
            final_text = transform_fn(translated) if transform_fn else translated
            escaped = _escape_for_quote(final_text, entry.quote)
            new_content = new_content[:entry.start] + escaped + new_content[entry.end:]
            changed = True
            lines_replaced += 1

        if changed:
            if backup_dir and game_dir:
                rel = os.path.relpath(file_path, game_dir)
                b_path = os.path.join(backup_dir, rel)
                os.makedirs(os.path.dirname(b_path), exist_ok=True)
                if not os.path.exists(b_path):
                    with open(b_path, "w", encoding="utf-8") as bf:
                        bf.write(content)

            with open(file_path, "w", encoding="utf-8") as f:
                f.write(new_content)
            files_modified += 1

            # Remove stale compiled .rpyc so Ren'Py recompiles the translated .rpy
            if remove_stale_rpyc:
                rpyc_candidate = file_path + "c"  # .rpy -> .rpyc, .rpym -> .rpymc
                if os.path.exists(rpyc_candidate):
                    try:
                        if backup_dir and game_dir:
                            rel_c = os.path.relpath(rpyc_candidate, game_dir)
                            bc_path = os.path.join(backup_dir, rel_c)
                            os.makedirs(os.path.dirname(bc_path), exist_ok=True)
                            if not os.path.exists(bc_path):
                                with open(rpyc_candidate, "rb") as rf, open(bc_path, "wb") as bf:
                                    bf.write(rf.read())
                        os.remove(rpyc_candidate)
                    except OSError:
                        pass

    return files_modified, lines_replaced


def write_tl_arabic(
    game_dir: str,
    entries_by_file: Dict[str, List[ExtractedEntry]],
    translations: Dict[str, str],
    transform_fn: Optional[Callable[[str], str]] = None,
) -> Tuple[int, int]:
    """
    Generate native Ren'Py `game/tl/arabic/<rel_path>` files using `translate arabic strings:`
    blocks (preserving all original .rpy/.rpyc files untouched).
    Returns (files_written, lines_written).
    """
    tl_root = os.path.join(game_dir, "tl", "arabic")
    os.makedirs(tl_root, exist_ok=True)

    files_written = 0
    lines_written = 0

    for file_path, file_entries in entries_by_file.items():
        if not file_entries:
            continue
        rel_path = file_entries[0].rel_path
        unique_pairs: List[Tuple[str, str]] = []
        seen_src: Set[str] = set()

        for entry in file_entries:
            if entry.text in seen_src:
                continue
            translated = translations.get(entry.text)
            if not translated or translated == entry.text:
                continue
            final_text = transform_fn(translated) if transform_fn else translated
            seen_src.add(entry.text)
            unique_pairs.append((entry.text, final_text))

        if not unique_pairs:
            continue

        out_path = os.path.join(tl_root, rel_path.replace("/", os.sep))
        os.makedirs(os.path.dirname(out_path), exist_ok=True)

        with open(out_path, "w", encoding="utf-8") as f:
            f.write(f"# Generated by Rentool Arabic Localizer from {rel_path}\n\n")
            f.write("translate arabic strings:\n\n")
            for src, tgt in unique_pairs:
                esc_src = _escape_rpy_double_quoted(src)
                esc_tgt = _escape_rpy_double_quoted(tgt)
                f.write(f'    old "{esc_src}"\n')
                f.write(f'    new "{esc_tgt}"\n\n')
                lines_written += 1

        files_written += 1

    return files_written, lines_written
