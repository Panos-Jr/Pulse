#!/usr/bin/env python3
"""Builds ARCHITECTURE.md from docs/architecture.src.md + a scan of the source.

- ⟦D/main/sync.js:handle⟧ / ⟦A/sync/SyncEngine.kt:run⟧ placeholders become links to the exact line.
- The function index lists every function/class, with its doc comment or the description in
  scripts/architecture_descriptions.py. Run it after changing code:  python3 scripts/gen-architecture.py
"""
import json, os, re, sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SHORT = {'D/': 'desktop/src/', 'A/': 'android/app/src/main/java/dev/pulse/player/', 'I/': 'ios/Pulse/'}
def full(short):
    for k, v in SHORT.items():
        if short.startswith(k): return v + short[len(k):]
    return short
def short(path):
    for k, v in SHORT.items():
        if path.startswith(v): return k + path[len(v):]
    return path

JS = [re.compile(r'^\s*(?:export\s+)?(?:async\s+)?function\s+([A-Za-z_$][\w$]*)\s*\('),
      re.compile(r'^\s*(?:export\s+)?const\s+([A-Za-z_$][\w$]*)\s*=\s*(?:async\s*)?(?:\([^)]*\)|[A-Za-z_$][\w$]*)\s*=>'),
      re.compile(r'^\s{2}(?:async\s+)?(?:get\s+)?([a-z_$][\w$]*)\s*\([^)]*\)\s*\{'),
      re.compile(r'^\s*(?:export\s+)?class\s+([A-Za-z_$][\w$]*)')]
KT = [re.compile(r'^\s*(?:(?:private|internal|override|suspend|operator|inline|public|protected)\s+)*fun\s+(?:<[^>]+>\s*)?(?:[\w.]+\.)?([A-Za-z_][\w]*)\s*\('),
      re.compile(r'^\s*(?:(?:private|internal|data|sealed|abstract|enum|public)\s+)*(?:class|object|interface)\s+([A-Za-z_][\w]*)')]
SW = [re.compile(r'^\s*(?:@\w+\s+)*(?:(?:private|fileprivate|internal|public|static|override|mutating|nonisolated|@discardableResult|@MainActor)\s+)*func\s+([A-Za-z_][\w]*)\s*[(<]'),
      re.compile(r'^\s*(?:@\w+\s+)*(?:(?:private|fileprivate|internal|public|final)\s+)*(?:class|struct|enum|protocol|actor)\s+([A-Za-z_][\w]*)')]
LOCAL = {'only', 'push', 'tryAll', 'score', 'worker', 'sleep', 'squash', 'sub', 'matches', 're', 'close', 'enc', 'str', 'pick', 'list', 'onReceive', 'set', 'componentDidCatch', 'render', 'root', 'join', 'clean', 'flip', 'has', 'canWrite', 'bySynced'}   # tiny local helpers, described by their callers
SKIP_KT = {'has', 'stamp', 'read', 'onServiceRegistered', 'onRegistrationFailed', 'onServiceUnregistered', 'onUnregistrationFailed'}   # tiny overrides / local helpers
SKIP_SW = {'Body', 'Res', 'Meta', 'CodingKeys', 'u32', 'u16', 'str', 'pick', 'stamp', 'makeUIView', 'updateUIView', 'Ok', 'head', 'has'}   # helpers nested in functions
SKIP = {'if', 'for', 'while', 'switch', 'catch', 'constructor', 'return', 'function'}

def scan():
    files = []
    for base, ext in (('desktop/src', '.js'), ('android/app/src/main/java', '.kt'), ('ios/Pulse', '.swift')):
        for d, _, fs in os.walk(os.path.join(ROOT, base)):
            files += [os.path.relpath(os.path.join(d, f), ROOT) for f in sorted(fs) if f.endswith(ext)]
    inv = {}
    for f in sorted(files):
        lines = open(os.path.join(ROOT, f), encoding='utf-8').read().split('\n')
        items = []
        for i, l in enumerate(lines, 1):
            for p in (KT if f.endswith('.kt') else SW if f.endswith('.swift') else JS):
                m = p.match(l)
                if not m or m.group(1) in SKIP or m.group(1) in LOCAL or (f.endswith('.swift') and m.group(1) in SKIP_SW) or (f.endswith('.kt') and m.group(1) in SKIP_KT): continue
                kind = 'class' if re.search(r'\b(class|object|interface|struct|enum|protocol|actor)\b', l[:m.start(1)]) else 'fn'
                doc, j = [], i - 2
                while j >= 0 and re.match(r'^\s*(@[\w()]+\s*)+$', lines[j]): j -= 1   # Swift attributes on their own line
                while j >= 0 and re.match(r'^\s*(//|\*|/\*\*|\*/)', lines[j]): doc.insert(0, lines[j].strip()); j -= 1
                trail = re.search(r'//\s*(.+)$', l)
                d = ' '.join(x.lstrip('/*').strip() for x in doc if x.lstrip('/*').strip()) or (trail.group(1) if trail else '')
                items.append({'name': m.group(1), 'line': i, 'kind': kind, 'doc': d})
                break
        inv[f] = items
    return inv

def main():
    sys.path.insert(0, os.path.join(ROOT, 'scripts'))
    from architecture_descriptions import D
    inv = scan()
    first = {}
    for f, items in inv.items():
        for it in items: first.setdefault((short(f), it['name']), it['line'])
    src = open(os.path.join(ROOT, 'docs/architecture.src.md'), encoding='utf-8').read()
    bad = []
    def link(m):
        s, name = m.group(1).rsplit(':', 1)
        line = first.get((s, name))
        if line is None: bad.append(m.group(1)); return f'`{name}`'
        return f'[`{name}`]({full(s)}#L{line})'
    out = re.sub(r'⟦([^⟧]+)⟧', link, src)
    if bad: sys.exit(f'Unknown references: {bad}')

    groups = [('Desktop · main process', 'desktop/src/main/'), ('Desktop · renderer (UI)', 'desktop/src/renderer/'),
              ('Android', 'android/app/src/main/java/'), ('iPhone', 'ios/Pulse/')]
    seen, missing, total = {}, [], 0
    out += '\nEvery function and class, by file. Click a name to jump to its line.\n'
    for title, prefix in groups:
        out += f'\n### {title}\n'
        for f, items in inv.items():
            if not f.startswith(prefix) or not items: continue
            out += f'\n#### [`{short(f)[2:]}`]({f})\n\n| Name | | What it does |\n|---|---|---|\n'
            for it in items:
                k = (short(f), it['name'])
                d = it['doc']
                if not d:
                    v = D.get(k)
                    if isinstance(v, list): n = seen.get(k, 0); seen[k] = n + 1; v = v[min(n, len(v) - 1)]
                    d = v or ''
                if not d: missing.append(k)
                d = d.replace('|', '\\|').replace('\n', ' ')
                kind = 'class' if it['kind'] == 'class' else ''
                out += f"| [`{it['name']}`]({f}#L{it['line']}) | {kind} | {d} |\n"
                total += 1
    out += f'\n<sub>{total} functions and classes indexed.</sub>\n'
    open(os.path.join(ROOT, 'ARCHITECTURE.md'), 'w', encoding='utf-8').write(out)
    if os.environ.get('LIST_MISSING'): print('\n'.join(f'{a} {b}' for a, b in missing))
    print(f'ARCHITECTURE.md: {total} symbols, {len(out)//1024} KB' + (f', {len(missing)} without description: {missing[:10]}' if missing else ''))

main()
