#!/usr/bin/env python3
# From BierDav/dotkt, branch clr/retest-0.9.41 (tests/retest/tools/check-il.py, b4282ef58). Change it there.
"""Verify assemblies compiled by DotKt with ILVerify and list the methods whose code is wrong.

  check-il.py <directory | dll>...      e.g. check-il.py artifacts/bin

Directories are searched recursively. Only assemblies that use DotKt.Stdlib are checked, identical copies once. An
assembly's references are taken from its own directory, so pass output directories that contain the dependencies.
Needs `dotnet`. Uses $ILVERIFY or `ilverify` from the PATH, or else installs it into the user's cache directory.

Output, one line per method: assembly, method, what is on the stack and what the code expects there.
  WRONG VALUE   a number, Boolean or Nullable where an object or another number is expected, or the reverse. Gives a
                wrong value, a crash or InvalidProgramException. A few turn out right, such as
                `x?.genericCall() == null`. Known causes: `a ?: b` with a
                nullable primitive, `x?.genericCall()` returning a nullable primitive when x is a parameter or a local
                val or the call is the result of an inlined lambda, an extension property on CharSequence,
                `nullableEnum!!.ordinal` and Compose parameters of an enum type that are nullable or have a default
                (hasValue instead of the ordinal, so always 1).
  NOT LOADABLE  a class lacks a method of its interface: TypeLoadException when it is first used.
  OTHER         anything else ILVerify reports. Not known to be harmless.
Nothing is filtered out. A clean result does not prove that the code is right: arithmetic compared at the wrong width,
suspend calls that run once in a loop and some missing interface methods are valid IL.

Exit status: 0 everything checked and clean, 1 findings, 2 an assembly could not be checked (with or without findings).
"""
import collections, concurrent.futures, hashlib, os, pathlib, re, shutil, subprocess, sys

VERSION = '10.0.15'
ENV = {**os.environ, 'DOTNET_ROLL_FORWARD': 'LatestMajor', 'DOTNET_NOLOGO': '1', 'DOTNET_CLI_TELEMETRY_OPTOUT': '1'}


def fail(message):
    print(f'check-il: {message}', file=sys.stderr)
    sys.exit(2)


def ilverify():
    if not shutil.which('dotnet'): fail('dotnet is not in the PATH')
    found = os.environ.get('ILVERIFY') or shutil.which('ilverify')
    if found: return found
    cache = pathlib.Path(os.environ.get('XDG_CACHE_HOME') or pathlib.Path.home() / '.cache') / f'dotkt-ilverify-{VERSION}'
    tool = cache / 'ilverify'
    if not tool.exists():
        subprocess.run(['dotnet', 'tool', 'install', 'dotnet-ilverify', '--version', VERSION, '--tool-path', str(cache)],
                       check=True, env=ENV, stdout=sys.stderr)
    return str(tool)


def framework():
    """the newest installed Microsoft.NETCore.App"""
    lines = subprocess.run(['dotnet', '--list-runtimes'], check=True, env=ENV, capture_output=True, text=True).stdout
    found = re.findall(r'^Microsoft\.NETCore\.App (\d+)\.(\d+)\.(\d+)\S* \[(.*)\]$', lines, re.M)
    if not found: fail('dotnet lists no Microsoft.NETCore.App runtime')
    major, minor, patch, root = max(found, key=lambda f: tuple(map(int, f[:3])))
    # The ilverify launcher looks for .NET only in DOTNET_ROOT and the default places, not in the PATH.
    if not pathlib.Path(ENV.get('DOTNET_ROOT') or '/nonexistent').is_dir(): ENV['DOTNET_ROOT'] = str(pathlib.Path(root).parents[1])
    return next(pathlib.Path(root).glob(f'{major}.{minor}.{patch}*'))


def assemblies(paths):
    seen = set()
    for path in map(pathlib.Path, paths):
        if not path.exists(): fail(f'{path} does not exist')
        for dll in sorted(path.rglob('*.dll')) if path.is_dir() else [path]:
            if {'obj', 'ref', 'refint'} & set(dll.parts[:-1]): continue
            data = dll.read_bytes()
            digest = hashlib.sha256(data).digest()
            if b'DotKt.Stdlib' in data and digest not in seen:
                seen.add(digest)
                yield dll


