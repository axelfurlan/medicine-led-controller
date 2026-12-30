"""Build the Android app and publish it, so the installed copies offer the update by themselves.

    python publish_app.py "What changed (shown in the app, in Italian)"
    python publish_app.py "..." --version 1.0.0      # otherwise the last number of the version goes up by one

Needs app-update.properties (see app-update.example.properties). It pushes the APK and version.json to that private
repository with your git credentials (SSH); the token in the file is only what the app uses to download them.
"""

import argparse
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import urllib.error
import urllib.request
from pathlib import Path

SCRIPT_DIR = Path(__file__).resolve().parent
ANDROID_DIR = SCRIPT_DIR / "MedicineLedController"
UPDATE_FILE = SCRIPT_DIR / "app-update.properties"
VERSION_FILE = ANDROID_DIR / "version.properties"
CONFIG_FILE = SCRIPT_DIR / "configuration.json"
BUILT_APK = ANDROID_DIR / "app" / "build" / "outputs" / "apk" / "debug" / "app-debug.apk"
CLONE_DIR = SCRIPT_DIR.parent / "farmaci-app"
APK_NAME = "medicine-led.apk"
WINDOWS = os.name == "nt"


class PublishError(Exception):
    pass


def read_properties(path):
    lines = (line.strip() for line in path.read_text(encoding="utf-8").splitlines())
    pairs = (line.split("=", 1) for line in lines if line and not line.startswith("#") and "=" in line)
    return {key.strip(): value.strip() for key, value in pairs}


def write_version(code, name):
    text = VERSION_FILE.read_text(encoding="utf-8")
    text = re.sub(r"(?m)^versionCode=.*$", f"versionCode={code}", text)
    text = re.sub(r"(?m)^versionName=.*$", f"versionName={name}", text)
    VERSION_FILE.write_text(text, encoding="utf-8")


def run(cmd, cwd):
    print("$", " ".join(str(part) for part in cmd), flush=True)
    if subprocess.run(cmd, cwd=cwd).returncode != 0:
        raise PublishError(f"{Path(cmd[0]).name} failed.")


def github(settings, path):
    """GET from the GitHub API with the app's token: (HTTP status, body)."""
    request = urllib.request.Request(settings.get("api", "https://api.github.com") + path, headers={
        "Accept": "application/vnd.github.raw+json",
        "Authorization": f"Bearer {settings['token']}",
        "User-Agent": "MedicineLedController",
    })
    try:
        with urllib.request.urlopen(request, timeout=60) as response:
            return response.status, response.read()
    except urllib.error.HTTPError as e:
        return e.code, b""
    except urllib.error.URLError as e:
        raise PublishError(f"GitHub is not reachable: {e.reason}")


def check_settings():
    """The token ends up inside the APK, so it must be able to read the app's repository and nothing private besides."""
    if not UPDATE_FILE.is_file():
        raise PublishError(f"{UPDATE_FILE.name} not found: copy it from farmaci-firmware/config, or fill in app-update.example.properties.")
    settings = read_properties(UPDATE_FILE)
    repo, token = settings.get("repo", ""), settings.get("token", "")
    if not re.fullmatch(r"[\w.-]+/[\w.-]+", repo) or repo.startswith("YOUR_"):
        raise PublishError(f"Set repo=<user>/<repository> in {UPDATE_FILE.name}.")
    if not token.startswith("github_pat_"):
        raise PublishError(f"The token in {UPDATE_FILE.name} must be a fine-grained one (github_pat_...): classic tokens open every repository.")

    status, body = github(settings, f"/repos/{repo}")
    if status != 200:
        raise PublishError(f"The token cannot read {repo} (HTTP {status}): wrong repository, or token expired.")
    if not json.loads(body).get("private"):
        raise PublishError(f"{repo} is public: the APK contains the medicine names and a token. Make it private.")

    if not CONFIG_FILE.is_file():
        raise PublishError("configuration.json not found: the app would show the dummy medicine names.")
    firmware_url = json.loads(CONFIG_FILE.read_text(encoding="utf-8")).get("connections", {}).get("firmware_url", "")
    match = re.match(r"https://raw\.githubusercontent\.com/([^/]+/[^/]+)/", firmware_url)
    if match and match.group(1).lower() == repo.lower():
        raise PublishError(f"{repo} is the firmware repository, which holds the passwords. Use a separate one for the app.")
    if match and github(settings, f"/repos/{match.group(1)}")[0] == 200:
        raise PublishError(f"The token can also read {match.group(1)}, which holds the passwords. Limit it to {repo} only.")
    return settings


