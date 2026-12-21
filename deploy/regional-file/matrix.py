"""Build the recipe matrix from the compiled server's source registry."""
import hashlib
import os
import re
from pathlib import Path
import json
from lab import req, primary, regional, setup, wait
from database import catchup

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

    assert batch(regional, "download")["error"]["code"] == 404
    action = batch(regional, "upload")["actions"]["upload"]
    req(
        regional,
        action["href"].removeprefix(regional),
        "PUT",
        body,
        headers=action["header"],
        ok=(200, 201, 204),
    )
    catchup()
    download = batch(regional, "download")["actions"]["download"]["href"]
    assert download.startswith(regional + "/")
    assert req(regional, download.removeprefix(regional))[2] == body
    assert req(primary, download.removeprefix(regional))[2] == body
    print("Git LFS upload and cross-region download OK")


def matrix():
    configure()
    fixture()
    wait(regional, "/v2/", (401,))
    for recipe in ("maven2-group", "raw-proxy", "raw-group", "helm-group", "docker-group"):
        hosted = recipe.split("-")[0] + "-hosted"
        assert req(regional, route(recipe))[2] == req(primary, route(hosted))[2], recipe
    assert b"demo" in req(regional, "/repository/helm-group/index.yaml")[2]
    print("Maven, Raw, Helm, Docker groups and cached Raw proxy match source")
    git_lfs()
    return {"gitlfs-hosted", "docker-hosted", "docker-group"}


if __name__ == "__main__":
    matrix()
