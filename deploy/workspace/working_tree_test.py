#!/usr/bin/env python3
"""Host checkout reports for workspace baseline checks. No network and no IDE."""
import os
import stat
import subprocess
import tempfile
import unittest
from pathlib import Path

import node


def commit(repo, name="a.txt", text="a"):
    path = repo / name
    path.write_text(text)
    subprocess.run(["git", "-C", str(repo), "add", name], check=True, stdout=subprocess.DEVNULL)
    subprocess.run(["git", "-C", str(repo), "-c", "user.email=test@example.com", "-c", "user.name=test",
                    "commit", "-qm", "init"], check=True, stdout=subprocess.DEVNULL)


class WorkingTreeTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.repo = Path(self.tmp.name) / "source"
        self.repo.mkdir()
        subprocess.run(["git", "init", "-q", str(self.repo)], check=True)
        commit(self.repo)

    def tearDown(self):
        self.tmp.cleanup()

    def test_clean_checkout_reports_head(self):
        expected = subprocess.check_output(["git", "-C", str(self.repo), "rev-parse", "HEAD"], text=True).strip()
        report = node.working_tree(self.repo, 3)
        self.assertEqual(report, {
            "generation": 3, "headSha": expected, "clean": True, "untrackedCount": 0, "dirtyPaths": [],
        })

    def test_edits_and_untracked_files_are_listed(self):
        (self.repo / "a.txt").write_text("changed")
        (self.repo / "extra.txt").write_text("new")
        report = node.working_tree(self.repo, 1)
        self.assertFalse(report["clean"])
        self.assertEqual(report["untrackedCount"], 1)
        self.assertEqual(report["dirtyPaths"], ["a.txt", "extra.txt"])

    def test_rename_uses_the_current_path(self):
        subprocess.run(["git", "-C", str(self.repo), "mv", "a.txt", "orders.txt"], check=True)
        report = node.working_tree(self.repo, 1)
        self.assertFalse(report["clean"])
        self.assertEqual(report["untrackedCount"], 0)
        self.assertEqual(report["dirtyPaths"], ["orders.txt"])

    def test_missing_or_empty_repository_is_not_reported(self):
        self.assertIsNone(node.working_tree(self.repo / "absent", 1))
        empty = Path(self.tmp.name) / "empty"
        empty.mkdir()
        subprocess.run(["git", "init", "-q", str(empty)], check=True)
        self.assertIsNone(node.working_tree(empty, 1))
        self.assertIsNone(node.working_tree(self.repo, 0))

    def test_user_and_repo_fsmonitor_do_not_run(self):
        home = Path(self.tmp.name) / "home"
        home.mkdir()
        marker = Path(self.tmp.name) / "hook-ran"
        hook = Path(self.tmp.name) / "hook.sh"
        hook.write_text("#!/bin/sh\ntouch '%s'\n" % marker)
        hook.chmod(hook.stat().st_mode | stat.S_IEXEC)
        (home / ".gitconfig").write_text('[core]\n\tfsmonitor = %s\n' % hook)
        subprocess.run(["git", "-C", str(self.repo), "config", "core.fsmonitor", str(hook)], check=True)
        previous = os.environ.get("HOME")
        os.environ["HOME"] = str(home)
        os.environ["X-Agent-Token"] = "should-not-reach-git"
        try:
            report = node.working_tree(self.repo, 1)
        finally:
            if previous is None:
                os.environ.pop("HOME", None)
            else:
                os.environ["HOME"] = previous
            os.environ.pop("X-Agent-Token", None)
        self.assertTrue(report["clean"])
        self.assertFalse(marker.exists())


if __name__ == "__main__":
    unittest.main()
