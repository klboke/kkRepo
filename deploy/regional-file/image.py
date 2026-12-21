"""Actual Docker push and pull in both directions, including a mutable tag."""
import hashlib
import json
from pathlib import Path
import secrets
import subprocess as sp
import tempfile

from lab import basic, primary, regional, req, tar, wait

DOCKER_PATH = "/v2/docker/lab/demo"


def docker_content(site):
    token = json.loads(
        req(
            site,
            "/service/rest/v1/docker/token?service="
            + site.split("//")[1]
            + "&scope=repository:docker/lab/demo:pull,push",
        )[2]
    )
    auth = "Bearer " + token["token"]
    manifest_path = DOCKER_PATH + "/manifests/1.0"
    head = req(site, manifest_path, "HEAD", auth=auth)[1]["Docker-Content-Digest"]
    manifest = req(site, manifest_path, auth=auth)[2]
    assert head == "sha256:" + hashlib.sha256(manifest).hexdigest()
    items = json.loads(manifest)
    for desc in [items["config"], *items["layers"]]:
        blob = req(site, DOCKER_PATH + "/blobs/" + desc["digest"], auth=auth)[2]
        assert len(blob) == desc["size"]
        assert "sha256:" + hashlib.sha256(blob).hexdigest() == desc["digest"]
    print("OCI", site, "manifest, config and layers verified", head[:21])
    return head


def exercise():
    wait(regional, "/v2/", (401,))
    with tempfile.TemporaryDirectory() as home:
        config = Path(home) / "config.json"
        hosts = [site.split("//")[1] for site in (primary, regional)]
        config.write_text(json.dumps({"auths": {h: {"auth": basic.split()[1]} for h in hosts}}))
        cli = ["docker", "--config", home]
        tags = [h + "/docker/lab/demo:1.0" for h in hosts]
        previous = None
        for src, dst in (tags, tags[::-1]):
            sp.run(
                cli + ["import", "-", src],
                input=tar("message", secrets.token_bytes(2048)),
                check=True,
                timeout=60,
            )
            sp.run(cli + ["push", src], check=True, timeout=90)
            digest = docker_content(primary)
            assert digest != previous and digest == docker_content(regional)
            previous = digest
            sp.run(cli + ["pull", dst], check=True, timeout=90)
            assert sp.check_output(
                cli + ["image", "inspect", "-f", "{{.Id}}", src]
            ) == sp.check_output(cli + ["image", "inspect", "-f", "{{.Id}}", dst])
    print("Docker tag overwritten across regions, both directions OK")


if __name__ == "__main__":
    exercise()
