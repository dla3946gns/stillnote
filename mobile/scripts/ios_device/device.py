"""Local installation and UI smoke checks for the dedicated AJ Notes Debug app."""
import argparse
import datetime as dt
import hashlib
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import urllib.request
import uuid

from appium import webdriver
from appium.options.ios import XCUITestOptions
from appium.webdriver.common.appiumby import AppiumBy
from selenium.webdriver.support import expected_conditions as EC
from selenium.webdriver.support.ui import WebDriverWait

from package_device import BUNDLES, decrypt, extract


def capabilities(udid, ios_version):
    if int(ios_version.split('.')[0]) < 18:
        raise ValueError('Windows automation requires iOS 18 or later')
    if not udid.strip():
        raise ValueError('An explicit device UDID is required')
    return {
        'platformName': 'iOS', 'appium:automationName': 'XCUITest',
        'appium:udid': udid, 'appium:platformVersion': ios_version,
        'appium:bundleId': BUNDLES['app'], 'appium:usePreinstalledWDA': True,
        'appium:updatedWDABundleId': BUNDLES['wda'], 'appium:updatedWDABundleIdSuffix': '',
        'appium:noReset': True, 'appium:newCommandTimeout': 120,
    }


def validate_manifest(manifest, component, udid, ipa):
    if manifest['component'] != component or manifest['bundleId'] != BUNDLES[component]:
        raise ValueError('Unexpected package component or bundle ID')
    if manifest['configuration'] != 'Debug':
        raise ValueError('Expected a Debug build')
    if udid not in manifest['devices']:
        raise ValueError('This iPhone is absent from the development provisioning profile')
    if dt.datetime.fromisoformat(manifest['expires'].replace('Z', '+00:00')) <= dt.datetime.now(dt.timezone.utc):
        raise ValueError('The development profile has expired; rebuild with a renewed profile')
    if hashlib.sha256(ipa.read_bytes()).hexdigest() != manifest['sha256']:
        raise ValueError('IPA hash does not match the encrypted manifest')


def install(component, udid, state):
    with tempfile.TemporaryDirectory(dir=state, prefix='install-') as directory:
        work = Path(directory)
        archive = work / 'bundle.zip'
        decrypt(state / f'{component}.zip.aesgcm', archive)
        extract(archive, work / 'bundle')
        manifest = json.loads((work / 'bundle' / 'manifest.json').read_text())
        ipa = work / 'bundle' / f'{component}.ipa'
        validate_manifest(manifest, component, udid, ipa)
        subprocess.run([sys.executable, '-m', 'pymobiledevice3', 'apps', 'install', '--udid', udid, str(ipa)], check=True)
        print(f"Installed {manifest['bundleId']} from commit {manifest['commit']}")


def smoke(udid, ios_version, state):
    caps = capabilities(udid, ios_version)
    # Fail before creating a session if its required tunnel is absent.
    with urllib.request.urlopen(f'http://127.0.0.1:43000/remotexpc/tunnels/{udid}?waitMs=15000', timeout=20) as response:
        tunnel = json.load(response)
        if not tunnel:
            raise RuntimeError('Start the RemoteXPC tunnel before running Smoke')
    output = state / ('results-' + dt.datetime.now().strftime('%Y%m%d-%H%M%S') + '-' + uuid.uuid4().hex[:6])
    output.mkdir(parents=True)
    result = {'passed': False, 'steps': []}
    driver = None
    try:
        driver = webdriver.Remote('http://127.0.0.1:4723', options=XCUITestOptions().load_capabilities(caps))
        wait = WebDriverWait(driver, 20)

        def element(name):
            return wait.until(EC.element_to_be_clickable((AppiumBy.ACCESSIBILITY_ID, name)))

        def capture(name):
            driver.save_screenshot(str(output / f'{name}.png'))
            result['steps'].append(name)

        title = 'AJ Device QA ' + uuid.uuid4().hex[:10]
        body = 'Synthetic device test note.'
        element('새 메모').click()
        element('메모 제목').send_keys(title)
        element('메모 내용').send_keys(body)
        element('저장').click()
        capture('created')
        note_locator = (AppiumBy.IOS_PREDICATE, f'type == "XCUIElementTypeButton" AND label CONTAINS "{title}"')
        wait.until(EC.element_to_be_clickable(note_locator)).click()
        if element('메모 제목').get_attribute('value') != title or element('메모 내용').get_attribute('value') != body:
            raise AssertionError('Saved note contents differ')
        updated = body + ' Updated.'
        field = element('메모 내용')
        field.clear()
        field.send_keys(updated)
        element('저장').click()
        wait.until(EC.element_to_be_clickable(note_locator)).click()
        if element('메모 내용').get_attribute('value') != updated:
            raise AssertionError('Edited note was not persisted')
        capture('edited')
        element('목록').click()
        driver.terminate_app(BUNDLES['app'])
        driver.activate_app(BUNDLES['app'])
        wait.until(EC.element_to_be_clickable(note_locator)).click()
        if element('메모 내용').get_attribute('value') != updated:
            raise AssertionError('Note did not survive relaunch')
        element('목록').click()
        element('검색').click()
        search = element('notes-search-field')
        search.send_keys(title + '\n')
        wait.until(EC.element_to_be_clickable(note_locator))
        capture('search')
        wait.until(EC.element_to_be_clickable(note_locator)).click()
        element('메모 작업').click()
        element('삭제').click()
        element('메모 삭제').click()
        wait.until(EC.invisibility_of_element_located(note_locator))
        capture('deleted')
        result['passed'] = True
    except Exception as error:
        result['error'] = str(error)
        if driver:
            try:
                driver.save_screenshot(str(output / 'failure.png'))
                (output / 'failure.xml').write_text(driver.page_source, encoding='utf-8')
            except Exception as capture_error:
                result['captureError'] = str(capture_error)
        raise
    finally:
        (output / 'result.json').write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding='utf-8')
        if driver:
            driver.quit()
        print(f'Device test evidence: {output}')


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('operation', choices=['install', 'smoke'])
    parser.add_argument('--udid', required=True)
    parser.add_argument('--ios-version')
    parser.add_argument('--component', choices=BUNDLES, default='app')
    parser.add_argument('--state', type=Path, required=True)
    args = parser.parse_args()
    args.state.mkdir(parents=True, exist_ok=True)
    if args.operation == 'install':
        install(args.component, args.udid, args.state)
    else:
        if not args.ios_version:
            parser.error('smoke requires --ios-version')
        smoke(args.udid, args.ios_version, args.state)


if __name__ == '__main__':
    main()
