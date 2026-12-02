import unittest

from release_preflight import next_build_major, verify_ios_version, version_tuple


def response(version, state, **extra):
    return {"data": [{"attributes": {
        "platform": "IOS", "versionString": version, "appVersionState": state,
    }}], **extra}


class ReleasePreflightTests(unittest.TestCase):
    def test_newer_version(self):
        verify_ios_version("1.0.10", response("1.0.9", "READY_FOR_DISTRIBUTION"))

    def test_lower_or_same_approved_version(self):
        for version in ("1.0.1", "1.0.2"):
            with self.subTest(version=version), self.assertRaises(ValueError):
                verify_ios_version(version, response("1.0.2", "READY_FOR_DISTRIBUTION"))

    def test_editable_version(self):
        verify_ios_version("1.0.3", response("1.0.3", "PREPARE_FOR_SUBMISSION"))

    def test_missing_pages(self):
        with self.assertRaises(ValueError):
            verify_ios_version("1.0.3", response("1.0.2", "READY_FOR_SALE", links={"next": "page2"}))

    def test_next_build_major(self):
        self.assertEqual(next_build_major({"data": []}), 1)
        self.assertEqual(next_build_major({"data": [
            {"attributes": {"version": "5.1"}},
            {"attributes": {"version": "12.2"}},
        ]}), 13)
        with self.assertRaises(ValueError):
            next_build_major({"data": [], "links": {"next": "page2"}})

    def test_normalized_version(self):
        self.assertEqual(version_tuple("1.2"), version_tuple("1.2.0"))
        with self.assertRaises(ValueError):
            version_tuple("1.2-beta")


if __name__ == "__main__":
    unittest.main()