def is_number(kind):
    """ILVerify names references as ref '...' and structs as value '...'; everything else on the stack is a number"""
    return not kind.startswith(('ref ', 'value ', 'address of', 'Nullobjref')) or "System.Nullable`1" in kind.split('<')[0]


def classify(code, text):
    pair = re.search(r'\[found (.*)\]\[expected (.*?)\](?= |$)', text)
    if pair:
        found, expected = pair.groups()
        short = lambda t: re.sub(r'\[[^\]]*\]', '', t).replace("'", '').removeprefix('ref ').removeprefix('value ')
        wrong = is_number(found) or is_number(expected) or ('CharSequence' in found and expected == "ref 'string'")
        return ('WRONG VALUE' if wrong else 'OTHER'), f'found {short(found)}, expected {short(expected)}'
    alone = re.search(r"\[found (value '.*')\] ", text)
    if code == 'ExpectedNumericType' and alone:
        found = re.sub(r'\[[^\]]*\]', '', alone[1]).removeprefix('value ').replace("'", '')
        return 'WRONG VALUE', f'found {found}, expected a number' + (
            ' (ordinal of a nullable enum?)' if found.startswith('System.Nullable`1<') else '')
    return 'OTHER', f'{code}: ' + re.split(r'\] (?=[A-Z][a-z])', text)[-1][:160]


def check(tool, runtime, dll):
    run = subprocess.run([tool, str(dll), '-r', f'{runtime}/*.dll', '-r', f'{dll.parent}/*.dll'],
                         env=ENV, capture_output=True, text=True)
    findings, problems = collections.Counter(), []
    for line in (run.stdout + run.stderr).splitlines():
        il = re.match(r'\[IL\]: Error \[(\w+)\]: \[.*?\.(?:dll|exe) : (.*)$', line, re.I)
        load = re.match(r"\[MD\]: Error: Class implements interface but not method, Class: '\[.*?\](.*?)' .*Missing method: '(.*)'", line)
        if il:
            code, rest = il.groups()
            method, _, detail = rest.partition(')]')
            method, _, _ = method.partition('(')
            findings[(*classify(code, detail), method)] += 1
        elif load: findings['NOT LOADABLE', 'missing ' + re.sub(r'\[[^\]]*\]', '', load[2]), load[1]] += 1
        elif line.startswith('['): findings['OTHER', line[:200], ''] += 1
        elif re.search(r'error|not found|exception', line, re.I) and not re.match(r'\d+ Error\(s\)', line): problems.append(line)
    if not findings and not problems and 'Verified' not in run.stdout: problems.append((run.stdout + run.stderr)[-300:] or 'no output')
    return findings, problems


def main():
    if len(sys.argv) < 2 or sys.argv[1] in ('-h', '--help'): sys.exit(__doc__)
    dlls, tool, runtime = list(assemblies(sys.argv[1:])), ilverify(), framework()
    if not dlls: fail('no assembly here uses DotKt.Stdlib')
    totals, failed = collections.Counter(), 0
    with concurrent.futures.ThreadPoolExecutor(3) as pool:
        for dll, (findings, problems) in zip(dlls, pool.map(lambda d: check(tool, runtime, d), dlls)):
            order = ['WRONG VALUE', 'NOT LOADABLE', 'OTHER']
            for (kind, detail, method), count in sorted(findings.items(), key=lambda f: (order.index(f[0][0]), f[0][2])):
                totals[kind] += 1
                print(f'{kind:<13} {dll.name}  {method}\n{"":<13} {detail}' + (f'  ({count} places)' if count > 1 else ''))
            for problem in problems[:3]: print(f'NOT CHECKED   {dll}: {problem}')
            failed += bool(problems)
    summary = [f'{n} {k.lower()}' for k, n in totals.items()]
    if failed: summary.insert(0, f'{failed} NOT CHECKED, the result is incomplete')
    print(f'{len(dlls)} assemblies: ' + (', '.join(summary) or 'no findings'))
    sys.exit(2 if failed else 1 if totals else 0)


try: main()
except Exception as error: fail(f'{type(error).__name__}: {error}')   # never exit 1, which means findings