def update_clone(repo):
    if not (CLONE_DIR / ".git").exists():
        run(["git", "clone", f"git@github.com:{repo}.git", str(CLONE_DIR)], SCRIPT_DIR)
    origin = subprocess.run(["git", "remote", "get-url", "origin"], cwd=CLONE_DIR, capture_output=True, text=True).stdout.strip()
    if not re.search(rf"[:/]{re.escape(repo)}(\.git)?$", origin, re.IGNORECASE):
        raise PublishError(f"{CLONE_DIR} is a clone of {origin}, not of {repo}.")
    # A repository without commits has nothing to pull.
    if subprocess.run(["git", "rev-parse", "--verify", "-q", "HEAD"], cwd=CLONE_DIR, capture_output=True).returncode == 0:
        run(["git", "pull", "--ff-only"], CLONE_DIR)


def signer(apk):
    """SHA-256 of the certificate that signed the APK."""
    roots = [os.environ.get("ANDROID_HOME"), os.environ.get("ANDROID_SDK_ROOT"), Path.home() / "Library/Android/sdk",
             Path.home() / "AppData/Local/Android/Sdk", Path.home() / "Android/Sdk"]
    name = "apksigner.bat" if WINDOWS else "apksigner"
    tools = [tool for root in roots if root for tool in sorted(Path(root).glob(f"build-tools/*/{name}"))]
    if not tools:
        raise PublishError("apksigner not found: set ANDROID_HOME to the Android SDK folder.")
    result = subprocess.run([str(tools[-1]), "verify", "--print-certs", str(apk)], capture_output=True, text=True)
    match = re.search(r"certificate SHA-256 digest: ([0-9a-f]{64})", result.stdout)
    if not match:
        raise PublishError(f"Cannot read the APK's signature: {result.stderr.strip()}")
    return match.group(1)


def publish(notes, version_name=None):
    settings = check_settings()
    repo = settings["repo"]
    update_clone(repo)
    manifest = CLONE_DIR / "version.json"
    published = json.loads(manifest.read_text(encoding="utf-8")) if manifest.is_file() else {}

    old = read_properties(VERSION_FILE)
    code = max(int(old["versionCode"]), published.get("versionCode", 0)) + 1
    if not version_name:
        head, last = old["versionName"].rsplit(".", 1)
        version_name = f"{head}.{int(last) + 1}"

    write_version(code, version_name)
    try:
        # Without the old APK a build that silently does nothing cannot be mistaken for a new one.
        BUILT_APK.unlink(missing_ok=True)
        gradle = [str(ANDROID_DIR / "gradlew.bat")] if WINDOWS else ["sh", "gradlew"]
        run(gradle + ["assembleDebug", "-q"], ANDROID_DIR)
        certificate = signer(BUILT_APK)
        if published.get("signer", certificate) != certificate:
            raise PublishError("This computer signs the app with a different key than the published version, so the phones "
                               "would refuse the update. Clone or update farmaci-firmware beside this repository: it has the right key.")
        data = BUILT_APK.read_bytes()
        shutil.copyfile(BUILT_APK, CLONE_DIR / APK_NAME)
        manifest.write_text(json.dumps({
            "versionCode": code,
            "versionName": version_name,
            "notes": notes,
            "apk": APK_NAME,
            "size": len(data),
            "sha256": hashlib.sha256(data).hexdigest(),
            "signer": certificate,
        }, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
        run(["git", "add", APK_NAME, manifest.name], CLONE_DIR)
        run(["git", "commit", "-q", "-m", f"App {version_name} ({code}): {notes}"], CLONE_DIR)
    except BaseException:
        write_version(old["versionCode"], old["versionName"])
        raise
    run(["git", "push", "-u", "origin", "HEAD"], CLONE_DIR)

    # Read it back the way the app does.
    status, body = github(settings, f"/repos/{repo}/contents/version.json")
    if status != 200 or json.loads(body).get("versionCode") != code:
        raise PublishError(f"Pushed, but the app's token does not see the new version yet (HTTP {status}). Check the repository's default branch.")
    print(f"\nPublished version {version_name} ({code}). The app offers it within 6 hours, or at once with \"Cerca aggiornamenti\".")
    print(f"First install on a phone: send it {CLONE_DIR / APK_NAME}")


def main():
    parser = argparse.ArgumentParser(description="Build the Android app and publish it to the phones.")
    parser.add_argument("notes", help="what changed, shown in the app")
    parser.add_argument("--version", help="version name, e.g. 1.0.0 (default: last number + 1)")
    args = parser.parse_args()
    if args.version and not re.fullmatch(r"\d+(\.\d+)+", args.version):
        parser.error("--version must look like 1.0.0")
    try:
        publish(args.notes.strip(), args.version)
    except PublishError as e:
        sys.exit(f"Error: {e}")


if __name__ == "__main__":
    main()
