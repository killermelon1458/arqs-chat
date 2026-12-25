#!/usr/bin/env python3
"""Offline tests of int-live.py against a local fake server and fake phones. No adb, no network.

    python3 scripts/int-live-test.py
"""
import importlib.util
import json
import os
import signal
import stat
import tempfile
import threading
import unittest
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

spec = importlib.util.spec_from_file_location("int_live", Path(__file__).with_name("int-live.py"))
live = importlib.util.module_from_spec(spec)
spec.loader.exec_module(live)


class FakeServer:
    """The pinned server's routes that the host uses."""

    def __init__(self):
        self.nodes = {}  # key -> node
        self.links = {}
        self.deliveries = {}  # id -> delivery
        self.requests = []
        self.fail = {}  # (method, path) -> list of (status, apply the effect)
        self.counts = {}
        self.on_register = lambda: None
        fake = self

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def handle_any(self):
                length = int(self.headers.get("Content-Length") or 0)
                body = json.loads(self.rfile.read(length)) if length else None
                path = self.path.split("?")[0]
                key = self.headers.get("X-ARQS-API-Key")
                fake.requests.append((self.command, path, key))
                queue = fake.fail.get((self.command, path))
                status, apply = queue.pop(0) if queue else (None, True)
                if status == "truncated":
                    self.send_response(200)
                    self.send_header("Content-Length", "100")
                    self.end_headers()
                    self.wfile.write(b"{")
                    self.close_connection = True
                    return
                result = fake.handle(self.command, path, key, body) if apply else (500, None)
                if status is not None:
                    result = (status, {"detail": "injected"})
                self.send_response(result[0])
                if result[0] == 302:
                    self.send_header("Location", "http://127.0.0.1:1/")
                content = json.dumps(result[1]).encode()
                self.send_header("Content-Length", str(len(content)))
                self.end_headers()
                self.wfile.write(content)

            do_GET = do_POST = do_DELETE = handle_any

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.origin = f"http://127.0.0.1:{self.server.server_address[1]}"
        threading.Thread(target=self.server.serve_forever, daemon=True).start()

    def close(self):
        self.server.shutdown()
        self.server.server_close()

    def handle(self, method, path, key, body):
        if path == "/health":
            return 200, {"status": "ok"}
        if path == "/register":
            self.on_register()
            key = "secret-" + uuid.uuid4().hex
            node = {"node_id": str(uuid.uuid4()), "endpoint": str(uuid.uuid4()), "name": body["node_name"]}
            self.nodes[key] = node
            return 200, {"node_id": node["node_id"], "api_key": key, "default_endpoint_id": node["endpoint"]}
        node = self.nodes.get(key)
        if node is None:
            return 401, {"detail": "invalid"}
        endpoint = node["endpoint"]
        if path == "/links":
            return 200, [v for v in self.links.values() if endpoint in (v["endpoint_a_id"], v["endpoint_b_id"])]
        if path.startswith("/links/") and method == "DELETE":
            return (200, {}) if self.links.pop(path.split("/")[2], None) else (404, None)
        if path == "/inbox":
            return 200, {"deliveries": [d for d in self.deliveries.values() if d["to"] == endpoint]}
        if path == "/packet_ack":
            return (200, {}) if self.deliveries.pop(body["delivery_id"], None) else (404, None)
        if path == "/identity" and method == "DELETE":
            del self.nodes[key]
            counts = {"deleted": True, "node_id": node["node_id"], "endpoints_deleted": 1}
            counts.update(self.counts)
            return 200, counts
        return 404, None

    def link(self, a, b):
        link_id = str(uuid.uuid4())
        self.links[link_id] = {"link_id": link_id, "endpoint_a_id": a, "endpoint_b_id": b}
        return link_id

    def queue(self, sender, recipient):
        delivery_id = str(uuid.uuid4())
        self.deliveries[delivery_id] = {
            "delivery_id": delivery_id, "to": recipient,
            "packet": {"packet_id": str(uuid.uuid4()), "from_endpoint_id": sender, "to_endpoint_id": recipient},
        }

    def endpoints(self):
        return [n["endpoint"] for n in self.nodes.values()]


