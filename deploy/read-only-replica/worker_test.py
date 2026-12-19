"""Run inside the worker container with a disposable destination."""
import hashlib
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
import uuid

import worker


class VerificationIndexTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        digest = hashlib.sha256(b"example").hexdigest()
        key = f"repositories/test/blobs/v2/{digest[:2]}/{digest[2:4]}/{digest}/{uuid.uuid4()}"
        self.row = [7, key, 7, digest, "default"]
        self.path = self.root / "default" / key
        self.path.parent.mkdir(parents=True)
        self.path.write_bytes(b"example")
        self.enterContext(patch.object(worker, "ROOT", self.root))
        self.enterContext(patch.object(worker, "rows", side_effect=self.rows))
        self.objects = [self.row]

    def rows(self, condition, last):
        return [row for row in self.objects if row[0] > last]

    def test_late_commit_and_replacement(self):
        self.assertEqual(worker.sync("https")["present"], 1)
        with patch.object(worker, "valid", side_effect=AssertionError):
            self.assertEqual(worker.sync("https")["skipped"], 1)
        other = self.root / "packages" / self.row[1]
        other.parent.mkdir(parents=True)
        other.write_bytes(b"example")
        self.objects.insert(0, [3, *self.row[1:4], "packages"])
        run = worker.sync("https")
        self.assertEqual((run["present"], run["skipped"]), (1, 1))
        self.path.write_bytes(b"changed")
        with patch.object(worker, "download", side_effect=OSError):
            with self.assertRaises(OSError):
                worker.sync("https")

    def test_unusable_index_falls_back_to_hashing(self):
        (self.root / ".verified.sqlite").write_bytes(b"invalid index")
        self.assertEqual(worker.sync("https")["present"], 1)

    def test_rejects_unknown_stores_cross_store_links_and_wrong_hashes(self):
        with self.assertRaises(ValueError):
            worker.copy([*self.row[:4], "other"], "https")
        (self.root / "packages").symlink_to(self.root / "default")
        with self.assertRaises(ValueError):
            worker.copy([*self.row[:4], "packages"], "https")
        with self.assertRaises(ValueError):
            worker.copy([*self.row[:3], "0" * 64, "default"], "https")


if __name__ == "__main__":
    unittest.main()
