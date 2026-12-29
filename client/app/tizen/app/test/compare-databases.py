#!/usr/bin/env python3
"""compare-databases.py <data folder before an update> <data folder after it>

Fails unless each profile's database has every table it had, with the same rows: what the sync brought, and what waits to be
uploaded. The update may add tables and columns, and create Room's tables anew: a search index then has the same words, stored
in another way, and Room's own table another version. Works on copies, because SQLite writes even where one only reads.
"""
import shutil
import sqlite3
import sys
import tempfile
from pathlib import Path

before, after = map(Path, sys.argv[1:])


def contents(database, columns={}):
    """Each table's columns and rows, only with those of the given columns that it has. A search index is the words in it."""
    with tempfile.TemporaryDirectory() as folder:
        for file in database.parent.glob(database.name + "*"):
            if not file.name.endswith("-shm"):
                shutil.copy(file, folder)
        connection = sqlite3.connect(Path(folder) / database.name)
        tables = dict(connection.execute("SELECT name, sql FROM sqlite_master WHERE type = 'table'"))
        virtual = {name: sql for name, sql in tables.items() if sql.startswith("CREATE VIRTUAL")}
        tables = {name: sql for name, sql in tables.items() if name not in virtual}
        found = {}
        for index in [name for name, sql in virtual.items() if "using fts5" in sql.lower()]:
            tables = {name: sql for name, sql in tables.items() if not name.startswith(index + "_")}
            connection.execute(f"CREATE VIRTUAL TABLE temp.[{index} words] USING fts5vocab(main, '{index}', instance)")
            found[index] = f"{index} words"
        found |= {name: name for name in tables if name != "room_master_table"}
        result = {}
        for name, source in found.items():
            has = [column for _, column, *_ in connection.execute(f'PRAGMA table_info("{source}")')]
            wanted = [column for column in columns.get(name, has) if column in has]
            names = ", ".join(f'"{column}"' for column in wanted)
            rows = connection.execute(f'SELECT {names} FROM "{source}"') if wanted else []
            result[name] = wanted, sorted(map(repr, rows))
        connection.close()
        return result


databases = [file.relative_to(before) for file in sorted(before.rglob("*.db"))]
lost, waiting = not databases, 0
for number, name in enumerate(databases, 1):
    old = contents(before / name)
    new = contents(after / name, {table: columns for table, (columns, _) in old.items()})
    uploads = len(old["ps_crud"][1]) if "ps_crud" in old else 0
    waiting += uploads
    print(f"database {number}: {len(old)} tables with {sum(len(rows) for _, rows in old.values())} rows, {uploads} of them waiting to be uploaded; "
          f"the update added {len(new.keys() - old.keys())} tables")
    for table, (columns, rows) in old.items():
        new_columns, new_rows = new.get(table, ([], []))
        if (columns, rows) != (new_columns, new_rows):
            lost = True
            print(f"  {table} is not the same")
            if columns != new_columns:
                print(f"    without {', '.join(column for column in columns if column not in new_columns)}")
            for sign, one, other in (("-", rows, new_rows), ("+", new_rows, rows)):
                for row in [row for row in one if row not in other][:5]:
                    print(f"    {sign} {row[:300]}")
if not waiting:
    print("nothing waits to be uploaded, so this proves too little")
sys.exit(lost or not waiting)
