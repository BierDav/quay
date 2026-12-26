#!/usr/bin/env python3
"""compare-databases.py <data folder before an update> <data folder after it>

Fails unless each profile's database has every table it had, with the same rows: what the sync brought, and what waits to be
uploaded. The update may add tables. Works on copies, because SQLite writes even where one only reads.
"""
import shutil
import sqlite3
import sys
import tempfile
from pathlib import Path

before, after = map(Path, sys.argv[1:])


def contents(database):
    with tempfile.TemporaryDirectory() as folder:
        for file in database.parent.glob(database.name + "*"):
            if not file.name.endswith("-shm"):
                shutil.copy(file, folder)
        connection = sqlite3.connect(Path(folder) / database.name)
        names = [name for name, in connection.execute("SELECT name FROM sqlite_master WHERE type = 'table' AND sql NOT LIKE 'CREATE VIRTUAL%'")]
        return {name: sorted(map(repr, connection.execute(f'SELECT * FROM "{name}"'))) for name in names}


databases = [file.relative_to(before) for file in sorted(before.rglob("*.db"))]
lost, waiting = not databases, 0
for number, name in enumerate(databases, 1):
    old, new = contents(before / name), contents(after / name)
    waiting += len(old.get("ps_crud", []))
    print(f"database {number}: {len(old)} tables with {sum(map(len, old.values()))} rows, {len(old.get('ps_crud', []))} of them waiting to be uploaded; "
          f"the update added {len(new.keys() - old.keys())} tables")
    for table, rows in old.items():
        if rows != new.get(table):
            lost = True
            print(f"  {table} is not the same")
            for sign, one, other in (("-", rows, new.get(table, [])), ("+", new.get(table, []), rows)):
                for row in [row for row in one if row not in other][:5]:
                    print(f"    {sign} {row[:300]}")
if not waiting:
    print("nothing waits to be uploaded, so this proves too little")
sys.exit(lost or not waiting)
