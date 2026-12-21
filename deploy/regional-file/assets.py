"""Exercise real download handlers with synthetic rows on the lab writer only."""
import hashlib
from matrix import recipes, name, req, regional, catchup
from database import sql, mysql

cases = {
    "raw": "hello.txt",
    "maven2": "team/demo/1.0/demo-1.0.jar",
    "npm": "demo/-/demo-1.0.0.tgz",
    "ohpm": "demo/-/demo-1.0.0.har",
    "pypi": "packages/demo-1.0.tar.gz",
    "cargo": "api/v1/crates/demo/1.0.0/download",
    "pub": "api/archives/demo-1.0.0.tar.gz",
    "composer": "dist/team/demo/1.0.0/demo.zip",
    "go": "example.org/demo/@v/v1.0.0.zip",
    "helm": "demo-1.0.0.tgz",
    "nuget": "v3/flatcontainer/demo/1.0.0/demo.1.0.0.nupkg",
    "rubygems": "gems/demo-1.0.0.gem",
    "yum": "packages/demo-1.0.0-1.x86_64.rpm",
    "terraform": "v1/providers/team/demo/1.0.0/download/linux/amd64",
    "swift": "team/demo/1.0.0.zip",
    "ansiblegalaxy": "api/v3/plugin/ansible/content/published/collections/artifacts/team-demo-1.0.0.tar.gz",
    "conda": "linux-64/demo-1.0.0-0.tar.bz2",
    "conan": "v2/conans/demo/1.0/team/dev/revisions/11111111111111111111111111111111/files/conanfile.py",
    "apt": "pool/main/d/demo/demo_1.0_amd64.deb",
    "alpine": "x86_64/demo-1.0.0-r0.apk",
    "huggingface": "team/demo/resolve/main/demo.txt",
}


def key(*parts):
    digest = hashlib.sha256(b"".join(p.encode() + b"\x00" for p in parts)).hexdigest()
    return f"UNHEX('{digest}')" if mysql else f"decode('{digest}','hex')"


def cached_model():
    commit = "a" * 40
    path = f"team/demo/resolve/{commit}/demo.txt"
    sql(
        "pg",
        f"""
    INSERT INTO asset(repository_id,format,path,path_hash,name,content_type,asset_blob_id,
              kind,size,attributes_json,last_updated_at)
        SELECT p.id,p.format,'{path}',{key(path)},'demo.txt',a.content_type,a.asset_blob_id,
               p.format,a.size,a.attributes_json,a.last_updated_at
        FROM asset a JOIN repository h ON h.id=a.repository_id
        JOIN repository p ON p.name='huggingface-proxy'
        WHERE h.name='raw' AND a.path='hello.txt' AND NOT EXISTS
         (SELECT 1 FROM asset e WHERE e.repository_id=p.id AND e.path='{path}');
    INSERT INTO huggingface_model_revision(repository_id,repo_id,repo_id_hash,commit_hash,observed_at)
        SELECT p.id,'team/demo',{key('huggingface','repo','team/demo')},'{commit}',CURRENT_TIMESTAMP
        FROM repository p WHERE p.name='huggingface-proxy' AND NOT EXISTS
        (SELECT 1 FROM huggingface_model_revision r WHERE r.repository_id=p.id AND r.commit_hash='{commit}');
    INSERT INTO huggingface_file(revision_id,repository_id,repo_id,repo_id_hash,commit_hash,file_path,path_hash,
           asset_id,expected_size,internal_sha256,content_type,file_kind,file_state)
        SELECT r.id,r.repository_id,r.repo_id,r.repo_id_hash,r.commit_hash,'demo.txt',
        {key('huggingface','path','demo.txt')},a.id,a.size,b.sha256,a.content_type,'GIT','READY'
        FROM huggingface_model_revision r JOIN asset a ON a.repository_id=r.repository_id
        JOIN asset_blob b ON b.id=a.asset_blob_id WHERE a.path='{path}' AND r.commit_hash='{commit}'
        AND NOT EXISTS (SELECT 1 FROM huggingface_file f WHERE f.asset_id=a.id);
    """,
    )
    catchup()
    url = "/repository/huggingface-proxy/" + path
    assert req(regional, url)[2] == req(regional, "/repository/raw/hello.txt")[2]
    req(regional, url, "HEAD")
    print("Hugging Face cached model file OK")


def install():
    rows = []
    for recipe in recipes:
        fmt, kind = recipe.split("-")
        if fmt not in cases or kind == "group":
            continue
        path = cases[fmt]
        repo = name(recipe)
        hashed = key(path)
        rows.append(
            f"""INSERT INTO asset(repository_id,format,path,path_hash,name,content_type,asset_blob_id,
              kind,size,attributes_json,last_updated_at)
        SELECT p.id,p.format,'{path}',{hashed},'{path.split('/')[-1]}',a.content_type,a.asset_blob_id,
               p.format,a.size,a.attributes_json,a.last_updated_at
        FROM asset a JOIN repository h ON h.id=a.repository_id
        JOIN repository p ON p.name='{repo}'
        WHERE h.name='raw' AND a.path='hello.txt' AND NOT EXISTS
         (SELECT 1 FROM asset e WHERE e.repository_id=p.id AND e.path='{path}');"""
        )
    sql("pg", "\n".join(rows))
    catchup()


def exercise():
    install()
    cached_model()
    expected = req(regional, "/repository/raw/hello.txt")[2]
    verified = {"huggingface-proxy"}
    hits = 0
    misses = 0
    for fmt, path in cases.items():
        for kind in ("hosted", "proxy", "group"):
            recipe = f"{fmt}-{kind}"
            if recipe not in recipes:
                continue
            url = "/repository/" + name(recipe) + "/" + path
            if (
                fmt
                in (
                    "raw",
                    "maven2",
                    "npm",
                    "pypi",
                    "go",
                    "nuget",
                    "rubygems",
                    "yum",
                    "apt",
                )
                or recipe == "conda-proxy"
            ):
                code = 200
            elif fmt == "helm" and kind != "proxy":
                code = 200
            elif fmt == "ohpm":
                code = 401
            else:
                code = 404
            _, _, data = req(regional, url, ok=(code,))
            req(regional, url, "HEAD", ok=(code,))
            if code == 200:
                assert data and (fmt == "helm" or data == expected), recipe
                verified.add(recipe)
                hits += 1
            else:
                misses += 1
    print("File GET + HEAD", hits, "payloads", misses, "expected misses or challenges")
    return verified


if __name__ == "__main__":
    exercise()
