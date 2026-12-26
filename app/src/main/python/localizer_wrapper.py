"""
Chaquopy bridge for the Rentool Arabic Localization engine.

Orchestrates:
- Scanning .rpy scripts and extracting translatable dialogue/UI lines
- Resumable AI translation via Gemini API with SQLite checkpointing
- Safe tag/variable protection and validation
- Applying translations (in_place or tl_arabic)
- Injecting Arabic fonts, auto-activation, and RTL / legacy reshaping support
"""

import json
import os
import time
from typing import Dict, List

from localizer import arabic_injector, arabic_shaper, renpy_parser, rpyc_patcher
from localizer.checkpoint_store import CheckpointStore
from localizer.gemini_translator import GeminiError, GeminiTranslator


def _write_progress(progress_file, data):
    if not progress_file:
        return
    try:
        with open(progress_file, "w", encoding="utf-8") as f:
            json.dump(data, f, ensure_ascii=False)
    except Exception:
        pass


def _is_canceled(cancel_flag_file):
    return bool(cancel_flag_file and os.path.exists(cancel_flag_file))


def test_gemini_connection(api_key, model="gemini-2.5-flash", provider="auto", api_base=""):
    """Quickly verify API key, provider, and model connectivity."""
    try:
        translator = GeminiTranslator(
            api_key=api_key,
            model=model,
            max_retries=2,
            provider=provider or "auto",
            api_base=api_base or "",
        )
        ok, msg = translator.test_connection()
        return dict(success=bool(ok), message=str(msg))
    except Exception as e:
        return dict(success=False, message=str(e))


def detect_renpy_version(game_dir):
    """Return detected Ren'Py version string and HarfBuzz RTL compatibility."""
    ver_tuple, ver_str = arabic_injector.detect_renpy_version(game_dir)
    return dict(
        version=str(ver_str),
        supportsHarfbuzz=bool(arabic_injector.supports_harfbuzz_rtl(ver_tuple)),
    )


def get_checkpoint_status(checkpoint_db_path):
    """Return how many unique translations are cached in the checkpoint DB."""
    if not checkpoint_db_path or not os.path.exists(checkpoint_db_path):
        return dict(exists=False, translatedCount=0, lastModel="")
    store = None
    try:
        store = CheckpointStore(checkpoint_db_path)
        return dict(
            exists=True,
            translatedCount=int(store.count()),
            lastModel=str(store.get_meta("model", "")),
        )
    except Exception:
        return dict(exists=False, translatedCount=0, lastModel="")
    finally:
        if store:
            store.close()


def inject_arabic_only(
    game_dir,
    bundled_font_path=None,
    bundled_bold_font_path=None,
    custom_font_path=None,
    inject_font=True,
    auto_activate=True,
    arabic_mode="auto",
):
    """Inject Arabic fonts & 00_arabic_support.rpy without calling any AI API."""
    return arabic_injector.inject_arabic_support(
        game_dir=game_dir,
        bundled_font_path=bundled_font_path,
        bundled_bold_font_path=bundled_bold_font_path,
        custom_font_path=custom_font_path,
        inject_font=inject_font,
        auto_activate=auto_activate,
        arabic_mode=arabic_mode,
    )


