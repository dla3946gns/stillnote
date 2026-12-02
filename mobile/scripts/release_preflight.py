"""Read-only App Store version preflight before spending macOS runner time."""
import argparse
import json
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


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("version")
    args = parser.parse_args()
    version_tuple(args.version)
    query = urlencode({"filter[platform]": "IOS", "limit": 200})
    endpoint = f"/v1/apps/{APP}/appStoreVersions?{query}"
    response = subprocess.run(
        ["asc", "api", "GET", endpoint], check=True, capture_output=True, text=True
    )
    verify_ios_version(args.version, json.loads(response.stdout))
    print(f"Read-only App Store version preflight passed for {args.version}")


if __name__ == "__main__":
    main()
