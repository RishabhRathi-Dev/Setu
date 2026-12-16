"""Check distribution contents against the built server's JAR manifest."""
import importlib.util
from pathlib import Path
import tempfile
import unittest
import zipfile

SPEC = importlib.util.spec_from_file_location("package_distribution", Path(__file__).with_name("package-distribution.py"))
DISTRIBUTION = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(DISTRIBUTION)


class PackageDistributionTests(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        (self.root / "pom.xml").write_text(
            '<project xmlns="http://maven.apache.org/POM/4.0.0"><version>2</version></project>', encoding="utf-8")
        for name in ("LICENSE", "docs/distribution.md", "scripts/start-broker.sh", "scripts/start-broker.ps1"):
            path = self.root / name
            path.parent.mkdir(exist_ok=True)
            path.touch()
        self.server = self.root / "setu-server/target/setu-server-2.jar"
        lib = self.server.parent / "lib"
        lib.mkdir(parents=True)
        for name in ("core-1.jar", "core-2.jar", "client-2.jar"):
            (lib / name).write_bytes(name.encode())

    def write_server(self, headers):
        with zipfile.ZipFile(self.server, "w") as jar:
            jar.writestr("META-INF/MANIFEST.MF", f"Manifest-Version: 1.0\r\n{headers}\r\n\r\n")

    def test_only_folded_class_path_dependencies_are_packaged_and_checksummed(self):
        self.write_server("Class-Path: lib/core-2.jar lib/cli\r\n ent-2.jar\r\nMain-Class: io.setu.server.SetuServerMain")
        with zipfile.ZipFile(DISTRIBUTION.package(self.root)) as archive:
            self.assertCountEqual(["setu-2/lib/core-2.jar", "setu-2/lib/client-2.jar"],
                                  [name for name in archive.namelist() if name.startswith("setu-2/lib/")])
            checksums = archive.read("setu-2/SHA256SUMS").decode()
            self.assertIn("  lib/core-2.jar\n", checksums)
            self.assertIn("  lib/client-2.jar\n", checksums)
            self.assertNotIn("core-1.jar", checksums)

    def test_missing_dependency_rejects_incomplete_distribution(self):
        self.write_server("Class-Path: lib/core-2.jar lib/missing.jar")
        with self.assertRaisesRegex(SystemExit, r"lib/missing\.jar"):
            DISTRIBUTION.package(self.root)

    def test_missing_or_empty_main_class_path_rejects_unlisted_libraries(self):
        for headers in ("Main-Class: io.setu.server.SetuServerMain", "Class-Path: ",
                        "\r\nName: example.class\r\nClass-Path: lib/core-1.jar"):
            with self.subTest(headers=headers):
                self.write_server(headers)
                with self.assertRaisesRegex(SystemExit, "Class-Path"):
                    DISTRIBUTION.package(self.root)


if __name__ == "__main__":
    unittest.main()
