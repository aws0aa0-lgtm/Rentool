"""
Zero-dependency AI translator for Ren'Py Arabic localization.

Supports:
- Google Gemini API (official `x-goog-api-key` header + strict `responseSchema`)
- OpenAI-compatible APIs (OpenRouter, OpenAI, Groq, DeepSeek, or custom Base URL)
- Auto-detection of provider from API key prefix (`AIza` -> Gemini, `sk-or-` -> OpenRouter,
  `gsk_` -> Groq, `sk-` -> OpenAI)
- Aggressive API key sanitization (strips BiDi marks, zero-width chars, BOM, whitespace,
  quotes, and accidental `KEY=` / `Bearer ` prefixes commonly introduced on Arabic Android keyboards)
- Multi-stage fault-tolerant JSON parsing, object-by-object salvage, recursive batch
  splitting, and plain-text single-line fallback so malformed model output never aborts
  an entire APK localization.
"""

import json
import re
import ssl
import time
import unicodedata
import urllib.error
import urllib.request
from typing import Callable, Dict, List, Optional, Tuple

from . import tag_protector

GEMINI_API_BASE = "https://generativelanguage.googleapis.com/v1beta/models"
OPENAI_API_BASE = "https://api.openai.com/v1"
OPENROUTER_API_BASE = "https://openrouter.ai/api/v1"
GROQ_API_BASE = "https://api.groq.com/openai/v1"
DEEPSEEK_API_BASE = "https://api.deepseek.com/v1"

DEFAULT_MODEL = "gemini-2.5-flash"

_SYSTEM_PROMPT_TEMPLATE = """You are an expert Arabic visual novel and video game localizer.
Translate the given JSON array of game script entries from their original language into natural, fluent, expressive Modern Standard Arabic (الفصحى السلسة المناسبة لألعاب القصة).

STRICT RULES:
1. Return ONLY a valid JSON array with the exact same length and the exact same "id" values:
   [{{"id": 0, "ar": "translated text"}}, ...]
2. NEVER translate, modify, reorder-break, duplicate, or remove placeholder tokens matching @@P0@@, @@P1@@, @@P2@@, etc. Every single token present in an item's "src" MUST appear EXACTLY ONCE in its "ar".
3. Preserve dialogue tone, emotion, punctuation, and brevity appropriate for visual novel textboxes.
4. Keep character names consistent according to the glossary below (if provided).
5. Escape any double quotes inside translated strings as \\" and do NOT include markdown fences or extra text.
{glossary_section}"""

_SINGLE_LINE_SYSTEM_TEMPLATE = """You are an expert Arabic visual novel and video game localizer.
Translate the user's single game dialogue line into natural, fluent Modern Standard Arabic.
Return ONLY the Arabic translation text — no JSON, no quotes around the whole line, no explanations, no markdown.
NEVER modify, translate, duplicate, or remove placeholder tokens matching @@P0@@, @@P1@@, @@P2@@, etc.
{glossary_section}"""

_GEMINI_RESPONSE_SCHEMA = {
    "type": "ARRAY",
    "items": {
        "type": "OBJECT",
        "properties": {
            "id": {"type": "INTEGER"},
            "ar": {"type": "STRING"},
        },
        "required": ["id", "ar"],
    },
}

_TRAILING_COMMA_RE = re.compile(r",\s*([\]}])")
_SALVAGE_PAIR_RE = re.compile(
    r'\{\s*"id"\s*:\s*(\d+)\s*,\s*"ar"\s*:\s*"((?:\\.|[^"\\])*)"\s*,?\s*\}',
    re.DOTALL,
)
_SALVAGE_PAIR_REV_RE = re.compile(
    r'\{\s*"ar"\s*:\s*"((?:\\.|[^"\\])*)"\s*,\s*"id"\s*:\s*(\d+)\s*,?\s*\}',
    re.DOTALL,
)
_SALVAGE_KEY_VAL_RE = re.compile(
    r'"id"\s*:\s*(\d+)\s*,\s*"ar"\s*:\s*"((?:\\.|[^"\\])*)"',
    re.DOTALL,
)


