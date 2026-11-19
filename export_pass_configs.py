import sqlite3
from pathlib import Path
from datetime import datetime

con = sqlite3.connect(
    "file:goatvpn_database?mode=ro",
    uri=True
)

query = """
SELECT
    c.id,
    c.protocol,
    c.config,
    o.status,
    o.testedAt
FROM configs c
JOIN config_test_outcomes o
    ON o.id = (
        SELECT o2.id
        FROM config_test_outcomes o2
        WHERE o2.configId = c.id
        ORDER BY o2.testedAt DESC, o2.id DESC
        LIMIT 1
    )
WHERE UPPER(TRIM(o.status)) = 'PASS'
ORDER BY o.testedAt DESC
"""

rows = con.execute(query).fetchall()
con.close()

output = []

for i, (config_id, protocol, config, status, tested_at) in enumerate(rows, 1):
    timestamp = datetime.fromtimestamp(
        tested_at / 1000
    ).strftime("%Y-%m-%d %H:%M:%S")

    output.extend([
        "=" * 80,
        f"NUMBER: {i}",
        f"ID: {config_id}",
        f"PROTOCOL: {protocol}",
        f"STATUS: {status}",
        f"TESTED AT: {timestamp}",
        "CONFIG LINK:",
        config,
        ""
    ])

Path("backend_test_candidates.txt").write_text(
    "\n".join(output),
    encoding="utf-8"
)

print(f"Found {len(rows)} locally PASS configs.")
print("Saved to: backend_test_candidates.txt")

for i, (config_id, protocol, config, status, tested_at) in enumerate(rows, 1):
    print(f"\n[{i}] {protocol} | {config_id}")
    print(config)

