"""
Lossless binary .rpyc AST extractor, translator/patcher, and Arabic support injector.

Why this exists:
Ren'Py on Android loads game assets from inside the APK with `dir = None`.
In Ren'Py's `script.py`:
    elif fn.endswith(".rpy"):
        if dir is None:
            continue
So raw `.rpy` files inside `assets/x-game/` are SILENTLY IGNORED on Android!
If `.rpyc` files are deleted and replaced with `.rpy` files, Ren'Py falls back
to its empty black default screen ("Start Game / Load Game / Preferences / Quit")
and crashes when pressing Start.

This module solves the problem cleanly and losslessly:
1. Reads .rpyc v1 and v2 (both Slot 1 and Slot 2) for both Ren'Py 7.x (Py2) and 8.x (Py3).
2. Unpickles with a lossless class factory that preserves exact module/class names,
   __new__ args, __setstate__ payloads (dicts, (dict, slotstate) tuples, PyCode 4..7 tuples,
   PyExpr args, RevertableSet/List/Dict, Sentinel).
3. Extracts player-facing strings directly from AST nodes (Say, Menu, SLDisplayable,
   TranslateString, Character/config.name/gui.about in PyCode).
4. Patches translated strings directly back into BOTH Slot 2 and Slot 1, re-serializes
   with proper protocol & UTF-8 GLOBAL opcodes (fixing a bug in unrpyc's magic.SafePickler),
   verifies the output by re-unpickling, and restores original bytes if anything fails.
5. Synthesizes a valid `game/zz_arabic_support.rpyc` using the game's own `data['version']`,
   `data['key']`, and AST class metadata so Arabic fonts and RTL activate natively on Android.
"""

import collections
import hashlib
import io
import os
import pickle
import pickletools
import re
import shutil
import struct
import sys
import tempfile
import zlib
from typing import Callable, Dict, List, Optional, Set, Tuple

from . import renpy_parser, tag_protector

RPYC2_HEADER = b"RENPY RPC2"
MD5_LEN = 16


# ---------------------------------------------------------------------------
# Lossless fake class hierarchy for round-trip pickle preservation
# ---------------------------------------------------------------------------

class _LosslessMeta(type):
    pass


class _LosslessObj(object, metaclass=_LosslessMeta):
    _is_lossless_generic = True

    def __new__(cls, *args, **kwargs):
        obj = object.__new__(cls)
        obj._ll_newargs = args
        obj._ll_has_state = False
        obj._ll_state = None
        obj._ll_state_is_dict = False
        return obj

    def __getnewargs__(self):
        return getattr(self, "_ll_newargs", ())

    def __setstate__(self, state):
        self._ll_has_state = True
        self._ll_state = state
        if isinstance(state, dict):
            self._ll_state_is_dict = True
            self.__dict__.update(state)
        elif (
            isinstance(state, tuple)
            and len(state) == 2
            and (state[0] is None or isinstance(state[0], dict))
            and (state[1] is None or isinstance(state[1], dict))
        ):
            self._ll_state_is_dict = False
            if state[0]:
                self.__dict__.update(state[0])
            if state[1]:
                self.__dict__.update(state[1])
        else:
            self._ll_state_is_dict = False

    def __getstate__(self):
        if getattr(self, "_ll_has_state", False):
            state = self._ll_state
            # Sync any modified scalar attributes back into state dicts
            if isinstance(state, dict):
                out = dict(state)
                for k in out:
                    if k in self.__dict__:
                        out[k] = self.__dict__[k]
                for k, v in self.__dict__.items():
                    if not k.startswith("_ll_") and k not in out:
                        out[k] = v
                return out
            if (
                isinstance(state, tuple)
                and len(state) == 2
                and (state[0] is None or isinstance(state[0], dict))
                and (state[1] is None or isinstance(state[1], dict))
            ):
                d0 = dict(state[0]) if state[0] is not None else None
                d1 = dict(state[1]) if state[1] is not None else None
                if d0 is not None:
                    for k in d0:
                        if k in self.__dict__:
                            d0[k] = self.__dict__[k]
                if d1 is not None:
                    for k in d1:
                        if k in self.__dict__:
                            d1[k] = self.__dict__[k]
                return (d0, d1)
            return state
        return {k: v for k, v in self.__dict__.items() if not k.startswith("_ll_")}


