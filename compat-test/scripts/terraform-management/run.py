"""Run only against two disposable, freshly bootstrapped servers. No production state is used."""
import json
import os
from pathlib import Path
import secrets
import shutil
import subprocess
import tempfile

FIXTURE = Path(__file__).with_name("main.tf")
RESOURCES = {
    "blob_store_file.files": "files",
    "routing_rule.deny": "rule",
    "repository_maven2_hosted.releases": "releases",
    "repository_raw_proxy.remote": "remote",
    "repository_raw_group.group": "group",
    "privilege_repository_view.read": "read",
    "repository_maven2_proxy.maven": "maven",
    "repository_docker_proxy.docker": "docker",
    "repository_oci_proxy.oci": "oci",
    "role.reader": "reader",
    "user.local": "user,default",
}


def proxy_matrix():
    """Exercise the remaining unsigned proxy recipes with inert, offline upstreams."""
    special = {
        "apt": {"apt": {"distribution": "stable", "flat": False}},
        "cargo": {"cargo": {"require_authentication": False}},
        "conan": {"conan": {"conan_version": "V2"}},
        "nuget": {"nuget_proxy": {"nuget_version": "V3", "query_cache_item_max_age": 3600}},
        "swift": {"swift": {"require_authentication": False}},
        "terraform": {"terraform": {"require_authentication": False}},
    }
    urls = {"swift": "https://github.com/", "huggingface": "https://huggingface.co/",
            "terraform": "https://registry.terraform.io/", "nuget": "https://api.nuget.org/v3/index.json"}
    formats = ("ansiblegalaxy", "apt", "cargo", "composer", "conan", "conda", "go", "helm",
               "huggingface", "npm", "nuget", "pub", "pypi", "r", "rubygems", "swift", "terraform", "yum")
    return {
        f"sonatyperepo_repository_{fmt}_proxy": {"fixture": {
            "name": "${var.prefix}-" + fmt, "online": False, "storage": "${local.proxy_storage}",
            "negative_cache": "${local.negative_cache}",
            "http_client": {"blocked": True, "auto_block": True, "connection": "${local.connection}"},
            "proxy": {"remote_url": urls.get(fmt, "https://example.org/"),
                      "content_max_age": 1440, "metadata_max_age": 1440},
            **special.get(fmt, {}),
        }} for fmt in formats
    }


def main():
    if os.environ.get("COMPAT_WRITE_ENABLED") != "true":
        raise SystemExit("Set COMPAT_WRITE_ENABLED=true only on disposable instances")
    version = os.environ.get("COMPAT_PROVIDER_VERSION", "1.23.0")
    if version not in ("1.23.0", "1.24.0"):
        raise SystemExit("Choose provider 1.23.0 or 1.24.0")
    extra = proxy_matrix() if os.environ.get("COMPAT_PROXY_MATRIX") == "true" else {}
    resources = dict(RESOURCES)
    for key, value in extra.items():
        resources[key.removeprefix("sonatyperepo_") + ".fixture"] = value["fixture"]["name"].split("-")[-1]
    prefix = "tf-" + secrets.token_hex(6)
    password = "Test1!" + secrets.token_hex(20)
    targets = ("NEXUS", "KKREPO")
    urls = [os.environ[target + "_COMPAT_BASE_URL"].rstrip("/") for target in targets]
    if len(set(urls)) != len(targets):
        raise SystemExit("The two targets must be distinct")
    print("Fixture", prefix, flush=True)
    with tempfile.TemporaryDirectory(prefix="kkrepo-terraform-") as tmp:
        root = Path(tmp)

        def run(target, directory, *args, imported=False, detach=False):
            work = root / directory
            env = {key: value for key, value in os.environ.items()
                   if not key.startswith(("NXRM_", "TF_", "NEXUS_COMPAT_", "KKREPO_COMPAT_"))}
            for key, field in (("URL", "BASE_URL"), ("USERNAME", "USERNAME"), ("PASSWORD", "PASSWORD")):
                env["NXRM_SERVER_" + key] = os.environ[target + "_COMPAT_" + field]
            if os.environ.get("COMPAT_CLEANUP_POLICY") and not detach:
                env["TF_VAR_cleanup_policy"] = os.environ["COMPAT_CLEANUP_POLICY"]
            env.update(CHECKPOINT_DISABLE="1", TF_VAR_prefix=prefix, TF_VAR_password=password, TF_INPUT="0",
                       TF_IN_AUTOMATION="1", TF_VAR_fresh_import=str(imported).lower())
            print(target, directory, *args, flush=True)
            subprocess.run(["terraform", *args], env=env, cwd=work, check=True, timeout=240)

        def init(target, directory):
            work = root / directory
            work.mkdir()
            (work / "main.tf").write_text(FIXTURE.read_text().replace(
                'version = "1.24.0"', f'version = "{version}"'))
            if extra:
                (work / "matrix.tf.json").write_text(json.dumps({"resource": extra}))
            args = ["init", "-backend=false"]
            if os.environ.get("COMPAT_TERRAFORM_MIRROR"):
                args.append("-plugin-dir=" + os.environ["COMPAT_TERRAFORM_MIRROR"])
            run(target, directory, *args)

        owned = []
        try:
            for target in targets:
                init(target, target)
                owned.append(target)
                run(target, target, "apply", "-auto-approve")
                run(target, target, "plan", "-detailed-exitcode")
                imported = "import-" + target
                init(target, imported)
                for address, name in resources.items():
                    run(target, imported, "import", "sonatyperepo_" + address,
                        prefix + "-" + name, imported=True)
                # Neither server returns passwords. The provider imports a disabled firewall as absent.
                run(target, imported, "plan", "-detailed-exitcode", imported=True)
            # Only the cloned state is pointed at the other server, and only for a plan.
            init("KKREPO", "migration")
            shutil.copyfile(root / "NEXUS/terraform.tfstate", root / "migration/terraform.tfstate")
            run("KKREPO", "migration", "plan", "-detailed-exitcode")
            for target in targets:
                run(target, target, "apply", "-auto-approve", "-var=online=false")
                run(target, target, "plan", "-detailed-exitcode", "-var=online=false")
                if os.environ.get("COMPAT_CLEANUP_POLICY"):
                    # Detach the test proxy before deleting it. Never delete the seeded policy.
                    run(target, target, "apply", "-auto-approve", "-var=online=false", detach=True)
        finally:
            failures = []
            for target in reversed(owned):
                try:
                    run(target, target, "destroy", "-auto-approve")
                except subprocess.SubprocessError:
                    failures.append(target)
            if failures:
                raise RuntimeError(f"Check fixture {prefix} on {failures}")


if __name__ == "__main__":
    main()
