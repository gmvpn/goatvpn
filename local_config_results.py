import sqlite3
from datetime import datetime

con = sqlite3.connect(
    "file:goatvpn_database?mode=ro",
    uri=True
)

def show_time(value):
    if value is None:
        return "-"
    try:
        timestamp = value / 1000 if value > 10**12 else value
        return datetime.fromtimestamp(timestamp).strftime("%Y-%m-%d %H:%M:%S")
    except:
        return str(value)

query = """
SELECT
    c.id,
    c.protocol,
    c.downloadSpeedKbps,
    c.lastTestPassed,
    c.lastGeneralTestStatus,
    c.lastOverallTestStatus,
    c.lastGeneralDownloadSpeedKbps,
    c.lastGeneralTestAt,
    c.isStandby,
    (
        SELECT o.status
        FROM config_test_outcomes o
        WHERE o.configId = c.id
        ORDER BY o.testedAt DESC, o.id DESC
        LIMIT 1
    ) AS latest_status,
    (
        SELECT o.testedAt
        FROM config_test_outcomes o
        WHERE o.configId = c.id
        ORDER BY o.testedAt DESC, o.id DESC
        LIMIT 1
    ) AS latest_tested_at
FROM configs c
ORDER BY latest_tested_at DESC
"""

print("=" * 100)
print("LOCAL CONFIG TEST RESULTS")
print("=" * 100)

for r in con.execute(query):
    print()
    print("ID:", r[0])
    print("Protocol:", r[1])
    print("Overall speed:", r[2])
    print("Last test passed:", r[3])
    print("General status:", r[4])
    print("Overall status:", r[5])
    print("General speed:", r[6])
    print("General tested at:", show_time(r[7]))
    print("Standby:", r[8])
    print("Latest outcome:", r[9])
    print("Latest outcome time:", show_time(r[10]))

print("\n" + "=" * 100)
print("OUTCOME COUNTS")
print("=" * 100)

for status, count in con.execute("""
    SELECT status, COUNT(*)
    FROM config_test_outcomes
    GROUP BY status
    ORDER BY status
"""):
    print(status, "=", count)

con.close()
