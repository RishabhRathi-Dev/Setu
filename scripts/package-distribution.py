"""Package an already-built broker, launchers and documentation with a SHA-256 manifest."""
import hashlib
from pathlib import Path
import xml.etree.ElementTree as ET
import zipfile

ROOT = Path(__file__).resolve().parents[1]


def runtime_libraries(jar):
    """Match the standalone launcher's classpath even after incremental Maven builds."""
    try:
        with zipfile.ZipFile(jar) as archive:
            manifest = archive.read("META-INF/MANIFEST.MF")
    except (KeyError, zipfile.BadZipFile) as error:
        raise SystemExit(f"Cannot read the server JAR manifest in {jar}") from error
    # Unfold continuation lines before decoding. Only the main section defines the classpath.
    main = manifest.replace(b"\r\n", b"\n").replace(b"\r", b"\n").partition(b"\n\n")[0]
    lines = main.replace(b"\n ", b"").decode("utf-8").splitlines()
    paths = next((line.split(":", 1)[1].split() for line in lines if line.lower().startswith("class-path:")), [])
    if not paths:
        raise SystemExit(f"Missing Class-Path in {jar}")
    available = {f"lib/{path.name}": path for path in (jar.parent / "lib").glob("*.jar")
                 if path.is_file() and not path.is_symlink()}
    missing = sorted(set(paths) - available.keys())
    if missing:
        raise SystemExit("Missing server Class-Path dependencies: " + ", ".join(missing))
    return {name: available[name] for name in paths}


def package(root=ROOT):
    version = ET.parse(root / "pom.xml").findtext("{http://maven.apache.org/POM/4.0.0}version")
    jar = root / "setu-server" / "target" / f"setu-server-{version}.jar"
    if not jar.is_file():
        raise SystemExit("Build first: ./mvnw -pl setu-server -am package")
    entries = {jar.name: jar, "LICENSE": root / "LICENSE", "README.md": root / "docs/distribution.md"}
    entries.update(runtime_libraries(jar))
    for directory in ("config", "docs"):
        for path in (root / directory).rglob("*"):
            if path.is_file() and not path.is_symlink() and "performance" not in path.parts:
                entries[path.relative_to(root).as_posix()] = path
    for name in ("start-broker.sh", "start-broker.ps1"):
        entries["scripts/" + name] = root / "scripts" / name
    output = root / "target" / f"setu-{version}.zip"
    output.parent.mkdir(exist_ok=True)
    manifest = []
    with zipfile.ZipFile(output, "w", zipfile.ZIP_DEFLATED) as archive:
        for name, path in sorted(entries.items()):
            data = path.read_bytes()
            manifest.append(f"{hashlib.sha256(data).hexdigest()}  {name}\n")
            info = zipfile.ZipInfo(f"setu-{version}/{name}", (2026, 1, 1, 0, 0, 0))
            info.compress_type = zipfile.ZIP_DEFLATED
            info.external_attr = (0o100755 if name.endswith(".sh") else 0o100644) << 16
            archive.writestr(info, data)
        archive.writestr(zipfile.ZipInfo(f"setu-{version}/SHA256SUMS", (2026, 1, 1, 0, 0, 0)), "".join(manifest))
    digest = hashlib.sha256(output.read_bytes()).hexdigest()
    output.with_suffix(".zip.sha256").write_text(f"{digest}  {output.name}\n", encoding="utf-8")
    print(output)
    return output


if __name__ == "__main__":
    package()
