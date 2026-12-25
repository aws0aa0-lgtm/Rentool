"""
Crash-safe SQLite checkpoint store for resumable AI translation.

Deduplicates identical source strings across the entire game so repeated lines
and UI labels are only translated once, saving API quota and preserving progress
if internet disconnects or the user cancels mid-run.
"""

import os
import sqlite3
import time
from typing import Dict, Iterable, List, Optional, Tuple


class CheckpointStore:
    def __init__(self, db_path: str):
        self.db_path = db_path
        parent = os.path.dirname(db_path)
        if parent and not os.path.exists(parent):
            os.makedirs(parent, exist_ok=True)
        self._conn = sqlite3.connect(db_path, timeout=30.0)
        self._conn.execute("PRAGMA journal_mode=WAL;")
        self._conn.execute("PRAGMA synchronous=NORMAL;")
        self._init_schema()

    def _init_schema(self) -> None:
        self._conn.execute(
            """
            CREATE TABLE IF NOT EXISTS translations (
                source TEXT PRIMARY KEY,
                target TEXT NOT NULL,
                model TEXT DEFAULT '',
                updated_at INTEGER NOT NULL
            )
            """
        )
        self._conn.execute(
            """
            CREATE TABLE IF NOT EXISTS meta (
                key TEXT PRIMARY KEY,
                value TEXT NOT NULL
            )
            """
        )
        self._conn.commit()

    def get(self, source: str) -> Optional[str]:
        row = self._conn.execute(
            "SELECT target FROM translations WHERE source = ?",
            (source,),
        ).fetchone()
        return row[0] if row else None

    def get_many(self, sources: Iterable[str]) -> Dict[str, str]:
        result: Dict[str, str] = {}
        unique = list(dict.fromkeys(sources))
        # SQLite max variable limit safety (chunk by 500)
        for i in range(0, len(unique), 500):
            chunk = unique[i:i + 500]
            placeholders = ",".join("?" for _ in chunk)
            rows = self._conn.execute(
                f"SELECT source, target FROM translations WHERE source IN ({placeholders})",
                chunk,
            ).fetchall()
            for src, tgt in rows:
                result[src] = tgt
        return result

    def save_many(self, pairs: List[Tuple[str, str]], model: str = "") -> None:
        if not pairs:
            return
        now = int(time.time())
        self._conn.executemany(
            """
            INSERT INTO translations (source, target, model, updated_at)
            VALUES (?, ?, ?, ?)
            ON CONFLICT(source) DO UPDATE SET
                target = excluded.target,
                model = excluded.model,
                updated_at = excluded.updated_at
            """,
            [(src, tgt, model, now) for src, tgt in pairs],
        )
        self._conn.commit()

    def set_meta(self, key: str, value: str) -> None:
        self._conn.execute(
            """
            INSERT INTO meta (key, value) VALUES (?, ?)
            ON CONFLICT(key) DO UPDATE SET value = excluded.value
            """,
            (key, str(value)),
        )
        self._conn.commit()

    def get_meta(self, key: str, default: str = "") -> str:
        row = self._conn.execute(
            "SELECT value FROM meta WHERE key = ?",
            (key,),
        ).fetchone()
        return row[0] if row else default

    def count(self) -> int:
        row = self._conn.execute("SELECT COUNT(*) FROM translations").fetchone()
        return int(row[0]) if row else 0

    def close(self) -> None:
        try:
            self._conn.close()
        except Exception:
            pass
