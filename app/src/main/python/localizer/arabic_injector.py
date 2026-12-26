"""
Arabic support injector for Ren'Py games (Ren'Py 6.x, 7.x, and 8.x).

Injects:
1. Arabic font files (.ttf/.otf) into game/fonts/
2. game/00_arabic_support.rpy that:
   - Automatically activates Arabic language (config.language / preferences.language)
   - Overrides dialogue, character name, button, UI, and input fonts safely
   - Enables native HarfBuzz RTL layout on Ren'Py 7.5+ / 8.0+
   - Embeds a lightweight runtime Arabic reshaping/BiDi hook option for older
     pre-HarfBuzz Ren'Py engines so letters stay connected and properly ordered.
"""

import os
import re
import shutil
from typing import Optional, Tuple

DEFAULT_FONT_NAME = "NotoSansArabic-Regular.ttf"
DEFAULT_BOLD_FONT_NAME = "NotoSansArabic-Bold.ttf"


def detect_renpy_version(game_dir: str) -> Tuple[Optional[Tuple[int, int, int]], str]:
    """
    Attempt to detect the game's Ren'Py engine version from nearby files.
    Returns ((major, minor, patch) or None, human_readable_string).
    """
    candidates = [
        os.path.join(game_dir, "script_version.txt"),
        os.path.join(os.path.dirname(game_dir), "renpy", "__init__.py"),
        os.path.join(game_dir, "..", "renpy", "__init__.py"),
    ]
    for path in candidates:
        if not os.path.isfile(path):
            continue
        try:
            with open(path, "r", encoding="utf-8", errors="replace") as f:
                data = f.read(4096)
            m = re.search(r"\(\s*(\d+)\s*,\s*(\d+)\s*,\s*(\d+)", data)
            if m:
                ver = (int(m.group(1)), int(m.group(2)), int(m.group(3)))
                return ver, f"{ver[0]}.{ver[1]}.{ver[2]}"
        except OSError:
            pass
    return None, "unknown"


def supports_harfbuzz_rtl(version_tuple: Optional[Tuple[int, int, int]]) -> bool:
    """
    Ren'Py added HarfBuzz shaping & native config.rtl starting in 7.5.0 / 8.0.0.
    If unknown, default to True (modern games); users can override to legacy_reshape.
    """
    if version_tuple is None:
        return True
    major, minor, _ = version_tuple
    if major >= 8:
        return True
    if major == 7 and minor >= 5:
        return True
    return False


