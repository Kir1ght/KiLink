#!/usr/bin/env python3
"""Build a self-contained Linux server kit from this checkout, without machine-specific files."""
import hashlib
import sys
import zipfile
from pathlib import Path

base = Path(__file__).resolve().parents[1]
locale = Path('mobile/app/src/main/assets')
# Allowlist: never include local configs, signing keys, Rust target dirs or workstation state.
paths = {Path(p) for p in (
    'deploy/README-RU.md', 'deploy/kiritunnel.py', 'deploy/test_deploy.py', 'deploy/build_bundle.py',
    'mobile/LICENSE', 'mobile/scripts/server_asset_provenance.ps1', 'mobile/scripts/native_provenance.py')}
paths |= {locale/p for p in ('deploy.sh','domains.txt','csqtt-linux-amd64','csqtt-linux-arm64','csqtt-linux-armv7','csqtt.server-provenance.json')}
paths |= {locale/'licenses'/p for p in ('CSQTT-LICENSE','PolyForm-Noncommercial-1.0.0.txt','FOCSQ-Root-NOTICE.txt','primp-LICENSE')}
for path in ('mobile/rust-server','mobile/shared'):
    for p in (base/path).iterdir():
        if p.is_file() and (p.suffix in ('.rs','.toml','.lock','.sh','.ps1','.bat')): paths.add(p.relative_to(base))

def entry(z,name,data,mode):
    i=zipfile.ZipInfo('Kiritunnel-Server/'+name,(2026,1,1,0,0,0))
    i.compress_type=zipfile.ZIP_DEFLATED
    i.create_system=3
    i.external_attr=((0o100000|mode) << 16)
    z.writestr(i,data,compresslevel=6)

if __name__ == '__main__':
    dest = Path(sys.argv[1]) if len(sys.argv)>1 else Path('Kiritunnel-Server.zip')
    sums = []
    with zipfile.ZipFile(dest, 'x') as out:
        for path in sorted(paths, key=str):
            data=(base/path).read_bytes()
            sums.append(f'{hashlib.sha256(data).hexdigest()}  {path.as_posix()}')
            entry(out,path.as_posix(),data,0o755 if path.suffix=='.sh' or path.name.startswith('csqtt-linux-') else 0o644)
        entry(out,'SHA256SUMS', ('\n'.join(sums)+'\n').encode(),0o644)
    print(f'{dest.name}: {len(sums)} checked files plus SHA256SUMS')
