"""Prepare an explicit external D06 class allowlist and local acceptance gateway.

This copies no JUnit, fixture or complete test classpath. The separately invoked
launcher still checks the actual database before it creates a synthetic provider
or the harness-only issuance receipt schema. No ordinary runtime is modified.
"""

import argparse
import hashlib
import json
from pathlib import Path
import shutil
import zipfile


ROOT = Path(__file__).resolve().parents[2]
SOURCE = ROOT / "backend/target/test-classes"
DESTINATION = ROOT / "artifacts/d06-e2e-runtime"
OWNER_MARKER = "D06 explicit isolated external classpath\n"
CLASS_ROOTS = (
    "com/xksystem/logistics/tms/internal/D06ProductionBridge",
    "com/xksystem/logistics/tms/internal/D06SyntheticPolicies",
    "com/xksystem/acceptance/d06/D06E2eApplication",
    "com/xksystem/acceptance/d06/D06HttpConfiguration",
    "com/xksystem/acceptance/d06/D06HttpController",
)


def digest(data):
    return hashlib.sha256(data).hexdigest()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--https-port", required=True, type=int)
    args = parser.parse_args()
    reserved = {8000, 8001, 8080, 8081, 8082, 8083, 8085, 9222, 31460, 50002}
    if not 1024 <= args.https_port <= 65535 or args.https_port in reserved:
        parser.error("Use an unused non-system loopback HTTPS port")
    files = []
    for relative in CLASS_ROOTS:
        parent = SOURCE / Path(relative).parent
        name = Path(relative).name
        main_class = parent / (name + ".class")
        if not main_class.is_file() or main_class.is_symlink():
            raise SystemExit("Compile every explicitly allowed D06 runtime class first")
        files.append(main_class)
        files.extend(sorted(parent.glob(name + "$*.class")))
    if len(files) != len(set(files)) or any(p.is_symlink() for p in files):
        raise SystemExit("The external runtime class list is not safe and unique")
    for path in files:
        if b"org/junit/" in path.read_bytes():
            raise SystemExit("JUnit-dependent classes cannot enter the external runtime")
    jar = ROOT / "backend/target/xk-logistics-0.1.0-SNAPSHOT.jar"
    with zipfile.ZipFile(jar) as archive:
        if any(name.startswith("BOOT-INF/classes/") and
               ("D06" in name or "acceptance/d06/" in name) for name in archive.namelist()):
            raise SystemExit("D06 acceptance code must not be packaged in the normal JAR")
    if DESTINATION.exists():
        marker = DESTINATION / ".d06-runtime-owned"
        if DESTINATION.is_symlink() or not DESTINATION.is_dir() or not marker.is_file() or marker.read_text() != OWNER_MARKER:
            raise SystemExit("Refusing to replace an unowned runtime directory")
        shutil.rmtree(DESTINATION)
    DESTINATION.mkdir(parents=True, mode=0o755)
    # Evidence commands use umask077; the mounted public classpath must remain
    # traversable by the normal container UID10001, including its root itself.
    DESTINATION.chmod(0o755)
    rows = []
    for path in files:
        relative = path.relative_to(SOURCE)
        target = DESTINATION / relative
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(path, target)
        target.chmod(0o644)
        rows.append({"path": relative.as_posix(), "sha256": digest(target.read_bytes())})
    for directory in DESTINATION.rglob("*"):
        if directory.is_dir():
            directory.chmod(0o755)
    (DESTINATION / ".d06-runtime-owned").write_text(OWNER_MARKER)
    (DESTINATION / ".d06-runtime-owned").chmod(0o644)

    source_conf = (ROOT / "infrastructure/nginx-dev.conf").read_text()
    anchor = "    location /api/ {\n"
    if source_conf.count(anchor) != 1 or source_conf.count("proxy_set_header X-Forwarded-Port 8443;") != 3:
        raise SystemExit("Review the changed ordinary gateway before preparing acceptance")
    locations = """    # Standalone built acceptance entry; absent from the ordinary gateway.
    location = /__d06__ { return 308 /__d06__/; }
    location /__d06__/ {
        alias /usr/share/nginx/d06/;
        index index.html;
        autoindex off;
        add_header Cache-Control "no-store" always;
        add_header X-Robots-Tag "noindex, nofollow" always;
    }
"""
    prepared = source_conf.replace(anchor, locations + anchor, 1).replace(
        "proxy_set_header X-Forwarded-Port 8443;",
        f"proxy_set_header X-Forwarded-Port {args.https_port};")
    gateway = ROOT / "artifacts/d06-gateway.conf"
    gateway.write_text(prepared)
    gateway.chmod(0o644)
    manifest = {
        "scope": "Only explicit isolated D06 external runtime and gateway",
        "normalJarExcludesD06": True,
        "normalJarSha256": digest(jar.read_bytes()),
        "baseGatewaySha256": digest(source_conf.encode()),
        "preparedGatewaySha256": digest(prepared.encode()),
        "httpsPort": args.https_port,
        "classes": rows,
    }
    (ROOT / "artifacts/d06-runtime-manifest.json").write_text(json.dumps(manifest, indent=2) + "\n")
    print(json.dumps({"status": "PREPARED_NOT_TESTED", "classes": len(rows),
                      "normalJarExcludesD06": True, "gatewaySha256": manifest["preparedGatewaySha256"]}))


if __name__ == "__main__":
    main()
