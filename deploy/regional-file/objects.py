"""Both ends admit only immutable file-store object keys from this lab."""
import os
from pathlib import Path
import re
import stat

ROOT = Path("/blobs")
STORES = tuple(os.getenv("FILE_STORES", "default").split(","))
if not all(re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._-]*", name) for name in STORES):
    raise ValueError("invalid file store name")
ALLOWED = re.compile(
    r"repositories/[a-zA-Z0-9._-]+/blobs/v2/[0-9a-f]{2}/[0-9a-f]{2}/([0-9a-f]{64})/"
    r"[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}"
)


def resolve(store, key):
    match = ALLOWED.fullmatch(key)
    if store not in STORES or not match or ".." in Path(key).parts or "/./" in key:
        raise ValueError("invalid object")
    if key.split("/")[4:6] != [match[1][:2], match[1][2:4]]:
        raise ValueError("invalid digest shard")
    path = ROOT / store / key
    if path.resolve() != path or (path.exists() and not stat.S_ISREG(path.lstat().st_mode)):
        raise ValueError("unexpected path")
    return path, match[1]