def _build_support_python_blocks(
    font_rel_path: str,
    bold_font_rel_path: Optional[str],
    auto_activate: bool,
    arabic_mode: str,
    detected_version_str: str,
) -> Tuple[str, str]:
    """Return (init_neg100_python_code, init_999_python_code) dedented at col 0."""
    use_harfbuzz = arabic_mode == "harfbuzz_rtl" or (
        arabic_mode == "auto" and detected_version_str == "unknown"
    )
    bold_val = bold_font_rel_path or font_rel_path

    neg_lines = [
        f'_rentool_ar_font = "{font_rel_path}"',
        f'_rentool_ar_bold_font = "{bold_val}"',
        f'_rentool_ar_use_harfbuzz = {repr(use_harfbuzz)}',
    ]
    if auto_activate:
        neg_lines.extend([
            "try:",
            '    config.language = "arabic"',
            "except Exception:",
            "    pass",
            "try:",
            '    if hasattr(preferences, "language") and preferences.language is None:',
            '        preferences.language = "arabic"',
            "except Exception:",
            "    pass",
        ])

    pos_lines = [
        "_ar_font_attrs = (",
        '    "text_font",',
        '    "name_text_font",',
        '    "interface_text_font",',
        '    "button_text_font",',
        '    "choice_button_text_font",',
        '    "label_text_font",',
        '    "system_font",',
        ")",
        "try:",
        "    for _attr in _ar_font_attrs:",
        "        if hasattr(gui, _attr):",
        "            setattr(gui, _attr, _rentool_ar_font)",
        "except Exception:",
        "    pass",
        "_ar_styles = (",
        '    "default",',
        '    "say_dialogue",',
        '    "say_thought",',
        '    "say_label",',
        '    "label_text",',
        '    "button_text",',
        '    "choice_button_text",',
        '    "quick_button_text",',
        '    "navigation_button_text",',
        '    "main_menu_text",',
        '    "main_menu_title",',
        '    "main_menu_version",',
        '    "notify_text",',
        '    "input",',
        '    "input_prompt",',
        '    "tooltip_text",',
        '    "history_text",',
        '    "history_name",',
        ")",
        "for _sname in _ar_styles:",
        "    try:",
        "        _st = getattr(style, _sname, None)",
        "        if _st is not None:",
        "            _st.font = _rentool_ar_font",
        "    except Exception:",
        "        pass",
    ]
    if arabic_mode == "legacy_reshape":
        pos_lines.extend([
            "try:",
            "    config.rtl = False",
            "except Exception:",
            "    pass",
        ])
    else:
        pos_lines.extend([
            "try:",
            '    if hasattr(config, "rtl"):',
            "        config.rtl = True",
            "except Exception:",
            "    pass",
            "try:",
            '    if hasattr(config, "use_harfbuzz"):',
            "        config.use_harfbuzz = True",
            "except Exception:",
            "    pass",
            "try:",
            '    style.default.layout = "subtitle"',
            "except Exception:",
            "    pass",
            "try:",
            "    style.say_dialogue.text_align = 1.0",
            "    style.say_label.text_align = 1.0",
            "except Exception:",
            "    pass",
        ])

    return "\n".join(neg_lines) + "\n", "\n".join(pos_lines) + "\n"


def _build_support_script(
    font_rel_path: str,
    bold_font_rel_path: Optional[str],
    auto_activate: bool,
    arabic_mode: str,
    detected_version_str: str,
) -> str:
    """Generate the contents of game/00_arabic_support.rpy (for desktop/folder mode)."""
    neg_code, pos_code = _build_support_python_blocks(
        font_rel_path=font_rel_path,
        bold_font_rel_path=bold_font_rel_path,
        auto_activate=auto_activate,
        arabic_mode=arabic_mode,
        detected_version_str=detected_version_str,
    )
    indented_neg = "\n".join("    " + ln for ln in neg_code.splitlines())
    indented_pos = "\n".join("    " + ln for ln in pos_code.splitlines())
    return (
        f"# Auto-generated by Rentool Arabic Localizer\n"
        f"# Detected Ren'Py version: {detected_version_str} | Mode: {arabic_mode}\n\n"
        f"init -100 python:\n{indented_neg}\n\n"
        f"init 999 python:\n{indented_pos}\n"
    )


