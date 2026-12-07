"""Regenerate the pinned core snapshot from upstream or its local working tree (Python 3.11+)."""
import argparse
import hashlib
import io
import json
import os
from pathlib import Path, PurePosixPath
import shutil
import subprocess
import tarfile
import tempfile

root = Path(__file__).resolve().parents[1]
source_url = 'https://github.com/Infinifar/rustclipsync-core.git'
provenance_path = root / 'vendor' / 'core-provenance.json'
parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('--source-repo', type=Path, help='Optional existing Git object store for maintenance; never a build dependency')
parser.add_argument('--revision', default=json.loads(provenance_path.read_text())['revision'],
                    help='Full upstream commit; for a working-tree export, its current HEAD')
parser.add_argument('--working-tree', action='store_true',
                    help='Include tracked Rust source and manifest changes on top of that commit')
args = parser.parse_args()
revision = args.revision
if args.working_tree and args.source_repo is None:
    parser.error('--working-tree requires --source-repo')
if len(revision) != 40 or any(character not in '0123456789abcdef' for character in revision):
    raise SystemExit('Core must be pinned to a full Git commit')
with tempfile.TemporaryDirectory(prefix='rcs-core-vendor-') as temporary:
    temporary = Path(temporary)
    source = args.source_repo
    if source is None:
        source = temporary / 'upstream'
        subprocess.run(['git', 'init', '--quiet', str(source)], check=True)
        subprocess.run(['git', '-C', str(source), 'fetch', '--depth=1', source_url, revision], check=True)
    def git(*arguments):
        return subprocess.check_output(['git', '-C', str(source), *arguments])
    if git('rev-parse', revision + '^{commit}').decode().strip() != revision:
        raise SystemExit('Upstream revision mismatch')
    archive = git('archive', '--format=tar', revision)
    staged = temporary / 'rustclipsync-core'
    staged.mkdir()
    with tarfile.open(fileobj=io.BytesIO(archive)) as stream:
        for entry in stream:
            path = PurePosixPath(entry.name)
            if path.is_absolute() or '..' in path.parts or not (entry.isdir() or entry.isfile()):
                raise SystemExit('Unexpected upstream archive entry')
            destination = staged / entry.name
            if entry.isdir():
                destination.mkdir(parents=True, exist_ok=True)
            else:
                destination.parent.mkdir(parents=True, exist_ok=True)
                destination.write_bytes(stream.extractfile(entry).read())
                os.chmod(destination, entry.mode & 0o777)
    if args.working_tree:
        if git('rev-parse', 'HEAD').decode().strip() != revision:
            raise SystemExit('Working tree HEAD differs from the requested base revision')
        paths = ('Cargo.toml', 'src', 'README.md', 'README-ZH.md')
        for name in git('diff', '--no-renames', '--name-only', '-z', revision, '--', *paths).decode().split('\0'):
            if not name:
                continue
            local = source / name
            destination = staged / name
            if local.is_symlink():
                raise SystemExit(f'Unexpected upstream symlink: {name}')
            if local.is_file():
                destination.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(local, destination)
            else:
                destination.unlink(missing_ok=True)
    files = {str(file.relative_to(staged)): hashlib.sha256(file.read_bytes()).hexdigest()
             for file in sorted(staged.rglob('*')) if file.is_file()}
    checksums = json.dumps({'files': files, 'package': None}, indent=2, sort_keys=True) + '\n'
    (staged / '.cargo-checksum.json').write_text(checksums)
    provenance = {'source_url': source_url, 'revision': revision,
                  'upstream_tree': git('rev-parse', revision + '^{tree}').decode().strip(),
                  'git_archive_sha256': hashlib.sha256(archive).hexdigest(),
                  'snapshot_kind': 'working-tree' if args.working_tree else 'git-archive',
                  'snapshot_checksums_sha256': hashlib.sha256(checksums.encode()).hexdigest(),
                  'snapshot_file_count': len(files), 'license': 'MIT'}
    destination = root / 'vendor' / 'rustclipsync-core'
    if destination.exists():
        shutil.rmtree(destination)
    shutil.copytree(staged, destination)
    provenance_path.write_text(json.dumps(provenance, indent=2, sort_keys=True) + '\n')
    print(f"Exported core {provenance['snapshot_kind']} from {revision}; files: {len(files)}")
