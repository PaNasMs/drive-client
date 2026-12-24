"""Build and smoke-test the native application image on its target platform."""
from pathlib import Path
import os
import platform
import shutil
import struct
import subprocess
import sys
import xml.etree.ElementTree as ET

os.chdir(Path(__file__).resolve().parents[1])
system = platform.system()
version = ET.parse("pom.xml").findtext("{*}version")
assert version and version.replace(".", "").isdigit()
if os.getenv("GITHUB_REF", "").startswith("refs/tags/"):
    assert os.environ["GITHUB_REF"] == "refs/tags/v" + version
name = "PaNas Drive"
target = Path("target")
app = target / "app"
native = target / "native"
release = target / "release"
release.mkdir(exist_ok=True)
for source in ("NOTICE", "LICENSE"):
    shutil.copy(source, app)
icon = Path("src/main/resources/icon.png")
extension = {"Darwin": ".app"}.get(system, "")
image = native / (name + extension)
if image.exists():
    sys.exit("Run mvn clean package before rebuilding the application image")
formats = {"Linux": ["deb", "rpm"], "Darwin": ["dmg"], "Windows": ["msi", "exe"]}[system]
if system == "Windows":
    png = Path("packaging/small.png").read_bytes()
    icon = target / "drive.ico"
    icon.write_bytes(struct.pack("<HHHBBBBHHII", 0, 1, 1, 0, 0, 0, 0, 1, 32, len(png), 22) + png)
elif system == "Darwin":
    png = icon.read_bytes()
    icon = target / "drive.icns"
    icon.write_bytes(b"icns" + struct.pack(">I", 16 + len(png)) + b"ic10" + struct.pack(">I", 8 + len(png)) + png)
# Apple requires a positive first component in the bundle build number.
bundle = "1." + version[2:] if system == "Darwin" and version.startswith("0.") else version
common = ["jpackage", "--name", name, "--vendor", "PaNasMs", "--app-version", bundle,
          "--description", "Sync files with a PaNasMs NAS"]
options = {"Windows": ["--win-menu", "--win-shortcut", "--win-per-user-install",
                       "--win-upgrade-uuid", "944803ed-7a6a-4595-918c-d37fd0476a71"],
           "Linux": ["--linux-package-name", "panas-drive", "--linux-shortcut",
                     "--linux-menu-group", "Network", "--linux-app-category", "Network"],
           "Darwin": []}
modules = ("java.base,java.desktop,java.net.http,java.logging,java.naming,java.prefs,java.sql,"
           "java.management,java.security.jgss,jdk.crypto.ec,jdk.unsupported,jdk.unsupported.desktop,"
           "jdk.zipfs,jdk.localedata,jdk.charsets,jdk.security.auth")
fx = [path for path in app.glob("javafx-*.jar") if path.stat().st_size > 1024]
assert len(fx) == 3
args = common + ["--type", "app-image", "--input", str(app), "--dest", str(native),
                 "--main-jar", f"drive-client-{version}.jar", "--main-class", "io.panas.drive.Launcher",
                 "--module-path", os.pathsep.join(map(str, fx)), "--add-modules", modules + ",javafx.controls",
                 "--java-options", "--add-modules=javafx.controls",
                 "--java-options", "--enable-native-access=ALL-UNNAMED,javafx.graphics",
                 "--icon", str(icon)]
if system == "Darwin":
    args += ["--mac-package-identifier", "io.panas.drive"]
subprocess.run(args, check=True)
launcher = image / {"Windows": name + ".exe", "Darwin": "Contents/MacOS/" + name, "Linux": "bin/" + name}[system]
smoke = ["xvfb-run", "-a"] if system == "Linux" else []
try:
    env = os.environ.copy()
    if system == "Darwin":
        env["JAVA_TOOL_OPTIONS"] = "-Dprism.order=sw -Djavafx.verbose=true"
    subprocess.run(smoke + [str(launcher), "--smoke-test"], check=True, timeout=90, env=env)
except subprocess.CalledProcessError:
    if system == "Darwin":
        import time
        subprocess.run(["lldb", "--batch", "-o", "run", "-k", "bt", "--", str(launcher), "--smoke-test"],
                       timeout=60, check=False)
        time.sleep(5)
        for report in (Path.home() / "Library/Logs/DiagnosticReports").glob("PaNas Drive*.ips"):
            print(report.read_text()[:7500])
    raise
for kind in sys.argv[1:] or formats:
    assert kind in formats
    out = target / ("installer-" + kind)
    cmd = common + ["--app-image", str(image), "--type", kind, "--dest", str(out)] + options[system]
    if kind == "deb":
        cmd += ["--linux-package-deps", "libsecret-tools, libgtk-3-0"]
    if kind == "rpm":
        cmd += ["--linux-package-deps", "libsecret, gtk3"]
    subprocess.run(cmd, check=True)
    artifact, = out.glob("*." + kind)
    arch = platform.machine().lower().replace("amd64", "x86_64")
    shutil.copy(artifact, release / f"PaNas-Drive-{version}-{system.lower()}-{arch}.{kind}")
