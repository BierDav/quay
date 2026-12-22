#!/usr/bin/env python3
# From BierDav/dotkt, branch clr/retest-0.9.41 (tests/retest/tools/find-dotkt-bugs.py). Change it there.
"""Finds code that DotKt 0.9.41 compiles without an error but gets wrong at run time.

Reads JSON BIR, the compiler's own input: build with -p:DotKtBirFormat=json, then pass the obj directories.
Exits 1 when it finds a site that must be rewritten. Lines starting with `look` are only suspicious.

mixed      `int + long > x`: arithmetic whose left operand is narrower than its result, used directly in a comparison,
           gets the left operand's type (InvalidCastException). Put the wider operand first.
try-loop   A suspend call inside `try` inside a loop runs once; later iterations reuse its first result. Move the
           whole try into a suspend function. A callee marked `?` is inlined and may contain a loop or a try.
elvis      `a ?: b` with a nullable primitive `a` and a `b` of another type: garbage or InvalidProgramException.
           Use `if (a != null) a else b`.
substring  `s.substring(n)` passed directly to a CharSequence parameter, as in s.substring(n).split(' '):
           EntryPointNotFoundException. Put it in a val or use substring(n, s.length).
sam        A function value or reference passed where a fun interface is expected: InvalidCastException, or an error of
           bir2cir when the interface is in another assembly. Pass a lambda that calls it: `{ handler(it) }`.
"""
import json,sys,pathlib
LOOPERS={'forEach','repeat','map','mapTo','mapNotNull','filter','forEachIndexed','any','all','none','firstOrNull','first','fold','flatMap','onEach','associate','associateWith','consumeEach','sumOf','collect','mapIndexed','firstNotNullOfOrNull','find'}
TRIERS={'runCatching','use','withLock','withPermit','useInstance','useBuffer','consume','synchronized'}
PLAIN={'let','also','apply','run','with','takeIf','takeUnless','buildString','buildList','suspendCoroutine','suspendCancellableCoroutine','require','check','requireNotNull','checkNotNull','ifEmpty','orEmpty','getOrElse','lazy','trace','error'}
hits=set()
def span(o,cur):
    s=o.get('span') or o.get('pos') if isinstance(o,dict) else None
    return (s['f'],s['l']) if isinstance(s,dict) and 'l' in s and 'f' in s else cur
def name(c):
    return str(c.get('callee') or '?').rsplit('.',1)[-1]
def walk(o,cur,loop,tr):
    """loop: innermost loop description or None; tr: a try inside that loop, or None"""
    if isinstance(o,list):
        ids={}
        for i,v in enumerate(o):
            if isinstance(v,dict) and v.get('k')=='label': ids[v['id']]=i
        ends={}
        def gotos(v,acc):
            if isinstance(v,dict):
                if v.get('k') in('goto','brIf'): acc.add(v['id'])
                if v.get('k') in('newSuspendLambda','newClosure','localFun','newSam'): return
                for w in v.values(): gotos(w,acc)
            elif isinstance(v,list):
                for w in v: gotos(w,acc)
        for i,v in enumerate(o):
            acc=set(); gotos(v,acc)
            for g in acc:
                if g in ids and ids[g]<=i: ends[ids[g]]=max(ends.get(ids[g],0),i)
        for i,v in enumerate(o):
            cur=span(v,cur) if isinstance(v,dict) else cur
            inl=any(a<=i<=b for a,b in ends.items())
            walk(v,cur,'loop' if inl else loop,None if inl else tr)
        return
    if not isinstance(o,dict): return
    cur=span(o,cur); k=o.get('k')
    if k in('newSuspendLambda','newClosure','localFun','newSam') or (k is None and 'body' in o and 'params' in o and 'ret' in o):
        for v in o.values(): walk(v,cur,None,None)
        return
    if o.get('suspendCall') and loop and tr:
        n=o.get('method') or o.get('id')
        hits.add((cur[0],cur[1],'direct' if loop=='loop' and tr=='try' else 'inline',f'loop={loop}',f'try={tr}',str(n)))
    if k in('forIn','forArray'):
        for a,v in o.items(): walk(v,cur,'loop' if a=='body' else loop,None if a=='body' else tr)
        return
    if k=='try':
        for a,v in o.items():
            walk(v,cur,loop,('try' if loop else None) if a=='body' else tr)
        return
    if k=='callInline':
        n=name(o)
        l2,t2=loop,tr
        if n in LOOPERS: l2,t2=n,None
        if n in TRIERS and l2: t2=n
        if n not in LOOPERS|TRIERS|PLAIN:
            if loop: t2=t2 or n+'?'        # unknown inline callee: may contain a try
            else: l2,t2=n+'?',None         # or a loop around the lambda
        if n in TRIERS and loop and o.get('suspendCall'): hits.add((cur[0],cur[1],'inline',f'loop={loop}',f'try={n}',n))
        for v in o.values(): walk(v,cur,l2,t2)
        return
    if k=='functionInvoke' and loop and tr and 'suspend": true' in json.dumps(o.get('invokedType')): hits.add((cur[0],cur[1],'inline-param',f'loop={loop}',f'try={tr}','invoke'))
    for v in o.values(): walk(v,cur,loop,tr)

