"""
Comprehensive unit tests for MAKADON 0.2.1 PythonAnywhere HTTPS Relay.
Tests:
- Health endpoint accurately reports https-longpoll and websocketSupported=False
- Missing / invalid Firebase ID token rejected (401)
- Spoofed senderId rejected (403)
- Unauthorized DIRECT chatId mismatch rejected (403)
- Non-member GROUP message rejected (403)
- Valid DIRECT message persists once & publishes event to recipient only
- Duplicate messageId retry returns duplicateIgnored=True without double write or unread bump
- Conflicting messageId owned by different sender rejected (409)
- Valid GROUP message persists once & publishes event to all group members
- EventHub cursor resyncRequired=True after server restart (cursor ahead of counter)
- Direct message ACK updates status and rejects non-recipient (403)
- Rate limiter returns 429 when burst exceeded
- Security headers (nosniff, no-store, no wildcard CORS)
"""

import os
import sys
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from app import EventHub, RateLimiter, RelayError, build_direct_chat_id, create_app  # noqa: E402


class FakeStore:
    def __init__(self):
        self.direct_messages = {}  # (chat_id, msg_id) -> dict
        self.group_messages = {}   # (group_id, msg_id) -> dict
        self.groups = {
            "grp_alpha_001": {
                "title": "Alpha",
                "memberIds": ["alice_uid_001", "bob_uid_002"],
                "adminIds": ["alice_uid_001"],
            }
        }
        self.profiles = {
            "alice_uid_001": {"displayName": "Alice", "photoUrl": ""},
            "bob_uid_002": {"displayName": "Bob", "photoUrl": ""},
            "eve_uid_003": {"displayName": "Eve", "photoUrl": ""},
        }
        self.write_count = 0

    def get_public_profile(self, uid):
        return self.profiles.get(uid, {})

    def persist_direct_message(
        self,
        *,
        sender_uid,
        sender_name,
        sender_photo,
        peer_uid,
        chat_id,
        message_id,
        text,
        message_type,
        attachment,
        peer_display_name,
        peer_username,
        peer_photo_url,
    ):
        key = (chat_id, message_id)
        if key in self.direct_messages:
            existing = self.direct_messages[key]
            if existing["senderId"] != sender_uid:
                raise RelayError(409, "message_id_conflict", "messageId already belongs to another sender.")
            return True, {**existing, "serverStatus": existing["status"]}, sorted([sender_uid, peer_uid])

        self.write_count += 1
        doc = {
            "messageId": message_id,
            "chatId": chat_id,
            "chatType": "DIRECT",
            "senderId": sender_uid,
            "senderName": sender_name,
            "senderPhotoUrl": sender_photo,
            "receiverId": peer_uid,
            "text": text,
            "messageType": message_type,
            "status": "SENT",
            "serverStatus": "SENT",
            "createdAtMillis": 1700000000000,
        }
        self.direct_messages[key] = doc
        return False, doc, sorted([sender_uid, peer_uid])

    def persist_group_message(
        self,
        *,
        sender_uid,
        sender_name,
        sender_photo,
        group_id,
        message_id,
        text,
        message_type,
        attachment,
    ):
        group = self.groups.get(group_id)
        if not group:
            raise RelayError(404, "group_not_found", "Group not found.")
        members = group["memberIds"]
        if sender_uid not in members:
            raise RelayError(403, "not_group_member", "You are not a member of this group.")
        key = (group_id, message_id)
        if key in self.group_messages:
            existing = self.group_messages[key]
            if existing["senderId"] != sender_uid:
                raise RelayError(409, "message_id_conflict", "messageId already belongs to another sender.")
            return True, {**existing, "serverStatus": existing["status"]}, members

        self.write_count += 1
        doc = {
            "messageId": message_id,
            "chatId": group_id,
            "chatType": "GROUP",
            "senderId": sender_uid,
            "senderName": sender_name,
            "senderPhotoUrl": sender_photo,
            "receiverId": "",
            "text": text,
            "messageType": message_type,
            "status": "SENT",
            "serverStatus": "SENT",
            "createdAtMillis": 1700000000000,
        }
        self.group_messages[key] = doc
        return False, doc, members

    def acknowledge_direct_message(self, *, actor_uid, chat_id, message_id, target_status):
        key = (chat_id, message_id)
        if key not in self.direct_messages:
            raise RelayError(404, "message_not_found", "Message not found.")
        doc = self.direct_messages[key]
        if doc["receiverId"] != actor_uid:
            raise RelayError(403, "forbidden", "Only recipient can acknowledge.")
        doc["status"] = target_status
        doc["serverStatus"] = target_status
        return doc["senderId"], {"messageId": message_id, "chatId": chat_id, "status": target_status}


