"""Resolve fresh packages with native clients and isolated client caches."""
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import threading
import os
import secrets
import struct
import subprocess
import tempfile
from pathlib import Path
from urllib.parse import urlsplit

from lab import basic, env, primary, reader, req
from database import catchup, check_writes
from packages import packed, multipart, binary


def verify(home):
    name = "sample" + secrets.token_hex(4)
    url = reader + "/repository/"
    password = env["ADMINPASS"]

    def run(*args, **options):
        result = subprocess.run(
            args,
            cwd=home,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            timeout=60,
            text=True,
            env={
                k: os.environ[k]
                for k in ("PATH", "JAVA_HOME", "TMPDIR", "LANG", "RUSTUP_HOME")
                if k in os.environ
            }
            | {"HOME": str(home)}
            | options,
        )
        if result.returncode:
            output = result.stdout.replace(password, "***").replace(basic[6:], "***")
            raise RuntimeError(f"{args[0]} failed: {output[-1800:]}")
        print(Path(args[0]).name, "OK")

    (home / ".netrc").write_text(f"machine 127.0.0.1 login admin password {password}\n")
    (home / ".netrc").chmod(0o600)
    config = home / "helm.yaml"
    config.write_text(
        f"""apiVersion: v1
repositories:
  - name: local
    url: {url}helm
    username: admin
    password: {password}
"""
    )
    config.chmod(0o600)
    helm_env = dict(HELM_REPOSITORY_CONFIG=str(config), HELM_REPOSITORY_CACHE=str(home / "index"))
    run("helm", "repo", "update", "local", **helm_env)
    run("helm", "pull", "local/demo", "--version", "1.0.0", **helm_env)
    assert (home / "demo-1.0.0.tgz").read_bytes() == req(
        primary, "/repository/helm/demo-1.0.0.tgz"
    )[2]

    pom = f"""<project><modelVersion>4.0.0</modelVersion><groupId>org.example</groupId>
<artifactId>{name}</artifactId><version>1.0</version><packaging>pom</packaging></project>"""
    pom_path = f"org/example/{name}/1.0/{name}-1.0.pom"
    req(primary, "/repository/maven/" + pom_path, "PUT", pom.encode(), ok=(200, 201, 204))
    catchup()
    (home / "pom.xml").write_text(
        f"""<project><modelVersion>4.0.0</modelVersion>
<parent><groupId>org.example</groupId><artifactId>{name}</artifactId><version>1.0</version>
<relativePath/></parent><artifactId>probe</artifactId></project>"""
    )
    (home / "settings.xml").write_text(
        f"""<settings><servers><server><id>reader</id>
<username>admin</username><password>{password}</password></server></servers>
<mirrors><mirror><id>reader</id><url>{url}maven</url><mirrorOf>*</mirrorOf></mirror></mirrors></settings>"""
    )
    run(
        os.getenv("MVN", "mvn"),
        "-B",
        "-ntp",
        "-s",
        "settings.xml",
        f"-Dmaven.repo.local={home}/repo",
        "validate",
    )
    assert (home / "repo" / pom_path).read_text() == pom

    module = f"example.org/{name}"
    prefix = module + "@v1.0.0/"
    archive = packed(
        {
            prefix + "go.mod": f"module {module}\n\ngo 1.22\n".encode(),
            prefix + "demo.go": b"package demo\n",
        },
        "zip",
    )
    req(primary, "/repository/go/v1.0.0.zip", "PUT", archive, ok=(200, 201, 204))
    catchup()
    (home / "go.mod").write_text("module example.org/client\n\ngo 1.22\n")

    # Go refuses credentials over plain HTTP. Bridge just this random
    # module's three GETs to the authenticated loopback reader.
    class GoProxy(BaseHTTPRequestHandler):
        def do_GET(self):
            if self.path not in {f"/{module}/@v/v1.0.0.{ext}" for ext in ("info", "mod", "zip")}:
                return self.send_error(404)
            data = req(reader, "/repository/go" + self.path)[2]
            self.send_response(200)
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

    with ThreadingHTTPServer(("127.0.0.1", 0), GoProxy) as proxy:
        thread = threading.Thread(target=proxy.serve_forever)
        thread.start()
        try:
            run(
                "go",
                "mod",
                "download",
                module + "@v1.0.0",
                GOPROXY=f"http://127.0.0.1:{proxy.server_port}",
                GOSUMDB="off",
                GOWORK="off",
                GOMODCACHE=str(home / "gomod"),
                GOTOOLCHAIN="local",
            )
        finally:
            proxy.shutdown()
            thread.join()
    assert (home / "gomod" / (module + "@v1.0.0") / "demo.go").read_bytes() == b"package demo\n"

    wheel = name + "-1.0.0-py3-none-any.whl"
    dist = name + "-1.0.0.dist-info/"
    data = packed(
        {
            dist
            + "WHEEL": b"Wheel-Version: 1.0\nGenerator: test\nRoot-Is-Purelib: true\nTag: py3-none-any\n",
            dist + "METADATA": f"Metadata-Version: 2.1\nName: {name}\nVersion: 1.0.0\n".encode(),
            dist + "RECORD": b"",
            name + "/__init__.py": b"",
        },
        "zip",
    )
    body, headers = multipart("pypi.asset", wheel, data)
    req(
        primary,
        "/service/rest/v1/components?repository=pypi",
        "POST",
        body,
        headers=headers,
        ok=(200, 201, 204),
    )
    catchup()
    run(
        "pip3",
        "download",
        "--no-deps",
        "--no-input",
        "--no-cache-dir",
        "--disable-pip-version-check",
        "--only-binary=:all:",
        "--index-url",
        url + "pypi/simple/",
        name + "==1.0.0",
        PIP_CONFIG_FILE=os.devnull,
        PIP_EXTRA_INDEX_URL="",
        PIP_FIND_LINKS="",
    )
    assert (home / wheel).read_bytes() == data

    (home / "index.js").write_text("module.exports = 42;")
    (home / "package.json").write_bytes(
        binary(dict(name=name, version="1.0.0", files=["index.js"]))
    )
    (home / ".npmrc").write_text(
        "".join(
            f"//{urlsplit(host).netloc}/repository/npm/:_auth={basic[6:]}\n"
            for host in (primary, reader)
        )
    )
    npm_env = dict(NPM_CONFIG_USERCONFIG=str(home / ".npmrc"), NPM_CONFIG_CACHE=str(home / "npm"))
    run(
        "npm",
        "publish",
        "--ignore-scripts",
        "--registry",
        primary + "/repository/npm/",
        "--access",
        "public",
        **npm_env,
    )
    catchup()
    npm_env["NPM_CONFIG_CACHE"] = str(home / "npm-reader")
    run("npm", "pack", "--ignore-scripts", "--registry", url + "npm/", name + "@1.0.0", **npm_env)
    filename = name + "-1.0.0.tgz"
    assert (home / filename).read_bytes() == req(primary, f"/repository/npm/{name}/-/{filename}")[2]
    crate = packed(
        {
            name + "-1.0.0/Cargo.toml": f'[package]\nname = "{name}"\nversion = "1.0.0"\n'.encode(),
            name + "-1.0.0/src/lib.rs": b"pub const N: u32 = 1;\n",
        }
    )
    meta = binary(dict(name=name, vers="1.0.0", deps=[], features={}, description="example"))
    req(
        primary,
        "/repository/cargo/api/v1/crates/new",
        "PUT",
        b"".join(struct.pack("<I", len(b)) + b for b in (meta, crate)),
        ok=(200, 201, 204),
    )
    catchup()
    (home / ".cargo").mkdir()
    (home / ".cargo/config.toml").write_text(
        f"""
[registry]
global-credential-providers = ["cargo:token"]
[registries.reader]
index = "sparse+{url}cargo/"
"""
    )
    (home / "Cargo.toml").write_text(
        f"""
[package]
name = "probe"
version = "0.1.0"
edition = "2021"
[dependencies]
{name} = {{ version = "=1.0.0", registry = "reader" }}
"""
    )
    (home / "src").mkdir()
    (home / "src/lib.rs").touch()
    run("cargo", "fetch", CARGO_HOME=str(home / "cargo"), CARGO_REGISTRIES_READER_TOKEN=basic)
    assert next((home / "cargo/registry/cache").rglob(name + "-1.0.0.crate")).read_bytes() == crate
    check_writes()


if __name__ == "__main__":
    with tempfile.TemporaryDirectory() as tmp:
        verify(Path(tmp))
