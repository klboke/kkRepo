"""Verify a second file store, persistent index hits and repair of changed files."""
import os
import uuid
from database import catchup, destination
from lab import primary, reader, req
from verify import lookup, sync


def seed():
    url = "/repository/raw-alt/" + uuid.uuid4().hex + ".bin"
    data = os.urandom(65536)
    req(primary, url, "PUT", data, ok=(200, 201, 204))
    catchup()
    key = lookup(data).relative_to(destination / "default")
    assert not (destination / "default" / key).exists()
    return url, data, destination / "packages" / key


def verify():
    url, data, path = seed()
    assert not path.exists()
    assert req(reader, url)[2] == path.read_bytes() == data
    sync("https")
    for mode in ("https", "sftp"):
        warm = sync(mode)
        assert warm["skipped"] > 1 and warm["copied"] == warm["present"] == 0
        url, data, path = seed()
        delta = sync(mode)
        assert delta["copied"] == 1 and delta["bytes"] == len(data)
        assert delta["skipped"] == warm["skipped"] and not delta["present"]
        assert req(reader, url)[2] == data
        os.utime(path)
        assert sync(mode)["present"] == 1
        path.write_bytes(bytes(len(data)))
        assert sync(mode)["copied"] == 1 and path.read_bytes() == data
        path.unlink()
        assert sync(mode)["copied"] == 1 and path.read_bytes() == data
        print(mode, "second store, incremental sync, corruption and missing file recovery OK")


if __name__ == "__main__":
    verify()