class GeminiError(Exception):
    """Raised when AI API returns a non-retryable or exhausted error."""


def sanitize_api_key(raw_key: str) -> Tuple[str, int]:
    """
    Strip whitespace, invisible Unicode BiDi/format marks (LRM/RLM/ZWSP/BOM),
    control characters, surrounding quotes, and accidental prefixes like
    'GEMINI_API_KEY=' or 'Bearer '.
    """
    if not raw_key:
        return "", 0
    s = str(raw_key)
    removed = 0
    cleaned_chars = []
    for ch in s:
        cat = unicodedata.category(ch)
        if cat in ("Cf", "Cc", "Zs", "Zl", "Zp") or ch.isspace():
            removed += 1
            continue
        cleaned_chars.append(ch)
    cleaned = "".join(cleaned_chars)

    while len(cleaned) >= 2 and cleaned[0] in ("'", '"', "`") and cleaned[-1] == cleaned[0]:
        cleaned = cleaned[1:-1]
        removed += 2

    for prefix in ("Bearer", "GEMINI_API_KEY=", "GOOGLE_API_KEY=", "OPENAI_API_KEY=", "API_KEY=", "KEY="):
        if cleaned.startswith(prefix):
            cleaned = cleaned[len(prefix):]
            removed += len(prefix)
            break

    cleaned = cleaned.strip("'\"`")
    ascii_only = "".join(ch for ch in cleaned if 33 <= ord(ch) <= 126)
    removed += len(cleaned) - len(ascii_only)
    return ascii_only, removed


def mask_key_info(key: str) -> str:
    """Safely summarize key prefix/length without exposing the secret."""
    if not key:
        return "empty"
    if len(key) <= 10:
        return f"len={len(key)}"
    return f"{key[:4]}...{key[-3:]} ({len(key)} chars)"


def detect_provider(api_key: str, provider_pref: str = "auto", custom_base_url: str = "") -> Tuple[str, str]:
    """Determine (provider_kind, base_url). provider_kind is 'gemini' or 'openai'."""
    pref = (provider_pref or "auto").strip().lower()
    custom = (custom_base_url or "").strip().rstrip("/")

    if custom:
        if "generativelanguage.googleapis.com" in custom.lower():
            return "gemini", custom
        return "openai", custom

    if pref == "gemini":
        return "gemini", GEMINI_API_BASE
    if pref == "openrouter":
        return "openai", OPENROUTER_API_BASE
    if pref == "openai":
        return "openai", OPENAI_API_BASE
    if pref == "groq":
        return "openai", GROQ_API_BASE
    if pref == "deepseek":
        return "openai", DEEPSEEK_API_BASE

    if api_key.startswith("sk-or-"):
        return "openai", OPENROUTER_API_BASE
    if api_key.startswith("gsk_"):
        return "openai", GROQ_API_BASE
    if api_key.startswith("sk-"):
        return "openai", OPENAI_API_BASE
    return "gemini", GEMINI_API_BASE


def _normalize_model_for_provider(model: str, provider_kind: str, base_url: str) -> str:
    m = (model or "").strip()
    if m.startswith("models/"):
        m = m[len("models/"):]
    if provider_kind == "gemini":
        return m or DEFAULT_MODEL
    if not m or m.startswith("gemini-"):
        if "openrouter.ai" in base_url:
            return "google/gemini-2.5-flash"
        if "groq.com" in base_url:
            return "llama-3.3-70b-versatile"
        if "deepseek.com" in base_url:
            return "deepseek-chat"
        return "gpt-4o-mini"
    return m


def _format_http_error(code: int, raw_body: str, provider_label: str, key: str, hidden_removed: int) -> str:
    """Format a concise, LTR-friendly diagnostic error message."""
    reason = ""
    msg = ""
    try:
        data = json.loads(raw_body)
        err = data.get("error", {}) if isinstance(data, dict) else {}
        if isinstance(err, dict):
            msg = str(err.get("message", "")).strip()
            details = err.get("details") or []
            for d in details:
                if isinstance(d, dict) and d.get("reason"):
                    reason = str(d["reason"])
                    break
    except Exception:
        msg = raw_body.strip().replace("\n", " ")[:220]

    parts = [f"{provider_label} HTTP {code}"]
    if reason:
        parts.append(f"[{reason}]")
    if msg:
        parts.append(msg)
    parts.append(f"(key={mask_key_info(key)}, cleaned={hidden_removed})")
    return " ".join(parts)


