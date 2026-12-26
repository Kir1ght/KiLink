"""Regenerate the three bundled lists from an extracted v2fly/domain-list-community tree.

Snapshot 2c22408bf551d648cad456c14499ca7a508e8952 (2026-12-25). MIT.
Usage: uv run --no-project python scripts/geosite.py PATH_TO_EXTRACTED_TREE
"""

import sys
from collections import defaultdict
from functools import cache
from pathlib import Path

source = Path(sys.argv[1])
dest = Path(__file__).resolve().parents[1] / 'app/src/main/assets/geosite'
dest.mkdir(parents=True, exist_ok=True)
entries = defaultdict(set)
includes = defaultdict(list)
for file in sorted((source / 'data').iterdir()):
    for line in file.read_text().splitlines():
        fields = line.partition('#')[0].split()
        if not fields:
            continue
        rule, *tags = fields
        if rule.startswith('include:'):
            includes[file.name].append((rule[8:].lower(), tags))
            continue
        if ':' not in rule:
            rule = 'domain:' + rule
        if not rule.startswith('regexp:'):
            rule = rule.lower()
        attrs = frozenset(t.lower() for t in tags if t.startswith('@'))
        entries[file.name].add((rule, attrs))
        for tag in tags:
            if tag.startswith('&'):
                entries[tag[1:].lower()].add((rule, attrs))


@cache
def resolve(name):
    result = entries[name].copy()
    for child, filters in includes[name]:
        for rule, attrs in resolve(child):
            if all((('@' + f[2:]) not in attrs if f.startswith('@!') else f in attrs)
                   for f in filters):
                result.add((rule, attrs))
    if not result:
        raise ValueError(name)
    return result


for group in ('category-ru', 'category-ads-all', 'private'):
    rules = {key for key, _ in resolve(group)}
    if not all(r.startswith(('domain:', 'full:', 'regexp:')) and r.isascii() for r in rules):
        raise ValueError(f'Unsupported entry in {group}')
    (dest / (group + '.txt')).write_text(''.join(r + '\n' for r in sorted(rules)))
    print(group, len(rules))
(dest / 'LICENSE.txt').write_bytes((source / 'LICENSE').read_bytes())
