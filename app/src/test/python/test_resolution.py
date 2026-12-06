# -*- coding: utf-8 -*-
import base64
import json
import os
import struct
import sys
import tempfile
import time
import types
import unittest
from pathlib import Path
from unittest import mock

PYTHON_DIR = Path(__file__).resolve().parents[2] / 'main' / 'python'
if str(PYTHON_DIR) not in sys.path:
    sys.path.insert(0, str(PYTHON_DIR))

import catalog_index
import resolver


def _pack_ascii_str(value):
    raw = value.encode('ascii')
    return b'\x00' + struct.pack('<i', len(raw)) + raw


def _pack_json_obj(obj):
    raw = json.dumps(obj).encode('utf-16-le')
    return b'\x07\x00\x00' + struct.pack('<i', len(raw)) + raw


def build_fake_catalog(bundle_defs, asset_defs):
    """Build a minimal valid Addressables catalog dict for unit tests.

    bundle_defs: list of (bundle_name, hash_str, size_int, internal_id)
    asset_defs: list of (asset_key, bundle_idx)
    """
    keys_bytes = bytearray()
    bucket_entries = []
    entry_bytes = bytearray()
    extra_bytes = bytearray()
    internal_ids = []

    def add_key(packed):
        off = len(keys_bytes)
        keys_bytes.extend(packed)
        return off

    total_entries = len(bundle_defs) + len(asset_defs)
    entry_bytes.extend(struct.pack('<i', total_entries))

    # Bundle entries first (indices 0 .. len(bundle_defs)-1)
    for idx, (bname, bhash, bsize, internal_id) in enumerate(bundle_defs):
        ii_idx = len(internal_ids)
        internal_ids.append(internal_id)
        key_off = add_key(_pack_ascii_str(bname))
        bucket_entries.append((key_off, [idx]))

        extra_off = len(extra_bytes)
        extra_bytes.extend(_pack_json_obj({
            'm_BundleName': bname,
            'm_Hash': bhash,
            'm_BundleSize': bsize,
        }))
        entry_bytes.extend(struct.pack('<7i', ii_idx, 0, -1, 0, extra_off, idx, 0))

    # Asset entries follow
    for offset_idx, (asset_key, bundle_idx) in enumerate(asset_defs):
        ent_idx = len(bundle_defs) + offset_idx
        key_off = add_key(_pack_ascii_str(asset_key))
        dep_bucket_idx = len(bucket_entries)
        bucket_entries.append((key_off, [bundle_idx]))
        entry_bytes.extend(struct.pack('<7i', -1, 1, dep_bucket_idx, 0, -1, dep_bucket_idx, 0))

    bucket_bytes = bytearray()
    bucket_bytes.extend(struct.pack('<i', len(bucket_entries)))
    for data_off, deps in bucket_entries:
        bucket_bytes.extend(struct.pack('<ii', data_off, len(deps)))
        for d in deps:
            bucket_bytes.extend(struct.pack('<i', d))

    return {
        'm_ProviderIds': [catalog_index.BUNDLE_PROVIDER, 'UnityEngine.ResourceManagement.ResourceProviders.BundledAssetProvider'],
        'm_BucketDataString': base64.b64encode(bytes(bucket_bytes)).decode('ascii'),
        'm_KeyDataString': base64.b64encode(bytes(keys_bytes)).decode('ascii'),
        'm_ExtraDataString': base64.b64encode(bytes(extra_bytes)).decode('ascii'),
        'm_EntryDataString': base64.b64encode(bytes(entry_bytes)).decode('ascii'),
        'm_InternalIds': internal_ids,
    }


