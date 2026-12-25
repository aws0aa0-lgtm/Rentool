"""
Zero-dependency AI translator for Ren'Py Arabic localization.

Supports:
- Google Gemini API (official `x-goog-api-key` header)
- OpenAI-compatible APIs (OpenRouter, OpenAI, Groq, DeepSeek, or custom Base URL)
- Auto-detection of provider from API key prefix (`AIza` -> Gemini, `sk-or-` -> OpenRouter,
  `gsk_` -> Groq, `sk-` -> OpenAI)
- Aggressive API key sanitization (strips BiDi marks, zero-width chars, BOM, whitespace,
  quotes, and accidental `KEY=` / `Bearer ` prefixes commonly introduced on Arabic Android keyboards)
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
5. Do NOT add markdown fences, explanations, notes, or extra keys.
{glossary_section}"""


class GeminiError(Exception):
    """Raised when AI API returns a non-retryable or exhausted error."""


def sanitize_api_key(raw_key: str) -> Tuple[str, int]:
    """
    Strip whitespace, invisible Unicode BiDi/format marks (LRM/RLM/ZWSP/BOM),
    control characters, surrounding quotes, and accidental prefixes like
    'GEMINI_API_KEY=' or 'Bearer '.

    Returns:
        (cleaned_key, removed_hidden_count)
    """
    if not raw_key:
        return "", 0
    s = str(raw_key)
    removed = 0
    # Strip invisible format/control/BiDi characters and all whitespace
    cleaned_chars = []
    for ch in s:
        cat = unicodedata.category(ch)
        if cat in ("Cf", "Cc", "Zs", "Zl", "Zp") or ch.isspace():
            removed += 1
            continue
        cleaned_chars.append(ch)
    cleaned = "".join(cleaned_chars)

    # Strip surrounding quotes / backticks
    while len(cleaned) >= 2 and cleaned[0] in ("'", '"', "`") and cleaned[-1] == cleaned[0]:
        cleaned = cleaned[1:-1]
        removed += 2

    # Strip accidental prefixes like Bearer / GEMINI_API_KEY= / API_KEY:
    for prefix in ("Bearer", "GEMINI_API_KEY=", "GOOGLE_API_KEY=", "OPENAI_API_KEY=", "API_KEY=", "KEY="):
        if cleaned.startswith(prefix):
            cleaned = cleaned[len(prefix):]
            removed += len(prefix)
            break

    # Strip stray leading/trailing quotes again if prefix had them
    cleaned = cleaned.strip("'\"`")
    # Remove any non-ASCII stray glyphs inside API keys (API keys are strictly printable ASCII)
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
    """
    Determine (provider_kind, base_url).
    provider_kind is either 'gemini' or 'openai'.
    """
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

    # Auto-detect from key prefix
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
    # If user left a Gemini model name while switching to an OpenAI-compatible provider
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


def _extract_json_array(raw_text: str) -> List[Dict]:
    """Robustly parse a JSON array from model output (handles stray fences/text)."""
    text = raw_text.strip()
    if text.startswith("```"):
        text = re.sub(r"^```(?:json)?\s*", "", text, flags=re.IGNORECASE)
        text = re.sub(r"\s*```$", "", text)
        text = text.strip()
    try:
        data = json.loads(text)
        if isinstance(data, list):
            return data
    except json.JSONDecodeError:
        pass
    start = text.find("[")
    end = text.rfind("]")
    if start != -1 and end > start:
        data = json.loads(text[start:end + 1])
        if isinstance(data, list):
            return data
    raise ValueError("Model response did not contain a valid JSON array")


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

    def _build_system_prompt(self) -> str:
        return _SYSTEM_PROMPT_TEMPLATE.format(
            glossary_section=_parse_glossary(self.glossary)
        )

    def _rate_limit_wait(self) -> None:
        if self.request_delay_sec <= 0:
            return
        elapsed = time.time() - self._last_request_time
        if elapsed < self.request_delay_sec:
            time.sleep(self.request_delay_sec - elapsed)

    def _build_request(self, user_prompt: str) -> Tuple[str, bytes, Dict[str, str], str]:
        system_prompt = self._build_system_prompt()
        if self.provider_kind == "gemini":
            # Support base URL with or without trailing /models
            base = self.api_base.rstrip("/")
            if not base.endswith("/models"):
                base = base + "/models"
            url = f"{base}/{self.model}:generateContent"
            body = {
                "systemInstruction": {"parts": [{"text": system_prompt}]},
                "contents": [{"role": "user", "parts": [{"text": user_prompt}]}],
                "generationConfig": {
                    "temperature": 0.2,
                    "responseMimeType": "application/json",
                },
            }
            headers = {
                "Content-Type": "application/json; charset=utf-8",
                "x-goog-api-key": self.api_key,
                "User-Agent": "Rentool-ArabicLocalizer/2.1",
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
                "User-Agent": "Rentool-ArabicLocalizer/2.1",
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
            # Skip internal reasoning/thought parts on Gemini 2.5 models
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

    def _call_api(self, items: List[Dict], strict_hint: str = "") -> str:
        user_payload = json.dumps(items, ensure_ascii=False)
        user_prompt = f"{strict_hint}\n\n{user_payload}" if strict_hint else user_payload
        url, data, headers, label = self._build_request(user_prompt)

        last_err: Optional[Exception] = None
        for attempt in range(self.max_retries):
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

    def test_connection(self) -> Tuple[bool, str]:
        """Perform a lightweight API call to verify API key, provider & model."""
        try:
            raw = self._call_api([{"id": 0, "src": "Hello, world!"}])
            arr = _extract_json_array(raw)
            if arr and isinstance(arr[0], dict) and arr[0].get("ar"):
                return True, f"Connected [{self.provider_kind}] {self.model}: {arr[0]['ar']}"
            return True, f"Connected [{self.provider_kind}] {self.model}"
        except Exception as e:
            return False, str(e)

    def translate_batch(
        self,
        sources: List[str],
        should_cancel: Optional[Callable[[], bool]] = None,
    ) -> Dict[str, str]:
        """
        Translate a batch of unique source strings with tag/variable protection.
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

        raw = self._call_api(protected_items)
        try:
            arr = _extract_json_array(raw)
        except Exception:
            raw = self._call_api(
                protected_items,
                strict_hint='IMPORTANT: Return ONLY a raw JSON array like [{"id":0,"ar":"..."}]',
            )
            arr = _extract_json_array(raw)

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

        for idx in failed_indices:
            if should_cancel and should_cancel():
                break
            src = sources[idx]
            prot = protected_items[idx]["src"]
            tok_map = token_maps[idx]
            try:
                tok_list = ", ".join(tok_map.keys())
                hint = (
                    f"Translate this single item. Preserve these exact tokens once each: {tok_list}"
                    if tok_list
                    else "Translate this single item into Arabic."
                )
                retry_raw = self._call_api([{"id": 0, "src": prot}], strict_hint=hint)
                retry_arr = _extract_json_array(retry_raw)
                if retry_arr and isinstance(retry_arr[0], dict):
                    cand = retry_arr[0].get("ar", "")
                    if isinstance(cand, str) and cand.strip():
                        ok, _ = tag_protector.validate_tokens(cand, tok_map)
                        if ok:
                            results[src] = tag_protector.restore(cand, tok_map)
                            continue
            except Exception:
                pass
            results[src] = src

        return results
