#!/usr/bin/env python3
"""
Prune top-level directories in the repo to a keep-list.
- Files at the top level are never touched.
- Symlinked directories are never followed or deleted.
- Dry-run by default; pass --apply to actually delete.
"""
import sys
import shutil
from pathlib import Path

# ---- Folders to KEEP (names only, spaces/dashes/globs are all safe) ----
KEEP = {
    "BdixDhakaFlix",
    "gradle",
    ".github",
    ".git",
}

REPO = Path(".").resolve()
APPLY = "--apply" in sys.argv[1:]


def main() -> int:
    keep, delete = [], []

    for entry in REPO.iterdir():
        if not entry.is_dir():
            continue                 # skip files (e.g. xxxx.json)
        if entry.is_symlink():
            print(f"  ! skipping symlink: {entry.name}")
            continue                 # never follow/delete symlinks
        (keep if entry.name in KEEP else delete).append(entry)

    print("KEEP:")
    for p in sorted(keep):
        print(f"  + {p.name}")
    if not keep:
        print("  (none matched — check KEEP names!)")

    print("DELETE:")
    for p in sorted(delete):
        print(f"  - {p.name}")
    if not delete:
        print("  (nothing to delete)")

    if not APPLY:
        print("\nDRY RUN — no changes. Re-run with --apply to delete.")
        return 0

    for p in delete:
        shutil.rmtree(p)
        print(f"deleted: {p.name}")

    print(f"\nDone. Removed {len(delete)} folder(s).")
    return 0


if __name__ == "__main__":
    sys.exit(main())
