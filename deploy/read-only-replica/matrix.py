"""Build the recipe matrix from the compiled server's source registry."""
import hashlib
import os
import re
from pathlib import Path
import json
from lab import req, primary, reader, setup, wait
from database import catchup, check_writes

recipes = re.findall(
    r'new RepositoryRecipe\("([^"]+)",',
    next(Path("core/src/main").rglob("RepositoryRecipes.java")).read_text(),
)


def name(recipe):
    return recipe.removesuffix("-hosted").replace("maven2", "maven")


def configure():
    setup()
    existing = {r["name"] for r in json.loads(req(primary, "/internal/repositories")[2])}
    for recipe in sorted(recipes, key=lambda x: x.endswith("-group")):
        repo = name(recipe)
        if repo in existing:
            continue
        fmt, kind = recipe.rsplit("-", 1)
        item = dict(
            name=repo,
            recipe=recipe,
            online=True,
            blobStoreName="default",
            strictContentTypeValidation=True,
        )
        if kind == "proxy":
            item["proxy"] = dict(
                remoteUrl="https://github.com/"
                if fmt == "swift"
                else "https://upstream.example.org/",
                blockOutboundConnections=True,
                contentMaxAgeMinutes=1440,
                metadataMaxAgeMinutes=1440,
            )
        elif kind == "hosted":
            item["hosted"] = dict(writePolicy="ALLOW")
        else:
            item["group"] = dict(memberNames=[name(fmt + "-hosted")])
        try:
            req(primary, "/internal/repositories", "POST", item, ok=(200, 201, 204))
        except RuntimeError as err:
            print(recipe, str(err)[:160])
    catchup()
    actual = {r["name"] for r in json.loads(req(primary, "/internal/repositories")[2])}
    missing = [r for r in recipes if name(r) not in actual]
    print("Configured", len(recipes) - len(missing), "of", len(recipes))
    assert len(recipes) >= 67 and not missing, missing


paths = dict(
    maven2="org/example/demo/1.0/demo-1.0.jar",
    raw="hello.txt",
    helm="demo-1.0.0.tgz",
    docker="lab/demo/manifests/1.0",
    npm="demo",
    ohpm="-/ping",
    pypi="simple/demo/",
    cargo="config.json",
    pub="api/packages/demo",
    composer="packages.json",
    go="example.org/demo/@v/list",
    nuget="index.json",
    rubygems="specs.4.8.gz",
    yum="repodata/repomd.xml",
    terraform="v1/providers/team/demo/versions",
    swift="team/demo",
    ansiblegalaxy="api/",
    conda="linux-64/repodata.json",
    conan="v1/ping",
    apt="dists/stable/InRelease",
    alpine="x86_64/APKINDEX.tar.gz",
    r="src/contrib/PACKAGES",
    huggingface="api/models/demo/model",
    gitlfs="info/lfs/objects/" + "c" * 64,
)


def route(recipe):
    fmt = recipe.split("-")[0]
    return ("/v2/" if fmt == "docker" else "/repository/") + name(recipe) + "/" + paths[fmt]


def fixture():
    # Mirror a cached Raw asset on the lab primary without a real upstream.
    from database import sql

    sql(
        "pg",
        """INSERT INTO asset(repository_id,format,path,path_hash,name,content_type,asset_blob_id,
              kind,size,attributes_json,last_updated_at)
        SELECT p.id,a.format,a.path,a.path_hash,a.name,a.content_type,a.asset_blob_id,
               a.kind,a.size,a.attributes_json,a.last_updated_at
        FROM asset a JOIN repository h ON h.id=a.repository_id
        JOIN repository p ON p.name='raw-proxy'
        WHERE h.name='raw' AND a.path='hello.txt' AND NOT EXISTS
         (SELECT 1 FROM asset e WHERE e.repository_id=p.id AND e.path=a.path)""",
    )
    catchup()


def git_lfs():
    body = os.urandom(96)
    oid = hashlib.sha256(body).hexdigest()

    def batch(site, operation, status=200):
        data = {"operation": operation, "objects": [{"oid": oid, "size": len(body)}]}
        result = req(
            site,
            "/repository/gitlfs/info/lfs/objects/batch",
            "POST",
            json.dumps(data).encode(),
            headers={"Content-Type": "application/vnd.git-lfs+json"},
            ok=(status,),
        )
        if status == 200:
            return json.loads(result[2])["objects"][0]

    batch(reader, "upload", 405)
    assert batch(reader, "download")["error"]["code"] == 404
    action = batch(primary, "upload")["actions"]["upload"]
    req(
        primary,
        action["href"].removeprefix(primary),
        "PUT",
        body,
        headers=action["header"],
        ok=(200, 201, 204),
    )
    catchup()
    download = batch(reader, "download")["actions"]["download"]["href"]
    assert download.startswith(reader + "/")
    assert req(reader, download.removeprefix(reader))[2] == body
    print("Git LFS batch, upload denial and download OK")


def matrix():
    configure()
    fixture()
    wait(reader, "/v2/", (401,))
    hits = []
    misses = []
    for recipe in recipes:
        path = route(recipe)
        code, _, body = req(reader, path, ok=(200, 404))
        # The stock Conan v1 ping only implements GET.
        if recipe.startswith("conan-"):
            assert code == 200
            req(primary, path, "HEAD", ok=(404,))
        req(reader, path, "HEAD", ok=(404 if recipe.startswith("conan-") else code,))
        for method in ("POST", "PUT", "DELETE", "PATCH"):
            req(reader, path, method, ok=(405,))
        if code == 200:
            assert body or recipe.startswith(("ohpm-", "conan-")), recipe
            hits.append(recipe)
        else:
            misses.append(recipe)
    print(
        "GET + HEAD and write denial",
        len(hits),
        "hits",
        len(misses),
        "missing",
        len(paths),
        "formats",
    )
    for recipe in ("maven2-group", "raw-proxy", "raw-group", "helm-group", "docker-group"):
        hosted = recipe.split("-")[0] + "-hosted"
        assert req(reader, route(recipe))[2] == req(primary, route(hosted))[2], recipe
    assert b"demo" in req(reader, "/repository/helm-group/index.yaml")[2]
    print("Maven, Raw, Helm, Docker groups and cached Raw proxy match source")
    for action in ("new", "finalize/foobar"):
        for method in ("GET", "HEAD"):
            req(reader, "/repository/pub/api/packages/versions/" + action, method, ok=(401, 405))
    git_lfs()
    token = req(reader, "/repository/conan/v2/users/authenticate")[2].decode()
    for repo, status in [("conan", 200), ("conan-proxy", 401)]:
        req(
            reader,
            f"/repository/{repo}/v2/users/check_credentials",
            auth="Bearer " + token,
            ok=(status,),
        )
    print("Conan bearer accepted only for its repository")
    check_writes()
    return {"gitlfs-hosted", "docker-hosted", "docker-group"}


if __name__ == "__main__":
    matrix()