class _LosslessPyCode(object, metaclass=_LosslessMeta):
    """Preserves Ren'Py's exact PyCode tuple state (length 4, 5, 6, or 7)."""

    def __new__(cls, *args):
        obj = object.__new__(cls)
        obj._ll_newargs = args
        obj._ll_raw_state = None
        return obj

    def __getnewargs__(self):
        return getattr(self, "_ll_newargs", ())

    def __setstate__(self, state):
        self._ll_raw_state = state
        if isinstance(state, tuple) and len(state) >= 4:
            self.source = state[1]
            self.location = state[2]
            self.mode = state[3]
            self.py = state[4] if len(state) >= 5 else None
            self.hashcode = state[5] if len(state) >= 6 else None
            self.col_offset = state[6] if len(state) >= 7 else None

    def __getstate__(self):
        raw = getattr(self, "_ll_raw_state", None)
        if isinstance(raw, tuple) and len(raw) >= 4:
            return raw
        return (
            1,
            getattr(self, "source", ""),
            getattr(self, "location", ("game/script.rpy", 1)),
            getattr(self, "mode", "exec"),
            getattr(self, "py", 3),
            getattr(self, "hashcode", None),
            getattr(self, "col_offset", 0),
        )

    def update_source(self, new_source: str):
        self.source = new_source
        self.hashcode = None
        raw = getattr(self, "_ll_raw_state", None)
        if isinstance(raw, tuple) and len(raw) >= 4:
            items = list(raw)
            items[1] = new_source
            if len(items) >= 6:
                items[5] = None  # Clear stale hashcode so Ren'Py recomputes it
            self._ll_raw_state = tuple(items)


class _LosslessPyExpr(str, metaclass=_LosslessMeta):
    """Preserves Ren'Py's PyExpr string subclass & constructor args."""

    def __new__(cls, *args):
        text = args[0] if args else ""
        self = str.__new__(cls, text)
        self._ll_newargs = args
        self.filename = args[1] if len(args) > 1 else ""
        self.linenumber = args[2] if len(args) > 2 else 1
        self.py = args[3] if len(args) > 3 else None
        self.hashcode = args[4] if len(args) > 4 else None
        self.column = args[5] if len(args) > 5 else None
        return self

    def __getnewargs__(self):
        return getattr(self, "_ll_newargs", (str(self), "", 1))

    def with_text(self, new_text: str):
        args = list(getattr(self, "_ll_newargs", (str(self), self.filename, self.linenumber)))
        args[0] = new_text
        if len(args) >= 5:
            args[4] = None  # Clear stale hashcode
        return type(self)(*args)


class _LosslessSentinel(object, metaclass=_LosslessMeta):
    def __new__(cls, *args):
        obj = object.__new__(cls)
        obj._ll_newargs = args
        obj.name = args[0] if args else ""
        return obj

    def __getnewargs__(self):
        return getattr(self, "_ll_newargs", (self.name,))


class _LosslessList(list, metaclass=_LosslessMeta):
    def __new__(cls, *args):
        return list.__new__(cls)


class _LosslessDict(dict, metaclass=_LosslessMeta):
    def __new__(cls, *args):
        return dict.__new__(cls)


class _LosslessSet(set, metaclass=_LosslessMeta):
    def __new__(cls, *args):
        return set.__new__(cls)

    def __setstate__(self, state):
        if isinstance(state, tuple) and state and isinstance(state[0], dict):
            self.update(state[0].keys())
        elif state:
            self.update(state)

    def __getstate__(self):
        return ({item: True for item in self},)

    __reduce__ = object.__reduce__
    __reduce_ex__ = object.__reduce_ex__


_SPECIAL_MAP = {
    ("renpy.ast", "PyCode"): _LosslessPyCode,
    ("renpy.ast", "PyExpr"): _LosslessPyExpr,
    ("renpy.astsupport", "PyExpr"): _LosslessPyExpr,
    ("renpy.object", "Sentinel"): _LosslessSentinel,
    ("renpy.revertable", "RevertableList"): _LosslessList,
    ("renpy.python", "RevertableList"): _LosslessList,
    ("renpy.revertable", "RevertableDict"): _LosslessDict,
    ("renpy.python", "RevertableDict"): _LosslessDict,
    ("renpy.revertable", "RevertableSet"): _LosslessSet,
    ("renpy.python", "RevertableSet"): _LosslessSet,
    ("__builtin__", "set"): set,
    ("__builtin__", "frozenset"): frozenset,
    ("builtins", "set"): set,
    ("builtins", "frozenset"): frozenset,
}


