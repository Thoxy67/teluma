#!/usr/bin/env python3
"""Version check and release for the Forgejo workflow (also works by hand with FORGEJO_TOKEN set).

  version.py check [TAG]          without TAG: only checks that appVersion looks like 1.2.3 (new=false).
                                  With TAG: fails unless TAG is v<versionName>, that version has no release yet
                                  and versionCode is higher than at the previous v* tag. Writes new=true|false
                                  to $GITHUB_OUTPUT.
  version.py release DIR TAG      publishes release TAG with one Teluma-<versionName>-<abi>.apk per ABI
                                  (arm64, armv7, x86_64, x86; from DIR/app-<abi>-release.apk) and SHA256SUMS.txt

A release is made only when a tag v<appVersion> is pushed (git tag v1.1.0 && git push origin v1.1.0).
appVersion (app/build.gradle.kts) is major.minor.fixes; versionCode is major*10000 + minor*100 + fixes.

Teluma's self-updater reads the newest release, takes the APK of its device's ABI, compares the version in the
file name with its own and checks the file against SHA256SUMS.txt. All the ABI APKs of a version share one
versionCode.
"""
import hashlib, json, os, re, subprocess, sys, urllib.error, urllib.request, uuid

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SERVER = os.environ.get("GITHUB_SERVER_URL", "https://git.thoxy.xyz").rstrip("/")
REPO = os.environ.get("GITHUB_REPOSITORY", "thoxy/teluma")
# Android ABI -> short name in the file name
ABIS = {"arm64-v8a": "arm64", "armeabi-v7a": "armv7", "x86_64": "x86_64", "x86": "x86", "universal": "universal"}
ASSET = re.compile(r"Teluma-(\d+(?:\.\d+)*)-(" + "|".join(re.escape(a) for a in ABIS.values()) + r")\.apk")
TOKEN = os.environ.get("RELEASE_TOKEN") or os.environ.get("FORGEJO_TOKEN") or os.environ.get("GITHUB_TOKEN") or ""
API = f"{SERVER}/api/v1/repos/{REPO}"


def code_of(name):
    """versionCode of a major.minor.fixes version, as app/build.gradle.kts computes it."""
    major, minor, fixes = (int(x) for x in name.split("."))
    return major * 10_000 + minor * 100 + fixes


def parse(g):
    """(versionName, versionCode) of a build.gradle.kts: appVersion = "1.2.3", or the older literal fields."""
    m = re.search(r'appVersion\s*=\s*"([^"]+)"', g)
    if m:
        return m.group(1), code_of(m.group(1)) if re.fullmatch(r"\d+\.\d+\.\d+", m.group(1)) else None
    name = re.search(r'versionName\s*=\s*"([^"]+)"', g)
    code = re.search(r"versionCode\s*=\s*(\d+)", g)
    return (name.group(1) if name else None), (int(code.group(1)) if code else None)


def version():
    name, code = parse(open(os.path.join(ROOT, "app/build.gradle.kts")).read())
    if not name or not re.fullmatch(r"\d+\.\d+\.\d+", name):
        sys.exit(f"appVersion {name!r} must be major.minor.fixes, like 1.2.3")
    return name, code


def call(method, url, body=None, headers=None):
    h = {"Accept": "application/json", **(headers or {})}
    if TOKEN:
        h["Authorization"] = f"token {TOKEN}"
    if isinstance(body, dict):
        body = json.dumps(body).encode()
        h["Content-Type"] = "application/json"
    req = urllib.request.Request(url, data=body, method=method, headers=h)
    try:
        with urllib.request.urlopen(req, timeout=60) as r:
            data = r.read()
            return r.status, json.loads(data) if data else None
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode(errors="replace")


def releases():
    st, data = call("GET", f"{API}/releases?limit=50")
    if st != 200:
        sys.exit(f"cannot list releases: HTTP {st} {data}")
    # (tag, has APKs, id, draft)
    return [(r["tag_name"], any(ASSET.fullmatch(a["name"]) for a in r.get("assets", [])), r["id"], r.get("draft", False))
            for r in data]


def previous_code(tag):
    """versionCode at the v* tag before TAG (None when there is none)."""
    prev = subprocess.run(["git", "describe", "--tags", "--abbrev=0", "--match", "v*", f"{tag}^"], cwd=ROOT,
                          capture_output=True, text=True).stdout.strip()
    if not prev:
        return None, None
    g = subprocess.run(["git", "show", f"{prev}:app/build.gradle.kts"], cwd=ROOT, capture_output=True, text=True).stdout
    return prev, parse(g)[1]


