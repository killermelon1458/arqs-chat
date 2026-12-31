#!/usr/bin/env python3
"""Tests of release-check.py. Needs no network; leaves the repository as it is."""
import importlib.util, os, subprocess, sys, tempfile, unittest

HERE = os.path.dirname(os.path.abspath(__file__))
sys.dont_write_bytecode = True
spec = importlib.util.spec_from_file_location("check", os.path.join(HERE, "release-check.py"))
check = importlib.util.module_from_spec(spec)
spec.loader.exec_module(check)


class Kinds(unittest.TestCase):
    def test_kinds(self):
        for good in (b'{"kinds":["fixes"]}', b'{"kinds":["major","security","features","fixes"]}'):
            self.assertEqual([], check.kinds_problems(good))
        for bad in (b"", b"[]", b"{}", b'{"kinds":[]}', b'{"kinds":"fixes"}', b'{"kinds":["Fixes"]}', b'{"kinds":[1]}',
                    b'{"kinds":["fixes","fixes"]}', b"\xff", b'{"kinds":["fixes"]}' + b" " * 5000):
            self.assertTrue(check.kinds_problems(bad), bad[:30])


GOOD = "package: name='us.voidpoint.arqs.chat' versionCode='9' versionName='1.2.0' x\n"
KEY = "Signer #1 certificate SHA-256 digest: "


class Apk(unittest.TestCase):
    def test_apk(self):
        self.assertEqual([], check.apk_problems(GOOD, KEY + "a" * 64, "1.2.0"))
        for badging, key, words in (
            (GOOD.replace("chat'", "chat.debug'"), "a" * 64, "test build"), (GOOD.replace("1.2.0", "1.1.0"), "a" * 64, "version 1.1.0"),
            (GOOD + "application-debuggable\n", "a" * 64, "debuggable"), (GOOD, "", "not signed"), (GOOD, check.DEVELOPMENT_KEY, "development key"),
            ("", "a" * 64, "not a readable APK"), (None, "", "not looked at"),
        ):
            problems = check.apk_problems(badging, KEY + key, "1.2.0")
            self.assertEqual(1, len(problems))
            self.assertIn(words, problems[0])


class Features(unittest.TestCase):
    def test_features(self):
        tree = ('      E: meta-data (line=1)\n        A: http://schemas.android.com/apk/res/android:name(0x01010003)="us.voidpoint.arqs.chat.features" '
                '(Raw: "us.voidpoint.arqs.chat.features")\n        A: http://schemas.android.com/apk/res/android:value(0x01010024)="%s" (Raw: "%s")\n')
        self.assertEqual(["groups", "voice"], check.feature_list(tree % (("voice groups",) * 2)))
        self.assertEqual([], check.feature_list(tree % (("none",) * 2)))
        self.assertIsNone(check.feature_list(""))


class Before(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.root = check.ROOT = folder.name
        os.mkdir(self.root + "/app")
        self.write("app/build.gradle.kts", 'versionName = "1.2.0"\n')
        self.write("CHANGELOG.md", "## 1.2.0 (2027-01-01)\n")
        self.write(".gitignore", "out\n")
        self.git("init", "-q")
        self.git("add", ".")
        self.git("commit", "-qm", "x")
        self.git("tag", "-a", "v1.2.0", "-m", "1.2.0")
        os.mkdir(self.root + "/out")
        self.apk, self.update = self.root + "/out/arqs-chat-1.2.0.apk", self.root + "/out/update.json"
        self.write("out/arqs-chat-1.2.0.apk", "apk")
        self.write("out/update.json", '{"kinds":["fixes"]}')
        check.inspect = lambda apk: (GOOD, KEY + "a" * 64)
        check.features = lambda apk: ["groups"]

    def git(self, *args):
        subprocess.run(("git", "-C", self.root, "-c", "user.name=t", "-c", "user.email=t@example.org") + args, check=True)

    def write(self, name, text):
        with open(os.path.join(self.root, name), "w", encoding="utf-8") as file:
            file.write(text)

    def test_complete(self):
        self.assertEqual([], check.before(self.apk, self.update))

    def test_without_kinds(self):
        os.remove(self.update)
        self.assertIn("update.json cannot be read", check.before(self.apk, self.update)[0])
        self.write("out/update.json", '{"kinds":[]}')
        self.assertIn("names no kind", check.before(self.apk, self.update)[0])

    def test_wrong_tag_name_or_changes(self):
        self.write("CHANGELOG.md", "nothing\n")
        self.assertEqual(2, len(check.before(self.apk, self.update)))
        self.git("commit", "-qam", "y")
        self.assertIn("another commit", check.before(self.apk, self.update)[0])
        self.assertIn("must be called", check.before(self.root + "/out/app.apk", self.update)[-2])


if __name__ == "__main__":
    unittest.main()
