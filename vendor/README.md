# Core source snapshot

Cargo builds the versioned source snapshot in this directory. Its MIT license, upstream
base, snapshot kind and checksum manifest are recorded in core-provenance.json.
Other locked crates use crates.io.

Make changes in rustclipsync-core and regenerate this snapshot with Python 3.11+.
Use the full commit ID for a released upstream revision:

```sh
python3 scripts/vendor-core.py --revision FULL_UPSTREAM_SHA
python3 scripts/verify-vendor.py
scripts/check.sh
```

For coordinated development before the upstream change has a published commit, use
`--source-repo path/to/rustclipsync-core --revision FULL_BASE_SHA --working-tree`.
That command includes tracked Rust source changes and records the base commit and
the exact snapshot checksums. Builds are independent of the local source path.
