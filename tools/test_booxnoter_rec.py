#!/usr/bin/env python3
"""Cross-check: the Python reader must replay a recording exactly as the app's Replay.kt does.

Run after `./gradlew :core:test` (which writes core/build/rec-fixture):
    python3 tools/test_booxnoter_rec.py
"""
import json
import sqlite3
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).parent))
import booxnoter_rec as br  # noqa: E402

fixture = Path(__file__).parent.parent / "core/build/rec-fixture"
expected = json.loads((fixture / "expected.json").read_text())

# Snapshot: page 7 (lines) holding one stroke, id 4242, as the Kotlin test set up.
snap = fixture / "snapshot.sqlite"
snap.unlink(missing_ok=True)
con = sqlite3.connect(snap)
con.execute("CREATE TABLE page(id INTEGER PRIMARY KEY, ord REAL, width REAL, height REAL, background TEXT, created_at INTEGER, updated_at INTEGER, title_text TEXT)")
con.execute("CREATE TABLE stroke(id INTEGER PRIMARY KEY, page_id INTEGER, created_at INTEGER, width REAL, left REAL, top REAL, right REAL, bottom REAL, data BLOB)")
con.execute("INSERT INTO page VALUES(7, 1, 1404, 1872, 'lines', 0, 0, NULL)")
con.execute("INSERT INTO stroke VALUES(4242, 7, 0, 3.0, 0, 0, 0, 0, ?)", ((fixture / "initial_stroke.bin").read_bytes(),))
con.commit(); con.close()
(fixture / "manifest.json").write_text(json.dumps({"notebookTitle": "fixture", "complete": True}))

rec = br.Recording(fixture)
assert rec.clean, "log should end cleanly"
assert rec.air_duration_us == 3_000_000, rec.air_duration_us
failures = 0
for e in expected:
    page, strokes = rec.frame(rec.session_time(e["air"]))
    got = {"air": e["air"], "page": page.id, "strokes": len(strokes), "points": sum(len(s.xs) for s in strokes)}
    ok = got == e
    failures += not ok
    print(("ok  " if ok else "FAIL"), got if ok else f"python {got} != kotlin {e}")
img = br.render(*rec.frame(rec.session_time(1_150_000)), out_w=640)
assert img.size == (640, 360)
print("render ok")
sys.exit(1 if failures else 0)
