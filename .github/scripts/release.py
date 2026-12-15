"""Validate Release Please drafts and publish their verified Android assets."""

import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys


REPO = os.environ["GITHUB_REPOSITORY"]
MANIFEST = Path(".release-please-manifest.json")
CONFIG = Path("release-please-config.json")
TAG_PATTERN = re.compile(r"v(0|[1-9][0-9]{0,3})\.(0|[1-9][0-9]{0,2})\.(0|[1-9][0-9]{0,2})")


def require(condition, message):
    if not condition:
        sys.exit(message)


def api(endpoint, *args):
    response = subprocess.check_output(["gh", "api", endpoint, *args])
    return json.loads(response) if response else None


def releases():
    pages = api(f"repos/{REPO}/releases?per_page=100", "--paginate", "--slurp")
    return [release for page in pages for release in page]


def output(**values):
    with open(os.environ["GITHUB_OUTPUT"], "a", encoding="utf-8") as out:
        for name, value in values.items():
            print(f"{name}={value}", file=out)


def approved_tag():
    manifest = json.loads(MANIFEST.read_text(encoding="utf-8"))
    if not manifest:
        return ""
    return "v" + manifest["."]


def pending_release(tag, all_releases):
    """Compare the merged manifest with published stable releases."""
    published = [
        version_key(release["tag_name"])
        for release in all_releases
        if not release["draft"] and not release["prerelease"]
        and TAG_PATTERN.fullmatch(release["tag_name"])
    ]
    if not tag:
        require(not published, "Published releases exist but the root manifest is empty.")
        return False

    version = version_key(tag)
    if not published:
        initial_version = json.loads(CONFIG.read_text(encoding="utf-8"))["initial-version"]
        require(tag == f"v{initial_version}", "First release must match initial-version.")
        return True

    latest = max(published)
    require(version >= latest, "The manifest version is older than a published release.")
    require(latest[0] != 0 or version[0] == 0, "Approve a change to the 0.x release policy before publishing 1.0.0.")
    return version > latest


def version_key(tag):
    match = TAG_PATTERN.fullmatch(tag)
    require(match, f"Expected a stable Android tag, got {tag!r}.")
    return tuple(map(int, match.groups()))


def plan():
    all_releases = releases()
    for release in all_releases:
        tag = release["tag_name"]
        if release["draft"] and TAG_PATTERN.fullmatch(tag):
            sys.exit(f"Draft {tag} is pending. Dispatch this workflow with retry_tag={tag}.")
    output(create_release=str(pending_release(approved_tag(), all_releases)).lower())


def validate_draft(release, tag, sha):
    require(release["draft"] and not release["prerelease"], f"{tag} must be a stable draft.")
    require(release["tag_name"] == release["name"] == tag, "Draft name or tag differs from the approved version.")
    require(release["target_commitish"] == sha, "Draft target differs from the approved commit.")
    require(release["author"]["login"] == os.environ["RELEASE_APP_SLUG"] + "[bot]", "Draft must be created by the Release App.")


def check_tag(tag, sha):
    ref = f"refs/tags/{tag}"
    refs = api(f"repos/{REPO}/git/matching-refs/tags/{tag}")
    for match in refs:
        if match["ref"] == ref:
            require(match["object"]["type"] == "commit" and match["object"]["sha"] == sha,
                    f"Existing tag {tag} does not point to the approved commit.")
            return True
    return False


def resolve(tag):
    version_key(tag)
    all_releases = releases()
    require(tag == approved_tag() and pending_release(tag, all_releases),
            "Only the current unpublished version approved on master can be released.")
    candidates = [release for release in all_releases if release["tag_name"] == tag]
    require(len(candidates) == 1, f"Expected exactly one Release Please draft for {tag}.")
    release = candidates[0]
    sha = release["target_commitish"]
    require(re.fullmatch(r"[0-9a-f]{40}", sha), "The draft must target a full commit SHA.")
    validate_draft(release, tag, sha)
    check_tag(tag, sha)

    pull_requests = api(f"repos/{REPO}/commits/{sha}/pulls")
    require(any(
        pr["merged_at"] and pr["merge_commit_sha"] == sha
        and pr["base"]["ref"] == "master" and pr["base"]["repo"]["full_name"] == REPO
        and pr["head"]["ref"] == "release-please--branches--master"
        and pr["title"] == f"chore(master): release {tag[1:]}"
        and pr["user"]["login"] == os.environ["RELEASE_APP_SLUG"] + "[bot]"
        for pr in pull_requests
    ), "The draft target must be the merge commit of the matching Release App PR.")

    output(release_id=release["id"], tag=tag, sha=sha)


def publish(tag, sha, release_id):
    endpoint = f"repos/{REPO}/releases/{release_id}"
    apk = f"tajonggak-{tag}.apk"
    files = {apk: "application/vnd.android.package-archive", f"{apk}.sha256": "text/plain"}
    digests = {}
    for filename in files:
        with Path(filename).open("rb") as asset:
            digests[filename] = "sha256:" + hashlib.file_digest(asset, "sha256").hexdigest()

    release = api(endpoint)
    validate_draft(release, tag, sha)
    check_tag(tag, sha)
    require(all(asset["name"] in files for asset in release["assets"]),
            "Unexpected draft assets. Inspect the draft before retrying.")
    upload_url = f"https://uploads.github.com/repos/{REPO}/releases/{release_id}/assets"
    for asset in release["assets"]:
        api(f"repos/{REPO}/releases/assets/{asset['id']}", "--method", "DELETE")
    for filename, content_type in files.items():
        api(f"{upload_url}?name={filename}", "--method", "POST",
            "--header", f"Content-Type: {content_type}", "--input", filename)

    release = api(endpoint)
    validate_draft(release, tag, sha)
    assets = {asset["name"]: asset["digest"] for asset in release["assets"] if asset["state"] == "uploaded"}
    require(len(release["assets"]) == len(files) and assets == digests,
            "Uploaded assets must match the two local SHA-256 digests.")

    # Release Please chooses the tag and target. Reserve the verified ref only after both uploads.
    if not check_tag(tag, sha):
        api(f"repos/{REPO}/git/refs", "--method", "POST", "-f", f"ref=refs/tags/{tag}", "-f", f"sha={sha}")

    published = api(endpoint, "--method", "PATCH", "-F", "draft=false", "-f", "make_latest=true")
    require(not published["draft"] and published["tag_name"] == tag, "GitHub did not publish the expected release.")
    print(f"Published {published['html_url']}")


if __name__ == "__main__":
    command, *arguments = sys.argv[1:]
    {"plan": plan, "resolve": resolve, "publish": publish}[command](*arguments)
