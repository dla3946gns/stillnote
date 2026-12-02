"""Read-only App Store version preflight before spending macOS runner time."""
import argparse
import json
import os
import re
import subprocess
from urllib.parse import urlencode

APP = "6835123279"
VERSION = r"[0-9]+(?:\.[0-9]+){0,2}"
APPROVED = {
    "READY_FOR_DISTRIBUTION", "READY_FOR_SALE", "PENDING_DEVELOPER_RELEASE",
    "PENDING_APPLE_RELEASE", "PROCESSING_FOR_APP_STORE", "PREORDER_READY_FOR_SALE",
    "REPLACED_WITH_NEW_VERSION", "DEVELOPER_REMOVED_FROM_SALE", "REMOVED_FROM_SALE",
}


def version_tuple(version: str) -> tuple[int, ...]:
    if not re.fullmatch(VERSION, version):
        raise ValueError(f"Invalid iOS version: {version}")
    parts = tuple(map(int, version.split(".")))
    return parts + (0,) * (3 - len(parts))


def verify_ios_version(target: str, response: dict) -> None:
    requested = version_tuple(target)
    if response.get("links", {}).get("next"):
        raise ValueError("Version list is incomplete; inspect App Store Connect before building.")
    for row in response["data"]:
        attrs = row["attributes"]
        if attrs["platform"] != "IOS":
            raise ValueError("Unexpected non-iOS version in preflight response")
        state = attrs.get("appVersionState") or attrs["appStoreState"]
        if state in APPROVED and requested <= version_tuple(attrs["versionString"]):
            raise ValueError(
                f"iOS {target} must exceed approved version {attrs['versionString']} ({state})."
            )


def next_build_major(response: dict) -> int:
    if response.get("links", {}).get("next"):
        raise ValueError("Build list is incomplete; inspect App Store Connect before building.")
    return max((version_tuple(row["attributes"]["version"])[0] for row in response["data"]), default=0) + 1


def read_api(endpoint: str) -> dict:
    result = subprocess.run(
        ["asc", "api", "GET", endpoint], check=True, capture_output=True, text=True
    )
    return json.loads(result.stdout)


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("version")
    args = parser.parse_args()
    version_tuple(args.version)
    query = urlencode({"filter[platform]": "IOS", "limit": 200})
    endpoint = f"/v1/apps/{APP}/appStoreVersions?{query}"
    verify_ios_version(args.version, read_api(endpoint))
    query = urlencode({
        "filter[app]": APP, "filter[preReleaseVersion.version]": args.version,
        "filter[preReleaseVersion.platform]": "IOS", "limit": 200,
        "fields[builds]": "version",
    })
    major = next_build_major(read_api(f"/v1/builds?{query}"))
    # An incremented attempt also distinguishes a retry of the macOS job.
    output = os.environ.get("GITHUB_OUTPUT")
    if output:
        with open(output, "a", encoding="utf-8") as stream:
            stream.write(f"build_major={major}\n")
    print(f"Read-only App Store version preflight passed for {args.version}; next build major: {major}")


if __name__ == "__main__":
    main()
