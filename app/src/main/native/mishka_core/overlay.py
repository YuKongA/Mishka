"""Create a Go -overlay manifest against the pinned, unmodified mihomo tree."""
import json
import shutil
import subprocess
import sys
from pathlib import Path


here = Path(__file__).resolve().parent
upstream = here.parents[4] / 'mihomo'
out = Path(sys.argv[1]).resolve()
if out == upstream or upstream in out.parents:
    raise ValueError('overlay output must not be inside the upstream checkout')
out.mkdir(parents=True, exist_ok=True)
replace = {}
for patch in sorted((here / 'overlay').glob('*.patch')):
    # Each file belongs to exactly one patch. Start from a fresh copy even
    # when Gradle reuses the output directory after updating an input.
    for header in patch.read_text().splitlines():
        if not header.startswith('+++ b/'):
            continue
        name = Path(header[6:])
        if name.is_absolute() or '..' in name.parts:
            raise ValueError(f'invalid overlay path: {name}')
        old, new = upstream / name, out / name
        if str(old) in replace:
            raise ValueError(f'duplicate overlay entry: {name}')
        new.parent.mkdir(parents=True, exist_ok=True)
        if old.exists():
            shutil.copyfile(old, new)
        else:
            new.unlink(missing_ok=True)
        replace[str(old)] = str(new)
    subprocess.run(['patch', '-s', '-f', '-F', '0', '-p1', '-i', str(patch)], cwd=out, check=True)
if not replace:
    raise ValueError('missing mihomo overlay patches')
(out / 'overlay.json').write_text(json.dumps({'Replace': replace}, indent=2))
