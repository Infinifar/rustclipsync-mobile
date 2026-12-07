"""Detect vendor drift; commit provenance is reviewed separately, not authenticated by checksums."""
import hashlib
import json
from pathlib import Path
import tomllib

root = Path(__file__).resolve().parents[1]
source = root / 'vendor' / 'rustclipsync-core'
provenance = json.loads((root / 'vendor' / 'core-provenance.json').read_text())
workspace = tomllib.loads((root / 'Cargo.toml').read_text())
dependency = workspace['workspace']['dependencies']['rustclipsync-core']
release = tomllib.loads((source / 'Cargo.toml').read_text())['package']['version']
if (root / dependency['path']).resolve() != source or dependency['version'] != '=' + release:
    raise SystemExit('Core dependency does not target the versioned source snapshot')
checksum_bytes = (source / '.cargo-checksum.json').read_bytes()
if hashlib.sha256(checksum_bytes).hexdigest() != provenance['snapshot_checksums_sha256']:
    raise SystemExit('Core checksum manifest and provenance disagree')
checksum = json.loads(checksum_bytes)
actual = {str(file.relative_to(source)): hashlib.sha256(file.read_bytes()).hexdigest()
          for file in source.rglob('*') if file.is_file() and file.name != '.cargo-checksum.json'}
if actual != checksum['files'] or len(actual) != provenance['snapshot_file_count']:
    raise SystemExit('Vendored core changed; regenerate the pinned snapshot')
print('Core vendor files verified:', len(actual), provenance['snapshot_kind'], provenance['revision'])