def _build_ssl_context() -> ssl.SSLContext:
    try:
        import certifi
        return ssl.create_default_context(cafile=certifi.where())
    except Exception:
        return ssl.create_default_context()


def _parse_glossary(glossary_text: str) -> str:
    if not glossary_text or not glossary_text.strip():
        return ""
    lines = []
    for raw in glossary_text.splitlines():
        line = raw.strip()
        if not line or line.startswith("#"):
            continue
        if "=" in line:
            src, tgt = line.split("=", 1)
            src, tgt = src.strip(), tgt.strip()
            if src and tgt:
                lines.append(f"- {src} -> {tgt}")
        elif ":" in line:
            src, tgt = line.split(":", 1)
            src, tgt = src.strip(), tgt.strip()
            if src and tgt:
                lines.append(f"- {src} -> {tgt}")
    if not lines:
        return ""
    return "\nGLOSSARY (use these exact Arabic equivalents):\n" + "\n".join(lines)


def _unwrap_list_from_parsed(data) -> Optional[List[Dict]]:
    """Return list of dicts if parsed JSON is an array or a dict wrapping an array."""
    if isinstance(data, list):
        return data
    if isinstance(data, dict):
        # Single object {"id": 0, "ar": "..."}
        if "id" in data and "ar" in data:
            return [data]
        for key in ("translations", "items", "results", "data", "entries", "lines"):
            val = data.get(key)
            if isinstance(val, list):
                return val
        for val in data.values():
            if isinstance(val, list) and val and isinstance(val[0], dict):
                return val
    return None


def _decode_json_string_body(raw_body: str) -> str:
    """Safely unescape a JSON string body captured by salvage regex."""
    try:
        return json.loads(f'"{raw_body}"', strict=False)
    except Exception:
        return raw_body.replace('\\"', '"').replace("\\n", "\n").replace("\\t", "\t").replace("\\\\", "\\")


def _salvage_entries(text: str) -> List[Dict]:
    """Extract any valid {id, ar} entries even from truncated or partially broken JSON."""
    found: Dict[int, str] = {}
    for m in _SALVAGE_PAIR_RE.finditer(text):
        found[int(m.group(1))] = _decode_json_string_body(m.group(2))
    for m in _SALVAGE_PAIR_REV_RE.finditer(text):
        eid = int(m.group(2))
        if eid not in found:
            found[eid] = _decode_json_string_body(m.group(1))
    if not found:
        for m in _SALVAGE_KEY_VAL_RE.finditer(text):
            eid = int(m.group(1))
            if eid not in found:
                found[eid] = _decode_json_string_body(m.group(2))
    return [{"id": k, "ar": v} for k, v in sorted(found.items())]


def _extract_json_array(raw_text: str) -> List[Dict]:
    """
    Fault-tolerant JSON array parser:
    1. Strip markdown fences and parse strictly.
    2. Fix trailing commas / raw control chars and parse with strict=False.
    3. Unwrap envelope dicts like {"translations": [...]}.
    4. Salvage individual {"id": N, "ar": "..."} items from truncated/malformed output.
    """
    text = (raw_text or "").strip().lstrip("\ufeff")
    if text.startswith("```"):
        text = re.sub(r"^```(?:json)?\s*", "", text, flags=re.IGNORECASE)
        text = re.sub(r"\s*```$", "", text)
        text = text.strip()

    # Stage 1: Direct parse
    for strict_mode in (True, False):
        try:
            data = json.loads(text, strict=strict_mode)
            unwrapped = _unwrap_list_from_parsed(data)
            if unwrapped is not None:
                return unwrapped
        except json.JSONDecodeError:
            pass

    # Stage 2: Extract outermost [...] or {...} and strip trailing commas
    for open_ch, close_ch in (("[", "]"), ("{", "}")):
        start = text.find(open_ch)
        end = text.rfind(close_ch)
        if start != -1 and end > start:
            snippet = _TRAILING_COMMA_RE.sub(r"\1", text[start:end + 1])
            try:
                data = json.loads(snippet, strict=False)
                unwrapped = _unwrap_list_from_parsed(data)
                if unwrapped is not None:
                    return unwrapped
            except json.JSONDecodeError:
                pass

    # Stage 3: Salvage any valid entries from truncated/malformed JSON
    salvaged = _salvage_entries(text)
    if salvaged:
        return salvaged

    preview = text.replace("\n", " ")[:120]
    raise ValueError(f"Model returned invalid JSON (preview: {preview})")


