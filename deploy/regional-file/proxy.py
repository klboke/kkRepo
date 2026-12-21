"""Populate protocol-specific cache rows in the isolated writer without an Internet upstream."""
import hashlib
import json
import re
from assets import key
from database import sql, catchup


def populate(name):
    if not re.fullmatch("lab[0-9a-f]{6}", name):
        raise ValueError("unexpected test coordinate")
    url = "https://upstream.example.org/"
    fp = hashlib.sha256(f"{len(url)}:{url};0:;0:;0:;0:;".encode()).hexdigest()
    chart = f"{name}-1.0.0.tgz"
    query = f"""
    INSERT INTO component(repository_id, format, namespace, name, version, kind, coordinate_hash,
                 attributes_json, last_updated_at)
      SELECT p.id,c.format,c.namespace,c.name,c.version,c.kind,c.coordinate_hash,c.attributes_json,c.last_updated_at
      FROM component c JOIN repository h ON h.id=c.repository_id
      JOIN repository p ON p.name=concat(h.name,'-proxy')
      WHERE c.name='{name}' AND NOT EXISTS
        (SELECT 1 FROM component e WHERE e.repository_id=p.id AND e.coordinate_hash=c.coordinate_hash);
    INSERT INTO asset(repository_id,component_id,format,path,path_hash,name,content_type,asset_blob_id,
              kind,size,attributes_json,last_updated_at)
      SELECT p.id,d.id,a.format,a.path,a.path_hash,a.name,a.content_type,a.asset_blob_id,
             a.kind,a.size,a.attributes_json,a.last_updated_at
      FROM asset a JOIN repository h ON h.id=a.repository_id
      JOIN repository p ON p.name=concat(h.name,'-proxy')
      LEFT JOIN component c ON c.id=a.component_id
      LEFT JOIN component d ON d.repository_id=p.id AND d.coordinate_hash=c.coordinate_hash
      WHERE (LOWER(a.path) LIKE '%{name}%' OR h.name='docker') AND NOT EXISTS
        (SELECT 1 FROM asset e WHERE e.repository_id=p.id AND e.path=a.path);
    INSERT INTO asset(repository_id,format,path,path_hash,name,content_type,asset_blob_id,
              kind,size,attributes_json,last_updated_at)
      SELECT p.id,a.format,'{chart}',{key(chart)},'{chart}',a.content_type,a.asset_blob_id,
             a.kind,a.size,'{{"helmProxyConfiguration":"{fp}"}}',a.last_updated_at
      FROM asset a JOIN repository h ON h.id=a.repository_id
      JOIN repository p ON p.name='helm-proxy'
      WHERE h.name='helm' AND a.path='demo-1.0.0.tgz' AND NOT EXISTS
        (SELECT 1 FROM asset e WHERE e.repository_id=p.id AND e.path='{chart}');
    INSERT INTO docker_manifest(repository_id,image_name,image_name_hash,digest_algorithm,digest,
                digest_hash,media_type,asset_id,size,attributes_json)
      SELECT p.id,m.image_name,m.image_name_hash,m.digest_algorithm,m.digest,m.digest_hash,m.media_type,
             d.id,m.size,m.attributes_json
      FROM docker_manifest m JOIN repository h ON h.id=m.repository_id AND h.name='docker'
      JOIN repository p ON p.name='docker-proxy'
      JOIN asset a ON a.id=m.asset_id JOIN asset d ON d.repository_id=p.id AND d.path_hash=a.path_hash
      WHERE m.deleted_at IS NULL AND NOT EXISTS
         (SELECT 1 FROM docker_manifest e WHERE e.repository_id=p.id AND e.digest_hash=m.digest_hash);
    INSERT INTO swift_release(repository_id,component_id,archive_asset_id,scope_lc,scope_display,name_lc,
                name_display,version,published_at,metadata_json,archive_sha256,source_kind,revision,status)
      SELECT p.id,d.id,b.id,s.scope_lc,s.scope_display,s.name_lc,s.name_display,s.version,s.published_at,
             s.metadata_json,s.archive_sha256,'PROXY',s.revision,s.status
      FROM swift_release s JOIN repository h ON h.id=s.repository_id AND h.name='swift'
      JOIN repository p ON p.name='swift-proxy'
      JOIN component d ON d.repository_id=p.id AND d.name=s.name_lc
      JOIN asset a ON a.id=s.archive_asset_id JOIN asset b ON b.repository_id=p.id AND b.path_hash=a.path_hash
      WHERE s.name_lc='{name}' AND NOT EXISTS (SELECT 1 FROM swift_release e WHERE e.component_id=d.id);
    INSERT INTO ansible_collection_version(repository_id,component_id,artifact_asset_id,namespace_lc,
                namespace_display,name_lc,name_display,version_original,version_normalized,artifact_filename,
                artifact_sha256,artifact_size,metadata_json,dependencies_json,source_kind,revision,state,published_at)
      SELECT p.id,d.id,b.id,s.namespace_lc,s.namespace_display,s.name_lc,s.name_display,s.version_original,
             s.version_normalized,s.artifact_filename,s.artifact_sha256,s.artifact_size,s.metadata_json,
             s.dependencies_json,'PROXY',s.revision,s.state,s.published_at
      FROM ansible_collection_version s JOIN repository h ON h.id=s.repository_id AND h.name='ansiblegalaxy'
      JOIN repository p ON p.name='ansiblegalaxy-proxy'
      JOIN component d ON d.repository_id=p.id AND d.name=s.name_lc
      JOIN asset a ON a.id=s.artifact_asset_id JOIN asset b ON b.repository_id=p.id AND b.path_hash=a.path_hash
      WHERE s.name_lc='{name}' AND NOT EXISTS
        (SELECT 1 FROM ansible_collection_version e WHERE e.component_id=d.id);
    INSERT INTO conan_recipe(repository_id,component_id,coordinate_hash,name_key,version_key,user_key,channel_key)
      SELECT p.id,d.id,c.coordinate_hash,c.name_key,c.version_key,c.user_key,c.channel_key
      FROM conan_recipe c JOIN repository h ON h.id=c.repository_id AND h.name='conan'
      JOIN repository p ON p.name='conan-proxy'
      JOIN component d ON d.repository_id=p.id AND d.name=c.name_key
      WHERE c.name_key='{name}' AND NOT EXISTS (SELECT 1 FROM conan_recipe e WHERE e.component_id=d.id);
    INSERT INTO conan_recipe_revision(recipe_id,rrev,rrev_hash,manifest_sha256,source_kind,status,
              repository_revision,published_at)
      SELECT d.id,v.rrev,v.rrev_hash,v.manifest_sha256,'PROXY',v.status,v.repository_revision,v.published_at
      FROM conan_recipe_revision v JOIN conan_recipe c ON c.id=v.recipe_id
      JOIN repository h ON h.id=c.repository_id AND h.name='conan'
      JOIN repository p ON p.name='conan-proxy'
      JOIN conan_recipe d ON d.repository_id=p.id AND d.coordinate_hash=c.coordinate_hash
      WHERE c.name_key='{name}' AND NOT EXISTS (SELECT 1 FROM conan_recipe_revision e WHERE e.recipe_id=d.id);
    INSERT INTO conan_revision_file(owner_kind,owner_id,path_value,path_hash,asset_id,md5,sha1,sha256,
              size_bytes,content_type,source_repository_id)
      SELECT 'RECIPE',w.id,f.path_value,f.path_hash,b.id,f.md5,f.sha1,f.sha256,f.size_bytes,f.content_type,p.id
      FROM conan_revision_file f JOIN conan_recipe_revision v ON v.id=f.owner_id AND f.owner_kind='RECIPE'
      JOIN conan_recipe c ON c.id=v.recipe_id JOIN repository h ON h.id=c.repository_id AND h.name='conan'
      JOIN repository p ON p.name='conan-proxy'
      JOIN conan_recipe d ON d.repository_id=p.id AND d.coordinate_hash=c.coordinate_hash
      JOIN conan_recipe_revision w ON w.recipe_id=d.id AND w.rrev_hash=v.rrev_hash
      JOIN asset a ON a.id=f.asset_id JOIN asset b ON b.repository_id=p.id AND b.path_hash=a.path_hash
      WHERE c.name_key='{name}' AND NOT EXISTS (SELECT 1 FROM conan_revision_file e WHERE e.asset_id=b.id);
    """
    sql("pg", query)
    cached_ohpm(name)
    catchup()