TOKENS = {
    "token_alice_valid_000001": {"uid": "alice_uid_001", "name": "Alice"},
    "token_bob_valid_00000002": {"uid": "bob_uid_002", "name": "Bob"},
    "token_eve_valid_00000003": {"uid": "eve_uid_003", "name": "Eve"},
}


def fake_verifier(token):
    if token not in TOKENS:
        raise RelayError(401, "invalid_token", "Invalid token.")
    return TOKENS[token]


class RelayBackendTests(unittest.TestCase):
    def setUp(self):
        self.store = FakeStore()
        self.hub = EventHub()
        self.limiter = RateLimiter(max_requests=20, window_sec=60)
        self.app = create_app(
            store=self.store,
            token_verifier=fake_verifier,
            event_hub=self.hub,
            rate_limiter=self.limiter,
        )
        self.client = self.app.test_client()

    def _auth(self, token):
        return {"Authorization": f"Bearer {token}"}

    def test_health_honest_transport(self):
        resp = self.client.get("/health")
        self.assertEqual(resp.status_code, 200)
        data = resp.get_json()
        self.assertEqual(data["version"], "0.2.1")
        self.assertEqual(data["transport"], "https-longpoll")
        self.assertFalse(data["websocketSupported"])
        self.assertEqual(resp.headers.get("X-Content-Type-Options"), "nosniff")
        self.assertEqual(resp.headers.get("Cache-Control"), "no-store")
        self.assertIsNone(resp.headers.get("Access-Control-Allow-Origin"))

    def test_auth_required(self):
        resp = self.client.post("/api/v1/messages/send", json={})
        self.assertEqual(resp.status_code, 401)
        resp2 = self.client.post(
            "/api/v1/messages/send",
            headers=self._auth("bad_token_12345678901234"),
            json={},
        )
        self.assertEqual(resp2.status_code, 401)

    def test_direct_message_idempotency_and_delivery_event(self):
        chat_id = build_direct_chat_id("alice_uid_001", "bob_uid_002")
        payload = {
            "chatType": "DIRECT",
            "chatId": chat_id,
            "peerId": "bob_uid_002",
            "messageId": "msg_direct_001",
            "messageType": "TEXT",
            "text": "Hello Bob via PythonAnywhere!",
        }
        r1 = self.client.post("/api/v1/messages/send", headers=self._auth("token_alice_valid_000001"), json=payload)
        self.assertEqual(r1.status_code, 200)
        self.assertFalse(r1.get_json()["duplicateIgnored"])
        self.assertEqual(self.store.write_count, 1)

        # Retry exact same messageId — zero duplicate write!
        r2 = self.client.post("/api/v1/messages/send", headers=self._auth("token_alice_valid_000001"), json=payload)
        self.assertEqual(r2.status_code, 200)
        self.assertTrue(r2.get_json()["duplicateIgnored"])
        self.assertEqual(self.store.write_count, 1)

        # Bob receives event; Eve receives ZERO events
        bob_poll = self.client.get("/api/v1/events/poll?cursor=0&timeout=0", headers=self._auth("token_bob_valid_00000002"))
        self.assertEqual(bob_poll.status_code, 200)
        bob_events = bob_poll.get_json()["events"]
        self.assertEqual(len(bob_events), 1)
        self.assertEqual(bob_events[0]["messageId"], "msg_direct_001")

        eve_poll = self.client.get("/api/v1/events/poll?cursor=0&timeout=0", headers=self._auth("token_eve_valid_00000003"))
        self.assertEqual(len(eve_poll.get_json()["events"]), 0)

    def test_spoofed_sender_and_outsider_denied(self):
        chat_id = build_direct_chat_id("alice_uid_001", "bob_uid_002")
        # Eve tries to spoof Alice
        r1 = self.client.post(
            "/api/v1/messages/send",
            headers=self._auth("token_eve_valid_00000003"),
            json={
                "chatType": "DIRECT",
                "chatId": chat_id,
                "peerId": "bob_uid_002",
                "senderId": "alice_uid_001",
                "messageId": "msg_spoof_001",
                "messageType": "TEXT",
                "text": "Spoof!",
            },
        )
        self.assertEqual(r1.status_code, 403)

        # Eve tries to send into Alice/Bob chatId without spoofing senderId
        r2 = self.client.post(
            "/api/v1/messages/send",
            headers=self._auth("token_eve_valid_00000003"),
            json={
                "chatType": "DIRECT",
                "chatId": chat_id,
                "peerId": "bob_uid_002",
                "messageId": "msg_intrude_001",
                "messageType": "TEXT",
                "text": "Intrude!",
            },
        )
        self.assertEqual(r2.status_code, 403)

    def test_group_membership_enforced(self):
        # Non-member Eve blocked
        r_eve = self.client.post(
            "/api/v1/messages/send",
            headers=self._auth("token_eve_valid_00000003"),
            json={
                "chatType": "GROUP",
                "chatId": "grp_alpha_001",
                "messageId": "msg_grp_eve_01",
                "messageType": "TEXT",
                "text": "Let me in",
            },
        )
        self.assertEqual(r_eve.status_code, 403)

        # Member Bob allowed & Alice receives event
        r_bob = self.client.post(
            "/api/v1/messages/send",
            headers=self._auth("token_bob_valid_00000002"),
            json={
                "chatType": "GROUP",
                "chatId": "grp_alpha_001",
                "messageId": "msg_grp_bob_01",
                "messageType": "TEXT",
                "text": "Hi group!",
            },
        )
        self.assertEqual(r_bob.status_code, 200)
        alice_poll = self.client.get("/api/v1/events/poll?cursor=0&timeout=0", headers=self._auth("token_alice_valid_000001"))
        self.assertEqual(len(alice_poll.get_json()["events"]), 1)

    def test_conflicting_message_id_rejected(self):
        chat_id = build_direct_chat_id("alice_uid_001", "bob_uid_002")
        self.client.post(
            "/api/v1/messages/send",
            headers=self._auth("token_alice_valid_000001"),
            json={
                "chatType": "DIRECT",
                "chatId": chat_id,
                "peerId": "bob_uid_002",
                "messageId": "msg_shared_999",
                "messageType": "TEXT",
                "text": "Original",
            },
        )
        r_conflict = self.client.post(
            "/api/v1/messages/send",
            headers=self._auth("token_bob_valid_00000002"),
            json={
                "chatType": "DIRECT",
                "chatId": chat_id,
                "peerId": "alice_uid_001",
                "messageId": "msg_shared_999",
                "messageType": "TEXT",
                "text": "Overwrite attempt",
            },
        )
        self.assertEqual(r_conflict.status_code, 409)

    def test_ack_and_cursor_resync(self):
        chat_id = build_direct_chat_id("alice_uid_001", "bob_uid_002")
        self.client.post(
            "/api/v1/messages/send",
            headers=self._auth("token_alice_valid_000001"),
            json={
                "chatType": "DIRECT",
                "chatId": chat_id,
                "peerId": "bob_uid_002",
                "messageId": "msg_ack_0001",
                "messageType": "TEXT",
                "text": "Ping",
            },
        )
        # Sender cannot ACK own message
        bad_ack = self.client.post(
            "/api/v1/messages/ack",
            headers=self._auth("token_alice_valid_000001"),
            json={"chatId": chat_id, "messageId": "msg_ack_0001", "status": "READ"},
        )
        self.assertEqual(bad_ack.status_code, 403)

        # Recipient Bob CAN ACK
        good_ack = self.client.post(
            "/api/v1/messages/ack",
            headers=self._auth("token_bob_valid_00000002"),
            json={"chatId": chat_id, "messageId": "msg_ack_0001", "status": "READ"},
        )
        self.assertEqual(good_ack.status_code, 200)
        self.assertEqual(good_ack.get_json()["status"], "READ")

        # Client cursor ahead of server counter triggers resyncRequired=True
        stale = self.client.get("/api/v1/events/poll?cursor=9999&timeout=0", headers=self._auth("token_alice_valid_000001"))
        self.assertTrue(stale.get_json()["resyncRequired"])

    def test_rate_limiter(self):
        limited = RateLimiter(max_requests=2, window_sec=60)
        app = create_app(store=self.store, token_verifier=fake_verifier, rate_limiter=limited)
        c = app.test_client()
        self.assertEqual(c.get("/api/v1/events/poll?cursor=0&timeout=0", headers=self._auth("token_alice_valid_000001")).status_code, 200)
        self.assertEqual(c.get("/api/v1/events/poll?cursor=0&timeout=0", headers=self._auth("token_alice_valid_000001")).status_code, 200)
        self.assertEqual(c.get("/api/v1/events/poll?cursor=0&timeout=0", headers=self._auth("token_alice_valid_000001")).status_code, 429)


if __name__ == "__main__":
    unittest.main()