class GeminiTranslator:
    def __init__(
        self,
        api_key: str,
        model: str = DEFAULT_MODEL,
        glossary: str = "",
        max_retries: int = 4,
        request_delay_ms: int = 350,
        timeout_sec: int = 90,
        api_base: str = "",
        provider: str = "auto",
    ):
        cleaned_key, hidden_removed = sanitize_api_key(api_key)
        if not cleaned_key:
            raise GeminiError("API key is empty or contained only invalid/hidden characters")
        self.api_key = cleaned_key
        self._hidden_removed = hidden_removed
        self.provider_kind, self.api_base = detect_provider(
            cleaned_key,
            provider_pref=provider,
            custom_base_url=api_base,
        )
        self.model = _normalize_model_for_provider(model, self.provider_kind, self.api_base)
        self.glossary = glossary or ""
        self.max_retries = max(1, int(max_retries))
        self.request_delay_sec = max(0.0, float(request_delay_ms) / 1000.0)
        self.timeout_sec = max(15, int(timeout_sec))
        self._ssl_ctx = _build_ssl_context()
        self._last_request_time = 0.0
        self._use_response_schema = True

    def _build_system_prompt(self) -> str:
        return _SYSTEM_PROMPT_TEMPLATE.format(
            glossary_section=_parse_glossary(self.glossary)
        )

    def _build_single_system_prompt(self) -> str:
        return _SINGLE_LINE_SYSTEM_TEMPLATE.format(
            glossary_section=_parse_glossary(self.glossary)
        )

    def _rate_limit_wait(self) -> None:
        if self.request_delay_sec <= 0:
            return
        elapsed = time.time() - self._last_request_time
        if elapsed < self.request_delay_sec:
            time.sleep(self.request_delay_sec - elapsed)

    def _build_request(
        self,
        user_prompt: str,
        json_mode: bool = True,
        system_override: Optional[str] = None,
    ) -> Tuple[str, bytes, Dict[str, str], str]:
        system_prompt = system_override if system_override is not None else self._build_system_prompt()
        if self.provider_kind == "gemini":
            base = self.api_base.rstrip("/")
            if not base.endswith("/models"):
                base = base + "/models"
            url = f"{base}/{self.model}:generateContent"
            gen_cfg: Dict = {"temperature": 0.2}
            if json_mode:
                gen_cfg["responseMimeType"] = "application/json"
                if self._use_response_schema:
                    gen_cfg["responseSchema"] = _GEMINI_RESPONSE_SCHEMA
            body = {
                "systemInstruction": {"parts": [{"text": system_prompt}]},
                "contents": [{"role": "user", "parts": [{"text": user_prompt}]}],
                "generationConfig": gen_cfg,
            }
            headers = {
                "Content-Type": "application/json; charset=utf-8",
                "x-goog-api-key": self.api_key,
                "User-Agent": "Rentool-ArabicLocalizer/2.2",
            }
            label = "Gemini"
        else:
            base = self.api_base.rstrip("/")
            url = base if base.endswith("/chat/completions") else f"{base}/chat/completions"
            body = {
                "model": self.model,
                "temperature": 0.2,
                "messages": [
                    {"role": "system", "content": system_prompt},
                    {"role": "user", "content": user_prompt},
                ],
            }
            headers = {
                "Content-Type": "application/json; charset=utf-8",
                "Authorization": f"Bearer {self.api_key}",
                "User-Agent": "Rentool-ArabicLocalizer/2.2",
            }
            label = "OpenAI-API"
        return url, json.dumps(body, ensure_ascii=False).encode("utf-8"), headers, label

    def _parse_response(self, raw: str) -> str:
        parsed = json.loads(raw)
        if self.provider_kind == "gemini":
            candidates = parsed.get("candidates") or []
            if not candidates:
                block_reason = parsed.get("promptFeedback", {}).get("blockReason", "")
                raise GeminiError(f"Empty Gemini response (blockReason={block_reason or 'unknown'})")
            parts = candidates[0].get("content", {}).get("parts") or []
            text_parts = [
                p.get("text", "")
                for p in parts
                if isinstance(p, dict) and not p.get("thought", False) and isinstance(p.get("text"), str)
            ]
            if not text_parts:
                text_parts = [p.get("text", "") for p in parts if isinstance(p, dict) and isinstance(p.get("text"), str)]
            text = "".join(text_parts)
            if not text.strip():
                raise GeminiError("Gemini returned empty text part")
            return text
        else:
            choices = parsed.get("choices") or []
            if not choices:
                raise GeminiError("Empty response from API")
            msg = choices[0].get("message", {})
            text = msg.get("content", "")
            if not isinstance(text, str) or not text.strip():
                raise GeminiError("API returned empty content")
            return text

    def _send_prompt(
        self,
        user_prompt: str,
        json_mode: bool = True,
        system_override: Optional[str] = None,
    ) -> str:
        last_err: Optional[Exception] = None
        for attempt in range(self.max_retries):
            url, data, headers, label = self._build_request(
                user_prompt,
                json_mode=json_mode,
                system_override=system_override,
            )
            self._rate_limit_wait()
            req = urllib.request.Request(url, data=data, headers=headers, method="POST")
            try:
                self._last_request_time = time.time()
                with urllib.request.urlopen(req, timeout=self.timeout_sec, context=self._ssl_ctx) as resp:
                    raw = resp.read().decode("utf-8")
                return self._parse_response(raw)

            except urllib.error.HTTPError as e:
                err_body = ""
                try:
                    err_body = e.read().decode("utf-8", errors="replace")[:600]
                except Exception:
                    pass
                # Auto-fallback if a model doesn't support responseSchema
                if (
                    e.code == 400
                    and self.provider_kind == "gemini"
                    and json_mode
                    and self._use_response_schema
                    and "responseSchema" in err_body
                ):
                    self._use_response_schema = False
                    continue

                formatted = _format_http_error(e.code, err_body, label, self.api_key, self._hidden_removed)
                if e.code in (400, 401, 403, 404):
                    raise GeminiError(formatted) from e
                last_err = GeminiError(formatted)
                if attempt + 1 < self.max_retries:
                    time.sleep(min(30.0, (2 ** attempt) * 1.5))

            except (urllib.error.URLError, TimeoutError, OSError, json.JSONDecodeError) as e:
                last_err = GeminiError(f"Network error: {e}")
                if attempt + 1 < self.max_retries:
                    time.sleep(min(20.0, (2 ** attempt) * 1.2))

        raise last_err or GeminiError("API request failed after retries")

    def _call_api(self, items: List[Dict], strict_hint: str = "") -> str:
        user_payload = json.dumps(items, ensure_ascii=False)
        user_prompt = f"{strict_hint}\n\n{user_payload}" if strict_hint else user_payload
        return self._send_prompt(user_prompt, json_mode=True)

    def _translate_single_plain_text(self, src: str, prot: str, tok_map: Dict[str, str]) -> str:
        """Fallback for a single line using plain-text output (no JSON parsing at all!)."""
        try:
            tok_list = ", ".join(tok_map.keys())
            prompt = (
                f"Preserve these exact tokens once each: {tok_list}\n\nText:\n{prot}"
                if tok_list
                else prot
            )
            raw = self._send_prompt(
                prompt,
                json_mode=False,
                system_override=self._build_single_system_prompt(),
            ).strip()
            # Strip stray surrounding quotes if model added them
            if len(raw) >= 2 and raw[0] in ('"', "'") and raw[-1] == raw[0] and not src.startswith(raw[0]):
                raw = raw[1:-1].strip()
            if raw:
                ok, _ = tag_protector.validate_tokens(raw, tok_map)
                if ok:
                    return tag_protector.restore(raw, tok_map)
        except GeminiError:
            raise
        except Exception:
            pass
        return src

    def test_connection(self) -> Tuple[bool, str]:
        """Perform a lightweight API call to verify API key, provider & model."""
        try:
            raw = self._call_api([{"id": 0, "src": "Hello, world!"}])
            try:
                arr = _extract_json_array(raw)
                if arr and isinstance(arr[0], dict) and arr[0].get("ar"):
                    return True, f"Connected [{self.provider_kind}] {self.model}: {arr[0]['ar']}"
            except Exception:
                # Fallback plain-text check if model returned non-JSON prose
                txt = self._translate_single_plain_text("Hello, world!", "Hello, world!", {})
                if txt and txt != "Hello, world!":
                    return True, f"Connected [{self.provider_kind}] {self.model}: {txt}"
            return True, f"Connected [{self.provider_kind}] {self.model}"
        except Exception as e:
            return False, str(e)

    def translate_batch(
        self,
        sources: List[str],
        should_cancel: Optional[Callable[[], bool]] = None,
    ) -> Dict[str, str]:
        """
        Translate a batch of unique source strings with tag/variable protection,
        JSON salvage, recursive batch splitting, and plain-text single-line fallback.
        """
        if not sources:
            return {}
        if should_cancel and should_cancel():
            return {}

        protected_items = []
        token_maps: List[Dict[str, str]] = []
        for idx, src in enumerate(sources):
            prot, tok_map = tag_protector.protect(src)
            protected_items.append({"id": idx, "src": prot})
            token_maps.append(tok_map)

        # Try JSON batch call (plus one strict retry)
        arr: Optional[List[Dict]] = None
        try:
            raw = self._call_api(protected_items)
            arr = _extract_json_array(raw)
        except GeminiError as e:
            # Non-retryable auth/quota/key error should surface immediately
            if any(code in str(e) for code in ("HTTP 401", "HTTP 403", "HTTP 404", "API_KEY_INVALID")):
                raise
            # Content-filter or weird batch failure -> split batch!
            arr = None
        except Exception:
            try:
                raw = self._call_api(
                    protected_items,
                    strict_hint='IMPORTANT: Return ONLY a raw JSON array like [{"id":0,"ar":"..."}]',
                )
                arr = _extract_json_array(raw)
            except GeminiError as e:
                if any(code in str(e) for code in ("HTTP 401", "HTTP 403", "HTTP 404", "API_KEY_INVALID")):
                    raise
                arr = None
            except Exception:
                arr = None

        # If JSON batch completely failed, recursively split or fall back to plain text!
        if arr is None:
            if len(sources) == 1:
                src = sources[0]
                return {src: self._translate_single_plain_text(src, protected_items[0]["src"], token_maps[0])}
            mid = len(sources) // 2
            left = self.translate_batch(sources[:mid], should_cancel=should_cancel)
            right = self.translate_batch(sources[mid:], should_cancel=should_cancel)
            left.update(right)
            return left

        by_id: Dict[int, str] = {}
        for entry in arr:
            if not isinstance(entry, dict):
                continue
            eid = entry.get("id")
            ar_val = entry.get("ar")
            if isinstance(eid, int) and isinstance(ar_val, str) and ar_val.strip():
                by_id[eid] = ar_val

        results: Dict[str, str] = {}
        failed_indices: List[int] = []

        for idx, src in enumerate(sources):
            ar_prot = by_id.get(idx)
            if ar_prot is None:
                failed_indices.append(idx)
                continue
            ok, _reason = tag_protector.validate_tokens(ar_prot, token_maps[idx])
            if not ok:
                failed_indices.append(idx)
                continue
            results[src] = tag_protector.restore(ar_prot, token_maps[idx])

        # Retry missing/damaged lines individually using plain-text mode (never fails JSON!)
        for idx in failed_indices:
            if should_cancel and should_cancel():
                break
            src = sources[idx]
            results[src] = self._translate_single_plain_text(src, protected_items[idx]["src"], token_maps[idx])

        return results
