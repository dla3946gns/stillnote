"""Install only what is missing for local QA. Reuses existing SDKs/tools; never removes anything.

JDK, Python and Node.js are installed (with winget) by setup-qa.ps1 because this module needs Python.
Changes that require administrator rights (BIOS virtualization, Windows Hypervisor Platform, USB/Apple
drivers) are reported with instructions and never attempted.
"""
from __future__ import annotations

import json
import os
import shutil
import tempfile
import urllib.request
import zipfile
from pathlib import Path

from . import android_env, proc

# Google's "Command line tools only" package. Override with --cmdline-tools-url when a newer one is published.
CMDLINE_TOOLS_URL = 'https://dl.google.com/android/repository/commandlinetools-win-13114758_latest.zip'
VERSIONS_FILE = Path(__file__).resolve().parent / 'appium' / 'versions.json'
DRIVER_PACKAGE = 'appium-uiautomator2-driver'


def pinned_versions(versions_file: Path = VERSIONS_FILE) -> dict:
    return json.loads(versions_file.read_text(encoding='utf-8'))


APPIUM_VERSION = pinned_versions()['appium']   # same pin as PR #52's iOS device tools


def lock_file(qa_home: Path) -> Path:
    return qa_home / 'appium-lock.json'


def driver_pin(qa_home: Path, versions_file: Path = VERSIONS_FILE) -> tuple[str | None, str]:
    """(version, source): repository pin first, else the version recorded on first install."""
    pinned = pinned_versions(versions_file).get(DRIVER_PACKAGE)
    if pinned:
        return pinned, 'versions.json'
    lock = lock_file(qa_home)
    if lock.is_file():
        return json.loads(lock.read_text(encoding='utf-8')).get(DRIVER_PACKAGE), 'local lock'
    return None, 'unpinned'


def installed_driver_version(qa_home: Path) -> str | None:
    package = qa_home / 'appium-home' / 'node_modules' / DRIVER_PACKAGE / 'package.json'
    if not package.is_file():
        return None
    return json.loads(package.read_text(encoding='utf-8')).get('version')


def driver_install_command(appium: str, version: str | None) -> list[str]:
    return [appium, 'driver', 'install', f'uiautomator2@{version}' if version else 'uiautomator2']


def default_sdk_root() -> Path:
    base = os.environ.get('LOCALAPPDATA')
    return Path(base) / 'Android' / 'Sdk' if base else Path.home() / 'Android' / 'Sdk'


def safe_extract(archive: Path, destination: Path) -> None:
    with zipfile.ZipFile(archive) as zipped:
        for member in zipped.namelist():
            target = (destination / member).resolve()
            if member.startswith(('/', '\\')) or ':' in member.split('/')[0] or \
                    not str(target).startswith(str(destination.resolve())):
                raise ValueError(f'Unsafe archive entry: {member}')
        zipped.extractall(destination)


def install_cmdline_tools(sdk_root: Path, url: str, sha256: str | None, log: Path) -> None:
    import hashlib
    latest = sdk_root / 'cmdline-tools' / 'latest'
    if latest.is_dir():
        return
    sdk_root.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=sdk_root) as temp:
        archive = Path(temp) / 'cmdline-tools.zip'
        with urllib.request.urlopen(url, timeout=600) as response, archive.open('wb') as stream:
            shutil.copyfileobj(response, stream)
        if sha256:
            digest = hashlib.sha256(archive.read_bytes()).hexdigest()
            if digest.lower() != sha256.lower():
                raise ValueError(f'cmdline-tools SHA-256 mismatch: {digest}')
        safe_extract(archive, Path(temp) / 'x')
        extracted = Path(temp) / 'x' / 'cmdline-tools'
        if not (extracted / 'bin').is_dir():
            raise ValueError('Unexpected cmdline-tools archive layout')
        latest.parent.mkdir(parents=True, exist_ok=True)
        shutil.move(str(extracted), str(latest))
    with log.open('a', encoding='utf-8') as stream:
        stream.write(f'Installed cmdline-tools into {latest}\n')


def missing_sdk_packages(sdk: android_env.Sdk, image: str) -> list[str]:
    root = sdk.root
    present = {
        'platform-tools': bool(root and (root / 'platform-tools').is_dir()),
        'emulator': bool(root and (root / 'emulator').is_dir()),
        'build-tools;36.0.0': bool(root and (root / 'build-tools' / '36.0.0').is_dir()),
        image: sdk.has_system_image(image),
    }
    return [package for package, ok in present.items() if not ok]


