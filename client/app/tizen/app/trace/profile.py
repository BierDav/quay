#!/usr/bin/env python3
"""profile.py <file of walk.py>.profile [folder with libtvscene.so.dbg and other libraries that have symbols]
Where the drawing thread's processor time went: by library, by kind of work, and the functions with the most. "Under" counts a function
that the top of the stack (500 bytes of it) points back into; what called it from further away is missing there. Needs llvm-nm.
"""
import bisect
import collections
import re
import subprocess
import sys
from pathlib import Path

# The first that fits.
KINDS = [
    ("garbage collection", r"WKS::|gc_heap|GCHeap|GcInfo|StackFrameIterator|mark_|Thread::.*GcScan|UnixNativeCodeManager"),
    ("allocating", r"RhpNew|RhNew|RhpGcAlloc|InitObject|AllocateObject"),
    ("type checks and casts", r"TypeCast|IsInstanceOf|CheckCast|RhTypeCast|InterfaceDispatch|RhpInterface|RhpResolve"),
    ("write barriers", r"RhpAssignRef|RhpCheckedAssignRef|RhpByRefAssign|WriteBarrier"),
    ("Compose: text", r"compose_ui_text|Paragraph|paragraph|TextLine|Font"),
    ("Compose: layout", r"[Mm]easure|LayoutNode|Placeable|[Ll]ayout|LookaheadDelegate|NodeCoordinator"),
    ("Compose: composition", r"compose_runtime|SlotTable|Composer|Recompos|Snapshot|snapshots"),
    ("Compose: drawing", r"[Dd]raw|GraphicsLayer|RenderNode|graphics"),
    ("Compose: focus and semantics", r"[Ff]ocus|[Ss]emantics"),
    ("Compose: other", r"androidx"),
    ("Quay", r"quay"),
    ("coroutines", r"coroutines"),
    ("Kotlin and .NET library", r"kotlin|System|S_P_CoreLib|DotKt"),
]


def symbols(file):
    said = subprocess.run(["llvm-nm", "-C", "--defined-only", "--numeric-sort", str(file)], text=True, capture_output=True, errors="replace").stdout
    found = [(int(a, 16) & ~1, n) for a, kind, n in re.findall(r"^([0-9a-f]+) (\w) (.+)$", said, re.M) if kind in "tTwW"]
    return [a for a, _ in found], [n for _, n in found]


def main():
    text = Path(sys.argv[1]).read_text()
    maps, base = [], {}
    for start, end, rights, offset, path in re.findall(r"^M ([0-9a-f]+)-([0-9a-f]+) (\S+) ([0-9a-f]+) \S+ \d+ *(.*)$", text, re.M):
        start, end = int(start, 16), int(end, 16)
        name = Path(path).name if path else "no file"
        base[name] = min(base.get(name, start), start)
        if "x" in rights:
            maps.append((start, end, name))
    maps.sort()
    starts = [m[0] for m in maps]
    tables = {f.name.removesuffix(".dbg"): symbols(f) for f in (Path(sys.argv[2]).iterdir() if len(sys.argv) > 2 else []) if ".so" in f.name}

    def where(address):
        i = bisect.bisect_right(starts, address) - 1
        if i < 0 or address >= maps[i][1]:
            return None, None
        library = maps[i][2]
        table = tables.get(library)
        if not table or not table[0]:
            return library, None
        j = bisect.bisect_right(table[0], (address & ~1) - base[library]) - 1
        return library, table[1][j] if j >= 0 else None

    samples = [[int(w, 16) for w in line.split()[1:]] for line in text.splitlines() if line.startswith("S ")]
    if not samples:
        sys.exit("no samples")
    libraries, kinds, functions, under = (collections.Counter() for _ in range(4))
    for s in samples:
        library, function = where(s[0])
        libraries[library or "?"] += 1
        functions[f"{function or '?'} ({library})"] += 1
        kinds[next((k for k, pattern in KINDS if function and re.search(pattern, function)), "other of the library's") if library == "libtvscene.so" else library or "?"] += 1
        under.update({f for w in s[1:] if w & 1 for lib, f in [where(w)] if f and lib == "libtvscene.so"})
    for title, counter, most in (("By library", libraries, 15), ("By kind", kinds, 25), ("Functions", functions, 45), ("Under", under, 60)):
        print(f"\n### {title}, of {len(samples)} samples\n")
        for name, count in counter.most_common(most):
            print(f"{count / len(samples):6.1%}  {name[:170]}")


main()
