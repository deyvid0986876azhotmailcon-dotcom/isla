# SPDX-License-Identifier: GPL-3.0-or-later
"""Exercise install-ipa.sh without a device."""

import os
from pathlib import Path
import plistlib
import struct
import subprocess
import tarfile
import tempfile
import unittest
import zipfile

INSTALL = Path(__file__).resolve().parents[2] / "scripts/install-ipa.sh"
# Mach-O interface values and layouts from the SDK headers mach/machine.h
# (CPU types), mach-o/fat.h (fat_header, fat_arch) and mach-o/loader.h
# (mach_header_64, load_command and encryption_info_command[_64]).
ARM64 = 0x0100000C
ARM = 12


def thin(cryptid=0, cmd=0x2C):
    command = struct.pack("<6I", cmd, 24, 0, 0, cryptid, 0)
    return struct.pack("<8I", 0xFEEDFACF, ARM64, 0, 2, 1, len(command), 0, 0) + command


def fat(*slices):
    table = struct.pack(">II", 0xCAFEBABE, len(slices))
    offset = 8 + 20 * len(slices)
    for cpu, data in slices:
        table += struct.pack(">5I", cpu, 0, offset, len(data), 0)
        offset += len(data)
    return table + b"".join(data for _, data in slices)


def unsigned_executable():
    # LC_SEGMENT_64 records and section_64 as in signtest.cpp's make_macho.
    segment = "<II16sQQQQIIII"
    text = struct.pack(segment, 0x19, 152, b"__TEXT", 0, 0x8000, 0, 0x8000, 5, 5, 1, 0)
    section = struct.pack("<16s16sQQI28x", b"__text", b"__TEXT", 0x4000, 0x4000, 0x4000)
    link = struct.pack(segment, 0x19, 72, b"__LINKEDIT", 0x8000, 0x4000, 0x8000, 0x100, 1, 1, 0, 0)
    commands = text + section + link
    header = struct.pack("<8I", 0xFEEDFACF, ARM64, 0, 2, 2, len(commands), 0, 0)
    return (header + commands).ljust(0x8100, b"\0")


class AppGroup(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        adb = self.root / "adb"
        adb.write_text("""#!/bin/sh
case "$4" in
  "su -c true") exit 1 ;;
  "run-as local.isla.panel true") exit 0 ;;
  *) cat > "$OUTPUT" ;;
esac
""")
        adb.chmod(0o755)
        self.ipa = self.root / "Demo.ipa"
        self.output = self.root / "input.tar"

    def install(self, group, extension="dev.demo.widget"):
        with zipfile.ZipFile(self.ipa, "w") as archive:
            for path, identifier in [("", "dev.demo"), ("PlugIns/Widget.appex/", extension)]:
                bundle = "Payload/Demo.app/" + path
                info = dict(CFBundleIdentifier=identifier, CFBundleExecutable="Demo")
                archive.writestr(bundle + "Info.plist", plistlib.dumps(info))
                archive.writestr(bundle + "Demo", unsigned_executable())
        env = dict(os.environ, PATH=str(self.root) + os.pathsep + os.environ["PATH"],
                   ANDROID_SERIAL="test", OUTPUT=str(self.output))
        return subprocess.run(["bash", INSTALL, "--app-group", group, self.ipa],
                              env=env, capture_output=True, text=True)

    def test_shared_group(self):
        result = self.install("group.dev.demo")
        self.assertEqual(result.returncode, 0, result.stderr)
        with tarfile.open(self.output) as payload:
            for path, identifier in [("", "dev.demo"), ("PlugIns/Widget.appex/", "dev.demo.widget")]:
                data = payload.extractfile("Payload/Demo.app/" + path + "Demo").read()
                xml = data[data.index(b"<?xml"):data.index(b"</plist>") + len(b"</plist>")]
                entitlements = plistlib.loads(xml)
                self.assertEqual(entitlements["com.apple.security.application-groups"], ["group.dev.demo"])
                self.assertEqual(entitlements["keychain-access-groups"], ["IDROIDAPPS." + identifier])

    def test_reject_unrelated_group(self):
        result = self.install("group.other")
        self.assertIn("expected group.dev.demo", result.stderr)
        self.assertFalse(self.output.exists())

    def test_reject_unrelated_extension(self):
        result = self.install("group.dev.demo", "dev.demo2.widget")
        self.assertIn("unrelated extension", result.stderr)
        self.assertFalse(self.output.exists())


class Preflight(unittest.TestCase):
    def check(self, executable, code, fmt=plistlib.FMT_BINARY, name="Demo", paths=("Demo",), prefix=""):
        with tempfile.TemporaryDirectory() as tmp:
            adb = Path(tmp) / "adb"
            adb.write_text('#!/bin/sh\necho called >&2\nexit 77\n')
            adb.chmod(0o755)
            ipa = Path(tmp) / "Test App.ipa"
            info = dict(CFBundleIdentifier="dev.demo", CFBundleVersion="2", MinimumOSVersion="15")
            if name:
                info["CFBundleExecutable"] = name
            with zipfile.ZipFile(ipa, "w", zipfile.ZIP_DEFLATED) as z:
                if fmt is not None:
                    z.writestr(prefix + "Payload/Demo.app/Info.plist", plistlib.dumps(info, fmt=fmt))
                if executable is not None:
                    for path in paths:
                        z.writestr("Payload/Demo.app/" + path, executable)
            env = dict(os.environ, PATH=tmp + os.pathsep + os.environ["PATH"], ANDROID_SERIAL="")
            result = subprocess.run(["bash", INSTALL, ipa], env=env, capture_output=True, text=True)
            self.assertEqual(result.returncode, code, result.stderr)
            self.assertNotIn("Traceback", result.stderr)
            if code == 77:
                self.assertIn("preflight: dev.demo 2 [arm64] minos=15 cryptid=0", result.stderr)
                self.assertIn("called", result.stderr)
            else:
                self.assertNotIn("called", result.stderr)

    def test_valid(self):
        self.check(thin(), 77)
        self.check(fat((ARM, bytes(28)), (ARM64, thin())), 77, plistlib.FMT_XML)

    def test_encrypted(self):
        self.check(thin(1), 2)
        self.check(thin(1, 0x21), 2)
        self.check(fat((ARM64, thin()), (ARM64, thin(1))), 2)

    def test_member_paths(self):
        self.check(thin(), 77, prefix="././")
        self.check(thin(), 1, prefix="../")
        self.check(thin(), 77, paths=("./Demo",))
        self.check(thin(), 1, paths=("Demo", "./Demo"))
        self.check(thin(), 1, paths=("../Demo",))

    def test_missing(self):
        self.check(thin(), 1, fmt=None)
        self.check(None, 3)
        self.check(thin(), 3, name=None)
        self.check(b"", 3)

    def test_unsupported(self):
        arm = struct.pack("<7I", 0xFEEDFACE, ARM, 9, 2, 0, 0, 0)
        self.check(arm, 4)
        self.check(fat((ARM, arm)), 4)

    def test_truncated(self):
        self.check(thin()[:-1], 1)
        self.check(fat((ARM64, thin()))[:-1], 1)


if __name__ == "__main__":
    unittest.main()
