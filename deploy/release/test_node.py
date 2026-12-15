"""Linux 临时实例，实际签名、静态探针、失败恢复以及终态回执重放。"""
import functools
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer
import hashlib
import io
import json
import os
from pathlib import Path
import subprocess
import tarfile
import tempfile
import threading
import unittest
import uuid
import node


class Quiet(SimpleHTTPRequestHandler):
    def log_message(self, fmt, *args):
        pass


class Controller:
    def __init__(self):
        self.task = None
        self.payload = b""
        self.downloads = 0
        self.receipts = []
        self.lose = False
        self.config = None
        self.queries = []

    def open(self, route):
        self.downloads += 1
        return io.BytesIO(self.payload)

    def json(self, route, query=None, body=None):
        if route == "next":
            self.queries.append(query)
            return self.task
        if str(route).endswith("/config"):
            return self.config
        self.receipts.append(body.copy())
        if self.lose:
            self.lose = False
            raise ConnectionError("回执丢失")
        self.task = None


def archive(name, contents):
    out = io.BytesIO()
    with tarfile.open(fileobj=out, mode="w:gz") as bundle:
        entry = tarfile.TarInfo(name)
        entry.size = len(contents)
        bundle.addfile(entry, io.BytesIO(contents))
    return out.getvalue()


class ReleaseTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.central = Controller()
        self.generation = 0
        httpd = ThreadingHTTPServer(("127.0.0.1", 0), functools.partial(Quiet, directory=str(self.root / "active")))
        thread = threading.Thread(target=httpd.serve_forever)
        thread.start()
        self.addCleanup(httpd.server_close)
        self.addCleanup(thread.join)
        self.addCleanup(httpd.shutdown)
        self.config = {"server_id": 2, "project_id": 1, "environment": "test", "service": "orders",
            "kind": "static-tar", "signatures": str(self.root), "public_key": str(self.root / "verify.pem"),
            "active_probe": "http://127.0.0.1:" + str(httpd.server_port) + "/index.html", "probe_contains": "orders-ready"}
        self.key = self.root / "key"
        node.run("openssl", "genrsa", "-out", str(self.key), "2048")
        node.run("openssl", "rsa", "-in", str(self.key), "-pubout", "-out", self.config["public_key"])

    def enqueue(self, payload, kind="static-tar", config=None, environment="test", delivery=None):
        self.central.payload = payload
        sha = hashlib.sha256(payload).hexdigest()
        subprocess.run(["openssl", "dgst", "-sha256", "-sign", str(self.key), "-out", str(self.root / (sha + ".sig"))],
                       input=payload, check=True)
        self.generation += 1
        self.central.task = {"id": str(uuid.uuid4()), "projectId": 1, "serverId": 2, "environment": environment,
                             "service": "orders", "sha256": sha, "kind": kind, "generation": self.generation}
        if delivery is not None:
            self.central.task["delivery"] = delivery
        self.central.config = config
        if config is not None:
            self.central.task["configVersionId"] = config["id"]

    def run_node(self):
        node.execute(self.config, self.central, self.root)

    def test_health_switch_and_recovery(self):
        self.enqueue(archive("index.html", b"orders-ready-v1"))
        self.central.lose = True
        with self.assertRaises(ConnectionError):
            self.run_node()
        self.run_node()
        self.assertEqual(self.central.downloads, 1)
        self.assertEqual(self.central.receipts[0], self.central.receipts[1])
        self.assertEqual(self.central.receipts[-1]["status"], "healthy")
        self.assertEqual("http", self.central.queries[0]["delivery"])
        original = os.readlink(self.root / "active")
        self.enqueue(archive("index.html", b"unhealthy"))
        self.run_node()
        self.assertEqual(self.central.receipts[-1]["status"], "failed")
        self.assertEqual(os.readlink(self.root / "active"), original)
        self.assertEqual((self.root / "active" / "index.html").read_text(), "orders-ready-v1")

    def test_corruption_unsafe_archive_and_scope(self):
        self.enqueue(archive("index.html", b"orders-ready"))
        self.central.payload += b"corrupt"
        self.run_node()
        self.assertEqual(self.central.receipts[-1]["status"], "failed")
        self.enqueue(archive("../outside.txt", b"bad"))
        self.run_node()
        self.assertEqual(self.central.receipts[-1]["status"], "failed")
        self.assertFalse((self.root / "active").exists())
        self.enqueue(archive("index.html", b"orders-ready"))
        self.central.task["projectId"] = 15
        with self.assertRaises(ValueError):
            self.run_node()
        self.assertEqual(self.central.downloads, 2)

    def test_same_artifact_keeps_each_environment_config(self):
        payload = archive("index.html", b"orders-ready")
        test_config = self.frozen("test", "jdbc://127.0.0.1/orders-test")
        self.enqueue(payload, config=test_config)
        first = dict(self.central.task)
        self.run_node()
        self.assertEqual("healthy", self.central.receipts[-1]["status"])
        self.assertEqual("jdbc://127.0.0.1/orders-test", self.entry("orders-db-url"))
        self.assertFalse((self.root / "active" / "runtime-config.json").exists())

        prod = tempfile.TemporaryDirectory()
        self.addCleanup(prod.cleanup)
        prod_root = Path(prod.name)
        port = self.listen(prod_root / "active")
        prod_config = dict(self.config)
        prod_config["environment"] = "prod"
        prod_config["active_probe"] = "http://127.0.0.1:" + str(port) + "/index.html"
        other = Controller()
        other.payload = payload
        other.task = dict(first)
        other.task["id"] = str(uuid.uuid4())
        other.task["environment"] = "prod"
        frozen = self.frozen("prod", "jdbc://127.0.0.1/orders-prod")
        other.task["configVersionId"] = frozen["id"]
        other.config = frozen
        node.execute(prod_config, other, prod_root)
        self.assertEqual("healthy", other.receipts[-1]["status"])
        self.assertEqual("jdbc://127.0.0.1/orders-prod", self.entry("orders-db-url", prod_root))
        self.assertNotIn("orders-test", (prod_root / "runtime.env").read_text())
        self.assertNotIn("orders-prod", (self.root / "runtime.env").read_text())

    def test_java_process_gets_names_and_restores_the_previous_config(self):
        calls = self.patch_systemctl()
        probes = {"n": 0}

        def fake_probe(url, marker):
            probes["n"] += 1
            if probes["n"] == 4:
                raise RuntimeError("候选未就绪")

        node.probe = fake_probe
        self.config.update(kind="java-jar", candidate_unit="orders-candidate.service",
                           active_unit="orders.service", candidate_probe=self.config["active_probe"])
        payload = b"jar-bytes"
        first = self.frozen("test", "jdbc://127.0.0.1/orders")
        self.enqueue(payload, kind="java-jar", config=first)
        self.run_node()
        self.assertEqual("healthy", self.central.receipts[-1]["status"])
        self.assertIn("ORDERS_DB_URL=\"jdbc://127.0.0.1/orders\"", (self.root / "runtime.env").read_text())
        self.assertIn("CLOIDE_SECRET_REF_ORDERS_DB=\"orders-db\"", (self.root / "runtime.env").read_text())
        second = self.frozen("test", "jdbc://127.0.0.1/orders-next")
        self.enqueue(payload, kind="java-jar", config=second)
        self.run_node()
        self.assertEqual("failed", self.central.receipts[-1]["status"])
        self.assertIn("jdbc://127.0.0.1/orders\"", (self.root / "runtime.env").read_text())
        self.assertNotIn("orders-next", (self.root / "runtime.env").read_text())
        assigned = [argv for argv in calls if "set-environment" in argv]
        self.assertIn("ORDERS_DB_URL=jdbc://127.0.0.1/orders", assigned[-1])
        self.assertNotIn("ORDERS_DB_URL=jdbc://127.0.0.1/orders-next", assigned[-1])
        self.enqueue(payload, kind="java-jar")
        self.run_node()
        self.assertEqual("healthy", self.central.receipts[-1]["status"])
        self.assertEqual("", (self.root / "runtime.env").read_text())
        cleared = [argv for argv in calls if "unset-environment" in argv]
        self.assertIn("ORDERS_DB_URL", cleared[-1])
        self.assertIn("CLOIDE_SECRET_REF_ORDERS_DB", cleared[-1])

    def test_secret_like_config_is_not_written(self):
        calls = self.patch_systemctl()
        self.config.update(kind="java-jar", candidate_unit="orders-candidate.service",
                           active_unit="orders.service", candidate_probe=self.config["active_probe"])
        node.probe = lambda url, marker: None
        leaked = "db-password-value"
        bad = self.frozen("test", leaked)
        self.enqueue(b"jar-bytes", kind="java-jar", config=bad)
        self.run_node()
        self.assertEqual("failed", self.central.receipts[-1]["status"])
        self.assertNotIn(leaked, self.central.receipts[-1]["evidence"])
        for path in self.root.rglob("*"):
            if path.is_file():
                self.assertNotIn(leaked.encode(), path.read_bytes())
        self.assertFalse(any("set-environment" in argv for argv in calls))

    def frozen(self, environment, url):
        return {"id": str(uuid.uuid4()), "environment": environment, "service": "orders",
                "entries": [{"key": "orders-db-url", "value": url}], "secretRefs": ["orders-db"]}

    def entry(self, key, root=None):
        document = json.loads((root or self.root).joinpath("runtime-config.json").read_text())
        return next(item["value"] for item in document["entries"] if item["key"] == key)

    def listen(self, directory):
        directory.parent.mkdir(parents=True, exist_ok=True)
        httpd = ThreadingHTTPServer(("127.0.0.1", 0), functools.partial(Quiet, directory=str(directory)))
        thread = threading.Thread(target=httpd.serve_forever)
        thread.start()
        self.addCleanup(httpd.server_close)
        self.addCleanup(thread.join)
        self.addCleanup(httpd.shutdown)
        return httpd.server_port

    def patch_systemctl(self):
        calls = []
        real_run, real_probe = node.run, node.probe

        def wrapped(*argv):
            if argv and argv[0] == "systemctl":
                calls.append(argv)
                return
            real_run(*argv)

        node.run = wrapped
        self.addCleanup(lambda: setattr(node, "run", real_run))
        self.addCleanup(lambda: setattr(node, "probe", real_probe))
        return calls

    def test_rollback_release_returns_healthy_after_bad_version(self):
        v1 = archive("index.html", b"orders-ready-v1")
        self.enqueue(v1)
        self.run_node()
        self.assertEqual("healthy", self.central.receipts[-1]["status"])
        first = os.readlink(self.root / "active")
        bad = archive("index.html", b"not-ready-bad-v2")
        self.enqueue(bad)
        self.run_node()
        self.assertEqual("failed", self.central.receipts[-1]["status"])
        self.assertEqual(first, os.readlink(self.root / "active"))
        self.assertEqual(b"orders-ready-v1", (self.root / "active" / "index.html").read_bytes())

        # 显式回滚是新的代次，装回上一健康字节并重新通过业务探针。
        self.enqueue(v1)
        self.run_node()
        self.assertEqual("healthy", self.central.receipts[-1]["status"])
        second = os.readlink(self.root / "active")
        self.assertNotEqual(first, second)
        self.assertEqual(b"orders-ready-v1", (self.root / "active" / "index.html").read_bytes())

    def test_consumer_release_does_not_move_the_http_link(self):
        calls = self.patch_systemctl()
        consumer_probe = "http://127.0.0.1:9/consumer"
        self.config.update(kind="java-jar", delivery="consumer",
                           candidate_unit="orders-candidate.service", consumer_unit="orders-consumer.service",
                           candidate_probe=self.config["active_probe"], consumer_probe=consumer_probe)
        seen = []

        def fake_probe(url, marker):
            seen.append(url)
            if url == consumer_probe and seen.count(url) == 2:
                raise RuntimeError("消费者未就绪")

        node.probe = fake_probe
        payload = b"jar-bytes"
        self.enqueue(payload, kind="java-jar", delivery="consumer")
        self.run_node()
        self.assertEqual("consumer", self.central.queries[-1]["delivery"])
        self.assertEqual("healthy", self.central.receipts[-1]["status"])
        self.assertIn("后台消费者", self.central.receipts[-1]["evidence"])
        original = os.readlink(self.root / "consumer")
        self.assertFalse((self.root / "active").exists())
        self.assertTrue(any("orders-consumer.service" in argv for argv in calls))
        self.assertFalse(any(arg == "orders.service" for argv in calls for arg in argv))
        self.enqueue(payload, kind="java-jar", delivery="consumer")
        self.run_node()
        self.assertEqual("failed", self.central.receipts[-1]["status"])
        self.assertEqual(original, os.readlink(self.root / "consumer"))
        self.assertFalse((self.root / "active").exists())
        self.config.update(kind="static-tar", delivery="http")
        self.enqueue(archive("index.html", b"orders-ready"))
        self.run_node()
        self.assertEqual("healthy", self.central.receipts[-1]["status"])
        self.assertEqual(original, os.readlink(self.root / "consumer"))
        self.assertEqual("orders-ready", (self.root / "active" / "index.html").read_text())

    def test_http_task_on_a_consumer_node_does_not_switch(self):
        self.config.update(kind="java-jar", delivery="consumer",
                           candidate_unit="orders-candidate.service", consumer_unit="orders-consumer.service",
                           candidate_probe=self.config["active_probe"], consumer_probe="http://127.0.0.1:9/consumer")
        self.enqueue(b"jar-bytes", kind="java-jar")
        self.run_node()
        self.assertEqual("failed", self.central.receipts[-1]["status"])
        self.assertEqual(0, self.central.downloads)
        self.assertFalse((self.root / "active").exists())
        self.assertFalse((self.root / "consumer").exists())

    def test_interrupted_effect_requires_reconciliation(self):
        self.enqueue(archive("index.html", b"orders-ready"))
        task = self.central.task.copy()
        node.save(self.root / "release.json", {"id":task["id"], "sha":task["sha256"], "generation":1})
        self.run_node()
        self.assertEqual(self.central.downloads, 0)
        self.assertEqual(self.central.receipts[-1]["status"], "uncertain")


if __name__ == "__main__":
    unittest.main()