def install(repo: Path, *, accept_licenses: bool, skip_appium: bool, cmdline_tools_url: str,
            cmdline_tools_sha256: str | None, with_system_image: bool = True) -> list[str]:
    """Returns human-readable actions taken. Raises on hard failures."""
    mobile = repo / 'mobile'
    qa_home = repo / '.qa-local'
    log = qa_home / 'setup.log'
    qa_home.mkdir(parents=True, exist_ok=True)
    actions: list[str] = []
    sdk = android_env.find_sdk(mobile)
    root = sdk.root or default_sdk_root()
    if not sdk.sdkmanager:
        install_cmdline_tools(root, cmdline_tools_url, cmdline_tools_sha256, log)
        actions.append(f'cmdline-tools installed in {root}')
        sdk = android_env.Sdk(root)
    else:
        actions.append(f'reused Android SDK {root}')
    env = {'ANDROID_HOME': str(root), 'ANDROID_SDK_ROOT': str(root)}
    image = android_env.system_image()
    packages = missing_sdk_packages(sdk, image)
    if not with_system_image and image in packages:
        packages.remove(image)
    if packages:
        if accept_licenses:
            proc.run([sdk.sdkmanager, '--licenses'], timeout=300, env=env, log=log, input_text='y\n' * 30)
        else:
            # Interactive: the owner reads and accepts the Android SDK licenses themselves.
            import subprocess
            subprocess.run([sdk.sdkmanager, '--licenses'], env={**os.environ, **env}, check=False)
        result = proc.run([sdk.sdkmanager, '--install', *packages], timeout=3600, env=env, log=log)
        if not result.ok:
            raise RuntimeError(f'sdkmanager failed ({result.returncode}); see {log}')
        actions.append('installed SDK packages: ' + ', '.join(packages))
    else:
        actions.append('SDK packages already present')
    local = mobile / 'local.properties'
    if not local.exists():
        escaped = str(root).replace('\\', '\\\\').replace(':', '\\:')
        local.write_text(f'sdk.dir={escaped}\n', encoding='utf-8')
        actions.append('wrote mobile/local.properties (git-ignored sdk.dir)')
    if not skip_appium:
        actions += install_appium(qa_home, log, env)
    return actions


def verify_appium_versions(qa_home: Path, appium: str, env: dict, *, verify_driver: bool = True) -> None:
    """Reject an unknown/mismatched existing toolchain instead of silently upgrading it."""
    result = proc.run([appium, '--version'], timeout=60,
                      env={**env, 'APPIUM_HOME': str(qa_home / 'appium-home')})
    versions = [line.strip() for line in result.output.splitlines() if line.strip()]
    if not result.ok or not versions or versions[-1] != APPIUM_VERSION:
        raise RuntimeError(f'Appium must be exactly {APPIUM_VERSION}; check the existing local installation')
    if verify_driver:
        expected, source = driver_pin(qa_home)
        if not expected or source != 'versions.json' or installed_driver_version(qa_home) != expected:
            raise RuntimeError(f'UiAutomator2 must match versions.json ({expected}); check the existing installation')


def install_appium(qa_home: Path, log: Path, env: dict) -> list[str]:
    npm = proc.which('npm')
    if not npm:
        raise proc.ToolMissing('npm not found; setup-qa.ps1 -Install installs Node.js LTS with winget')
    actions = []
    if not android_env.appium_command(qa_home):
        prefix = qa_home / 'appium'
        prefix.mkdir(parents=True, exist_ok=True)
        result = proc.run([npm, 'install', '--prefix', str(prefix), '--no-fund', '--no-audit',
                           f'appium@{APPIUM_VERSION}'], timeout=1800, log=log)
        if not result.ok:
            raise RuntimeError(f'npm install appium failed; see {log}')
        actions.append(f'installed Appium {APPIUM_VERSION} in .qa-local/appium')
    else:
        actions.append('reused Appium')
    appium = android_env.appium_command(qa_home)
    if not appium:
        raise RuntimeError('Appium executable not found after installation')
    verify_appium_versions(qa_home, appium, env, verify_driver=False)
    home = qa_home / 'appium-home'
    version, source = driver_pin(qa_home)
    installed = installed_driver_version(qa_home)
    if installed and (version is None or installed == version):
        actions.append(f'reused UiAutomator2 driver {installed}')
    else:
        if installed:
            raise RuntimeError(f'UiAutomator2 driver {installed} is installed but {source} pins {version}; '
                               'remove .qa-local/appium-home to reinstall')
        result = proc.run(driver_install_command(appium, version), timeout=1800, log=log,
                          env={**env, 'APPIUM_HOME': str(home)})
        if not result.ok:
            raise RuntimeError(f'appium driver install uiautomator2 failed; see {log}')
        installed = installed_driver_version(qa_home)
        if not installed or (version is not None and installed != version):
            raise RuntimeError('UiAutomator2 installation did not produce the expected version')
        actions.append(f'installed UiAutomator2 driver {installed} ({source})')
    if source == 'unpinned' and installed:
        lock_file(qa_home).write_text(json.dumps({DRIVER_PACKAGE: installed}), encoding='utf-8')
        actions.append(f'recorded UiAutomator2 {installed} in .qa-local/appium-lock.json — '
                       'copy it into mobile/scripts/local_qa/appium/versions.json to pin it for everyone')
    return actions
