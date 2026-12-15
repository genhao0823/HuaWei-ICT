#!/usr/bin/env python3
"""Host checkout reports for workspace baseline checks. No network and no IDE."""
import json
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
            "untrackedFiles": [], "trackedDiff": "", "diffTruncated": False,
        })

    def test_edits_and_untracked_files_are_listed(self):
        (self.repo / "a.txt").write_text("changed")
        (self.repo / "extra.txt").write_text("new")
        report = node.working_tree(self.repo, 1)
        self.assertFalse(report["clean"])
        self.assertEqual(report["untrackedCount"], 1)
        self.assertEqual(report["dirtyPaths"], ["a.txt", "extra.txt"])
        self.assertEqual(report["untrackedFiles"], [{"path": "extra.txt", "bytes": 3}])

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

    def test_tracked_diff_keeps_edits_and_omits_untracked_bytes(self):
        (self.repo / "a.txt").write_text("changed\n")
        (self.repo / "extra.txt").write_text("secret-untracked\n")
        report = node.working_tree(self.repo, 1)
        self.assertIn("changed", report["trackedDiff"])
        self.assertNotIn("secret-untracked", report["trackedDiff"])
        self.assertNotIn("secret-untracked", json.dumps(report["untrackedFiles"]))
        self.assertEqual(report["untrackedFiles"], [{"path": "extra.txt", "bytes": len("secret-untracked\n")}])
        self.assertFalse(report["diffTruncated"])
        self.assertEqual(report["untrackedCount"], 1)

    def test_untracked_size_does_not_read_bytes_or_follow_links(self):
        blob = "x" * 200_000
        (self.repo / "extra.txt").write_text(blob)
        outside = Path(self.tmp.name) / "secret"
        outside.write_text("y" * 1000)
        (self.repo / "link.txt").symlink_to(outside)
        report = node.working_tree(self.repo, 1)
        sizes = {item["path"]: item["bytes"] for item in report["untrackedFiles"]}
        self.assertEqual(sizes["extra.txt"], 200_000)
        self.assertEqual(sizes["link.txt"], len(os.fsencode(str(outside))))
        dumped = json.dumps(report)
        self.assertNotIn(blob, dumped)
        self.assertNotIn("y" * 1000, dumped)

    def test_large_tracked_diff_is_truncated(self):
        (self.repo / "a.txt").write_text("x" * 80000)
        report = node.working_tree(self.repo, 1)
        self.assertTrue(report["diffTruncated"])
        self.assertLessEqual(len(report["trackedDiff"].encode()), 65536)
        self.assertNotIn("x" * 80000, report["trackedDiff"])

    def test_repo_diff_driver_does_not_run(self):
        marker = Path(self.tmp.name) / "diff-ran"
        hook = Path(self.tmp.name) / "diff.sh"
        hook.write_text("#!/bin/sh\ntouch '%s'\n" % marker)
        hook.chmod(hook.stat().st_mode | stat.S_IEXEC)
        subprocess.run(["git", "-C", str(self.repo), "config", "diff.ext.command", str(hook)], check=True)
        subprocess.run(["git", "-C", str(self.repo), "config", "diff.ext.textconv", str(hook)], check=True)
        subprocess.run(["git", "-C", str(self.repo), "config", "diff.external", str(hook)], check=True)
        (self.repo / ".gitattributes").write_text("*.txt diff=ext\n")
        (self.repo / "a.txt").write_text("changed\n")
        previous = os.environ.get("GIT_EXTERNAL_DIFF")
        os.environ["GIT_EXTERNAL_DIFF"] = str(hook)
        try:
            report = node.working_tree(self.repo, 1)
        finally:
            if previous is None:
                os.environ.pop("GIT_EXTERNAL_DIFF", None)
            else:
                os.environ["GIT_EXTERNAL_DIFF"] = previous
        self.assertFalse(marker.exists())
        self.assertIn("changed", report["trackedDiff"])
        self.assertFalse(report["diffTruncated"])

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


class AlignCommitTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.repo = Path(self.tmp.name) / "source"
        self.repo.mkdir()
        subprocess.run(["git", "init", "-q", str(self.repo)], check=True)
        commit(self.repo)
        self.first = subprocess.check_output(["git", "-C", str(self.repo), "rev-parse", "HEAD"], text=True).strip()
        (self.repo / "a.txt").write_text("next")
        subprocess.run(["git", "-C", str(self.repo), "add", "a.txt"], check=True)
        subprocess.run(["git", "-C", str(self.repo), "-c", "user.email=test@example.com", "-c", "user.name=test",
                        "commit", "-qm", "next"], check=True)
        self.second = subprocess.check_output(["git", "-C", str(self.repo), "rev-parse", "HEAD"], text=True).strip()
        subprocess.run(["git", "-C", str(self.repo), "checkout", "-q", "--detach", self.first], check=True)

    def tearDown(self):
        self.tmp.cleanup()

    def head(self):
        return subprocess.check_output(["git", "-C", str(self.repo), "rev-parse", "HEAD"], text=True).strip()

    def test_clean_checkout_moves_to_the_recorded_commit(self):
        self.assertEqual(node.align_commit(self.repo, self.second), "aligned")
        self.assertEqual(self.head(), self.second)
        self.assertEqual(node.align_commit(self.repo, self.second), "unchanged")

    def test_dirty_tree_is_left_in_place(self):
        (self.repo / "a.txt").write_text("local edit")
        self.assertEqual(node.align_commit(self.repo, self.second), "dirty")
        self.assertEqual(self.head(), self.first)
        self.assertIn("local edit", (self.repo / "a.txt").read_text())

    def test_missing_object_does_not_move_head(self):
        self.assertEqual(node.align_commit(self.repo, "e" * 40), "missing")
        self.assertEqual(self.head(), self.first)
        self.assertEqual(node.align_commit(self.repo, None), "unchanged")

    def test_checkout_does_not_run_repo_hooks(self):
        marker = Path(self.tmp.name) / "hook-ran"
        hook = self.repo / ".git" / "hooks" / "post-checkout"
        hook.write_text("#!/bin/sh\ntouch '%s'\n" % marker)
        hook.chmod(hook.stat().st_mode | stat.S_IEXEC)
        self.assertEqual(node.align_commit(self.repo, self.second), "aligned")
        self.assertFalse(marker.exists())


if __name__ == "__main__":
    unittest.main()
