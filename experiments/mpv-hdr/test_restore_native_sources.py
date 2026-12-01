import importlib.util
import tempfile
import unittest
from pathlib import Path
from zipfile import ZipInfo


spec = importlib.util.spec_from_file_location("native_restore", Path(__file__).with_name("restore-native-sources.py"))
restore = importlib.util.module_from_spec(spec)
spec.loader.exec_module(restore)


class WrapperLinkPolicyTest(unittest.TestCase):
    def test_accepts_only_the_original_in_tree_link(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            link, target = restore.checked_wrapper_link(root, ZipInfo(restore.WRAPPER_LINK), b"libs/")
            self.assertEqual(link, root.resolve() / restore.WRAPPER_LINK)
            self.assertEqual(target, "libs/")
            self.assertTrue((link.parent / target).resolve().is_relative_to(root.resolve()))

    def test_rejects_other_paths_and_link_targets(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            for name, target in [
                (restore.WRAPPER_LINK, b"../../../../outside"),
                (restore.WRAPPER_LINK, b"/tmp/"),
                (restore.WRAPPER_LINK, b"libs2/"),
                ("other/jniLibs", b"libs/"),
                ("../jniLibs", b"libs/"),
            ]:
                with self.subTest(name=name, target=target):
                    with self.assertRaises(ValueError):
                        restore.checked_wrapper_link(root, ZipInfo(name), target)


if __name__ == "__main__":
    unittest.main()
