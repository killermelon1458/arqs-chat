#!/usr/bin/env python3
"""INT two-phone live-server cases. See docs/implementation/INT_DEVICE_CASES.md.

    scripts/int-live.py run [--serial-a S] [--serial-b S] [--apk PATH]
    scripts/int-live.py run --single S [--apk PATH]     both roles on one phone: one-device evidence
    scripts/int-live.py cleanup [--inventory PATH] [--skip-devices] [--acknowledge-orphan]

Creates two disposable identities on the shared ARQS test service, records them in a protected
inventory outside Git before creating them, and deletes exactly those on every way out. Credentials
and pairing artifacts reach a phone only on adb's stdin, into the test package's private storage.
"""
import argparse
import contextlib
import fcntl
import hashlib
import http.client
import json
import os
import re
import secrets
import signal
import subprocess
import sys
import time
import urllib.error
import urllib.request
from pathlib import Path

ORIGIN = "https://arqs.voidpoint.us"
LABEL_PREFIX = "arqs-chat-netq-"
PACKAGE = "us.voidpoint.arqs.chat.runtime.test"
RUNNER = PACKAGE + "/androidx.test.runner.AndroidJUnitRunner"
TEST_CLASS = "us.voidpoint.arqs.chat.runtime.qualification.IntLiveTest"
SERIAL_A = "8e760c22"  # Galaxy S7, API 26
SERIAL_B = "R5CR3050Z7T"  # Galaxy S21, API 34
ROOT = Path(__file__).resolve().parent.parent
DEFAULT_APK = ROOT / "android-runtime/build/outputs/apk/androidTest/debug/android-runtime-debug-androidTest.apk"
DEFAULT_HOME = Path.home() / "logs/arqs-chat/INT-LIVE"

CREDENTIAL_FILE = "int-live-cred.json"
PAIRING_IN = "int-live-in"
PAIRING_OUT = "int-live-out"

BLOCKING = ("running", "outstanding", "uncertain", "escalate")
SETTLED = ("deleted", "not-created", "orphan-acknowledged")
HOST_REQUEST_BUDGET = 80
MAX_RESPONSE = 1 << 20
SIGNALS = (signal.SIGINT, signal.SIGTERM, signal.SIGHUP)


class Failure(Exception):
    """A step or precondition failed; the message carries no secret."""


class Escalation(Failure):
    """Something outside this run's resources is involved; nothing more may be mutated."""


class Interrupted(BaseException):
    pass


@contextlib.contextmanager
def signals_held():
    """A response holding a new credential must reach the inventory before an interrupt acts."""
    previous = signal.pthread_sigmask(signal.SIG_BLOCK, SIGNALS)
    try:
        yield
    finally:
        signal.pthread_sigmask(signal.SIG_SETMASK, previous)


# Inventory


def private_directory(path):
    path = Path(path)
    for candidate in (path.resolve(), *path.resolve().parents):
        if (candidate / ".git").exists():
            raise Failure(f"the inventory directory {path} is inside a Git checkout")
    path.mkdir(mode=0o700, parents=True, exist_ok=True)
    os.chmod(path, 0o700)
    return path


