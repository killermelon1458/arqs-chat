#!/usr/bin/env python3
"""Checks a release before it is published. It publishes nothing.

    release-check.py <apk> <update.json>     before: everything that belongs to the release
    release-check.py --published <version>   after: what the app will see on GitHub

Exits with 1 and says why when something is missing. See docs/implementation/RELEASING.md.
"""
import glob, hashlib, json, os, re, subprocess, sys, urllib.error, urllib.request

REPOSITORY = "killermelon1458/arqs-chat"
KINDS = ("security", "fixes", "features", "major")
APPLICATION = "us.voidpoint.arqs.chat"
# The development key signs test builds. A release signed with it could never be updated with the owner's key.
DEVELOPMENT_KEY = "61ed81848f389854140e8fcec9fe57687bc60c8b1228831ea371ae937a8008c4"
FEATURES = ("groups", "reactions", "voice", "groupFiles", "svg", "largePictures")
ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))


def git(*args):
    done = subprocess.run(("git", "-C", ROOT) + args, capture_output=True, text=True)
    return done.stdout.strip() if done.returncode == 0 else None


def kinds_problems(data):
    """What is wrong with the bytes of an update.json, by the same rules as the app."""
    if len(data) > 4096:
        return ["update.json is larger than 4 KiB"]
    try:
        kinds = json.loads(data.decode("utf-8"))["kinds"]
    except (ValueError, KeyError, TypeError):
        return ['update.json must look like {"kinds": ["fixes"]}']
    if not isinstance(kinds, list) or not kinds:
        return ["update.json names no kind of update; use one or more of: " + ", ".join(KINDS)]
    wrong = [str(kind) for kind in kinds if kind not in KINDS]
    if wrong:
        return ["unknown kind in update.json: " + ", ".join(wrong) + "; use: " + ", ".join(KINDS)]
    return ["update.json names a kind twice"] if len(set(kinds)) != len(kinds) else []


def tool(name):
    """The newest installed Android build tool of this name."""
    home = os.environ.get("ANDROID_HOME", os.path.expanduser("~/Android/Sdk"))
    found = sorted(glob.glob(os.path.join(home, "build-tools", "*", name)))
    return found[-1] if found else None


def inspect(apk):
    """What the Android tools say about the APK, and about its signature."""
    texts = []
    for name, args in (("aapt2", ("dump", "badging")), ("apksigner", ("verify", "--print-certs"))):
        path = tool(name)
        if path is None:
            return None, None
        done = subprocess.run((path,) + args + (apk,), capture_output=True, text=True)
        texts.append(done.stdout if done.returncode == 0 else "")
    return texts


def features(apk):
    """The build switches the APK was made with, or None when it does not say."""
    path = tool("aapt2")
    if path is None:
        return None
    done = subprocess.run((path, "dump", "xmltree", "--file", "AndroidManifest.xml", apk), capture_output=True, text=True)
    return feature_list(done.stdout)


def feature_list(tree):
    found = re.search(r'us\.voidpoint\.arqs\.chat\.features".*\n.*:value\([^)]*\)="([^"]*)"', tree)
    return None if found is None else [name for name in FEATURES if name in found.group(1).split()]


def apk_problems(badging, certificates, version):
    if badging is None:
        return ["the Android build tools were not found, so the APK was not looked at; set ANDROID_HOME"]
    problems = []
    package = re.search(r"^package: name='([^']*)'.* versionName='([^']*)'", badging, re.M)
    if not package:
        return ["this is not a readable APK"]
    if package.group(1) != APPLICATION:
        problems.append(f"the APK is {package.group(1)}, not {APPLICATION}; is it a test build?")
    if package.group(2) != version:
        problems.append(f"the APK says it is version {package.group(2)}")
    if "application-debuggable" in badging:
        problems.append("the APK is debuggable, so it is a test build")
    keys = re.findall(r"certificate SHA-256 digest: ([0-9a-f]{64})", certificates)
    if not keys:
        problems.append("the APK is not signed")
    if DEVELOPMENT_KEY in keys:
        problems.append("the APK is signed with the development key, not with the release key")
    return problems


