"""A fake AirPlay receiver for AirPlayIntegrationTest, built on pyatv's server-side AirPlay authentication.

Run it with a Python that has pyatv (0.16 or later) installed:

    python3 fake_airplay_receiver.py [--pin 1111] [--no-transient]

It listens on 127.0.0.1 and prints "PORT <n>" once ready. It answers PIN pair-setup (X-Apple-HKP 3) with the given
code, transient pair-setup (X-Apple-HKP 4, code 3939) unless --no-transient, and pair-verify, then switches the
connection to HAP's encrypted framing like a real receiver. After that it serves:

    GET  /playback-info  a fixed binary plist (duration 120, position 3.5, rate 1)
    POST /echo           the request body back
    GET  /stats          a binary plist of what it saw (pinStarts, pairSetups, transientSetups, verifies, and the
                         playback calls below)

and the AirPlay 2 playback calls like a receiver that has Samsung's quirks: SETUP (answers with an event port, then
connects nothing but sends one timing request to the sender's timingPort and one request on the event channel once the
sender connects it), RECORD, POST /play, /rate, /feedback, /stop, TEARDOWN; PUT /setProperty and POST /scrub answer
501 over RTSP and 200 over HTTP.

srptools hashes numbers at their shortest width; Apple's HAP code (and the Quay client) at the group's full width, so
1 in ~256 exchanges would disagree. The patch below makes this server use the full width too.
"""

import argparse
import asyncio
import plistlib
import struct
import sys

from srptools import SRPContext
from srptools.utils import int_to_bytes

from pyatv.auth.hap_session import HAPSession
from pyatv.auth.hap_srp import hkdf_expand
from pyatv.auth.hap_tlv8 import ErrorCode, TlvValue, write_tlv
from pyatv.protocols.airplay.server_auth import BaseAirPlayServerAuth
from pyatv.support import http


def _full_width_session_key(self, premaster_secret):
    return self.hash(self.pad(premaster_secret), as_bytes=True)


def _full_width_proof(self, session_key, salt, server_public, client_public):
    h = self.hash
    xor = int_to_bytes(h(self._prime) ^ h(self._gen)).rjust(64, b"\x00")
    return h(
        xor,
        h(self._user, as_bytes=True),
        int_to_bytes(salt),
        self.pad(client_public),
        self.pad(server_public),
        session_key,
        as_bytes=True,
    )


def _full_width_proof_hash(self, session_key, session_key_proof, client_public):
    return self.hash(self.pad(client_public), session_key_proof, session_key, as_bytes=True)


SRPContext.get_common_session_key = _full_width_session_key
SRPContext.get_common_session_key_proof = _full_width_proof
SRPContext.get_common_session_key_proof_hash = _full_width_proof_hash

STATS = {
    "pinStarts": 0,
    "pairSetups": 0,
    "transientSetups": 0,
    "verifies": 0,
    "setups": 0,
    "records": 0,
    "played": [],
    "rates": [],
    "scrubs": [],
    "setPropertyRtsp": 0,
    "setPropertyHttp": 0,
    "feedbacks": 0,
    "stops": 0,
    "teardowns": 0,
    "timingReplies": 0,
    "eventAcks": 0,
}


def _empty_response(request, code=200, message="OK"):
    return http.HttpResponse(
        request.protocol, request.version, code, message, {"CSeq": request.headers.get("CSeq", "0")}, b""
    )


def _plist_response(request, body):
    return http.HttpResponse(
        request.protocol,
        request.version,
        200,
        "OK",
        {"Content-Type": "application/x-apple-binary-plist", "CSeq": request.headers.get("CSeq", "0")},
        plistlib.dumps(body, fmt=plistlib.FMT_BINARY),
    )