def cached_ohpm(name):
    def fingerprint(text):
        return hashlib.sha256(text.encode() + b"\x00").hexdigest()

    url = "https://upstream.example.org/"
    source = fingerprint(
        json.dumps([url, None, None, None, None, [], "ALLOWLIST"], separators=(",", ":"))
    )
    meta = json.loads(
        sql(
            "pg",
            f"SELECT a.attributes_json FROM asset a JOIN repository r ON r.id=a.repository_id WHERE r.name='ohpm' AND a.path='{name}'",
        )
    )["ohpmMetadata"]
    dist = meta["versions"]["1.0.0"]["dist"]
    path = dist["tarball"]
    dist["tarball"] = url + path
    identity = source + ":" + fingerprint(dist["tarball"]) + ":" + dist["integrity"]
    for p, t, attrs in [
        (name, "METADATA", {"ohpmProxyMetadata": meta, "ohpmProxySource": source}),
        (path, "CONTENT", {"ohpmProxySource": identity}),
    ]:
        version = sql(
            "pg",
            f"SELECT version FROM cache_version WHERE name=concat('repo:',(SELECT id FROM repository WHERE name='ohpm-proxy'),':{t}')",
        )
        attrs["cache"] = dict(
            type=t, cache_token=version or "0", last_verified="2025-01-01T00:00:00Z"
        )
        data = json.dumps(attrs).replace("'", "''")
        sql(
            "pg",
            f"UPDATE asset SET attributes_json='{data}' WHERE repository_id=(SELECT id FROM repository WHERE name='ohpm-proxy') AND path='{p}'",
        )