def localize_game(
    game_dir,
    api_key,
    checkpoint_db_path,
    progress_file=None,
    cancel_flag_file=None,
    model="gemini-2.5-flash",
    batch_size=30,
    request_delay_ms=350,
    max_retries=4,
    output_mode="in_place",
    arabic_mode="auto",
    glossary="",
    translate_ui=True,
    translate_character_names=True,
    inject_font=True,
    auto_activate=True,
    bundled_font_path=None,
    bundled_bold_font_path=None,
    custom_font_path=None,
    backup_originals=True,
    remove_stale_rpyc=True,
    skip_translation=False,
    version_override=None,
    provider="auto",
    api_base="",
    apk_mode=False,
):
    """
    Run extraction, checkpointed AI translation, script application, and Arabic injection.
    When apk_mode=True (Android APK), extracts & patches compiled .rpyc files directly
    because Ren'Py ignores raw .rpy files inside APK assets (`dir = None`).
    Safe to re-run after network drop or cancellation — resumes directly from checkpoint_db_path.
    """
    start_time = time.time()
    store = None

    try:
        if not game_dir or not os.path.isdir(game_dir):
            raise ValueError(f"Game directory does not exist: {game_dir}")

        use_rpyc_mode = bool(apk_mode)

        # Phase 1: Scan and extract dialogues
        _write_progress(progress_file, {
            "operation": "extract_dialogues",
            "status": "in_progress",
            "startTime": int(start_time * 1000),
            "lastUpdateTime": int(time.time() * 1000),
            "totalFiles": 0,
            "processedFiles": 0,
            "currentFile": "جاري فحص ملفات اللعبة..." if use_rpyc_mode else "Scanning Ren'Py scripts...",
        })

        rpyc_files: List = []
        rpy_files: List = []
        entries_by_file: Dict[str, List[renpy_parser.ExtractedEntry]] = {}
        rpyc_strings_by_file: Dict[str, List[str]] = {}
        all_sources: List[str] = []

        if use_rpyc_mode:
            rpyc_files = rpyc_patcher.find_rpyc_files(game_dir)
            for idx, (full_path, rel_path) in enumerate(rpyc_files):
                if _is_canceled(cancel_flag_file):
                    raise InterruptedError("Paused by user")
                try:
                    found_strs = rpyc_patcher.extract_from_rpyc(
                        full_path,
                        translate_ui=bool(translate_ui),
                        translate_character_names=bool(translate_character_names),
                    )
                except Exception:
                    found_strs = []
                rpyc_strings_by_file[full_path] = found_strs
                all_sources.extend(found_strs)

                if idx % 5 == 0 or idx == len(rpyc_files) - 1:
                    _write_progress(progress_file, {
                        "operation": "extract_dialogues",
                        "status": "in_progress",
                        "startTime": int(start_time * 1000),
                        "lastUpdateTime": int(time.time() * 1000),
                        "totalFiles": len(rpyc_files),
                        "processedFiles": idx + 1,
                        "currentFile": rel_path,
                    })
        else:
            rpy_files = renpy_parser.find_rpy_files(game_dir)
            for idx, (full_path, rel_path) in enumerate(rpy_files):
                if _is_canceled(cancel_flag_file):
                    raise InterruptedError("Paused by user")
                file_entries = renpy_parser.extract_from_file(
                    full_path,
                    rel_path,
                    translate_ui=bool(translate_ui),
                    translate_character_names=bool(translate_character_names),
                )
                entries_by_file[full_path] = file_entries
                for e in file_entries:
                    all_sources.append(e.text)

                if idx % 10 == 0 or idx == len(rpy_files) - 1:
                    _write_progress(progress_file, {
                        "operation": "extract_dialogues",
                        "status": "in_progress",
                        "startTime": int(start_time * 1000),
                        "lastUpdateTime": int(time.time() * 1000),
                        "totalFiles": len(rpy_files),
                        "processedFiles": idx + 1,
                        "currentFile": rel_path,
                    })

        unique_sources = list(dict.fromkeys(all_sources))
        total_unique = len(unique_sources)

        # Resolve Arabic rendering mode early (prefer version_override read from APK if present)
        ver_tuple, ver_str = arabic_injector.detect_renpy_version(game_dir)
        if ver_tuple is None and version_override:
            try:
                parts = [int(p) for p in str(version_override).split(".")[:3]]
                while len(parts) < 3:
                    parts.append(0)
                ver_tuple = (parts[0], parts[1], parts[2])
                ver_str = f"{ver_tuple[0]}.{ver_tuple[1]}.{ver_tuple[2]}"
            except Exception:
                pass
        resolved_arabic_mode = (
            ("harfbuzz_rtl" if arabic_injector.supports_harfbuzz_rtl(ver_tuple) else "legacy_reshape")
            if arabic_mode == "auto"
            else arabic_mode
        )

        # Phase 2: Translate missing lines with checkpoint resume
        translations: Dict[str, str] = {}
        newly_translated = 0
        cached_count = 0

        if not skip_translation and total_unique > 0:
            if not checkpoint_db_path:
                checkpoint_db_path = os.path.join(game_dir, ".rentool_translation_checkpoint.db")
            store = CheckpointStore(checkpoint_db_path)
            store.set_meta("model", str(model))

            translations = store.get_many(unique_sources)
            cached_count = len(translations)
            pending = [s for s in unique_sources if s not in translations]

            if pending:
                if not api_key or not str(api_key).strip():
                    raise GeminiError(
                        f"Gemini API key missing ({len(pending)} lines need translation; "
                        f"{cached_count} already cached in checkpoint)."
                    )
                translator = GeminiTranslator(
                    api_key=api_key,
                    model=model,
                    glossary=glossary or "",
                    max_retries=max_retries,
                    request_delay_ms=request_delay_ms,
                    provider=provider or "auto",
                    api_base=api_base or "",
                )

                done_count = cached_count
                batch_sz = max(5, min(80, int(batch_size)))

                for start_i in range(0, len(pending), batch_sz):
                    if _is_canceled(cancel_flag_file):
                        _write_progress(progress_file, {
                            "operation": "translate_ai",
                            "status": "failed",
                            "startTime": int(start_time * 1000),
                            "lastUpdateTime": int(time.time() * 1000),
                            "totalFiles": total_unique,
                            "processedFiles": done_count,
                            "currentFile": "Paused — checkpoint saved",
                            "errorMessage": f"Paused at {done_count}/{total_unique} lines (saved in checkpoint).",
                        })
                        return dict(
                            success=False,
                            paused=True,
                            message=f"Paused at {done_count}/{total_unique} lines. Resume anytime!",
                            translatedCount=int(done_count),
                            totalLines=int(total_unique),
                            cachedCount=int(cached_count),
                            newlyTranslated=int(newly_translated),
                            filesModified=0,
                            checkpointPath=str(checkpoint_db_path),
                        )

                    batch = pending[start_i:start_i + batch_sz]
                    _write_progress(progress_file, {
                        "operation": "translate_ai",
                        "status": "in_progress",
                        "startTime": int(start_time * 1000),
                        "lastUpdateTime": int(time.time() * 1000),
                        "totalFiles": total_unique,
                        "processedFiles": done_count,
                        "currentFile": f"Translating lines {done_count + 1}-{min(total_unique, done_count + len(batch))}...",
                    })

                    batch_result = translator.translate_batch(
                        batch,
                        should_cancel=lambda: _is_canceled(cancel_flag_file),
                    )
                    if batch_result:
                        pairs = list(batch_result.items())
                        store.save_many(pairs, model=str(model))
                        translations.update(batch_result)
                        newly_translated += len(batch_result)
                        done_count += len(batch_result)

        # Phase 3: Apply translations (direct .rpyc patching in APK mode, .rpy in folder mode)
        _write_progress(progress_file, {
            "operation": "apply_translations",
            "status": "in_progress",
            "startTime": int(start_time * 1000),
            "lastUpdateTime": int(time.time() * 1000),
            "totalFiles": len(rpyc_files) if use_rpyc_mode else len(rpy_files),
            "processedFiles": 0,
            "currentFile": "جاري حقن الترجمة العربية داخل ملفات اللعبة (.rpyc)..." if use_rpyc_mode else "Applying Arabic translations...",
        })

        transform_fn = arabic_shaper.shape_and_bidi if resolved_arabic_mode == "legacy_reshape" else None
        files_modified = 0
        lines_applied = 0
        patch_errors = 0

        if translations:
            if use_rpyc_mode:
                for idx, (full_path, rel_path) in enumerate(rpyc_files):
                    if _is_canceled(cancel_flag_file):
                        raise InterruptedError("Paused by user")
                    if not rpyc_strings_by_file.get(full_path):
                        continue
                    try:
                        cnt = rpyc_patcher.patch_rpyc_file(
                            file_path=full_path,
                            translations=translations,
                            transform_fn=transform_fn,
                            translate_ui=bool(translate_ui),
                            translate_character_names=bool(translate_character_names),
                        )
                        if cnt > 0:
                            files_modified += 1
                            lines_applied += cnt
                    except Exception:
                        patch_errors += 1
                    if idx % 5 == 0 or idx == len(rpyc_files) - 1:
                        _write_progress(progress_file, {
                            "operation": "apply_translations",
                            "status": "in_progress",
                            "startTime": int(start_time * 1000),
                            "lastUpdateTime": int(time.time() * 1000),
                            "totalFiles": len(rpyc_files),
                            "processedFiles": idx + 1,
                            "currentFile": rel_path,
                        })
            elif output_mode == "tl_arabic":
                files_modified, lines_applied = renpy_parser.write_tl_arabic(
                    game_dir=game_dir,
                    entries_by_file=entries_by_file,
                    translations=translations,
                    transform_fn=transform_fn,
                )
            else:
                backup_dir = os.path.join(game_dir, ".rentool_backup") if backup_originals else None
                files_modified, lines_applied = renpy_parser.apply_in_place(
                    entries_by_file=entries_by_file,
                    translations=translations,
                    transform_fn=transform_fn,
                    remove_stale_rpyc=bool(remove_stale_rpyc),
                    backup_dir=backup_dir,
                    game_dir=game_dir,
                )

        # Phase 4: Inject Arabic fonts, language activation, and RTL/shaping config
        _write_progress(progress_file, {
            "operation": "inject_arabic",
            "status": "in_progress",
            "startTime": int(start_time * 1000),
            "lastUpdateTime": int(time.time() * 1000),
            "totalFiles": 1,
            "processedFiles": 0,
            "currentFile": "جاري حقن الخط العربي ودعم RTL..." if use_rpyc_mode else "Injecting Arabic font & RTL support...",
        })

        inject_result = arabic_injector.inject_arabic_support(
            game_dir=game_dir,
            bundled_font_path=bundled_font_path,
            bundled_bold_font_path=bundled_bold_font_path,
            custom_font_path=custom_font_path,
            inject_font=bool(inject_font),
            auto_activate=bool(auto_activate),
            arabic_mode=resolved_arabic_mode,
            version_override=ver_str if ver_str != "unknown" else None,
            rpyc_mode=use_rpyc_mode,
        )

        msg = (
            f"Localized {files_modified} files ({lines_applied} lines applied; "
            f"{cached_count} cached, {newly_translated} new"
            + (f", {patch_errors} skipped" if patch_errors else "")
            + f") — Arabic mode: {resolved_arabic_mode} (Ren'Py {ver_str})"
        )
        if skip_translation:
            msg = f"Injected Arabic support ({resolved_arabic_mode}, Ren'Py {ver_str})"

        _write_progress(progress_file, {
            "operation": "localize_game",
            "status": "completed",
            "startTime": int(start_time * 1000),
            "lastUpdateTime": int(time.time() * 1000),
            "totalFiles": max(1, total_unique),
            "processedFiles": max(1, total_unique),
            "currentFile": "Complete",
        })

        return dict(
            success=True,
            paused=False,
            message=str(msg),
            translatedCount=int(len(translations)),
            totalLines=int(total_unique),
            cachedCount=int(cached_count),
            newlyTranslated=int(newly_translated),
            filesModified=int(files_modified),
            linesApplied=int(lines_applied),
            renpyVersion=str(ver_str),
            arabicMode=str(resolved_arabic_mode),
            fontInjected=bool(inject_result.get("font_injected", False)),
            checkpointPath=str(checkpoint_db_path or ""),
        )

    except InterruptedError as e:
        _write_progress(progress_file, {
            "operation": "localize_game",
            "status": "failed",
            "startTime": int(start_time * 1000),
            "lastUpdateTime": int(time.time() * 1000),
            "errorMessage": str(e),
        })
        return dict(
            success=False,
            paused=True,
            message=str(e),
            translatedCount=0,
            totalLines=0,
            cachedCount=0,
            newlyTranslated=0,
            filesModified=0,
            checkpointPath=str(checkpoint_db_path or ""),
        )
    except Exception as e:
        error_msg = str(e)
        _write_progress(progress_file, {
            "operation": "localize_game",
            "status": "failed",
            "startTime": int(start_time * 1000),
            "lastUpdateTime": int(time.time() * 1000),
            "errorMessage": error_msg,
        })
        return dict(
            success=False,
            paused=False,
            message=error_msg,
            translatedCount=0,
            totalLines=0,
            cachedCount=0,
            newlyTranslated=0,
            filesModified=0,
            checkpointPath=str(checkpoint_db_path or ""),
        )
    finally:
        if store:
            store.close()