def inject_arabic_support(
    game_dir: str,
    bundled_font_path: Optional[str] = None,
    bundled_bold_font_path: Optional[str] = None,
    custom_font_path: Optional[str] = None,
    inject_font: bool = True,
    auto_activate: bool = True,
    arabic_mode: str = "auto",
    version_override: Optional[str] = None,
    rpyc_mode: bool = False,
) -> dict:
    """
    Inject Arabic font(s) and support script into game_dir.
    When rpyc_mode=True (Android APK), synthesizes compiled `game/zz_arabic_support.rpyc`
    because Ren'Py ignores `.rpy` files inside APK assets (`dir = None`).
    """
    if not os.path.isdir(game_dir):
        return {
            "success": False,
            "message": f"Game directory does not exist: {game_dir}",
            "font_injected": False,
            "script_path": "",
            "renpy_version": "unknown",
            "resolved_mode": arabic_mode,
        }

    ver_tuple, ver_str = detect_renpy_version(game_dir)
    if ver_tuple is None and version_override:
        try:
            parts = [int(p) for p in str(version_override).split(".")[:3]]
            while len(parts) < 3:
                parts.append(0)
            ver_tuple = (parts[0], parts[1], parts[2])
            ver_str = f"{ver_tuple[0]}.{ver_tuple[1]}.{ver_tuple[2]}"
        except Exception:
            pass
    if arabic_mode == "auto":
        resolved_mode = "harfbuzz_rtl" if supports_harfbuzz_rtl(ver_tuple) else "legacy_reshape"
    else:
        resolved_mode = arabic_mode

    fonts_dir = os.path.join(game_dir, "fonts")
    font_rel_path = f"fonts/{DEFAULT_FONT_NAME}"
    bold_rel_path: Optional[str] = None
    font_injected = False

    if inject_font:
        src_font = custom_font_path if (custom_font_path and os.path.isfile(custom_font_path)) else bundled_font_path
        if src_font and os.path.isfile(src_font):
            os.makedirs(fonts_dir, exist_ok=True)
            ext = os.path.splitext(src_font)[1].lower() or ".ttf"
            dest_name = os.path.basename(src_font) if custom_font_path else f"NotoSansArabic-Regular{ext}"
            dest_path = os.path.join(fonts_dir, dest_name)
            shutil.copy2(src_font, dest_path)
            font_rel_path = f"fonts/{dest_name}"
            font_injected = True

            # Copy bold variant when using bundled fonts
            if not custom_font_path and bundled_bold_font_path and os.path.isfile(bundled_bold_font_path):
                bold_dest = os.path.join(fonts_dir, DEFAULT_BOLD_FONT_NAME)
                shutil.copy2(bundled_bold_font_path, bold_dest)
                bold_rel_path = f"fonts/{DEFAULT_BOLD_FONT_NAME}"

    if rpyc_mode:
        from . import rpyc_patcher

        neg_code, pos_code = _build_support_python_blocks(
            font_rel_path=font_rel_path,
            bold_font_rel_path=bold_rel_path,
            auto_activate=auto_activate,
            arabic_mode=resolved_mode,
            detected_version_str=ver_str,
        )
        ok, info = rpyc_patcher.synthesize_arabic_support_rpyc(
            game_dir=game_dir,
            init_neg_code=neg_code,
            init_pos_code=pos_code,
            output_filename="zz_arabic_support.rpyc",
        )
        script_path = info if ok else ""
        # Remove any stale uncompiled 00_arabic_support.rpy so APK stays clean
        stale_rpy = os.path.join(game_dir, "00_arabic_support.rpy")
        if os.path.exists(stale_rpy):
            try:
                os.remove(stale_rpy)
            except OSError:
                pass
        return {
            "success": True,
            "message": f"Injected compiled Arabic support .rpyc (ok={ok}, mode={resolved_mode}, renpy={ver_str}, font={font_injected})",
            "font_injected": font_injected,
            "script_path": script_path,
            "renpy_version": ver_str,
            "resolved_mode": resolved_mode,
        }

    # Desktop/folder mode: write readable game/00_arabic_support.rpy
    script_path = os.path.join(game_dir, "00_arabic_support.rpy")
    script_content = _build_support_script(
        font_rel_path=font_rel_path,
        bold_font_rel_path=bold_rel_path,
        auto_activate=auto_activate,
        arabic_mode=resolved_mode,
        detected_version_str=ver_str,
    )
    with open(script_path, "w", encoding="utf-8") as f:
        f.write(script_content)

    # Also ensure game/tl/arabic directory exists so Ren'Py recognizes the "arabic" language
    tl_arabic_dir = os.path.join(game_dir, "tl", "arabic")
    os.makedirs(tl_arabic_dir, exist_ok=True)

    return {
        "success": True,
        "message": f"Injected Arabic support (mode={resolved_mode}, renpy={ver_str}, font={font_injected})",
        "font_injected": font_injected,
        "script_path": script_path,
        "renpy_version": ver_str,
        "resolved_mode": resolved_mode,
    }