class FakeDevice:
    def __init__(self, serial, journal):
        self.serial = serial
        self.journal = journal
        self.files = {}
        self.fail_step = None
        self.raise_at = {}
        self.installed = False
        self.about = []
        self.roles = []

    def act(self, what):
        self.journal.append((self.serial, what))
        if what in self.raise_at:
            raise self.raise_at.pop(what)

    def preflight(self):
        self.act("preflight")

    def install(self, apk):
        self.act("install")
        self.installed = True

    def uninstall(self):
        self.act("uninstall")
        self.installed = False
        self.files.clear()

    def clear(self):
        self.act("clear")
        self.files.clear()

    def force_stop(self):
        self.act("stop")

    def write_private(self, name, content):
        self.act("write " + name)
        self.files[name] = content

    def read_private(self, name):
        self.act("read " + name)
        return b"arqschat1:" + b"c2VjcmV0" if name.endswith(live.PAIRING_OUT) else self.files[name]

    def instrument(self, step, texts=(), fault="", packet="", role=""):
        self.roles.append((role, step))
        self.act(step)
        if packet:
            self.about.append((step, texts, packet))
        sent = ""
        if step in ("send", "replay"):
            sent = f"INSTRUMENTATION_STATUS: int.message_packet={self.serial}-{step}-{'-'.join(texts)}\n"
        ok = "" if step == self.fail_step else "OK (1 test)\n"
        key = json.loads(self.files[(f"role-{role}/" if role else "") + live.CREDENTIAL_FILE])["apiKey"]
        return live.Result(
            f"INSTRUMENTATION_STATUS: int.pid=42\nINSTRUMENTATION_STATUS: int.packet={uuid.uuid4()}\n"
            f"{sent}leak {key} arqschat1:AAAA\n{ok}"
        )

    def hold_and_stop(self, step, texts, output_file, role=""):
        return self.instrument(step, texts, role=role)

    def logcat(self, pid):
        return "line"