class _LosslessFactory:
    def __init__(self):
        self._cache: Dict[Tuple[str, str], type] = {}

    def get(self, module: str, name: str) -> type:
        key = (module, name)
        if key in self._cache:
            return self._cache[key]
        base = _SPECIAL_MAP.get(key)
        if base in (set, frozenset):
            self._cache[key] = base
            return base
        if base is not None:
            cls = type(name, (base,), {"__module__": module})
        else:
            cls = type(name, (_LosslessObj,), {"__module__": module})
        self._cache[key] = cls
        return cls


class _LosslessUnpickler(pickle._Unpickler):
    def __init__(self, file_obj, factory: _LosslessFactory, encoding: str = "latin1"):
        super().__init__(file_obj, fix_imports=False, encoding=encoding, errors="strict")
        self._factory = factory

    def find_class(self, module: str, name: str):
        if module == "collections" and name == "defaultdict":
            return collections.defaultdict
        if module in ("builtins", "__builtin__") and name in ("list", "dict", "tuple", "str", "int", "float", "bool", "bytes", "slice"):
            import builtins
            return getattr(builtins, name)
        if module == "__builtin__" and name == "unicode":
            return str
        if module == "__builtin__" and name == "long":
            return int
        if module == "copy_reg" and name == "_reconstructor":
            import copyreg
            return copyreg._reconstructor
        if module == "copyreg" and name == "_reconstructor":
            import copyreg
            return copyreg._reconstructor
        return self._factory.get(module, name)


class _LosslessPickler(pickle._Pickler):
    def __init__(self, file_obj, protocol: int = 2, is_py2: bool = False):
        super().__init__(file_obj, protocol=protocol, fix_imports=False)
        self._is_py2 = is_py2

    def save_global(self, obj, name=None):
        if isinstance(obj, _LosslessMeta):
            module = obj.__module__
            cls_name = name or obj.__name__
            if self.proto >= 4:
                self.save(module)
                self.save(cls_name)
                self.write(pickle.STACK_GLOBAL)
            else:
                self.write(pickle.GLOBAL + f"{module}\n{cls_name}\n".encode("utf-8"))
            self.memoize(obj)
            return
        if self._is_py2 and obj is set:
            self.write(pickle.GLOBAL + b"__builtin__\nset\n")
            self.memoize(obj)
            return
        if self._is_py2 and obj is frozenset:
            self.write(pickle.GLOBAL + b"__builtin__\nfrozenset\n")
            self.memoize(obj)
            return
        super().save_global(obj, name=name)


def _detect_proto_and_py2(buf: bytes) -> Tuple[int, bool]:
    proto = 2
    is_py2 = False
    try:
        for opcode, arg, _pos in pickletools.genops(buf):
            if opcode.code == "\x80":
                proto = int(arg)
                if proto < 2:
                    is_py2 = True
            if opcode.code in ("T", "U"):
                is_py2 = True
                break
            if proto > 2:
                break
    except Exception:
        pass
    return max(2, proto), is_py2


def _loads_lossless(buf: bytes, factory: _LosslessFactory):
    proto, is_py2 = _detect_proto_and_py2(buf)
    # Use UTF-8 for Py2 8-bit strings if present (safe fallback to latin1)
    try:
        obj = _LosslessUnpickler(io.BytesIO(buf), factory, encoding="utf-8").load()
    except UnicodeDecodeError:
        obj = _LosslessUnpickler(io.BytesIO(buf), factory, encoding="latin1").load()
    return obj, proto, is_py2


def _dumps_lossless(obj, protocol: int = 2, is_py2: bool = False) -> bytes:
    bio = io.BytesIO()
    _LosslessPickler(bio, protocol=max(2, protocol), is_py2=is_py2).dump(obj)
    return bio.getvalue()


# ---------------------------------------------------------------------------
# Binary RPYC v1 / v2 reader and writer
# ---------------------------------------------------------------------------

def _read_rpyc_raw(file_path: str) -> Tuple[bool, Dict[int, bytes], bytes]:
    """
    Returns (is_v2, slots_dict_uncompressed, trailing_md5_or_empty).
    """
    with open(file_path, "rb") as f:
        raw = f.read()

    if not raw.startswith(RPYC2_HEADER):
        return False, {1: zlib.decompress(raw)}, b""

    pos = len(RPYC2_HEADER)
    slots: Dict[int, bytes] = {}
    max_end = pos
    while pos + 12 <= len(raw):
        slot, start, length = struct.unpack_from("<III", raw, pos)
        pos += 12
        if slot == 0:
            break
        if start + length > len(raw):
            raise ValueError(f"Corrupt RPYC slot {slot} in {file_path}")
        slots[slot] = zlib.decompress(raw[start:start + length])
        if start + length > max_end:
            max_end = start + length

    trailing = raw[-MD5_LEN:] if len(raw) - max_end >= MD5_LEN else b""
    return True, slots, trailing