class CatalogAndResolverTests(unittest.TestCase):
    def test_main_cutscene_bundle_beats_sub_bundle_alphabetically(self):
        # Simulate char067804 where _1 sub-bundle hash ("cfc8...") sorts before main ("d6cf...")
        cat = build_fake_catalog(
            bundle_defs=[
                (
                    'cfc8693eaa3a8cd896fee2c369d89fab',
                    'bea343eb131cbdf80a0f7ad75f624343',
                    434446,
                    '{BDNetwork.CdnInfo.Info}/Android/HD/1/char067804/skeletondata/cutscene_char067804_1_bea343eb131cbdf80a0f7ad75f624343.bundle',
                ),
                (
                    'd6cfba984c838b488c9390f82f20d9b7',
                    'da1a9c4002c32e1be285dd4451cb359a',
                    12134446,
                    '{BDNetwork.CdnInfo.Info}/Android/HD/1/char067804/skeletondata/cutscene_char067804_da1a9c4002c32e1be285dd4451cb359a.bundle',
                ),
                (
                    '194ee066dfd5580384f18cc03de66093',
                    '69614f0c0d41c447b884b0a77c5d2673',
                    106527,
                    '{BDNetwork.CdnInfo.Info}/Android/HD/1/common-censorcloud_assets_censorcloud/entries_69614f0c0d41c447b884b0a77c5d2673.bundle',
                ),
            ],
            asset_defs=[
                ('Assets/CutScenes/char067804/cutscene_char067804.skel.bytes', 0),
                ('Assets/CutScenes/char067804/cutscene_char067804.atlas.txt', 0),
                ('Assets/CutScenes/char067804/cutscene_char067804.png', 0),
                ('Assets/CutScenes/char067804/cutscene_char067804.skel.bytes', 1),
                ('Assets/CutScenes/char067804/cutscene_char067804.atlas.txt', 1),
                ('Assets/CutScenes/char067804/cutscene_char067804.png', 1),
                ('Assets/CutScenes/char067804/cutscene_char067804_2.png', 1),
                ('Assets/CensorCloud/cutscene_char067804.json', 2),
            ],
        )

        index = catalog_index.build_catalog_index(cat, version='v1')

        # Both 1-page and multi-page mods must resolve to main bundle d6cf... first
        for files in (
            ['cutscene_char067804.skel', 'cutscene_char067804.atlas', 'cutscene_char067804.png'],
            ['cutscene_char067804.skel', 'cutscene_char067804.atlas', 'cutscene_char067804.png', 'cutscene_char067804_2.png'],
        ):
            res = resolver.resolve_mod_folder(files, index)
            self.assertEqual(res['resolutionState'], resolver.STATE_KNOWN)
            self.assertEqual(res['targetHash'], 'd6cfba984c838b488c9390f82f20d9b7')
            self.assertEqual(res['resolvedFamilyKey'], 'cutscene_char067804')
            self.assertGreater(
                res['candidateHashes'].index('cfc8693eaa3a8cd896fee2c369d89fab'),
                0,
            )

        # Explicitly targeting _1 sub-bundle still resolves to cfc8...
        sub_res = resolver.resolve_mod_folder(['cutscene_char067804_1.skel', 'cutscene_char067804_1.atlas'], index)
        self.assertEqual(sub_res['targetHash'], 'cfc8693eaa3a8cd896fee2c369d89fab')

    def test_size_tiebreaker_prefers_larger_bundle_for_family_collisions(self):
        cat = build_fake_catalog(
            bundle_defs=[
                ('aaa111', 'h1', 34000, 'specialillust7_1.prefab.bundle'),
                ('zzz999', 'h2', 260000, 'specialillust7.prefab.bundle'),
            ],
            asset_defs=[
                ('Assets/SpecialIllust7_1.prefab', 0),
                ('Assets/SpecialIllust7.prefab', 1),
            ],
        )
        index = catalog_index.build_catalog_index(cat, version='v1')
        res = resolver.resolve_mod_folder(['specialillust7.skel', 'specialillust7.atlas'], index)
        self.assertEqual(res['targetHash'], 'zzz999')


class MainScriptRefreshTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        # Stub Android-only / native runtime modules not installed in host python3
        for mod_name in ('requests', 'bs4', 'maintenance_info_pb2', 'PIL', 'PIL.Image',
                         'PIL.ImageFile', 'UnityPy', 'UnityPy.helpers', 'utils',
                         'utils.atlas_operations', 'repacker', 'repacker.repacker',
                         'unpacker', 'spine_merger'):
            if mod_name not in sys.modules:
                stub = types.ModuleType(mod_name)
                if mod_name == 'bs4':
                    stub.BeautifulSoup = object
                elif mod_name == 'PIL':
                    stub.__path__ = []
                    stub.Image = types.SimpleNamespace(LOAD_TRUNCATED_IMAGES=True)
                    stub.ImageFile = types.SimpleNamespace(LOAD_TRUNCATED_IMAGES=True)
                elif mod_name == 'repacker':
                    stub.__path__ = []
                elif mod_name == 'repacker.repacker':
                    stub.repack_bundle = lambda *a, **kw: (True, 'ok', [])
                elif mod_name == 'unpacker':
                    stub.unpack_bundle = lambda *a, **kw: (True, 'ok')
                elif mod_name == 'UnityPy':
                    stub.config = types.SimpleNamespace(FALLBACK_UNITY_VERSION='2022.3.22f1')
                elif mod_name == 'UnityPy.helpers':
                    stub.TypeTreeHelper = types.SimpleNamespace(read_typetree_boost=False)
                sys.modules[mod_name] = stub

    def test_update_character_data_ttl_and_force_refresh(self):
        import main_script

        with tempfile.TemporaryDirectory() as tmpdir:
            tmp = Path(tmpdir)
            (tmp / 'characters.json').write_text(json.dumps({
                'version': '20261202213730',
                'quality': 'HD',
                'characters': [{'file_id': 'char000101', 'character': 'Justia', 'costume': 'Base', 'type': 'idle', 'hashed_name': 'abc'}],
            }), encoding='utf-8')
            (tmp / 'bundle_hints.json').write_text('{}', encoding='utf-8')

            fake_index = {'version': '20261202213730', 'bundles': {}, 'exact': {}, 'family': {}, 'censored': {}}

            def fake_scrape(out_dir, version, index, quality='HD'):
                (Path(out_dir) / 'characters.json').write_text(json.dumps({
                    'version': version,
                    'quality': quality,
                    'characters': [
                        {'file_id': 'char000101', 'character': 'Justia', 'costume': 'Base', 'type': 'idle', 'hashed_name': 'abc'},
                        {'file_id': 'char003502', 'character': 'Sacred Justia', 'costume': 'Pure Santa', 'type': 'cutscene', 'hashed_name': 'e1f3bd9012272d1c889b28ca152d6e48'},
                    ],
                }), encoding='utf-8')
                return True, 'OK'

            with mock.patch.object(main_script, 'ensure_catalog_index', return_value=(fake_index, None)), \
                 mock.patch.object(main_script.character_scraper, 'scrape_and_save_from_index', side_effect=fake_scrape) as scrape_mock:

                # Within TTL and force=False -> SKIPPED
                status, _ = main_script.update_character_data(tmpdir, 'HD', force=False)
                self.assertEqual(status, 'SKIPPED')
                self.assertEqual(scrape_mock.call_count, 0)

                # force=True refreshes even for same bundle_version and returns SUCCESS when characters changed
                status, _ = main_script.update_character_data(tmpdir, 'HD', force=True)
                self.assertEqual(status, 'SUCCESS')
                self.assertEqual(scrape_mock.call_count, 1)

                # Subsequent force=True when webpage unchanged -> SKIPPED
                status, _ = main_script.update_character_data(tmpdir, 'HD', force=True)
                self.assertEqual(status, 'SKIPPED')
                self.assertEqual(scrape_mock.call_count, 2)

                # Make characters.json older than TTL -> auto-refreshes without force
                old_mtime = time.time() - (main_script.CHARACTERS_REFRESH_TTL_SEC + 60)
                os.utime(tmp / 'characters.json', (old_mtime, old_mtime))
                status, _ = main_script.update_character_data(tmpdir, 'HD', force=False)
                self.assertEqual(status, 'SKIPPED')
                self.assertEqual(scrape_mock.call_count, 3)


if __name__ == '__main__':
    unittest.main()
