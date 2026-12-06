"""Inspect APKs before installing them: real application ID, instrumentation target and SHA-256.

This runs for every install, including -SkipBuild, so a wrong or stale APK (for example one built
without the `.qa` suffix) can never be installed over, or instrument, the production app.
"""
from __future__ import annotations

import hashlib
import re
from pathlib import Path

from . import proc
from .android_env import Sdk


class ApkMismatch(PermissionError):
    pass


_PACKAGE = re.compile(r"^package: name='([^']+)'", re.MULTILINE)
_TARGET = re.compile(r'targetPackage\(0x[0-9a-f]+\)="([^"]+)"')


def find_aapt2(sdk: Sdk) -> str | None:
    if not sdk.root or not (sdk.root / 'build-tools').is_dir():
        return None

    def version_key(path: Path) -> tuple:
        return tuple(int(p) if p.isdigit() else 0 for p in re.split(r'[.-]', path.name))

    for directory in sorted((sdk.root / 'build-tools').iterdir(), key=version_key, reverse=True):
        found = proc.which('aapt2', [directory])
        if found:
            return found
    return None


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open('rb') as stream:
        for chunk in iter(lambda: stream.read(1 << 16), b''):
            digest.update(chunk)
    return digest.hexdigest()


def package_name(aapt2: str, apk: Path) -> str:
    result = proc.run([aapt2, 'dump', 'badging', str(apk)], timeout=120)
    match = _PACKAGE.search(result.output)
    if not result.ok or not match:
        raise ApkMismatch(f'Could not read the package name of {apk.name}')
    return match.group(1)


def instrumentation_target(aapt2: str, apk: Path) -> str:
    result = proc.run([aapt2, 'dump', 'xmltree', '--file', 'AndroidManifest.xml', str(apk)], timeout=120)
    match = _TARGET.search(result.output)
    if not result.ok or not match:
        raise ApkMismatch(f'{apk.name} declares no instrumentation targetPackage')
    return match.group(1)


def verify(aapt2: str | None, apk: Path, expected_package: str, expected_target: str | None = None) -> str:
    """Raise unless the APK really is what we are about to install. Returns its SHA-256."""
    if not aapt2:
        raise proc.ToolMissing('aapt2 not found in <SDK>/build-tools; run setup-qa.ps1 -Install')
    if not apk.is_file():
        raise ApkMismatch(f'APK missing: {apk}')
    actual = package_name(aapt2, apk)
    if actual != expected_package:
        raise ApkMismatch(f'{apk.name} is {actual}, expected {expected_package} '
                          '(was it built with -PstillnoteQaBuild=true?)')
    if expected_target is not None:
        target = instrumentation_target(aapt2, apk)
        if target != expected_target:
            raise ApkMismatch(f'{apk.name} instruments {target}, expected {expected_target}')
    return sha256(apk)
