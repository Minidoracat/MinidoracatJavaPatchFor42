#!/usr/bin/env python3
"""animal-save-watch.py 的離線測試（不連網）：python scripts/test_animal_save_watch.py"""
import contextlib
import importlib.util
import io
import json
from pathlib import Path
import tempfile
import unittest

spec = importlib.util.spec_from_file_location("watch", Path(__file__).with_name("animal-save-watch.py"))
watch = importlib.util.module_from_spec(spec)
spec.loader.exec_module(watch)

FAIL = ("LOG  : General      f:1 st:1> [MinidoracatJavaPatch][AnimalCellSave] serialize failed, kept previous file "
        "/save/apop/apop_1_2.bin failures=1 saves=0 error=java.nio.BufferOverflowException.\n")


class WatchTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.dir = Path(tmp.name)
        (self.dir / "apop").mkdir()
        self.console = self.dir / "console.txt"
        self.console.write_text("*** SERVER STARTED ****\n", "utf-8")
        self.cards = []

    def size(self, name, size):
        with open(self.dir / "apop" / name, "wb") as fh:
            fh.truncate(size)

    def run_watch(self, day="d1", send=None, extra=()):
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            rc = watch.main(["--console", str(self.console), "--apop-dir", str(self.dir / "apop"),
                             "--webhook-config", "unused", "--state", str(self.dir / "state.json"), *extra],
                            send=send or (lambda _, payload: self.cards.append(payload)), today=day)
        return rc, out.getvalue()

    def test_quiet_below_limit(self):
        self.size("apop_1_2.bin", watch.LIMIT - 1)
        self.assertEqual(self.run_watch(), (0, ""))
        self.assertEqual(self.cards, [])

    def test_alerts_at_limit_once_per_day_without_location(self):
        self.size("apop_1_2.bin", watch.LIMIT)
        self.assertIn("size:apop_1_2.bin", self.run_watch()[1])
        self.run_watch()
        self.assertEqual(len(self.cards), 1)
        self.assertNotIn("apop", json.dumps(self.cards))
        self.run_watch(day="d2")
        self.assertEqual(len(self.cards), 2)

    def test_failed_save_alerts_even_after_size_alert(self):
        self.size("apop_1_2.bin", watch.LIMIT)
        self.run_watch()
        self.console.write_text(FAIL * 3, "utf-8")
        self.assertIn("failed:apop_1_2.bin", self.run_watch()[1])
        self.assertEqual(len(self.cards), 2)
        self.assertIn("roll back", json.dumps(self.cards[1]))

    def test_send_failure_retries_and_hides_url(self):
        self.size("apop_1_2.bin", watch.LIMIT)

        def broken(*_):
            raise OSError("https://example.invalid/secret-token")

        rc, out = self.run_watch(send=broken)
        self.assertEqual(rc, 1)
        self.assertNotIn("secret-token", out)
        self.assertEqual(self.run_watch()[0], 0)
        self.assertEqual(len(self.cards), 1)

    def test_dry_run_sends_nothing(self):
        self.size("apop_1_2.bin", watch.LIMIT)
        self.assertIn("embeds", self.run_watch(extra=["--dry-run"])[1])
        self.assertEqual(self.cards, [])
        self.assertFalse((self.dir / "state.json").exists())

    def test_reads_webhook_formats(self):
        for line in ('DISCORD_WEBHOOK="https://x/y"\n', "DISCORD_WEBHOOK=https://x/y\n", "# c\n DISCORD_WEBHOOK='https://x/y'\n"):
            self.assertEqual(watch.WEBHOOK.search(line)[1], "https://x/y")


if __name__ == "__main__":
    unittest.main()
