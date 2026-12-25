"""
Zero-dependency Gemini API translator for Ren'Py Arabic localization.

Uses Python standard library (urllib.request, json) so it works out of the box
on Android via Chaquopy without extra native wheels.
"""

import json
import re
import ssl
import time
import urllib.error
import urllib.request
from typing import Callable, Dict, List, Optional, Tuple

from . import tag_protector

GEMINI_API_BASE = "https://generativelanguage.googleapis.com/v1beta/models"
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
    """Raised when Gemini API returns a non-retryable or exhausted error."""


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
    # Strip markdown code fences if present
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
    # Fallback: locate outermost [...]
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
        api_base: str = GEMINI_API_BASE,
    ):
        if not api_key or not api_key.strip():
            raise GeminiError("Gemini API key is required")
        self.api_key = api_key.strip()
        self.model = (model or DEFAULT_MODEL).strip()
        self.glossary = glossary or ""
        self.max_retries = max(1, int(max_retries))
        self.request_delay_sec = max(0.0, float(request_delay_ms) / 1000.0)
        self.timeout_sec = max(15, int(timeout_sec))
        self.api_base = api_base.rstrip("/")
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

    def _call_api(self, items: List[Dict], strict_hint: str = "") -> str:
        url = f"{self.api_base}/{self.model}:generateContent?key={self.api_key}"
        user_payload = json.dumps(items, ensure_ascii=False)
        if strict_hint:
            user_prompt = f"{strict_hint}\n\n{user_payload}"
        else:
            user_prompt = user_payload

        body = {
            "systemInstruction": {
                "parts": [{"text": self._build_system_prompt()}]
            },
            "contents": [
                {
                    "role": "user",
                    "parts": [{"text": user_prompt}]
                }
            ],
            "generationConfig": {
                "temperature": 0.2,
                "responseMimeType": "application/json",
            },
        }
        data = json.dumps(body, ensure_ascii=False).encode("utf-8")

        last_err: Optional[Exception] = None
        for attempt in range(self.max_retries):
            self._rate_limit_wait()
            req = urllib.request.Request(
                url,
                data=data,
                headers={
                    "Content-Type": "application/json; charset=utf-8",
                    "User-Agent": "Rentool-ArabicLocalizer/2.0",
                },
                method="POST",
            )
            try:
                self._last_request_time = time.time()
                with urllib.request.urlopen(req, timeout=self.timeout_sec, context=self._ssl_ctx) as resp:
                    raw = resp.read().decode("utf-8")
                parsed = json.loads(raw)
                candidates = parsed.get("candidates") or []
                if not candidates:
                    block_reason = parsed.get("promptFeedback", {}).get("blockReason", "")
                    raise GeminiError(f"Empty Gemini response (blockReason={block_reason or 'unknown'})")
                parts = candidates[0].get("content", {}).get("parts") or []
                text = "".join(p.get("text", "") for p in parts if isinstance(p, dict))
                if not text.strip():
                    raise GeminiError("Gemini returned empty text part")
                return text

            except urllib.error.HTTPError as e:
                err_body = ""
                try:
                    err_body = e.read().decode("utf-8", errors="replace")[:400]
                except Exception:
                    pass
                # Non-retryable client errors (bad API key, invalid model)
                if e.code in (400, 401, 403, 404):
                    raise GeminiError(f"Gemini HTTP {e.code}: {err_body}") from e
                # Retryable: 429 rate limit, 500/502/503/504
                last_err = GeminiError(f"Gemini HTTP {e.code}: {err_body}")
                backoff = min(30.0, (2 ** attempt) * 1.5)
                if attempt + 1 < self.max_retries:
                    time.sleep(backoff)

            except (urllib.error.URLError, TimeoutError, OSError, json.JSONDecodeError) as e:
                last_err = GeminiError(f"Network error: {e}")
                backoff = min(20.0, (2 ** attempt) * 1.2)
                if attempt + 1 < self.max_retries:
                    time.sleep(backoff)

        raise last_err or GeminiError("Gemini request failed after retries")

    def test_connection(self) -> Tuple[bool, str]:
        """Perform a lightweight API call to verify API key & model."""
        try:
            raw = self._call_api([{"id": 0, "src": "Hello, world!"}])
            arr = _extract_json_array(raw)
            if arr and isinstance(arr[0], dict) and arr[0].get("ar"):
                return True, f"Connected ({self.model}): {arr[0]['ar']}"
            return True, f"Connected ({self.model})"
        except Exception as e:
            return False, str(e)

    def translate_batch(
        self,
        sources: List[str],
        should_cancel: Optional[Callable[[], bool]] = None,
    ) -> Dict[str, str]:
        """
        Translate a batch of unique source strings with tag/variable protection.

        Returns:
            dict mapping original source string -> validated Arabic translation
            (with tags/variables restored).
        """
        if not sources:
            return {}
        if should_cancel and should_cancel():
            return {}

        # Protect Ren'Py tags and interpolations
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
            # Retry once with explicit JSON reminder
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

        # Individually retry any line whose tokens got damaged or omitted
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
            # Never corrupt game syntax: keep original string if validation still fails
            results[src] = src

        return results
