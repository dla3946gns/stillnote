import base64
import datetime as dt
import hashlib
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
import zipfile

from cryptography.exceptions import InvalidTag
from device import capabilities, validate_manifest
from package_device import BUNDLES, decrypt, encrypt, extract, validate_profile


class DeviceToolsTests(unittest.TestCase):
    def setUp(self):
        self.profile = {
            'Entitlements': {'get-task-allow': True, 'application-identifier': 'R8P3TN6FZS.com.stillnotes.*'},
            'TeamIdentifier': ['R8P3TN6FZS'], 'ApplicationIdentifierPrefix': ['R8P3TN6FZS'],
            'ExpirationDate': dt.datetime.now() + dt.timedelta(days=2),
            'ProvisionedDevices': ['test-device'],
        }

    def test_development_profile(self):
        entitlements = validate_profile(self.profile, BUNDLES['app'])
        self.assertTrue(entitlements['get-task-allow'])
        self.assertEqual(entitlements['application-identifier'], 'R8P3TN6FZS.' + BUNDLES['app'])

    def test_wrong_profile_rejected(self):
        for key, value in [('get-task-allow', False), ('application-identifier', 'R8P3TN6FZS.com.other.*')]:
            with self.subTest(key=key):
                profile = {**self.profile, 'Entitlements': {**self.profile['Entitlements'], key: value}}
                with self.assertRaises(ValueError):
                    validate_profile(profile, BUNDLES['app'])

    def test_expired_profile_rejected(self):
        self.profile['ExpirationDate'] = dt.datetime.now() - dt.timedelta(days=1)
        with self.assertRaises(ValueError):
            validate_profile(self.profile, BUNDLES['app'])

    def test_unregistered_profile_rejected(self):
        self.profile['ProvisionedDevices'] = []
        with self.assertRaises(ValueError):
            validate_profile(self.profile, BUNDLES['wda'])

    def test_wrong_team_rejected(self):
        self.profile['TeamIdentifier'] = ['ANOTHERTEAM']
        with self.assertRaises(ValueError):
            validate_profile(self.profile, BUNDLES['wda'])

    def test_encrypted_package_round_trip_and_tampering(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory)
            source, encrypted, decoded = [path / name for name in ['in.zip', 'out.aesgcm', 'decoded.zip']]
            source.write_bytes(b'private profile and app')
            key = base64.b64encode(os.urandom(32)).decode()
            with patch.dict(os.environ, IOS_DEVICE_ARTIFACT_KEY=key):
                encrypt(source, encrypted)
                decrypt(encrypted, decoded)
                self.assertEqual(source.read_bytes(), decoded.read_bytes())
                data = bytearray(encrypted.read_bytes())
                data[-1] ^= 1
                encrypted.write_bytes(data)
                with self.assertRaises(InvalidTag):
                    decrypt(encrypted, decoded)

    def test_unsafe_archives_rejected(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory)
            for entry in ['../escape', '/absolute', 'C:/escape', '..\\escape']:
                with self.subTest(entry=entry):
                    archive = path / 'test.zip'
                    with zipfile.ZipFile(archive, 'w') as zipped:
                        zipped.writestr(entry, 'test')
                    with self.assertRaises(ValueError):
                        extract(archive, path / 'out')

    def test_manifest_device_and_hash(self):
        with tempfile.TemporaryDirectory() as directory:
            ipa = Path(directory) / 'app.ipa'
            ipa.write_bytes(b'ipa')
            manifest = {
                'component': 'app', 'bundleId': BUNDLES['app'], 'configuration': 'Debug',
                'devices': ['registered'], 'expires': '2099-01-01T00:00:00Z',
                'sha256': hashlib.sha256(b'ipa').hexdigest(),
            }
            validate_manifest(manifest, 'app', 'registered', ipa)
            with self.assertRaises(ValueError):
                validate_manifest(manifest, 'app', 'unregistered', ipa)
            ipa.write_bytes(b'changed')
            with self.assertRaises(ValueError):
                validate_manifest(manifest, 'app', 'registered', ipa)

    def test_windows_capabilities(self):
        caps = capabilities('test-device', '26.1')
        self.assertEqual(caps['appium:bundleId'], 'com.stillnotes.app.debug')
        self.assertTrue(caps['appium:usePreinstalledWDA'])
        self.assertTrue(caps['appium:noReset'])
        self.assertEqual(caps['appium:updatedWDABundleIdSuffix'], '')
        with self.assertRaises(ValueError):
            capabilities('test-device', '17.7')
        with self.assertRaises(ValueError):
            capabilities('', '26.1')


if __name__ == '__main__':
    unittest.main()