def _write_rpyc_raw(file_path: str, is_v2: bool, slots: Dict[int, bytes], trailing_md5: bytes = b""):
    parent = os.path.dirname(file_path) or "."
    fd, tmp_path = tempfile.mkstemp(prefix=".rpyc_tmp_", dir=parent)
    try:
        with os.fdopen(fd, "wb") as f:
            if not is_v2:
                f.write(zlib.compress(slots[1], 3))
            else:
                ordered_slots = sorted(slots.keys())
                # Header: magic + (N + 1) slot descriptors (terminated by 0,0,0)
                f.write(RPYC2_HEADER)
                for _ in range(len(ordered_slots) + 1):
                    f.write(struct.pack("<III", 0, 0, 0))

                for idx, slot in enumerate(ordered_slots):
                    f.seek(0, 2)
                    start = f.tell()
                    comp = zlib.compress(slots[slot], 3)
                    f.write(comp)
                    f.seek(len(RPYC2_HEADER) + 12 * idx, 0)
                    f.write(struct.pack("<III", slot, start, len(comp)))

                f.seek(0, 2)
                digest = trailing_md5 if len(trailing_md5) == MD5_LEN else hashlib.md5(slots[ordered_slots[0]]).digest()
                f.write(digest)
        os.replace(tmp_path, file_path)
    except Exception:
        try:
            os.remove(tmp_path)
        except OSError:
            pass
        raise


# ---------------------------------------------------------------------------
# String literal extraction & replacement inside PyExpr / PyCode snippets
# ---------------------------------------------------------------------------

_UNDERSCORE_RE = re.compile(
    r'(?<![A-Za-z0-9_])(?:__|_|p_)\(\s*(?P<quote>"|\')(?P<body>(?:\\.|(?!(?P=quote)).)*)(?P=quote)\s*(?:,|\))'
)
_BARE_STR_RE = re.compile(
    r'^\s*(?P<quote>"|\')(?P<body>(?:\\.|(?!(?P=quote)).)*)(?P=quote)\s*$'
)
_CHARACTER_PY_RE = re.compile(
    r'(?:Dynamic)?Character\(\s*(?:_\(\s*)?(?P<quote>"|\')(?P<body>(?:\\.|(?!(?P=quote)).)*)(?P=quote)'
)
_CONFIG_PY_RE = re.compile(
    r'^(?:config\.name|gui\.about|config\.version_name|build\.name)\s*=\s*(?:_\(\s*)?(?P<quote>"""|\'\'\'|"|\')(?P<body>(?:\\.|(?!(?P=quote)).)*)(?P=quote)',
    re.MULTILINE,
)


def _escape_for_quote(text: str, quote: str) -> str:
    if quote in ('"""', "'''"):
        q = quote[0]
        return text.replace(quote, "\\" + q + "\\" + q + "\\" + q)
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


def _extract_from_pyexpr(expr_text: str, translate_ui: bool) -> List[str]:
    if not translate_ui or not expr_text:
        return []
    found: List[str] = []
    for m in _UNDERSCORE_RE.finditer(expr_text):
        body = m.group("body")
        if renpy_parser.is_translatable_string(body, kind="ui"):
            found.append(body)
    if found:
        return found
    m = _BARE_STR_RE.match(expr_text)
    if m:
        body = m.group("body")
        if renpy_parser.is_translatable_string(body, kind="ui"):
            return [body]
    return []


def _patch_pyexpr(
    expr_text: str,
    translations: Dict[str, str],
    transform_fn: Optional[Callable[[str], str]],
    translate_ui: bool,
) -> Tuple[str, int]:
    if not translate_ui or not expr_text:
        return expr_text, 0
    count = 0

    def repl(m):
        nonlocal count
        body = m.group("body")
        tr = translations.get(body)
        if not tr or tr == body:
            return m.group(0)
        final = transform_fn(tr) if transform_fn else tr
        esc = _escape_for_quote(final, m.group("quote"))
        count += 1
        s = m.group(0)
        rel_start = m.start("body") - m.start(0)
        rel_end = m.end("body") - m.start(0)
        return s[:rel_start] + esc + s[rel_end:]

    new_text = _UNDERSCORE_RE.sub(repl, expr_text)
    if count > 0:
        return new_text, count

    m = _BARE_STR_RE.match(expr_text)
    if m:
        body = m.group("body")
        tr = translations.get(body)
        if tr and tr != body:
            final = transform_fn(tr) if transform_fn else tr
            esc = _escape_for_quote(final, m.group("quote"))
            return expr_text[:m.start("body")] + esc + expr_text[m.end("body"):], 1
    return expr_text, 0