def before(apk, update):
    problems = []
    gradle = open(os.path.join(ROOT, "app/build.gradle.kts"), encoding="utf-8").read()
    version = re.search(r'versionName = "([^"]+)"', gradle).group(1)
    if not re.fullmatch(r"\d+\.\d+\.\d+", version):
        problems.append(f"the version {version} is not three plain numbers")
    if git("status", "--porcelain"):
        problems.append("the checkout has uncommitted changes")
    tag = git("rev-list", "-n1", f"refs/tags/v{version}")
    if tag is None:
        problems.append(f"there is no tag v{version}")
    elif tag != git("rev-parse", "HEAD"):
        problems.append(f"the tag v{version} is another commit than the checkout")
    changes = open(os.path.join(ROOT, "CHANGELOG.md"), encoding="utf-8").read()
    if not re.search(rf"^## {re.escape(version)} \(", changes, re.M):
        problems.append(f"CHANGELOG.md has no entry for {version}")
    if os.path.basename(apk) != f"arqs-chat-{version}.apk":
        problems.append(f"the APK must be called arqs-chat-{version}.apk")
    try:
        digest = hashlib.sha256(open(apk, "rb").read()).hexdigest()
    except OSError as error:
        digest = None
        problems.append(f"the APK cannot be read: {error.strerror}")
    if os.path.basename(update) != "update.json":
        problems.append("the file with the kinds must be called update.json")
    try:
        problems += kinds_problems(open(update, "rb").read())
    except OSError as error:
        problems.append(f"update.json cannot be read: {error.strerror}")
    if digest:
        print(f"version {version}\nSHA-256 {digest}")
        badging, certificates = inspect(apk)
        problems += apk_problems(badging, certificates, version)
        inside = features(apk)
        if inside is None:
            problems.append("the APK does not say which features it was built with")
        else:
            print("built with: " + (", ".join(inside) or "none of the switches"))
            left = [name for name in FEATURES if name not in inside]
            if left:
                print("LEFT OUT: " + ", ".join(left) + ". Is that what the owner decided?")
            if "groupFiles" in inside and "groups" not in inside:
                problems.append("groupFiles does nothing without groups")
        for key in re.findall(r"certificate SHA-256 digest: (\w+)", certificates or ""):
            print("signed with the key " + key)
    return problems


def published(version):
    def get(address, limit):
        request = urllib.request.Request(address, headers={"User-Agent": "ARQS-Chat"})
        with urllib.request.urlopen(request, timeout=20) as answer:
            return answer.read(limit)
    try:
        release = json.loads(get(f"https://api.github.com/repos/{REPOSITORY}/releases/tags/v{version}", 1 << 22))
    except urllib.error.HTTPError as error:
        return [f"GitHub has no published release v{version} ({error.code})"]
    problems = []
    if release.get("draft") or release.get("prerelease"):
        problems.append("it is a draft or a pre-release, which the app ignores")
    names = [asset["name"] for asset in release.get("assets", [])]
    if f"arqs-chat-{version}.apk" not in names:
        problems.append("the APK is not attached")
    if "update.json" not in names:
        problems.append("update.json is not attached, so the app counts it as every kind of update")
    else:
        problems += kinds_problems(get(f"https://github.com/{REPOSITORY}/releases/download/v{version}/update.json", 5000))
    return problems


def main(args):
    if len(args) == 2 and args[0] == "--published":
        problems = published(args[1])
    elif len(args) == 2:
        problems = before(*args)
    else:
        print(__doc__.strip(), file=sys.stderr)
        return 2
    for problem in problems:
        print("NOT READY: " + problem)
    if not problems:
        print("ready" if args[0] != "--published" else "published correctly")
    return 1 if problems else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
