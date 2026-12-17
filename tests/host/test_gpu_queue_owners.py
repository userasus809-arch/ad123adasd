# SPDX-License-Identifier: GPL-3.0-or-later
"""Existing allocation-failure and queue-owner lifecycle fixture."""
from pathlib import Path
import os
import subprocess
import tempfile
import unittest
ROOT = Path(__file__).resolve().parents[2]
class QueueOwnersTest(unittest.TestCase):
    def test_existing_queue_owner_fixture(self):
        with tempfile.TemporaryDirectory() as temporary:
            for name in ('queueownerstest',):
                with self.subTest(name=name):
                    output = str(Path(temporary) / name)
                    subprocess.run([os.environ.get('CXX', 'c++'), '-std=c++17', '-O1', '-UNDEBUG',
                                    '-pthread', str(ROOT / 'tests/host' / (name + '.cpp')),
                                    '-o', output], check=True, timeout=90)
                    subprocess.run([output], check=True, timeout=30)
if __name__ == '__main__':
    unittest.main()