def check(tag=""):
    name, code = version()
    if not tag:
        print(f"{name} ({code}): no version tag, this push only builds")
        return False
    if tag != f"v{name}":
        sys.exit(f"tag {tag} does not match versionName {name} in app/build.gradle.kts (expected v{name})")
    # a release without an APK (an upload that failed) or a draft does not count as released
    if any(t == tag and apks and not d for t, apks, _, d in releases()):
        sys.exit(f"{tag} is already released")
    prev, prev_code = previous_code(tag)
    if prev_code is not None and code <= prev_code:
        sys.exit(f"versionCode {code} must be greater than at {prev} ({prev_code})")
    print(f"{tag} ({code}) is a new version: it is published")
    return True


def output(new):
    if os.environ.get("GITHUB_OUTPUT"):
        with open(os.environ["GITHUB_OUTPUT"], "a") as f:
            f.write(f"new={'true' if new else 'false'}\n")


def notes(tag):
    prev = subprocess.run(["git", "describe", "--tags", "--abbrev=0", "HEAD^"], cwd=ROOT,
                          capture_output=True, text=True).stdout.strip()
    rng = f"{prev}..HEAD" if prev else "HEAD"
    log = subprocess.run(["git", "log", "--no-merges", "--format=- %s", rng], cwd=ROOT,
                         capture_output=True, text=True).stdout.strip()
    return f"Changes since {prev or 'the start'}:\n\n{log or '- (no commit message)'}\n"


def upload(rid, asset, data, ctype):
    boundary = uuid.uuid4().hex
    body = (f"--{boundary}\r\nContent-Disposition: form-data; name=\"attachment\"; filename=\"{asset}\"\r\n"
            f"Content-Type: {ctype}\r\n\r\n").encode() + data + f"\r\n--{boundary}--\r\n".encode()
    st, a = call("POST", f"{API}/releases/{rid}/assets?name={asset}", body,
                 {"Content-Type": f"multipart/form-data; boundary={boundary}"})
    if st not in (200, 201):
        sys.exit(f"cannot upload {asset}: HTTP {st} {a}")
    print(f"  {asset}  {len(data) // 1024} KB")


def release(apk_dir, tag):
    if not check(tag):
        return
    apks = {abi: os.path.join(apk_dir, f"app-{abi}-release.apk") for abi in ABIS}
    missing = [p for p in apks.values() if not os.path.isfile(p)]
    if missing:
        sys.exit(f"missing APK(s): {', '.join(missing)}")
    if not TOKEN:
        sys.exit("no token (RELEASE_TOKEN / FORGEJO_TOKEN / GITHUB_TOKEN)")
    name, code = version()
    tag = f"v{name}"
    sha = os.environ.get("GITHUB_SHA") or subprocess.run(["git", "rev-parse", "HEAD"], cwd=ROOT,
                                                         capture_output=True, text=True).stdout.strip()
    # draft first, published only once the APKs are attached: never a release without its APKs
    leftover = [i for t, _, i, d in releases() if t == tag]
    if leftover:
        rid = leftover[0]
        st, old = call("GET", f"{API}/releases/{rid}/assets")
        for a in old if st == 200 else []:
            call("DELETE", f"{API}/releases/{rid}/assets/{a['id']}")
    else:
        st, r = call("POST", f"{API}/releases", {"tag_name": tag, "target_commitish": sha, "name": f"Teluma {name}",
                                                  "body": notes(tag), "draft": True, "prerelease": False})
        if st not in (200, 201):
            sys.exit(f"cannot create the release: HTTP {st} {r}")
        rid = r["id"]
    sums = ""
    for abi, path in apks.items():
        asset = f"Teluma-{name}-{ABIS[abi]}.apk"
        data = open(path, "rb").read()
        upload(rid, asset, data, "application/vnd.android.package-archive")
        sums += f"{hashlib.sha256(data).hexdigest()}  {asset}\n"
    upload(rid, "SHA256SUMS.txt", sums.encode(), "text/plain")
    st, r = call("PATCH", f"{API}/releases/{rid}", {"draft": False, "tag_name": tag, "target_commitish": sha})
    if st not in (200, 201):
        sys.exit(f"cannot publish the release: HTTP {st} {r}")
    print(f"released {tag}: {SERVER}/{REPO}/releases/tag/{tag}")


if __name__ == "__main__":
    if len(sys.argv) >= 2 and sys.argv[1] == "check":
        output(check(sys.argv[2] if len(sys.argv) >= 3 else ""))
    elif len(sys.argv) >= 4 and sys.argv[1] == "release":
        release(sys.argv[2], sys.argv[3])
    else:
        sys.exit(__doc__)