def _extract_from_pycode(
    source: str,
    translate_ui: bool,
    translate_character_names: bool,
) -> List[str]:
    if not source:
        return []
    found: List[str] = []
    if translate_character_names:
        for m in _CHARACTER_PY_RE.finditer(source):
            body = m.group("body")
            if renpy_parser.is_translatable_string(body, kind="character"):
                found.append(body)
    if translate_ui:
        for m in _CONFIG_PY_RE.finditer(source):
            body = m.group("body")
            if renpy_parser.is_translatable_string(body, kind="config"):
                found.append(body)
        if "_(" in source or "__(" in source:
            for m in _UNDERSCORE_RE.finditer(source):
                body = m.group("body")
                if renpy_parser.is_translatable_string(body, kind="ui"):
                    found.append(body)
    return found


def _patch_pycode_source(
    source: str,
    translations: Dict[str, str],
    transform_fn: Optional[Callable[[str], str]],
    translate_ui: bool,
    translate_character_names: bool,
) -> Tuple[str, int]:
    if not source:
        return source, 0
    total = 0

    def make_repl():
        def repl(m):
            nonlocal total
            body = m.group("body")
            tr = translations.get(body)
            if not tr or tr == body:
                return m.group(0)
            final = transform_fn(tr) if transform_fn else tr
            esc = _escape_for_quote(final, m.group("quote"))
            total += 1
            s = m.group(0)
            rel_start = m.start("body") - m.start(0)
            rel_end = m.end("body") - m.start(0)
            return s[:rel_start] + esc + s[rel_end:]
        return repl

    out = source
    if translate_character_names and "Character(" in out:
        out = _CHARACTER_PY_RE.sub(make_repl(), out)
    if translate_ui:
        if "config." in out or "gui." in out or "build." in out:
            out = _CONFIG_PY_RE.sub(make_repl(), out)
        if "_(" in out or "__(" in out:
            out = _UNDERSCORE_RE.sub(make_repl(), out)
    return out, total


# ---------------------------------------------------------------------------
# AST Walker (supports extract and patch modes identically)
# ---------------------------------------------------------------------------

def _cls_key(obj) -> Tuple[str, str]:
    cls = type(obj)
    return (getattr(cls, "__module__", ""), getattr(cls, "__name__", ""))


_TEXT_SL_DISPLAYABLES = {
    "text", "textbutton", "label", "notify", "tooltip",
}
_UI_SL_KEYWORDS = {"tooltip", "alt", "caption"}


