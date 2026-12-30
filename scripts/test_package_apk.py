import io
import struct
import unittest
import xml.etree.ElementTree as ET
import zipfile
from pathlib import Path
from package_apk import expected_identity, verify_update_permissions, python_native_libraries


class UpdatePermissionTest(unittest.TestCase):
    def test_rc4_update_job_permissions_are_rejected(self):
        # rc4 declares Internet/boot permissions, but neither grants network-state access.
        badging = "\n".join([
            "uses-permission: name='android.permission.INTERNET'",
            "uses-permission: name='android.permission.RECEIVE_BOOT_COMPLETED'",
            "uses-permission: name='android.permission.POST_NOTIFICATIONS'",
        ])
        with self.assertRaisesRegex(ValueError, 'ACCESS_NETWORK_STATE'):
            verify_update_permissions(badging)

    def test_network_state_permission_allows_update_jobs(self):
        verify_update_permissions("uses-permission: name='android.permission.ACCESS_NETWORK_STATE'\n")

    def test_similarly_named_permission_does_not_grant_access(self):
        with self.assertRaisesRegex(ValueError, 'ACCESS_NETWORK_STATE'):
            verify_update_permissions("uses-permission: name='android.permission.ACCESS_NETWORK_STATE_EXTRA'\n")


class EmbeddedNativeLibraryTest(unittest.TestCase):
    def archive(self, alignment):
        elf = bytearray(120)
        elf[:6] = b'\x7fELF\x02\x01'
        struct.pack_into('<Q', elf, 32, 64)
        struct.pack_into('<HH', elf, 54, 56, 1)
        struct.pack_into('<IIQQQQQQ', elf, 64, 1, 5, 0, 0, 0, 120, 120, alignment)
        nested = io.BytesIO()
        with zipfile.ZipFile(nested, 'w') as z:
            z.writestr('numpy.libs/libopenblas.so.0', elf)
        apk = io.BytesIO()
        with zipfile.ZipFile(apk, 'w') as z:
            z.writestr('assets/chaquopy/requirements-arm64-v8a.imy', nested.getvalue())
        return zipfile.ZipFile(apk)

    def test_rejects_4kb_library_hidden_inside_python_assets(self):
        with self.archive(4096) as apk:
            with self.assertRaisesRegex(ValueError, '16 KB'):
                python_native_libraries(apk)

    def test_accepts_and_reports_16kb_embedded_library(self):
        with self.archive(16384) as apk:
            libraries = python_native_libraries(apk)
            self.assertEqual(libraries, {
                'assets/chaquopy/requirements-arm64-v8a.imy!/numpy.libs/libopenblas.so.0': [16384]
            })


class PlayManifestSyncTest(unittest.TestCase):
    def test_play_manifest_matches_main_without_self_update_entries(self):
        root = Path(__file__).resolve().parent.parent
        main_tree = ET.parse(root / 'app/src/main/AndroidManifest.xml')
        play_tree = ET.parse(root / 'app/src/play/AndroidManifest.xml')
        ns = '{http://schemas.android.com/apk/res/android}'
        github_only_perms = {
            'android.permission.REQUEST_INSTALL_PACKAGES',
            'android.permission.UPDATE_PACKAGES_WITHOUT_USER_ACTION',
            'android.permission.RECEIVE_BOOT_COMPLETED',
        }

        def normalize(tree: ET.ElementTree, strip_github_only: bool) -> list[tuple]:
            out = []
            for elem in tree.getroot().iter():
                name = elem.attrib.get(f'{ns}name')
                if strip_github_only and elem.tag == 'uses-permission' and name in github_only_perms:
                    continue
                if strip_github_only and elem.tag == 'service' and name == '.UpdateCheckService':
                    continue
                out.append((elem.tag, tuple(sorted(elem.attrib.items()))))
            return out

        self.assertEqual(normalize(main_tree, strip_github_only=True), normalize(play_tree, strip_github_only=False))
        play_text = (root / 'app/src/play/AndroidManifest.xml').read_text(encoding='utf-8')
        for forbidden in ('REQUEST_INSTALL_PACKAGES', 'UPDATE_PACKAGES_WITHOUT_USER_ACTION', 'RECEIVE_BOOT_COMPLETED', 'UpdateCheckService'):
            self.assertNotIn(forbidden, play_text)


class ChannelIdentityTest(unittest.TestCase):
    def test_stable_and_nightly_have_distinct_identities(self):
        self.assertEqual(expected_identity('stable'), ('app.pocket.local', 'RunLocal', 'runlocal'))
        self.assertEqual(expected_identity('nightly'), ('app.pocket.local.nightly', 'RunLocal Nightly', 'runlocal-nightly'))
        with self.assertRaises(ValueError):
            expected_identity('beta')