class Base(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.home = Path(self.temporary.name) / "home"
        self.server = FakeServer()
        self.lines = []
        self.journal = []
        self.devices = {"a": FakeDevice("A", self.journal), "b": FakeDevice("B", self.journal)}
        self.apk = Path(self.temporary.name) / "test.apk"
        self.apk.write_bytes(b"apk")

    def tearDown(self):
        self.server.close()
        self.temporary.cleanup()

    def api(self, **options):
        return live.Api(self.server.origin, allow_loopback_http=True, timeout=5, **options)

    def run_live(self):
        return live.run_live(
            self.api(), self.devices, self.apk, self.home, self.lines.append, pause=0,
            package_of=lambda apk: live.PACKAGE,
        )

    def inventory(self):
        (path,) = (self.home / "inventory").glob("*.json")
        return live.Inventory.load(path)

    def cleanup(self, **options):
        return live.run_cleanup(
            self.home, None, lambda origin: self.api(), lambda serial: self.devices[serial.lower()],
            options.get("skip", False), options.get("acknowledge", False), self.lines.append, pause=0,
        )

    def registered(self):
        inventory = live.Inventory.create(self.home / "inventory", "r1", {}, self.server.origin)
        for suffix in "ab":
            live.register(self.api(), inventory, "arqs-chat-netq-r1-" + suffix)
        return inventory


class InventoryTest(Base):
    def test_permissions_and_written_before_registration(self):
        seen = []
        self.server.on_register = lambda: seen.append([i["state"] for i in self.inventory().data["identities"]])
        inventory = self.registered()
        self.assertEqual([["intent"], ["active", "intent"]], seen)
        self.assertEqual(0o700, stat.S_IMODE(os.stat(inventory.path.parent).st_mode))
        self.assertEqual(0o600, stat.S_IMODE(os.stat(inventory.path).st_mode))
        self.assertEqual(2, len(self.inventory().secrets()))

    def test_refused_inside_a_git_checkout(self):
        (Path(self.temporary.name) / ".git").mkdir()
        with self.assertRaises(live.Failure):
            live.Inventory.create(self.home, "r1", {}, self.server.origin)

    def test_https_required_and_redirects_refused(self):
        for origin in ("http://arqs.voidpoint.us", "http://127.0.0.1:80"):
            with self.assertRaises(live.Failure):
                live.Api(origin)
        self.server.fail[("GET", "/health")] = [(302, True)]
        self.assertEqual(302, self.api().call("GET", "/health")[0])

    def test_truncated_response_is_an_unknown_outcome(self):
        self.server.fail[("GET", "/health")] = [("truncated", False)]
        self.assertEqual(0, self.api().call("GET", "/health")[0])

    def test_request_budget(self):
        api = self.api(budget=1)
        api.call("GET", "/health")
        with self.assertRaises(live.Failure):
            api.call("GET", "/health")


class CleanupTest(Base):
    def test_revokes_acks_deletes_and_verifies(self):
        inventory = self.registered()
        a, b = self.server.endpoints()
        link = self.server.link(a, b)
        self.server.queue(a, b)
        self.assertTrue(live.cleanup_server(self.api(), inventory, self.lines.append, pause=0))
        self.assertEqual(({}, {}, {}), (self.server.nodes, self.server.links, self.server.deliveries))
        saved = self.inventory()
        self.assertEqual("complete", saved.data["state"])
        self.assertIn(link, saved.data["links"])
        self.assertEqual(1, len(saved.data["deliveries"]))
        self.assertEqual([], saved.secrets())

    def test_foreign_link_stops_before_any_mutation(self):
        inventory = self.registered()
        a, b = self.server.endpoints()
        self.server.link(b, str(uuid.uuid4()))
        with self.assertRaises(live.Escalation):
            live.cleanup_server(self.api(), inventory, self.lines.append, pause=0)
        self.assertEqual(2, len(self.server.nodes))
        self.assertFalse([r for r in self.server.requests if r[0] == "DELETE" or r[1] == "/packet_ack"])
        self.assertEqual("escalate", self.inventory().data["state"])

    def test_failed_deletion_stays_outstanding_and_cleanup_mode_finishes(self):
        inventory = self.registered()
        self.server.fail[("DELETE", "/identity")] = [(500, False)] * 3
        self.assertFalse(live.cleanup_server(self.api(), inventory, self.lines.append, pause=0))
        self.assertEqual("outstanding", self.inventory().data["state"])
        with self.assertRaisesRegex(live.Failure, "cleanup first"):
            self.run_live()
        self.assertEqual(0, self.cleanup())
        self.assertEqual({}, self.server.nodes)

    def test_an_identity_that_cannot_be_inspected_is_not_deleted(self):
        for path, status in (("/links", 500), ("/links", 403), ("/inbox", 500)):
            with self.subTest(path=path, status=status):
                self.server.nodes.clear()
                directory = self.home / f"inventory-{path[1:]}-{status}"
                inventory = live.Inventory.create(directory, "r1", {}, self.server.origin)
                for suffix in "ab":
                    live.register(self.api(), inventory, "arqs-chat-netq-r1-" + suffix)
                first = inventory.secrets()[0]
                self.server.fail[("GET", path)] = [(status, False)] * (3 if status >= 500 else 1)
                self.assertFalse(live.cleanup_server(self.api(), inventory, self.lines.append, pause=0))
                self.assertEqual([first], list(self.server.nodes))
                self.assertEqual("outstanding", live.Inventory.load(inventory.path).data["state"])
                self.assertTrue(live.cleanup_server(self.api(), inventory, self.lines.append, pause=0))
                self.assertEqual({}, self.server.nodes)

    def test_lost_deletion_response_is_verified_by_the_rejected_key(self):
        inventory = self.registered()
        self.server.fail[("DELETE", "/identity")] = [(503, True)]
        self.assertTrue(live.cleanup_server(self.api(), inventory, self.lines.append, pause=0))
        self.assertEqual({}, self.server.nodes)

    def test_lost_registration_response_is_uncertain_until_acknowledged(self):
        self.server.fail[("POST", "/register")] = [(502, True)]
        self.assertEqual(3, self.run_live())
        self.assertEqual("uncertain", self.inventory().data["state"])
        self.assertEqual(1, len([r for r in self.server.requests if r[1] == "/register"]), "no retry")
        self.assertEqual(3, self.cleanup())
        self.assertEqual(0, self.cleanup(acknowledge=True))

    def test_count_above_the_inventory_is_flagged(self):
        inventory = self.registered()
        self.server.counts = {"packets_deleted": 9}
        self.assertFalse(live.cleanup_server(self.api(), inventory, self.lines.append, pause=0))
        self.assertEqual("complete-with-mismatch", self.inventory().data["state"])


class RunTest(Base):
    def assert_cleaned(self):
        self.assertEqual({}, self.server.nodes)
        self.assertFalse(any(d.installed for d in self.devices.values()))
        self.assertEqual("complete", self.inventory().data["state"])

    def test_all_cases_pass_and_no_secret_is_kept(self):
        keys = []
        original = self.server.handle

        def handle(method, path, key, body):
            status, result = original(method, path, key, body)
            if path == "/register":
                keys.append(result["api_key"])
            return status, result

        self.server.handle = handle
        self.assertEqual(0, self.run_live(), "\n".join(self.lines))
        self.assert_cleaned()
        kept = "".join(p.read_text() for p in self.home.rglob("*") if p.is_file() and p != self.apk)
        for secret in keys + ["arqschat1:AAAA", "c2VjcmV0"]:
            self.assertNotIn(secret, kept + "\n".join(self.lines))
        self.assertEqual(2, self.inventory().data["link_codes_requested"])
        self.assertEqual(1, self.journal.count(("A", "clear")))

    def test_redelivery_and_block_name_the_packet_they_are_about(self):
        self.assertEqual(0, self.run_live(), "\n".join(self.lines))
        self.assertEqual(
            [
                ("redelivered", ("m3",), "A-send-m3"), ("redelivered", ("m1",), "A-replay-"),
                ("redelivered", ("k1",), "A-send-k1"), ("block", ("x1",), "A-send-x1"),
            ],
            self.devices["b"].about,
        )

    def test_another_apk_is_refused_before_anything(self):
        with self.assertRaisesRegex(live.Failure, "not the test package"):
            live.run_live(
                self.api(), self.devices, self.apk, self.home, self.lines.append,
                package_of=lambda apk: "us.voidpoint.arqs.chat",
            )
        self.assertEqual(([], []), (self.journal, self.server.requests))

    def test_dead_output_does_not_stop_the_cleanup(self):
        def dead(line):
            raise BrokenPipeError()

        status = live.run_live(
            self.api(), self.devices, self.apk, self.home, dead, pause=0, package_of=lambda apk: live.PACKAGE,
        )
        self.assertEqual(0, status)
        self.assert_cleaned()

    def test_run_as_failure_creates_nothing_on_the_server(self):
        self.devices["a"].raise_at["write int-live-probe"] = live.Failure("run-as")
        self.assertEqual(1, self.run_live())
        self.assertFalse([r for r in self.server.requests if r[1] == "/register"])
        self.assert_cleaned()

    def test_failed_step_skips_the_round_and_still_cleans_up(self):
        self.devices["b"].fail_step = "block"
        self.assertEqual(1, self.run_live())
        self.assertIn("FAIL 1:block", self.lines)
        self.assertIn("PASS 2:disconnect", self.lines)
        self.assert_cleaned()

    def test_link_left_by_a_failed_round_is_revoked_before_the_next(self):
        def instrument(step, texts=(), fault="", packet="", role="", original=self.devices["b"].instrument):
            if step == "respond" and not self.server.links:
                self.server.link(*self.server.endpoints())
                self.devices["b"].fail_step = "block"
            return original(step, texts, fault, packet)

        self.devices["b"].instrument = instrument
        self.assertEqual(1, self.run_live())
        self.assertIn("PASS 2:disconnect", self.lines)
        self.assertEqual(1, len([r for r in self.server.requests if r[1].startswith("/links/")]))
        self.assert_cleaned()

    def test_interrupt_cleans_up(self):
        self.devices["b"].raise_at["respond"] = live.Interrupted()
        self.assertEqual(130, self.run_live())
        self.assert_cleaned()

    def test_unexpected_error_still_cleans_up(self):
        self.devices["a"].raise_at["send"] = RuntimeError("bug")
        with self.assertRaises(RuntimeError):
            self.run_live()
        self.assert_cleaned()

    def test_signal_handlers_are_restored(self):
        before = signal.getsignal(signal.SIGTERM)
        self.run_live()
        self.assertEqual(before, signal.getsignal(signal.SIGTERM))


class SingleDeviceTest(Base):
    def setUp(self):
        super().setUp()
        self.phone = FakeDevice("A", self.journal)
        self.devices = {role: live.Role(self.phone, role) for role in "ab"}

    def cleanup(self, **options):
        return live.run_cleanup(
            self.home, None, lambda origin: self.api(), lambda serial: self.phone, False, False,
            self.lines.append, pause=0,
        )

    def test_both_roles_pass_labelled_as_one_device(self):
        self.assertEqual(0, self.run_live(), "\n".join(self.lines))
        self.assertIn("PASS 1:pairing [one-device]", self.lines)
        self.assertTrue(all("[one-device]" in l for l in self.lines if l.startswith(("PASS", "FAIL", "SKIP"))))
        self.assertIn("ONE-DEVICE EVIDENCE", "\n".join(self.lines))
        self.assertIn("evidence=one-device", self.lines[-1])
        self.assertEqual("one-device", self.inventory().data["evidence"])
        for what in ("preflight", "install", "clear", "uninstall"):
            self.assertEqual(1, self.journal.count(("A", what)), what)
        self.assertEqual({}, self.server.nodes)
        self.assertFalse(self.phone.installed)

    def test_each_role_has_its_own_files_and_credential(self):
        written = {}
        original = self.phone.write_private

        def write(name, content):
            written.setdefault(name, []).append(content)
            original(name, content)

        self.phone.write_private = write
        self.assertEqual(0, self.run_live())
        self.assertTrue(all(name.startswith(("role-a/", "role-b/")) for name in written))
        a, b = (written[f"role-{r}/{live.CREDENTIAL_FILE}"][0] for r in "ab")
        self.assertNotEqual(json.loads(a), json.loads(b))
        self.assertEqual({"a", "b"}, {role for role, _ in self.phone.roles})
        self.assertIn(("a", "offer"), self.phone.roles)
        self.assertIn(("b", "respond"), self.phone.roles)
        self.assertIn(("b", "hold"), self.phone.roles)

    def test_interrupt_and_cleanup_mode(self):
        self.phone.raise_at["respond"] = live.Interrupted()
        self.phone.raise_at["uninstall"] = live.Failure("cable")
        self.assertEqual(3, self.run_live())
        self.assertEqual({}, self.server.nodes)
        self.assertEqual(["A"], self.inventory().data["installed"])
        self.assertEqual(0, self.cleanup())
        self.assertFalse(self.phone.installed)

    def test_selection(self):
        single = live.select_devices("S", None, None, "adb")
        self.assertEqual(["S"], list(live.phones(single)))
        command = single["b"].phone._instrumentation("setup", (), "", role="b")
        self.assertIn("-e intRole b ", command)
        both = live.select_devices(None, None, None, "adb")
        self.assertEqual([live.SERIAL_A, live.SERIAL_B], list(live.phones(both)))
        self.assertNotIn("intRole", both["a"]._instrumentation("setup", (), ""))
        with self.assertRaises(live.Failure):
            live.select_devices("S", "T", None, "adb")

    def test_same_serial_twice_without_single_is_refused(self):
        self.devices = {"a": self.phone, "b": self.phone}
        with self.assertRaisesRegex(live.Failure, "two different phones"):
            self.run_live()
        self.assertEqual([], self.journal)


if __name__ == "__main__":
    unittest.main()