def _walk_ast(
    root,
    mode: str,
    translations: Optional[Dict[str, str]] = None,
    transform_fn: Optional[Callable[[str], str]] = None,
    translate_ui: bool = True,
    translate_character_names: bool = True,
) -> Tuple[List[str], int]:
    extracted: List[str] = []
    replaced = 0
    visited: Set[int] = set()

    def handle_str(text: str, kind: str) -> str:
        nonlocal replaced
        if not isinstance(text, str) or not text:
            return text
        if mode == "extract":
            if renpy_parser.is_translatable_string(text, kind=kind):
                extracted.append(text)
            return text
        tr = translations.get(text) if translations else None
        if not tr or tr == text:
            return text
        final = transform_fn(tr) if transform_fn else tr
        replaced += 1
        return final

    def visit(obj):
        nonlocal replaced
        if obj is None or isinstance(obj, (str, bytes, int, float, bool)):
            return
        oid = id(obj)
        if oid in visited:
            return
        visited.add(oid)

        if isinstance(obj, list):
            for item in obj:
                visit(item)
            return
        if isinstance(obj, tuple):
            for item in obj:
                visit(item)
            return
        if isinstance(obj, dict):
            for v in obj.values():
                visit(v)
            return
        if isinstance(obj, set):
            return

        mod, name = _cls_key(obj)

        # 1. Say / TranslateSay
        if mod == "renpy.ast" and name in ("Say", "TranslateSay"):
            what = obj.__dict__.get("what")
            if isinstance(what, str):
                new_what = handle_str(what, "dialogue")
                if new_what != what:
                    obj.what = new_what
            return

        # 2. Menu items: list of (label, condition, block)
        if mod == "renpy.ast" and name == "Menu":
            items = obj.__dict__.get("items")
            if isinstance(items, list):
                new_items = []
                changed_menu = False
                for item in items:
                    if isinstance(item, tuple) and len(item) >= 3:
                        label, cond, block = item[0], item[1], item[2]
                        if isinstance(label, str) and label:
                            new_label = handle_str(label, "menu")
                            if new_label != label:
                                item = (new_label, cond, block) + item[3:]
                                changed_menu = True
                        visit(block)
                    new_items.append(item)
                if changed_menu:
                    obj.items = new_items
            return

        # 3. TranslateString
        if mod == "renpy.ast" and name == "TranslateString":
            if translate_ui:
                new_val = obj.__dict__.get("new")
                if isinstance(new_val, str) and new_val:
                    updated = handle_str(new_val, "ui")
                    if updated != new_val:
                        obj.new = updated
            return

        # 4. PyCode (Character names, config.name, gui.about, _("..."))
        if isinstance(obj, _LosslessPyCode):
            src = getattr(obj, "source", None)
            if isinstance(src, str) and src:
                if mode == "extract":
                    extracted.extend(_extract_from_pycode(src, translate_ui, translate_character_names))
                else:
                    new_src, cnt = _patch_pycode_source(
                        src, translations or {}, transform_fn, translate_ui, translate_character_names
                    )
                    if cnt > 0:
                        obj.update_source(new_src)
                        replaced += cnt
            return

        # 5. SL2 screen displayables (text, textbutton, tooltip, alt)
        if mod == "renpy.sl2.slast" and name == "SLDisplayable":
            disp_name = str(obj.__dict__.get("name") or "").lower()
            if not disp_name:
                disp = obj.__dict__.get("displayable")
                disp_name = str(getattr(disp, "__name__", "")).lstrip("_").lower()
            if translate_ui and disp_name in _TEXT_SL_DISPLAYABLES:
                pos = obj.__dict__.get("positional")
                if isinstance(pos, list) and pos:
                    first = pos[0]
                    if isinstance(first, _LosslessPyExpr):
                        if mode == "extract":
                            extracted.extend(_extract_from_pyexpr(str(first), translate_ui))
                        else:
                            new_expr, cnt = _patch_pyexpr(str(first), translations or {}, transform_fn, translate_ui)
                            if cnt > 0:
                                pos[0] = first.with_text(new_expr)
                                replaced += cnt
            kw_list = obj.__dict__.get("keyword")
            if translate_ui and isinstance(kw_list, list):
                for idx, pair in enumerate(kw_list):
                    if isinstance(pair, tuple) and len(pair) == 2:
                        k_name, k_val = pair
                        if isinstance(k_name, str) and k_name.lower() in _UI_SL_KEYWORDS and isinstance(k_val, _LosslessPyExpr):
                            if mode == "extract":
                                extracted.extend(_extract_from_pyexpr(str(k_val), translate_ui))
                            else:
                                new_expr, cnt = _patch_pyexpr(str(k_val), translations or {}, transform_fn, translate_ui)
                                if cnt > 0:
                                    kw_list[idx] = (k_name, k_val.with_text(new_expr))
                                    replaced += cnt
            # Recurse into children screens/blocks
            for k, v in obj.__dict__.items():
                if not k.startswith("_ll_") and k not in ("positional", "keyword", "displayable"):
                    visit(v)
            return

        # 6. Generic node — recurse into child attributes safely
        if isinstance(obj, _LosslessObj):
            for k, v in obj.__dict__.items():
                if k.startswith("_ll_") or k in ("next", "statement_start", "filename", "name", "identifier"):
                    continue
                visit(v)

    # Walk top-level statements iteratively to avoid stack overflow on huge scripts
    if isinstance(root, list):
        for stmt in root:
            visit(stmt)
    else:
        visit(root)

    return extracted, replaced


# ---------------------------------------------------------------------------
# Public API
# ---------------------------------------------------------------------------

def find_rpyc_files(game_dir: str) -> List[Tuple[str, str]]:
    """Find all .rpyc/.rpymc files in game_dir (skipping cache/saves/backup/zz_arabic_support)."""
    results: List[Tuple[str, str]] = []
    for root, dirs, files in os.walk(game_dir):
        dirs[:] = [
            d for d in sorted(dirs)
            if d.lower() not in ("cache", "saves", "__pycache__", ".rentool_backup")
            and not (os.path.basename(root).lower() == "tl" and d.lower() == "arabic")
        ]
        for fname in sorted(files):
            fl = fname.lower()
            if not fl.endswith(".rpyc") and not fl.endswith(".rpymc"):
                continue
            if fl in ("zz_arabic_support.rpyc", "00_arabic_support.rpyc"):
                continue
            full_path = os.path.join(root, fname)
            rel_path = os.path.relpath(full_path, game_dir).replace(os.sep, "/")
            results.append((full_path, rel_path))
    return results


