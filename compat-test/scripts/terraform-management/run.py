"""Run only against two disposable, freshly bootstrapped servers. No production state is used."""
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


def main():
    if os.environ.get("COMPAT_WRITE_ENABLED") != "true":
        raise SystemExit("Set COMPAT_WRITE_ENABLED=true only on disposable instances")
    version = os.environ.get("COMPAT_PROVIDER_VERSION", "1.23.0")
    if version not in ("1.23.0", "1.24.0"):
        raise SystemExit("Choose provider 1.23.0 or 1.24.0")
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
                for address, name in RESOURCES.items():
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
