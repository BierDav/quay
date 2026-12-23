#!/usr/bin/env python3
"""crash.py <log> [folder with *.so.dbg or libraries that have symbols]
Names the places in the last crash that the test port wrote into its log (tv.py log --previous --lines 20000). Of the stack it lists
every word that points behind a call in a library, so there are leftovers of earlier calls among them. Needs llvm-symbolizer for names.
"""
import re
import shutil
import subprocess
import sys
from pathlib import Path


def main():
    log = Path(sys.argv[1]).read_text(errors="replace")
    crashes = re.findall(r"^--- crash (.*?)^--- end of crash", log, re.S | re.M)
    if not crashes:
        sys.exit("no crash in this log")
    print(f"{len(crashes)} in this log")
    crash = crashes[-1]
    head = dict(zip(*[iter(crash.split("\n", 1)[0].split())] * 2))
    stack = [int(w, 16) for w in re.search(r"^stack ?(.*)$", crash, re.M).group(1).split()]
    libraries = {}
    maps = []
    for start, end, rights, offset, path in re.findall(r"^([0-9a-f]+)-([0-9a-f]+) (\S+) ([0-9a-f]+) \S+ \d+ *(.*)$", crash, re.M):
        start, end = int(start, 16), int(end, 16)
        if path.startswith("/"):
            libraries.setdefault(path, start - int(offset, 16))
        maps.append((start, end, rights, path))

    def place(address):
        for start, end, rights, path in maps:
            if start <= address < end:
                return rights, path, address - libraries.get(path, start)
        return None, None, address

    symbols = {}
    if len(sys.argv) > 2:
        for file in Path(sys.argv[2]).iterdir():
            symbols[file.name.removesuffix(".dbg")] = file

    def name(address, after_call):
        rights, path, offset = place(address)
        if path is None:
            return "not mapped"
        text = f"{Path(path).name or rights} +0x{offset:x}"
        file = symbols.get(Path(path).name)
        if file and shutil.which("llvm-symbolizer"):
            # The address is one behind the call, and has the Thumb bit.
            at = (offset & ~1) - (2 if after_call else 0)
            said = subprocess.run(["llvm-symbolizer", f"--obj={file}", "--functions=linkage", "--no-inlines", hex(at)], text=True, capture_output=True).stdout.split("\n")
            text += f"  {said[0]}  {said[1] if len(said) > 1 else ''}"
        return text

    pc, lr, sp, fault = (int(head[k], 16) for k in ("pc", "lr", "sp", "address"))
    print(f"signal {int(head['signal'], 16)}, thread {int(head['thread'], 16)}, address {fault:08x} ({name(fault, False)}), sp {sp:08x} ({name(sp, False)})")
    print("pc", name(pc, False))
    print("lr", name(lr, True))
    for i, word in enumerate(stack):
        rights, path, _ = place(word)
        if rights and "x" in rights and path:
            print(f"sp+{i * 4:04x}", name(word, True))


main()