def extract_from_rpyc(
    file_path: str,
    translate_ui: bool = True,
    translate_character_names: bool = True,
) -> List[str]:
    """Extract unique-order translatable strings directly from a compiled .rpyc file."""
    is_v2, slots, _ = _read_rpyc_raw(file_path)
    primary_slot = 2 if 2 in slots else 1
    if primary_slot not in slots:
        return []
    factory = _LosslessFactory()
    loaded, _proto, _is_py2 = _loads_lossless(slots[primary_slot], factory)
    if not isinstance(loaded, tuple) or len(loaded) != 2:
        return []
    _data, stmts = loaded
    strings, _ = _walk_ast(
        stmts,
        mode="extract",
        translate_ui=translate_ui,
        translate_character_names=translate_character_names,
    )
    return strings


def patch_rpyc_file(
    file_path: str,
    translations: Dict[str, str],
    transform_fn: Optional[Callable[[str], str]] = None,
    translate_ui: bool = True,
    translate_character_names: bool = True,
) -> int:
    """
    Patch translated strings into BOTH Slot 2 and Slot 1 of an .rpyc file.
    Verifies the patched output by re-unpickling before atomically replacing.
    Restores / preserves the original file untouched on any error.
    Returns number of string replacements applied in the primary slot.
    """
    if not translations:
        return 0
    with open(file_path, "rb") as f:
        original_bytes = f.read()

    is_v2, slots, trailing_md5 = _read_rpyc_raw(file_path)
    primary_slot = 2 if 2 in slots else 1
    new_slots: Dict[int, bytes] = dict(slots)
    primary_replaced = 0
    any_replaced = False

    for slot in sorted(slots.keys()):
        if slot not in (1, 2):
            continue
        factory = _LosslessFactory()
        loaded, proto, is_py2 = _loads_lossless(slots[slot], factory)
        if not isinstance(loaded, tuple) or len(loaded) != 2:
            continue
        data, stmts = loaded
        _, cnt = _walk_ast(
            stmts,
            mode="patch",
            translations=translations,
            transform_fn=transform_fn,
            translate_ui=translate_ui,
            translate_character_names=translate_character_names,
        )
        if cnt > 0:
            rebuilt = _dumps_lossless((data, stmts), protocol=proto, is_py2=is_py2)
            # Round-trip verify BEFORE accepting the patched slot
            verify_factory = _LosslessFactory()
            v_loaded, _, _ = _loads_lossless(rebuilt, verify_factory)
            if not isinstance(v_loaded, tuple) or len(v_loaded) != 2:
                raise ValueError(f"Verification failed for slot {slot} of {file_path}")
            v_data, _ = v_loaded
            if isinstance(data, dict) and isinstance(v_data, dict):
                if v_data.get("version") != data.get("version") or v_data.get("key") != data.get("key"):
                    raise ValueError(f"Header metadata mismatch after patching {file_path}")
            new_slots[slot] = rebuilt
            any_replaced = True
            if slot == primary_slot:
                primary_replaced = cnt

    if not any_replaced:
        return 0

    try:
        _write_rpyc_raw(file_path, is_v2=is_v2, slots=new_slots, trailing_md5=trailing_md5)
        # Re-read final file to ensure container integrity
        _read_rpyc_raw(file_path)
    except Exception:
        with open(file_path, "wb") as f:
            f.write(original_bytes)
        raise

    return primary_replaced


def _make_pycode_node(pycode_cls, source: str, filename: str, lineno: int, template_len: int, py_ver: int):
    pc = pycode_cls.__new__(pycode_cls)
    if template_len == 4:
        pc.__setstate__((1, source, (filename, lineno), "exec"))
    elif template_len == 5:
        pc.__setstate__((1, source, (filename, lineno), "exec", py_ver))
    elif template_len == 6:
        pc.__setstate__((1, source, (filename, lineno), "exec", py_ver, None))
    else:
        pc.__setstate__((1, source, (filename, lineno), "exec", py_ver, None, 0))
    return pc


