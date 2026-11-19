import sqlite3

con = sqlite3.connect(
    "file:goatvpn_database?mode=ro",
    uri=True
)

tables = [
    "configs",
    "config_test_history",
    "config_test_outcomes",
    "active_speed_history"
]

for table in tables:
    print("\n" + "=" * 60)
    print("TABLE:", table)

    try:
        rows = con.execute(f'PRAGMA table_info("{table}")').fetchall()

        for row in rows:
            print(f"column={row[1]} | type={row[2]} | not_null={row[3]} | primary_key={row[5]}")

        count = con.execute(f'SELECT COUNT(*) FROM "{table}"').fetchone()[0]
        print("ROW_COUNT:", count)

    except Exception as e:
        print("ERROR:", repr(e))

con.close()
