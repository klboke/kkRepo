"""One Docker upload session can change application nodes between requests."""
import hashlib
import secrets
from urllib.parse import urlsplit

from image import DOCKER_PATH
from lab import req, primary, regional


def exercise(first, second):
    chunks = [secrets.token_bytes(1200000), secrets.token_bytes(320000), secrets.token_bytes(8000)]
    content = b"".join(chunks)
    digest = "sha256:" + hashlib.sha256(content).hexdigest()
    start = DOCKER_PATH + "/blobs/uploads/"
    _, headers, _ = req(first, start, "POST", b"", ok=(202,))
    for site, data in zip((second, first), chunks):
        path = urlsplit(headers["Location"]).path
        assert path.startswith(start)
        _, headers, _ = req(site, path, "PATCH", data, ok=(202,))
    path = urlsplit(headers["Location"]).path
    assert path.startswith(start)
    _, final, _ = req(second, path + "?digest=" + digest, "PUT", chunks[-1], ok=(201,))
    assert final["Docker-Content-Digest"] == digest
    for site in first, second:
        assert req(site, DOCKER_PATH + "/blobs/" + digest)[2] == content
    print("Docker POST/PATCH/PATCH/PUT alternated, final digest and GET OK", first)


if __name__ == "__main__":
    exercise(primary, regional)
    exercise(regional, primary)