def _find_sample_pycode_info(stmts) -> Tuple[int, int]:
    """Return (tuple_length, py_version) from any existing PyCode in stmts."""
    found = [None]
    visited: Set[int] = set()

    def scan(obj):
        if found[0] is not None or obj is None or isinstance(obj, (str, bytes, int, float, bool)):
            return
        oid = id(obj)
        if oid in visited:
            return
        visited.add(oid)
        if isinstance(obj, _LosslessPyCode):
            raw = getattr(obj, "_ll_raw_state", None)
            if isinstance(raw, tuple) and len(raw) >= 4:
                py_v = raw[4] if len(raw) >= 5 and isinstance(raw[4], int) else 3
                found[0] = (len(raw), py_v)
            return
        if isinstance(obj, (list, tuple)):
            for x in obj:
                scan(x)
        elif isinstance(obj, dict):
            for v in obj.values():
                scan(v)
        elif isinstance(obj, _LosslessObj):
            for k, v in obj.__dict__.items():
                if not k.startswith("_ll_") and k != "next":
                    scan(v)

    scan(stmts)
    return found[0] or (7, 3)


def synthesize_arabic_support_rpyc(
    game_dir: str,
    init_neg_code: str,
    init_pos_code: str,
    output_filename: str = "zz_arabic_support.rpyc",
) -> Tuple[bool, str]:
    """
    Create a valid compiled `game/zz_arabic_support.rpyc` matching the target game's
    exact Ren'Py script_version, key, pickle protocol, and PyCode tuple format.
    """
    rpyc_files = find_rpyc_files(game_dir)
    if not rpyc_files:
        return False, "No template .rpyc found in game directory"

    # Prefer core small files for template metadata
    preferred = ["options.rpyc", "gui.rpyc", "screens.rpyc", "script.rpyc"]
    rpyc_files.sort(key=lambda item: (
        preferred.index(item[1].lower()) if item[1].lower() in preferred else len(preferred),
        item[1],
    ))

    template_path = rpyc_files[0][0]
    is_v2, slots, _ = _read_rpyc_raw(template_path)
    slot_key = 2 if 2 in slots else 1
    factory = _LosslessFactory()
    loaded, proto, is_py2 = _loads_lossless(slots[slot_key], factory)
    if not isinstance(loaded, tuple) or len(loaded) != 2:
        return False, "Template .rpyc could not be decoded"

    tpl_data, tpl_stmts = loaded
    if not isinstance(tpl_data, dict):
        return False, "Template .rpyc metadata is not a dict"

    pycode_len, py_ver = _find_sample_pycode_info(tpl_stmts)
    if is_py2:
        py_ver = 2

    init_cls = factory.get("renpy.ast", "Init")
    python_cls = factory.get("renpy.ast", "Python")
    pycode_cls = factory.get("renpy.ast", "PyCode")
    virtual_fn = "game/zz_arabic_support.rpy"

    def build_init_node(priority: int, code_text: str, serial: int):
        pc = _make_pycode_node(pycode_cls, code_text, virtual_fn, serial * 10 + 1, pycode_len, py_ver)
        py_node = python_cls.__new__(python_cls)
        py_node.__setstate__({
            "filename": virtual_fn,
            "linenumber": serial * 10 + 1,
            "name": (virtual_fn, 1790000000, serial * 2),
            "next": None,
            "code": pc,
            "store": "store",
            "hide": False,
        })
        init_node = init_cls.__new__(init_cls)
        init_node.__setstate__({
            "filename": virtual_fn,
            "linenumber": serial * 10,
            "name": (virtual_fn, 1790000000, serial * 2 + 1),
            "next": None,
            "priority": priority,
            "block": [py_node],
        })
        return init_node

    stmts = [
        build_init_node(-100, init_neg_code, 1),
        build_init_node(999, init_pos_code, 2),
    ]

    data = {
        "version": tpl_data.get("version"),
        "key": tpl_data.get("key", "unlocked"),
    }
    if "deferred_parse_errors" in tpl_data:
        data["deferred_parse_errors"] = collections.defaultdict(list)
    if "expressions" in tpl_data:
        data["expressions"] = []

    blob = _dumps_lossless((data, stmts), protocol=proto, is_py2=is_py2)
    # Self-verify immediately
    v_factory = _LosslessFactory()
    v_loaded, _, _ = _loads_lossless(blob, v_factory)
    if not isinstance(v_loaded, tuple) or len(v_loaded) != 2:
        return False, "Synthesized Arabic support .rpyc failed verification"

    out_path = os.path.join(game_dir, output_filename)
    out_slots = {1: blob, 2: blob} if is_v2 else {1: blob}
    _write_rpyc_raw(out_path, is_v2=is_v2, slots=out_slots)
    _read_rpyc_raw(out_path)
    return True, out_path