PRIMITIVES={'kotlin.'+n for n in('Int','Long','Short','Byte','Char','Boolean','Float','Double','UInt','ULong','UShort','UByte')}
bad=set(); look=set()
def tname(t): return t.get('name') if isinstance(t,dict) and t.get('t')=='fqn' else ('nullable '+str(tname(t.get('of'))) if isinstance(t,dict) and t.get('t')=='nullable' else None)
def static_type(o):
    """name of an expression's type, 'never' for one that does not return, None if the BIR does not say"""
    if not isinstance(o,dict): return None
    k=o.get('k')
    if k in('throwExpr','returnExpr'): return 'never'
    if k=='nullableValue': return tname(o.get('elem'))
    if k in('nullableWrap','nullableNull'): return 'nullable '+str(tname(o.get('elem')))
    for a in('sty','type'):
        if isinstance(o.get(a),dict): return tname(o[a])
    if k=='valueBlock': return static_type(o.get('result'))
    if k=='primitiveOperation': return tname(o.get('ret'))
    if k=='irOperation' or k in('objEq','unaryOp','nullableHasValue'): return 'kotlin.Boolean'
    if k=='cond':
        a,b=static_type(o.get('then')),static_type(o.get('else'))
        return b if a=='never' else a if b in('never',a) else None
    return None
def is_function(o):
    """a function value, or a reference to a function; a lambda converted to a fun interface is a newSam instead"""
    return isinstance(o,dict) and (o.get('k') in('newDelegate','newClosure','newSuspendLambda') or isinstance(o.get('sty'),dict) and o['sty'].get('t')=='fn')
def is_fun_interface(t):
    """a named type that a function value cannot have otherwise"""
    n=tname(t)
    if n in(None,'nullable None'): return False
    n=n.replace('nullable ','')
    return not n.startswith(('kotlin.','System.','java.')) and '$' not in n
substring_bindings=set()
def is_substring(o): return isinstance(o,dict) and (o.get('method')=='substring' and len(o.get('args',[]))==2 or o.get('k')=='bindRef' and o.get('id') in substring_bindings)
def patterns(o,cur):
    if isinstance(o,list):
        for v in o:
            cur=span(v,cur) if isinstance(v,dict) else cur
            patterns(v,cur)
        return
    if not isinstance(o,dict): return
    cur=span(o,cur); k=o.get('k'); at=(str(cur[0]),cur[1])
    for b in o.get('bindings') or []:
        if isinstance(b,dict) and is_substring(b.get('expr')): substring_bindings.add(b.get('id'))
    if k=='irOperation':
        for a in o.get('args',[]):
            if isinstance(a,dict) and a.get('k')=='primitiveOperation' and a.get('op') in('plus','minus','times','div','rem') \
               and a.get('ownerType')!=a.get('ret') and tname(a.get('ownerType')) not in('kotlin.Byte','kotlin.Short','kotlin.Char'):
                bad.add((*at,'mixed',tname(a['ownerType']),a['op'],'->',tname(a['ret'])))
    if k=='cond' and isinstance(o.get('cond'),dict) and o['cond'].get('k')=='nullableHasValue' and isinstance(o.get('then'),dict) and o['then'].get('k')=='nullableValue':
        p,e=static_type(o['then']),static_type(o.get('else'))
        if p in PRIMITIVES and e not in(p,'never'): (bad if e else look).add((*at,'elvis',p,'?:',str(e)))
    if isinstance(o.get('sig'),list) and isinstance(o.get('args'),list):
        for t,a in zip(o['sig'],o['args']):
            if is_function(a) and is_fun_interface(t): bad.add((*at,'sam',str(o.get('method')),str(tname(t))))
            if tname(t) in('kotlin.CharSequence','nullable kotlin.CharSequence') and is_substring(a): bad.add((*at,'substring',str(o.get('method'))))
    if k=='var' and is_function(o.get('init')) and is_fun_interface(o.get('type')): bad.add((*at,'sam','value',str(tname(o['type']))))
    for b in o.get('bindings') or []:
        if isinstance(b,dict) and is_function(b.get('expr')) and is_fun_interface(b.get('type')): bad.add((*at,'sam','inlined',str(tname(b['type']))))
        if isinstance(b,dict) and tname(b.get('type'))=='kotlin.CharSequence' and is_substring(b.get('expr')): bad.add((*at,'substring','inlined'))
    for v in o.values(): patterns(v,cur)

files=[f for r in sys.argv[1:] for f in sorted(pathlib.Path(r).rglob('*.bir.json'))]
if not files: sys.exit('no *.bir.json found: build with -p:DotKtBirFormat=json')
for f in files:
    d=json.loads(f.read_text()); walk(d,(f.name,0),None,None); substring_bindings.clear(); patterns(d,(f.name,0))
for h in hits: (bad if h[2]=='direct' or not any('?' in x for x in h[3:5]) and 'withLock' not in str(h) else look).add((*h[:2],'try-loop',*h[3:]))
for n,g in(('BAD',bad),('look',look)):
    for h in sorted(g,key=str): print(n,f'{h[0]}:{h[1]}',*h[2:])
print(f'{len(files)} files, {len(bad)} to rewrite, {len(look)} to look at')
sys.exit(1 if bad else 0)
