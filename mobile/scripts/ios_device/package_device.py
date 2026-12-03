"""Validate development provisioning, sign on macOS, and encrypt CI artifacts."""
import argparse
import base64
import datetime as dt
import hashlib
import json
import os
from pathlib import Path
import plistlib
import re
import shutil
import subprocess
import tempfile
import zipfile

from cryptography.hazmat.primitives.ciphers.aead import AESGCM

BUNDLES = {'app': 'com.stillnotes.app.debug', 'wda': 'com.stillnotes.wda.xctrunner'}
MAGIC = b'AJIOS1\0'


def artifact_key():
    key = base64.b64decode(os.environ['IOS_DEVICE_ARTIFACT_KEY'], validate=True)
    if len(key) != 32:
        raise ValueError('IOS_DEVICE_ARTIFACT_KEY must encode exactly 32 random bytes')
    return key


def encrypt(source, destination):
    nonce = os.urandom(12)
    destination.write_bytes(MAGIC + nonce + AESGCM(artifact_key()).encrypt(nonce, source.read_bytes(), MAGIC))


def decrypt(source, destination):
    data = source.read_bytes()
    if not data.startswith(MAGIC):
        raise ValueError('Unsupported encrypted artifact format')
    plain = AESGCM(artifact_key()).decrypt(data[len(MAGIC):len(MAGIC)+12], data[len(MAGIC)+12:], MAGIC)
    destination.write_bytes(plain)


def extract(archive, destination):
    with zipfile.ZipFile(archive) as zipped:
        for name in zipped.namelist():
            if '\\' in name or ':' in name or not (destination / name).resolve().is_relative_to(destination.resolve()):
                raise ValueError('Unsafe archive path')
        zipped.extractall(destination)


def validate_profile(profile, bundle_id):
    entitlements = profile['Entitlements']
    if entitlements.get('get-task-allow') is not True or not profile.get('ProvisionedDevices'):
        raise ValueError('An iOS Development profile with registered devices is required')
    if profile['ExpirationDate'] <= dt.datetime.now(dt.timezone.utc).replace(tzinfo=None):
        raise ValueError('Provisioning profile has expired')
    team = profile['TeamIdentifier'][0]
    if team != 'R8P3TN6FZS':
        raise ValueError('Provisioning team must match the AJ Notes development team')
    prefix = profile['ApplicationIdentifierPrefix'][0]
    app_id = f'{prefix}.{bundle_id}'
    allowed = entitlements['application-identifier']
    if allowed != app_id and not (allowed.endswith('.*') and app_id.startswith(allowed[:-1])):
        raise ValueError('Provisioning profile does not cover the requested bundle ID')
    return {
        'application-identifier': app_id,
        'com.apple.developer.team-identifier': team,
        'get-task-allow': True,
        'keychain-access-groups': [app_id],
    }


def run(*args):
    return subprocess.check_output(args, stderr=subprocess.STDOUT)


def sign(component, ipa, output):
    # Decode and validate all private material before invoking the signing tools.
    artifact_key()
    with tempfile.TemporaryDirectory(prefix='aj-ios-sign-') as directory:
        work = Path(directory)
        profile_path = work / 'profile.mobileprovision'
        profile_path.write_bytes(base64.b64decode(os.environ['IOS_DEV_PROFILE_BASE64'], validate=True))
        profile = plistlib.loads(run('security', 'cms', '-D', '-i', str(profile_path)))
        entitlements = validate_profile(profile, BUNDLES[component])
        entitlements_path = work / 'entitlements.plist'
        entitlements_path.write_bytes(plistlib.dumps(entitlements))
        cert_path = work / 'development.p12'
        cert_path.write_bytes(base64.b64decode(os.environ['IOS_DEV_P12_BASE64'], validate=True))
        keychain = str(work / 'signing.keychain-db')
        password = base64.b64encode(os.urandom(32)).decode()
        run('security', 'create-keychain', '-p', password, keychain)
        try:
            run('security', 'unlock-keychain', '-p', password, keychain)
            run('security', 'import', str(cert_path), '-k', keychain, '-P', os.environ['IOS_DEV_P12_PASSWORD'], '-T', '/usr/bin/codesign')
            run('security', 'set-key-partition-list', '-S', 'apple-tool:,apple:', '-s', '-k', password, keychain)
            identities = run('security', 'find-identity', '-v', '-p', 'codesigning', keychain).decode()
            valid = {hashlib.sha1(cert).hexdigest().upper() for cert in profile['DeveloperCertificates']}
            matching = [identity for identity in re.findall(r'\b[0-9A-F]{40}\b', identities) if identity in valid]
            if len(matching) != 1:
                raise ValueError('Expected one development identity matching the profile certificate')
            identity = matching[0]
            extract(ipa, work / 'package')
            apps = list((work / 'package' / 'Payload').glob('*.app'))
            if len(apps) != 1:
                raise ValueError('Expected one application in the IPA')
            app = apps[0]
            info = plistlib.loads((app / 'Info.plist').read_bytes())
            if info['CFBundleIdentifier'] != BUNDLES[component]:
                raise ValueError('Unexpected IPA bundle ID')
            if info['CFBundleSupportedPlatforms'] != ['iPhoneOS']:
                raise ValueError('Expected an iPhoneOS application')
            shutil.copyfile(profile_path, app / 'embedded.mobileprovision')
            nested = [p for p in app.rglob('*') if p.suffix in {'.framework', '.dylib', '.xctest'}]
            for item in sorted(nested, key=lambda p: len(p.parts), reverse=True):
                run('codesign', '--force', '--sign', identity, '--keychain', keychain, str(item))
            run('codesign', '--force', '--sign', identity, '--keychain', keychain, '--entitlements', str(entitlements_path), str(app))
            run('codesign', '--verify', '--deep', '--strict', str(app))
            actual = plistlib.loads(subprocess.check_output(['codesign', '-d', '--entitlements', ':-', str(app)], stderr=subprocess.DEVNULL))
            if actual.get('get-task-allow') is not True:
                raise ValueError('Signed app is missing the development entitlement')
            payload_ipa = work / f'{component}.ipa'
            run('ditto', '-c', '-k', '--keepParent', str(work / 'package' / 'Payload'), str(payload_ipa))
            manifest = {
                'bundleId': BUNDLES[component], 'component': component, 'configuration': 'Debug',
                'commit': os.environ.get('GITHUB_SHA'), 'sha256': hashlib.sha256(payload_ipa.read_bytes()).hexdigest(),
                'expires': profile['ExpirationDate'].isoformat() + 'Z',
                'devices': profile['ProvisionedDevices'], 'physicalDeviceTested': False,
            }
            bundle = work / 'bundle.zip'
            with zipfile.ZipFile(bundle, 'w', zipfile.ZIP_DEFLATED) as zipped:
                zipped.write(payload_ipa, payload_ipa.name)
                zipped.writestr('manifest.json', json.dumps(manifest, indent=2))
            output.parent.mkdir(parents=True, exist_ok=True)
            encrypt(bundle, output)
        finally:
            run('security', 'delete-keychain', keychain)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('operation', choices=['sign', 'decrypt'])
    parser.add_argument('source', type=Path)
    parser.add_argument('destination', type=Path)
    parser.add_argument('--component', choices=BUNDLES)
    args = parser.parse_args()
    if args.operation == 'decrypt':
        decrypt(args.source, args.destination)
    elif args.component:
        sign(args.component, args.source, args.destination)
    else:
        parser.error('sign requires --component')


if __name__ == '__main__':
    main()
