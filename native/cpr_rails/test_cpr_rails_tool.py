"""Host-side security & robustness tests for cpr_rails_tool.c. Run with python3 app/src/test/native/test_cpr_rails_tool.py."""

import os
from pathlib import Path
import shlex
import struct
import subprocess
import tempfile
import unittest


TEST_DIR = Path(__file__).resolve().parent
SOURCE = TEST_DIR / "cpr_rails_tool.c"


def build_elf64_single_load(vaddr: int, payload: bytes) -> bytes:
    phoff = 64
    data_off = 128
    ehdr = bytearray(64)
    ehdr[0:7] = b"\x7fELF\x02\x01\x01"
    struct.pack_into("<HHIQQQIHHHHHH", ehdr, 16,
                     2, 183, 1, 0, phoff, 0, 0, 64, 56, 1, 0, 0, 0)
    phdr = struct.pack("<IIQQQQQQ", 1, 4, data_off, vaddr, vaddr, len(payload), len(payload), 8)
    pad = bytes(data_off - len(ehdr) - len(phdr))
    return bytes(ehdr) + phdr + pad + payload


class CprRailsToolTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls._build_dir = tempfile.TemporaryDirectory(prefix="suntuner-cpr-build-")
        cls.addClassCleanup(cls._build_dir.cleanup)
        cls.tool = Path(cls._build_dir.name) / "cpr_rails_tool"
        subprocess.run(
            [
                *shlex.split(os.environ.get("CC", "cc")),
                "-std=c17", "-O2", "-Wall", "-Wextra", "-Werror",
                str(SOURCE), "-o", str(cls.tool),
            ],
            check=True,
        )

    def setUp(self):
        self._dir = tempfile.TemporaryDirectory(prefix="suntuner-cpr-test-")
        self.addCleanup(self._dir.cleanup)
        self.root = Path(self._dir.name)
        self.qf = self.root / "qfprom.bin"
        self.qf.write_bytes(bytes(4096))

    def test_wrapping_64bit_elf_vaddr_does_not_hang(self):
        # Previously caused an infinite loop when base_va + sz wrapped UINT64_MAX.
        payload = bytes(4096)
        elf = build_elf64_single_load(0xFFFFFFFFFFFFF000, payload)
        # Pad to >= 4096 bytes so main() passes the minimum XBL size check.
        xbl = self.root / "bad_va_xbl.bin"
        xbl.write_bytes(elf + bytes(max(0, 8192 - len(elf))))
        res = subprocess.run(
            [str(self.tool), str(xbl), str(self.qf)],
            capture_output=True, text=True, timeout=3,
        )
        self.assertEqual(res.returncode, 1)
        self.assertIn("未找到匹配的 CPR 电压表结构", res.stderr)

    def test_qfprom_dir_falls_back_to_qfprom12_without_of_node(self):
        nvmem_dir = self.root / "nvmem"
        (nvmem_dir / "qfprom12").mkdir(parents=True)
        (nvmem_dir / "qfprom12" / "nvmem").write_bytes(bytes(4096))
        # Valid non-matching XBL proves qfprom_load succeeded (reached ELF scan instead of QFPROM error).
        xbl = self.root / "empty_xbl.bin"
        xbl.write_bytes(bytes(8192))
        res = subprocess.run(
            [str(self.tool), str(xbl), str(nvmem_dir)],
            capture_output=True, text=True, timeout=3,
        )
        self.assertEqual(res.returncode, 1)
        self.assertIn("未找到匹配的 CPR 电压表结构", res.stderr)
        self.assertNotIn("无法读取 QFPROM", res.stderr)

    def test_usage_error_returns_exit_2(self):
        res = subprocess.run([str(self.tool)], capture_output=True, text=True)
        self.assertEqual(res.returncode, 2)


if __name__ == "__main__":
    unittest.main(verbosity=2)
