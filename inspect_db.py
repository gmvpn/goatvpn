import sqlite3
from pathlib import Path

db = Path("goatvpn_database")

for suffix in ["", "-wal", "-shm"]:
    p = Path(str(db) + suffix)
    print(f"{p.name}: {p.stat().st_size if p.exists() else 'MISSING'} bytes")

print("\nDATABASE TABLES:")

try:
    con = sqlite3.connect("file:goatvpn_database?mode=ro", uri=True)
    rows = con.execute("""
        SELECT name
        FROM sqlite_master
        WHERE type = 'table'
          AND name NOT LIKE 'sqlite_%'
        ORDER BY name
    """)
    for row in rows:
        print(row[0])
    con.close()
except Exception as e:
    print("DATABASE ERROR:", repr(e))