class FakeReceiverAuth(BaseAirPlayServerAuth):
    """pyatv's pairing routes plus a few encrypted ones."""

    def __init__(self, connection, pin, allow_transient):
        super().__init__("fake-receiver", pin=pin)
        self.connection = connection
        self.allow_transient = allow_transient
        self.add_route("GET", "^/playback-info$", self.handle_playback_info)
        self.add_route("POST", "^/echo$", self.handle_echo)
        self.add_route("GET", "^/stats$", lambda request: _plist_response(request, STATS))
        self.add_route("SETUP", ".*", self.handle_setup)
        self.add_route("RECORD", ".*", self.count("records"))
        self.add_route("TEARDOWN", ".*", self.count("teardowns"))
        self.add_route("POST", "^/feedback$", self.count("feedbacks"))
        self.add_route("POST", "^/stop$", self.count("stops"))
        self.add_route("POST", "^/play$", self.handle_play)
        self.add_route("POST", "^/rate", self.handle_rate)
        self.add_route("POST", "^/scrub", self.handle_scrub)
        self.add_route("PUT", "^/setProperty", self.handle_set_property)

    def count(self, key):
        def handler(request):
            self.require_encryption()
            STATS[key] += 1
            return _empty_response(request)

        return handler

    def handle_setup(self, request):
        self.require_encryption()
        STATS["setups"] += 1
        body = plistlib.loads(request.body)
        return asyncio.ensure_future(self.setup(request, body["timingPort"]))

    async def setup(self, request, timing_port):
        loop = asyncio.get_event_loop()
        secret = self.shared_key
        server = await asyncio.start_server(lambda r, w: _serve_events(r, w, secret), "127.0.0.1", 0)
        self.connection.servers.append(server)
        loop.create_task(_ask_time(timing_port))
        return _plist_response(request, {"eventPort": server.sockets[0].getsockname()[1], "timingPort": 0})

    def handle_play(self, request):
        self.require_encryption()
        body = plistlib.loads(request.body)
        STATS["played"].append({"url": body["Content-Location"], "start": body["Start-Position-Seconds"]})
        return _empty_response(request)

    def handle_rate(self, request):
        self.require_encryption()
        STATS["rates"].append(request.path.split("=", 1)[1])
        return _empty_response(request)

    def handle_scrub(self, request):
        self.require_encryption()
        if request.protocol == "RTSP":
            return _empty_response(request, 501, "Not Implemented")
        STATS["scrubs"].append(request.path.split("=", 1)[1])
        return _empty_response(request)

    def handle_set_property(self, request):
        self.require_encryption()
        if request.protocol == "RTSP":
            STATS["setPropertyRtsp"] += 1
            return _empty_response(request, 501, "Not Implemented")
        STATS["setPropertyHttp"] += 1
        return _empty_response(request)

    def handle_pair_pin_start(self, request):
        STATS["pinStarts"] += 1
        return super().handle_pair_pin_start(request)

    def handle_pair_setup(self, request):
        if request.headers.get("X-Apple-HKP") == "4":
            STATS["transientSetups"] += 1
            if not self.allow_transient:
                tlv = write_tlv({TlvValue.SeqNo: b"\x02", TlvValue.Error: bytes([ErrorCode.Authentication])})
                return http.HttpResponse(request.protocol, request.version, 200, "OK", {}, tlv)
        else:
            STATS["pairSetups"] += 1
        return super().handle_pair_setup(request)

    def handle_pair_verify(self, request):
        STATS["verifies"] += 1
        return super().handle_pair_verify(request)

    def handle_playback_info(self, request):
        self.require_encryption()
        return _plist_response(request, {"duration": 120.0, "position": 3.5, "rate": 1.0, "readyToPlay": True})

    def handle_echo(self, request):
        self.require_encryption()
        body = request.body if isinstance(request.body, bytes) else request.body.encode("utf-8")
        return http.HttpResponse(
            request.protocol, request.version, 200, "OK", {"Content-Type": "application/octet-stream"}, body
        )

    def require_encryption(self):
        if self.connection.session.chacha20 is None:
            raise RuntimeError("request arrived unencrypted")

    def enable_encryption(self, output_key, input_key):
        # The answer to the message that finished pairing still goes out in the clear.
        self.connection.pending_keys = (output_key, input_key)


async def _serve_events(reader, writer, secret):
    """The event channel: sends the sender one request and counts its 200."""
    session = HAPSession()
    session.enable(
        hkdf_expand("Events-Salt", "Events-Write-Encryption-Key", secret),
        hkdf_expand("Events-Salt", "Events-Read-Encryption-Key", secret),
    )
    writer.write(session.encrypt(b"POST /command RTSP/1.0\r\nCSeq: 7\r\nContent-Length: 0\r\n\r\n"))
    await writer.drain()
    answer = b""
    while b"\r\n\r\n" not in answer:
        data = await reader.read(4096)
        if not data:
            return
        answer += session.decrypt(data)
    if answer.startswith(b"RTSP/1.0 200") and b"CSeq: 7" in answer:
        STATS["eventAcks"] += 1


async def _ask_time(port):
    """Sends the sender one NTP timing request and counts a proper answer."""
    loop = asyncio.get_event_loop()
    answered = loop.create_future()

    class Client(asyncio.DatagramProtocol):
        def datagram_received(self, data, addr):
            if not answered.done():
                answered.set_result(data)

    transport, _ = await loop.create_datagram_endpoint(Client, remote_addr=("127.0.0.1", port))
    request = struct.pack(">BBHI", 0x80, 0xD2, 7, 0) + bytes(16) + struct.pack(">II", 1234, 5678)
    transport.sendto(request)
    try:
        data = await asyncio.wait_for(answered, 5)
        if data[1] == 0xD3 and data[8:16] == struct.pack(">II", 1234, 5678):
            STATS["timingReplies"] += 1
    finally:
        transport.close()


class FakeReceiverConnection(http.BasicHttpServer):
    """One client connection, encrypted once pairing finishes."""

    def __init__(self, pin, allow_transient):
        self.session = HAPSession()
        self.pending_keys = None
        self.servers = []
        super().__init__(FakeReceiverAuth(self, pin, allow_transient))

    def process_received(self, data):
        return self.session.decrypt(data)

    def process_sent(self, data):
        return self.session.encrypt(data)

    def _send_response(self, resp):
        super()._send_response(resp)
        if self.pending_keys is not None:
            self.session.enable(*self.pending_keys)
            self.pending_keys = None


async def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--pin", type=int, default=1111)
    parser.add_argument("--no-transient", action="store_true")
    args = parser.parse_args()
    server, port = await http.http_server(
        lambda: FakeReceiverConnection(args.pin, not args.no_transient), address="127.0.0.1"
    )
    print(f"PORT {port}", flush=True)
    async with server:
        # Exits when the test closes stdin.
        await asyncio.get_event_loop().run_in_executor(None, sys.stdin.read)


if __name__ == "__main__":
    asyncio.run(main())