class Inventory:
    """One run's resources. Every change is on disk before the call returns."""

    def __init__(self, path, data):
        self.path = Path(path)
        self.data = data

    @classmethod
    def create(cls, directory, run_id, serials, origin):
        directory = private_directory(directory)
        data = {
            "run": run_id, "origin": origin, "state": "running", "serials": serials, "installed": [],
            "identities": [], "links": [], "packets": [], "deliveries": [], "link_codes_requested": 0,
            "steps": [], "notes": [],
        }
        inventory = cls(directory / f"{run_id}.json", data)
        if inventory.path.exists():
            raise Failure("an inventory for this run already exists")
        inventory.save()
        return inventory

    @classmethod
    def load(cls, path):
        return cls(path, json.loads(Path(path).read_text()))

    def save(self):
        temporary = self.path.with_suffix(".tmp")
        descriptor = os.open(temporary, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        with os.fdopen(descriptor, "w") as stream:
            os.fchmod(stream.fileno(), 0o600)
            json.dump(self.data, stream, indent=1)
            stream.flush()
            os.fsync(stream.fileno())
        os.replace(temporary, self.path)
        directory = os.open(self.path.parent, os.O_RDONLY)
        try:
            os.fsync(directory)
        finally:
            os.close(directory)

    def add(self, key, value):
        if value not in self.data[key]:
            self.data[key].append(value)
            self.save()

    def secrets(self):
        return [i["api_key"] for i in self.data["identities"] if i.get("api_key")]


def outstanding_inventories(directory):
    directory = Path(directory)
    if not directory.is_dir():
        return []
    loaded = [Inventory.load(p) for p in sorted(directory.glob("*.json"))]
    # A test package left on a phone still holds a credential file, even with the server side clean.
    return [i.path for i in loaded if i.data["state"] in BLOCKING or i.data["installed"]]


@contextlib.contextmanager
def single_instance(home):
    directory = private_directory(home)
    descriptor = os.open(directory / "lock", os.O_WRONLY | os.O_CREAT, 0o600)
    try:
        try:
            fcntl.flock(descriptor, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except OSError:
            raise Failure("another int-live run or cleanup is active") from None
        yield
    finally:
        os.close(descriptor)


# Server, following the pinned arqs_api.py and server routes at 471ddc7


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None


class Api:
    def __init__(self, origin=ORIGIN, allow_loopback_http=False, budget=HOST_REQUEST_BUDGET, timeout=20):
        loopback = allow_loopback_http and re.fullmatch(r"http://127\.0\.0\.1:\d+", origin)
        if not (origin.startswith("https://") or loopback):
            raise Failure("HTTPS is required")
        self.origin = origin
        self.budget = budget
        self.timeout = timeout
        self.opener = urllib.request.build_opener(NoRedirect)

    def call(self, method, path, key=None, body=None):
        """Returns (status, JSON or None). Status 0 means no usable response: the effect is unknown."""
        if self.budget <= 0:
            raise Failure("host request budget exhausted")
        self.budget -= 1
        headers = {"Accept": "application/json", "User-Agent": "arqs-chat-int-live"}
        data = None
        if key:
            headers["X-ARQS-API-Key"] = key
        if body is not None:
            data = json.dumps(body).encode()
            headers["Content-Type"] = "application/json"
        request = urllib.request.Request(self.origin + path, data=data, headers=headers, method=method)
        try:
            with self.opener.open(request, timeout=self.timeout) as response:
                raw = response.read(MAX_RESPONSE + 1)
                if len(raw) > MAX_RESPONSE:
                    return 0, None
                return response.status, json.loads(raw)
        except urllib.error.HTTPError as error:
            error.close()
            return error.code, None  # the body may echo input; only the status is used
        except (OSError, ValueError, http.client.HTTPException) as error:  # connection, TLS, framing, JSON
            return 0, {"error": type(error).__name__}

    def healthy(self):
        status, body = self.call("GET", "/health")
        return status == 200 and body.get("status") == "ok"


def register(api, inventory, label):
    identity = {"label": label, "state": "intent"}
    inventory.data["identities"].append(identity)
    inventory.save()
    with signals_held():
        status, body = api.call("POST", "/register", body={"node_name": label})
        if status == 200 or status == 201:
            identity.update(
                state="active", node_id=body["node_id"], api_key=body["api_key"],
                endpoint=body["default_endpoint_id"],
            )
        else:
            # A refusal created nothing; no answer may have created a node nobody can delete.
            identity["state"] = "not-created" if 400 <= status < 500 else "uncertain"
        inventory.save()
    if identity["state"] != "active":
        raise Failure(f"registration of {label} failed with status {status}")
    return identity


def record_links(api, inventory):
    for identity in inventory.data["identities"]:
        status, links = api.call("GET", "/links", identity["api_key"])
        if status != 200:
            raise Failure(f"listing links failed with status {status}")
        for link in links:
            inventory.add("links", link["link_id"])


def revoke_links(api, inventory):
    """Between rounds: revokes what a failed round left, only between this run's two endpoints."""
    ours = {i["endpoint"] for i in inventory.data["identities"]}
    for identity in inventory.data["identities"]:
        status, links = api.call("GET", "/links", identity["api_key"])
        if status != 200:
            raise Failure(f"listing links failed with status {status}")
        for link in links:
            if not {link["endpoint_a_id"], link["endpoint_b_id"]} <= ours:
                raise Failure("a link involves an endpoint this run did not create")
            inventory.add("links", link["link_id"])
            status, _ = api.call("DELETE", f"/links/{link['link_id']}", identity["api_key"])
            if status not in (200, 404):
                raise Failure(f"revocation failed with status {status}")


def retrying(api, method, path, key=None, body=None, attempts=3, pause=2.0):
    for attempt in range(attempts):
        status, result = api.call(method, path, key, body)
        if status != 0 and status != 429 and status < 500:
            break
        if attempt + 1 < attempts:
            time.sleep(pause * (attempt + 1))
    return status, result


def cleanup_server(api, inventory, log=print, pause=2.0):
    """Deletes the recorded identities and nothing else. True when all of them are verified gone."""
    data = inventory.data
    ours = {i["endpoint"] for i in data["identities"] if i.get("endpoint")}

    def call(method, path, key=None, body=None):
        return retrying(api, method, path, key, body, pause=pause)

    def mine(*endpoints):
        if not set(endpoints) <= ours:
            data["state"] = "escalate"
            inventory.save()
            raise Escalation("a link or delivery involves an endpoint this run did not create")

    live, links, deliveries = [], {}, []
    # Everything is inspected before anything is changed.
    for identity in data["identities"]:
        if identity["state"] not in ("active", "delete-requested"):
            continue
        key = identity["api_key"]
        status, listed = call("GET", "/links", key)
        if status == 401:
            identity["state"] = "deleted"  # keys are never rotated here, so the node is gone
            identity.pop("api_key")
            inventory.save()
            continue
        if status != 200:
            # What cannot be inspected is not deleted; the identity stays outstanding.
            log(f"cleanup: listing links of {identity['label']} failed with status {status}")
            continue
        for link in listed:
            mine(link["endpoint_a_id"], link["endpoint_b_id"])
            inventory.add("links", link["link_id"])
            links[link["link_id"]] = key
        status, inbox = call("GET", "/inbox?wait=0&limit=100", key)
        if status not in (200, 401):
            log(f"cleanup: polling {identity['label']} failed with status {status}")
            continue
        live.append(identity)
        if status == 401:
            continue  # gone since the listing; the deletion below confirms it
        for delivery in inbox["deliveries"]:
            packet = delivery["packet"]
            mine(packet["from_endpoint_id"], packet["to_endpoint_id"])
            inventory.add("packets", packet["packet_id"])
            inventory.add("deliveries", delivery["delivery_id"])
            deliveries.append((delivery["delivery_id"], key))

    for delivery_id, key in deliveries:
        status, _ = call("POST", "/packet_ack", key, {"delivery_id": delivery_id, "status": "received"})
        if status not in (200, 404):
            log(f"cleanup: an ACK failed with status {status}; identity deletion will cover it")
    for link_id, key in links.items():
        status, _ = call("DELETE", f"/links/{link_id}", key)
        if status not in (200, 404):
            log(f"cleanup: a revocation failed with status {status}; identity deletion will cover it")

    mismatched = []
    for identity in live:
        key = identity["api_key"]
        identity["state"] = "delete-requested"
        inventory.save()
        status, counts = call("DELETE", "/identity", key)
        if status == 200:
            identity["delete_counts"] = counts
            inventory.save()
            limits = {
                "endpoints_deleted": 1, "links_deleted": len(data["links"]),
                "routes_deleted": 2 * len(data["links"]),
                "link_codes_deleted": data["link_codes_requested"],
                "packets_deleted": len(data["packets"]), "deliveries_deleted": len(data["packets"]),
            }
            mismatched += [
                f"{identity['label']} {name}={counts.get(name)} recorded={limit}"
                for name, limit in limits.items() if counts.get(name, 0) > limit
            ]
        elif status != 401:
            log(f"cleanup: deleting {identity['label']} failed with status {status}")
        status, _ = call("GET", "/links", key)
        if status == 401:
            identity["state"] = "deleted"
            identity.pop("api_key")
        inventory.save()

    for line in mismatched:
        log(f"cleanup: server count above the inventory: {line}")
        inventory.add("notes", line)
    states = [i["state"] for i in data["identities"]]
    if any(s in ("active", "delete-requested") for s in states):
        data["state"] = "outstanding"
    elif any(s in ("intent", "uncertain") for s in states):
        data["state"] = "uncertain"
    else:
        data["state"] = "complete-with-mismatch" if data["notes"] else "complete"
    inventory.save()
    log(f"cleanup: {data['state']} ({inventory.path})")
    return data["state"] == "complete"


# Phones


def safe(out):
    """A closed terminal or pipe must not stop a run before it has cleaned up."""

    def write(line):
        with contextlib.suppress(OSError, ValueError):
            out(line)

    return write


def console(line):
    print(line, flush=True)


def console_error(line):
    print(line, file=sys.stderr, flush=True)


def apk_package(apk):
    sdk = Path(os.environ.get("ANDROID_HOME", Path.home() / "Android/Sdk"))
    tools = sorted(sdk.glob("build-tools/*/aapt2"))
    if not tools:
        raise Failure("aapt2 is needed to identify the APK")
    done = subprocess.run([str(tools[-1]), "dump", "packagename", str(apk)], capture_output=True, timeout=60)
    if done.returncode != 0:
        raise Failure(f"could not read the package of {apk}")
    return done.stdout.decode(errors="replace").strip()


def redact(text, known=()):
    for value in known:
        text = text.replace(value, "<redacted>")
    return re.sub(r"(arqschat1|e2ee1):[A-Za-z0-9_+/=.:-]+", r"\1:<redacted>", text)


class Result:
    def __init__(self, output):
        self.output = output
        self.statuses = re.findall(r"^INSTRUMENTATION_STATUS: int\.(\w+)=(.*)$", output, re.M)
        skipped = re.search(r"^INSTRUMENTATION_STATUS_CODE: -[34]$", output, re.M)
        self.passed = not skipped and re.search(r"^OK \(1 test\)", output, re.M) is not None

    def values(self, key):
        return [value for name, value in self.statuses if name == key]


class Device:
    def __init__(self, serial, adb):
        self.serial = serial
        self.adb = adb

    def _command(self, arguments):
        return [self.adb, "-s", self.serial, *arguments]

    def call(self, *arguments, data=None, timeout=120):
        # Its own session, so a terminal interrupt does not kill an adb call that cleanup needs.
        try:
            done = subprocess.run(
                self._command(arguments), input=data if data is not None else b"", capture_output=True,
                timeout=timeout, start_new_session=True,
            )
        except subprocess.TimeoutExpired:
            raise Failure(f"adb {arguments[0]} timed out on {self.serial}") from None
        return done.returncode, done.stdout

    def shell(self, command, data=None):
        status, output = self.call("shell", "-T", command, data=data)
        return status, output.decode(errors="replace").replace("\r", "")

    def preflight(self):
        status, output = self.call("get-state", timeout=20)
        if status != 0 or output.strip() != b"device":
            raise Failure(f"{self.serial} is not ready")
        status, output = self.shell(f"pm list packages --user 0 {PACKAGE}")
        if status != 0 or f"package:{PACKAGE}" in output.split():
            raise Failure(f"{PACKAGE} is already installed on {self.serial}; not touching it")

    def install(self, apk):
        status, _ = self.call("install", "--user", "0", "-t", str(apk), timeout=300)
        if status != 0:
            raise Failure(f"install failed on {self.serial}")

    def uninstall(self):
        self.shell(f"am force-stop --user 0 {PACKAGE}")
        self.shell(f"pm uninstall --user 0 {PACKAGE}")
        status, output = self.shell(f"pm list packages --user 0 {PACKAGE}")
        if status != 0 or f"package:{PACKAGE}" in output.split():
            raise Failure(f"uninstall failed on {self.serial}")

    def clear(self):
        status, output = self.shell(f"pm clear --user 0 {PACKAGE}")
        if status != 0 or "Success" not in output:
            raise Failure(f"clearing the test package failed on {self.serial}")

    def force_stop(self):
        self.shell(f"am force-stop --user 0 {PACKAGE}")

    def wake(self):
        self.shell("input keyevent KEYCODE_WAKEUP")

    def write_private(self, name, content):
        parent = os.path.dirname(f"no_backup/{name}")
        status, _ = self.shell(
            f"run-as {PACKAGE} sh -c 'umask 077; mkdir -p {parent} && cat > no_backup/{name}'", data=content,
        )
        check, output = self.shell(f"run-as {PACKAGE} wc -c no_backup/{name}")
        if status != 0 or check != 0 or output.split()[:1] != [str(len(content))]:
            raise Failure(f"could not write private storage on {self.serial} (run-as)")

    def read_private(self, name):
        status, output = self.call("exec-out", f"run-as {PACKAGE} cat no_backup/{name}")
        if status != 0 or not output:
            raise Failure(f"could not read private storage on {self.serial} (run-as)")
        return output

    def _instrumentation(self, step, texts, fault, packet="", role=""):
        command = f"am instrument --user 0 -w -r -e class {TEST_CLASS}#step -e intLive {step}"
        for name, value in (("intText", ",".join(texts)), ("intFault", fault), ("intPacket", packet), ("intRole", role)):
            if value:
                if not re.fullmatch(r"[a-z0-9,A-Z-]+", value):
                    raise Failure("unexpected instrumentation argument")
                command += f" -e {name} {value}"
        return f"{command} {RUNNER}"

    def instrument(self, step, texts=(), fault="", packet="", role=""):
        self.wake()
        _, output = self.call("shell", self._instrumentation(step, texts, fault, packet, role), timeout=240)
        return Result(output.decode(errors="replace").replace("\r", ""))

    def hold_and_stop(self, step, texts, output_file, role=""):
        """Runs a step that waits before its ACK, then force-stops the package. True if it got there."""
        self.wake()
        with open(output_file, "wb") as sink:
            process = subprocess.Popen(
                self._command(["shell", self._instrumentation(step, texts, "", role=role)]), stdin=subprocess.DEVNULL,
                stdout=sink, stderr=subprocess.STDOUT, start_new_session=True,
            )
            ready = False
            try:
                deadline = time.monotonic() + 120
                while time.monotonic() < deadline and not ready:
                    ready = b"INSTRUMENTATION_STATUS: int.ready=" in Path(output_file).read_bytes()
                    if not ready and process.poll() is not None:
                        break
                    time.sleep(0.5)
            finally:
                self.force_stop()
                try:
                    process.wait(timeout=30)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait()
        text = Path(output_file).read_text(errors="replace").replace("\r", "")
        result = Result(text)
        status, output = self.shell(f"pidof {PACKAGE}")
        result.passed = ready and not output.strip()
        return result

    def logcat(self, pid):
        if not pid.isdigit():
            return ""
        _, output = self.call("logcat", "-d", f"--pid={pid}", timeout=60)
        return output.decode(errors="replace")


class Role:
    """One role of a single phone: its own private directory, and every step told which role it is."""

    def __init__(self, phone, role):
        self.phone = phone
        self.role = role
        self.serial = phone.serial
        self.force_stop = phone.force_stop
        self.logcat = phone.logcat

    def write_private(self, name, content):
        self.phone.write_private(f"role-{self.role}/{name}", content)

    def read_private(self, name):
        return self.phone.read_private(f"role-{self.role}/{name}")

    def instrument(self, step, texts=(), fault="", packet=""):
        return self.phone.instrument(step, texts, fault, packet, role=self.role)

    def hold_and_stop(self, step, texts, output_file):
        return self.phone.hold_and_stop(step, texts, output_file, role=self.role)


def phones(devices):
    """The distinct physical phones behind the two roles, by serial."""
    return {d.serial: getattr(d, "phone", d) for d in devices.values()}


# Scenario. Each tuple: (case, action, phone, texts, fault).


def pairing_steps(initiator, responder):
    return [
        ("pairing", "offer", initiator, (), ""),
        ("pairing", "relay", (initiator, responder), (), ""),
        ("pairing", "respond", responder, (), ""),
        ("pairing", "relay", (responder, initiator), (), ""),
        ("pairing", "complete", initiator, (), ""),
    ]


def exchange(case, sender, receiver, text, send_fault=""):
    return [
        (case, "send", sender, (text,), send_fault),
        (case, "receive", receiver, (text,), ""),
        (case, "confirm", sender, (text,), ""),
    ]


ROUNDS = [
    [
        *pairing_steps("a", "b"),
        *exchange("message-and-receipt", "a", "b", "m1", "keep"),
        *exchange("reverse-message-and-receipt", "b", "a", "r1"),
        *exchange("lost-send-response", "a", "b", "m2", "lostResponse"),
        ("lost-ack-redelivery", "send", "a", ("m3",), ""),
        ("lost-ack-redelivery", "receive", "b", ("m3",), "ackLost"),
        ("lost-ack-redelivery", "redelivered", "b", ("m3",), ""),
        ("lost-ack-redelivery", "confirm", "a", ("m3",), ""),
        ("replay-new-packet-id", "replay", "a", (), ""),
        ("replay-new-packet-id", "redelivered", "b", ("m1",), ""),
        ("offline-catch-up", "stop", "b", (), ""),
        ("offline-catch-up", "send", "a", ("o1", "o2", "o3"), ""),
        ("offline-catch-up", "receive", "b", ("o1", "o2", "o3"), ""),
        ("offline-catch-up", "confirm", "a", ("o1", "o2", "o3"), ""),
        ("process-death-before-ack", "send", "a", ("k1",), ""),
        ("process-death-before-ack", "hold", "b", ("k1",), ""),
        ("process-death-before-ack", "redelivered", "b", ("k1",), ""),
        ("process-death-before-ack", "confirm", "a", ("k1",), ""),
        ("block", "send", "a", ("x1",), ""),
        ("block", "block", "b", ("x1",), ""),
        ("block", "refused", "a", ("x2",), ""),
        ("block", "routeLost", "a", ("x3",), ""),
    ],
    [
        *pairing_steps("b", "a"),
        *exchange("roles-swapped-message-and-receipt", "b", "a", "d1"),
        ("disconnect", "disconnect", "a", ("d2",), ""),
        ("disconnect", "refused", "b", ("d3",), ""),
        ("disconnect", "routeLost", "b", ("d4",), ""),
    ],
]


class Run:
    def __init__(self, api, devices, inventory, logs, out=console):
        self.api = api
        self.devices = devices
        self.phones = phones(devices)
        self.label = " [one-device]" if len(self.phones) == 1 else ""
        self.inventory = inventory
        self.logs = private_directory(logs)
        self.out = out
        self.results = {}
        self.sequence = 0
        self.message_packet = ""  # of the latest message sent or replayed

    def note(self, line):
        self.out(line)
        with open(self.logs / "summary.txt", "a") as summary:
            summary.write(line + "\n")

    def keep(self, name, text):
        path = self.logs / name
        path.write_text(redact(text, self.inventory.secrets()))
        os.chmod(path, 0o600)

    def step(self, action, phone, texts, fault):
        device = self.devices[phone]
        self.sequence += 1
        name = f"{self.sequence:02d}-{phone}-{action}"
        entry = {"phone": phone, "step": action, "state": "started"}
        self.inventory.data["steps"].append(entry)
        if action == "offer":
            self.inventory.data["link_codes_requested"] += 1
        self.inventory.save()
        if action == "hold":
            raw = self.logs / f"{name}.txt"
            result = device.hold_and_stop(action, texts, raw)
        else:
            # These steps must see that packet itself, not just some delivery with the right outcome.
            about = self.message_packet if action in ("redelivered", "block") else ""
            result = device.instrument(action, texts, fault, about)
        self.keep(f"{name}.txt", result.output)
        for value in result.values("packet"):
            self.inventory.add("packets", value)
        for value in result.values("message_packet"):
            self.message_packet = value
        for value in result.values("delivery"):
            self.inventory.add("deliveries", value)
        for pid in result.values("pid")[:1]:
            self.keep(f"{name}.logcat", device.logcat(pid))
        for key, value in result.statuses:
            if key in ("submit", "disposition", "order", "send_status", "cleanup_outstanding"):
                self.note(f"     {name} {key}={redact(value)}")
        entry["state"] = "passed" if result.passed else "failed"
        self.inventory.save()
        if action in ("respond", "complete"):
            record_links(self.api, self.inventory)
        if not result.passed:
            raise Failure(f"step {name} failed, see {self.logs / (name + '.txt')}")

    def deliver_credentials(self):
        for phone, identity in zip("ab", self.inventory.data["identities"]):
            content = json.dumps({"apiKey": identity["api_key"], "endpoint": identity["endpoint"]})
            self.devices[phone].write_private(CREDENTIAL_FILE, content.encode())
            self.step("setup", phone, (), "")

    def relay(self, source, target):
        artifact = self.devices[source].read_private(PAIRING_OUT)
        if not artifact.startswith(b"arqschat1:") or len(artifact) > 16384:
            raise Failure("the exported pairing artifact is not one")
        self.devices[target].write_private(PAIRING_IN, artifact)

    def round(self, number, steps):
        cases = list(dict.fromkeys(f"{number}:{s[0]}" for s in steps))
        current = None
        try:
            if number > 1:
                for device in self.phones.values():
                    device.clear()  # new E2EE identities over the same two server identities
                revoke_links(self.api, self.inventory)
            current = f"{number}:pairing"
            self.deliver_credentials()
            for case, action, phone, texts, fault in steps:
                if f"{number}:{case}" != current:
                    self.finish(current, "PASS")
                    current = f"{number}:{case}"
                if action == "relay":
                    self.relay(*phone)
                elif action == "stop":
                    self.devices[phone].force_stop()
                else:
                    self.step(action, phone, texts, fault)
            self.finish(current, "PASS")
        except Failure as failure:
            self.note(f"     {failure}")
            self.finish(current or cases[0], "FAIL")
        for case in cases:
            if case not in self.results:
                self.finish(case, "SKIP")

    def finish(self, case, verdict):
        self.results[case] = verdict
        self.note(f"{verdict} {case}{self.label}")

    def execute(self, apk):
        """Everything after the inventory exists. The caller tears down."""
        for device in self.phones.values():
            self.inventory.add("installed", device.serial)
            device.install(apk)
        # run-as must work for both roles before anything exists on the server.
        for device in self.devices.values():
            device.write_private("int-live-probe", b"probe")
            if device.read_private("int-live-probe") != b"probe":
                raise Failure(f"run-as round trip failed on {device.serial}")
        for suffix in "ab":
            register(self.api, self.inventory, f"{LABEL_PREFIX}{self.inventory.data['run']}-{suffix}")
        for number, steps in enumerate(ROUNDS, 1):
            self.round(number, steps)


def remove_packages(inventory, devices, log):
    ok = True
    for serial in list(inventory.data["installed"]):
        try:
            devices[serial].uninstall()
            inventory.data["installed"].remove(serial)
            inventory.save()
        except (Failure, OSError, KeyError) as failure:
            ok = False
            log(f"cleanup: {serial}: {failure}")
    return ok


def run_live(api, devices, apk, home, out=console, pause=2.0, package_of=apk_package):
    """devices maps "a" and "b" to two Devices, or to two Roles of one. Returns the exit status."""
    out = safe(out)
    home = private_directory(home)
    directory = home / "inventory"
    pending = outstanding_inventories(directory)
    if pending:
        raise Failure(f"run cleanup first; unfinished inventory: {pending[0]}")
    if not Path(apk).is_file():
        raise Failure(f"no test APK at {apk}")
    if package_of(apk) != PACKAGE:
        raise Failure(f"{apk} is not the test package {PACKAGE}")
    by_serial = phones(devices)
    single = len(by_serial) == 1
    if single and not all(isinstance(d, Role) for d in devices.values()):
        raise Failure("two different phones are required, or --single")
    for device in by_serial.values():
        device.preflight()
    if not api.healthy():
        raise Failure("the server health check failed")
    run_id = time.strftime("%Y%m%dT%H%M%SZ", time.gmtime()) + "-" + secrets.token_hex(4)
    if single:
        run_id += "-one-device"
    inventory = Inventory.create(directory, run_id, {k: d.serial for k, d in devices.items()}, api.origin)
    evidence = "one-device" if single else "two-device"
    inventory.data["evidence"] = evidence
    inventory.save()
    run = Run(api, devices, inventory, home / run_id, out)
    if single:
        run.note("ONE-DEVICE EVIDENCE: both roles ran on one phone. This is not a two-device result.")
    run.note(f"run={run_id} apk={hashlib.sha256(Path(apk).read_bytes()).hexdigest()} inventory={inventory.path}")
    status, clean = 1, False
    try:
        run.execute(apk)
        verdicts = list(run.results.values())
        status = 0 if verdicts and all(v == "PASS" for v in verdicts) else 1
    except Failure as failure:
        run.note(f"aborted: {failure}")
    except (Interrupted, KeyboardInterrupt):
        run.note("interrupted")
        status = 130
    finally:
        previous = {number: signal.signal(number, signal.SIG_IGN) for number in SIGNALS}
        try:
            # Phones first, so that nothing is still creating server resources.
            removed = remove_packages(inventory, by_serial, run.note)
            api.budget = max(api.budget, 30)
            try:
                clean = cleanup_server(api, inventory, run.note, pause) and removed
            except Failure as failure:
                run.note(f"cleanup: {failure}")
        finally:
            for number, handler in previous.items():
                signal.signal(number, handler)
    counts = {v: list(run.results.values()).count(v) for v in ("PASS", "FAIL", "SKIP")}
    run.note(f"passed={counts['PASS']} failed={counts['FAIL']} skipped={counts['SKIP']} evidence={evidence} logs={run.logs}")
    return status if clean else 3


def run_cleanup(home, path, make_api, make_device, skip_devices, acknowledge_orphan, out=console, pause=2.0):
    out = safe(out)
    directory = Path(home) / "inventory"
    paths = [Path(path)] if path else outstanding_inventories(directory)
    if not paths:
        out("nothing to clean up")
        return 0
    status = 0
    for item in paths:
        inventory = Inventory.load(item)
        if acknowledge_orphan:
            for identity in inventory.data["identities"]:
                if identity["state"] in ("intent", "uncertain"):
                    out(f"acknowledged possible orphan {identity['label']}")
                    identity["state"] = "orphan-acknowledged"
            inventory.save()
        if skip_devices:
            for serial in inventory.data["installed"]:
                out(f"cleanup: the test package may remain on {serial}")
                inventory.data["notes"].append(f"package left on {serial}")
            inventory.data["installed"] = []
            inventory.save()
        removed = remove_packages(
            inventory, {s: make_device(s) for s in inventory.data["installed"]}, out,
        )
        try:
            clean = cleanup_server(make_api(inventory.data["origin"]), inventory, out, pause)
        except Failure as failure:
            out(f"cleanup: {failure}")
            clean = False
        if not (clean and removed):
            status = 3
    return status


def select_devices(single, serial_a, serial_b, adb):
    if single:
        if serial_a or serial_b:
            raise Failure("--single excludes --serial-a and --serial-b")
        phone = Device(single, adb)
        return {"a": Role(phone, "a"), "b": Role(phone, "b")}
    return {"a": Device(serial_a or SERIAL_A, adb), "b": Device(serial_b or SERIAL_B, adb)}


def main(arguments=None):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    commands = parser.add_subparsers(dest="command", required=True)
    run = commands.add_parser("run")
    run.add_argument("--serial-a")
    run.add_argument("--serial-b")
    run.add_argument("--single", metavar="SERIAL")
    run.add_argument("--apk", default=DEFAULT_APK)
    cleanup = commands.add_parser("cleanup")
    cleanup.add_argument("--inventory")
    cleanup.add_argument("--skip-devices", action="store_true")
    cleanup.add_argument("--acknowledge-orphan", action="store_true")
    options = parser.parse_args(arguments)

    home = Path(os.environ.get("INT_LIVE_HOME", DEFAULT_HOME))
    sdk = os.environ.get("ANDROID_HOME", str(Path.home() / "Android/Sdk"))
    adb = os.environ.get("ADB", f"{sdk}/platform-tools/adb")

    def interrupt(number, frame):
        raise Interrupted()

    for number in SIGNALS:
        signal.signal(number, interrupt)
    try:
        with single_instance(home):
            if options.command == "run":
                devices = select_devices(options.single, options.serial_a, options.serial_b, adb)
                return run_live(Api(), devices, options.apk, home)

            def api_for(origin):
                if origin != ORIGIN:
                    raise Failure("the inventory names another server")
                return Api()

            return run_cleanup(
                home, options.inventory, api_for, lambda serial: Device(serial, adb), options.skip_devices,
                options.acknowledge_orphan,
            )
    except Failure as failure:
        safe(console_error)(f"int-live: {failure}")
        return 2
    except Interrupted:
        safe(console_error)("int-live: interrupted; run the cleanup command")
        return 130


if __name__ == "__main__":
    sys.exit(main())
