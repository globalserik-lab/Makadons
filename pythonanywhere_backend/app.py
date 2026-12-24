"""
MAKADON 0.2.1 — PythonAnywhere HTTPS Messaging Relay Backend
============================================================

Architecture:
- Firebase Auth remains the sole authentication provider (ID Token verified on every request).
- Cloud Firestore remains the single permanent source of truth for message history.
- PythonAnywhere WSGI handles HTTPS messaging relay + near-real-time event delivery
  via bounded HTTPS long-polling (standard PythonAnywhere WSGI plans do NOT support
  native persistent WebSockets).

Security invariants:
- Never trusts client-supplied `senderId`; always derives UID from verified Firebase ID Token.
- Enforces DIRECT pair membership and GROUP `memberIds` membership before saving or relaying.
- Guarantees idempotency via unique `messageId` check inside a Firestore transaction.
- Never embeds or logs Firebase Service Account keys (loaded strictly via environment variables).
- No wildcard CORS on authenticated routes; explicit ALLOWED_ORIGINS allowlist.
"""

from __future__ import annotations

import collections
import hmac
import json
import logging
import os
import re
import threading
import time
from dataclasses import dataclass
from typing import Any, Callable, Dict, List, Optional, Tuple

from flask import Flask, Response, jsonify, request

# Optional runtime imports so unit tests can inject fakes without requiring live GCP credentials.
try:
    import firebase_admin
    from firebase_admin import auth as fb_auth
    from firebase_admin import credentials as fb_credentials
    from google.cloud import firestore as gcp_firestore
except ImportError:  # pragma: no cover - verified during deployment
    firebase_admin = None
    fb_auth = None
    fb_credentials = None
    gcp_firestore = None

APP_VERSION = "0.2.1"
TRANSPORT_MODE = "https-longpoll"
ID_REGEX = re.compile(r"^[a-zA-Z0-9_\-]{1,128}$")
MSG_ID_REGEX = re.compile(r"^[a-zA-Z0-9_\-]{8,128}$")
ALLOWED_CHAT_TYPES = {"DIRECT", "GROUP"}
ALLOWED_MESSAGE_TYPES = {"TEXT", "IMAGE", "FILE"}
ALLOWED_ACK_STATUSES = {"DELIVERED", "READ"}
MAX_TEXT_LEN = 4000
MAX_THUMB_BASE64_LEN = 120_000
MAX_FILE_SIZE_BYTES = 52_428_800
MAX_POLL_TIMEOUT_SEC = 20
DEFAULT_POLL_TIMEOUT_SEC = 10
MAX_EVENTS_PER_USER = 100
RATE_LIMIT_MAX_REQ = 60
RATE_LIMIT_WINDOW_SEC = 60

logger = logging.getLogger("makadon_relay")
logging.basicConfig(level=os.environ.get("LOG_LEVEL", "INFO"))


def build_direct_chat_id(uid_a: str, uid_b: str) -> str:
    return "_".join(sorted([uid_a, uid_b]))


def now_millis() -> int:
    return int(time.time() * 1000)


class RateLimiter:
    """Thread-safe sliding-window in-memory rate limiter keyed by authenticated UID."""

    def __init__(self, max_requests: int = RATE_LIMIT_MAX_REQ, window_sec: int = RATE_LIMIT_WINDOW_SEC):
        self._max_requests = max_requests
        self._window_sec = window_sec
        self._lock = threading.Lock()
        self._hits: Dict[str, collections.deque[float]] = {}

    def allow(self, key: str) -> bool:
        now = time.monotonic()
        cutoff = now - self._window_sec
        with self._lock:
            bucket = self._hits.setdefault(key, collections.deque())
            while bucket and bucket[0] < cutoff:
                bucket.popleft()
            if len(bucket) >= self._max_requests:
                return False
            bucket.append(now)
            return True


@dataclass
class RelayEvent:
    cursor: int
    event_type: str
    chat_id: str
    chat_type: str
    message_id: str
    payload: Dict[str, Any]
    created_at_millis: int

    def to_dict(self) -> Dict[str, Any]:
        return {
            "cursor": self.cursor,
            "eventType": self.event_type,
            "chatId": self.chat_id,
            "chatType": self.chat_type,
            "messageId": self.message_id,
            "payload": self.payload,
            "createdAtMillis": self.created_at_millis,
        }


class EventHub:
    """
    Bounded in-memory per-user event buffer with Condition wakeups for HTTPS long-polling.
    NOTE: On single-worker PythonAnywhere WSGI apps this delivers events immediately.
    If the worker restarts or events overflow, `resyncRequired` tells the Android client
    to reconcile missed messages from Firestore (single source of truth).
    """

    def __init__(self, max_per_user: int = MAX_EVENTS_PER_USER):
        self._max_per_user = max_per_user
        self._lock = threading.Lock()
        self._condition = threading.Condition(self._lock)
        self._counter = 0
        self._queues: Dict[str, collections.deque[RelayEvent]] = {}

    def publish(
        self,
        recipient_uids: List[str],
        event_type: str,
        chat_id: str,
        chat_type: str,
        message_id: str,
        payload: Dict[str, Any],
    ) -> int:
        unique_uids = {u for u in recipient_uids if u}
        if not unique_uids:
            return 0
        with self._condition:
            self._counter += 1
            event = RelayEvent(
                cursor=self._counter,
                event_type=event_type,
                chat_id=chat_id,
                chat_type=chat_type,
                message_id=message_id,
                payload=payload,
                created_at_millis=now_millis(),
            )
            for uid in unique_uids:
                q = self._queues.setdefault(uid, collections.deque(maxlen=self._max_per_user))
                q.append(event)
            self._condition.notify_all()
            return self._counter

    def wait_for_events(
        self,
        user_id: str,
        after_cursor: int,
        timeout_sec: float = DEFAULT_POLL_TIMEOUT_SEC,
    ) -> Tuple[List[Dict[str, Any]], int, bool]:
        clamped_timeout = max(0.0, min(float(timeout_sec), float(MAX_POLL_TIMEOUT_SEC)))
        deadline = time.monotonic() + clamped_timeout
        with self._condition:
            while True:
                q = self._queues.get(user_id)
                resync_required = False
                events: List[RelayEvent] = []
                if after_cursor > self._counter:
                    # Server restarted / cursor reset — instruct client to reconcile with Firestore
                    resync_required = True
                    return [], self._counter, resync_required
                if q:
                    oldest_cursor = q[0].cursor
                    if after_cursor > 0 and after_cursor < oldest_cursor - 1:
                        resync_required = True
                    events = [e for e in q if e.cursor > after_cursor]
                if events or resync_required:
                    next_cursor = events[-1].cursor if events else self._counter
                    return [e.to_dict() for e in events], next_cursor, resync_required

                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    return [], max(after_cursor, self._counter), False
                self._condition.wait(timeout=remaining)


class RelayError(Exception):
    def __init__(self, status_code: int, code: str, message: str):
        super().__init__(message)
        self.status_code = status_code
        self.code = code
        self.message = message


class FirestoreStore:
    """Thin wrapper over Firebase Admin Firestore client for transactional persistence."""

    def __init__(self, project_id: Optional[str] = None, database_id: Optional[str] = None):
        if firebase_admin is None or gcp_firestore is None:
            raise RuntimeError("firebase-admin and google-cloud-firestore must be installed.")
        self._init_admin_app(project_id)
        db_id = database_id or os.environ.get("FIRESTORE_DATABASE_ID") or "(default)"
        sa_json = os.environ.get("FIREBASE_SERVICE_ACCOUNT_JSON", "").strip()
        sa_path = os.environ.get("FIREBASE_SERVICE_ACCOUNT_PATH", "").strip()
        resolved_project = project_id or os.environ.get("FIREBASE_PROJECT_ID") or firebase_admin.get_app().project_id

        if sa_json:
            from google.oauth2 import service_account

            info = json.loads(sa_json)
            creds = service_account.Credentials.from_service_account_info(info)
            self._db = gcp_firestore.Client(project=info.get("project_id", resolved_project), credentials=creds, database=db_id)
        elif sa_path:
            from google.oauth2 import service_account

            creds = service_account.Credentials.from_service_account_file(sa_path)
            self._db = gcp_firestore.Client(project=resolved_project, credentials=creds, database=db_id)
        else:
            self._db = gcp_firestore.Client(project=resolved_project, database=db_id)

    @staticmethod
    def _init_admin_app(project_id: Optional[str]) -> None:
        if firebase_admin._apps:
            return
        sa_json = os.environ.get("FIREBASE_SERVICE_ACCOUNT_JSON", "").strip()
        sa_path = os.environ.get("FIREBASE_SERVICE_ACCOUNT_PATH", "").strip()
        options = {"projectId": project_id} if project_id else {}
        if sa_json:
            cred = fb_credentials.Certificate(json.loads(sa_json))
            firebase_admin.initialize_app(cred, options=options or None)
        elif sa_path:
            cred = fb_credentials.Certificate(sa_path)
            firebase_admin.initialize_app(cred, options=options or None)
        else:
            firebase_admin.initialize_app(options=options or None)

    def get_public_profile(self, uid: str) -> Dict[str, Any]:
        snap = self._db.collection("publicProfiles").document(uid).get()
        return snap.to_dict() if snap.exists else {}

    def persist_direct_message(
        self,
        *,
        sender_uid: str,
        sender_name: str,
        sender_photo: str,
        peer_uid: str,
        chat_id: str,
        message_id: str,
        text: str,
        message_type: str,
        attachment: Optional[Dict[str, Any]],
        peer_display_name: str,
        peer_username: str,
        peer_photo_url: str,
    ) -> Tuple[bool, Dict[str, Any], List[str]]:
        participants = sorted([sender_uid, peer_uid])
        chat_ref = self._db.collection("chats").document(chat_id)
        msg_ref = chat_ref.collection("messages").document(message_id)
        sender_inbox_ref = self._db.collection("userChats").document(sender_uid).collection("conversations").document(chat_id)
        peer_inbox_ref = self._db.collection("userChats").document(peer_uid).collection("conversations").document(chat_id)

        preview = build_preview(text, message_type, attachment)
        created_ms = now_millis()
        ts = gcp_firestore.SERVER_TIMESTAMP

        transaction = self._db.transaction()

        @gcp_firestore.transactional
        def _txn(txn):
            existing_msg = msg_ref.get(transaction=txn)
            if existing_msg.exists:
                data = existing_msg.to_dict() or {}
                if data.get("senderId") != sender_uid:
                    raise RelayError(409, "message_id_conflict", "messageId already belongs to another sender.")
                return True, {
                    "messageId": message_id,
                    "chatId": chat_id,
                    "chatType": "DIRECT",
                    "senderId": sender_uid,
                    "senderName": sender_name,
                    "senderPhotoUrl": sender_photo,
                    "receiverId": peer_uid,
                    "text": data.get("text", text),
                    "messageType": data.get("messageType", message_type),
                    "serverStatus": data.get("status", "SENT"),
                    "createdAtMillis": created_ms,
                }

            chat_snap = chat_ref.get(transaction=txn)
            sender_inbox_snap = sender_inbox_ref.get(transaction=txn)
            peer_inbox_snap = peer_inbox_ref.get(transaction=txn)

            msg_doc: Dict[str, Any] = {
                "chatId": chat_id,
                "participantIds": participants,
                "senderId": sender_uid,
                "receiverId": peer_uid,
                "text": text,
                "messageType": message_type,
                "status": "SENT",
                "edited": False,
                "deleted": False,
                "createdAt": ts,
                "updatedAt": ts,
            }
            if attachment:
                msg_doc["attachmentName"] = attachment["name"]
                msg_doc["attachmentMimeType"] = attachment["mimeType"]
                msg_doc["attachmentSizeBytes"] = attachment["sizeBytes"]
                if attachment.get("thumbnailBase64"):
                    msg_doc["attachmentThumbBase64"] = attachment["thumbnailBase64"]

            txn.set(msg_ref, msg_doc)

            summary = {
                "lastMessageId": message_id,
                "lastMessageText": preview,
                "lastMessageSenderId": sender_uid,
                "lastMessageType": message_type,
                "lastMessageStatus": "SENT",
                "lastMessageAt": ts,
                "updatedAt": ts,
            }
            if not chat_snap.exists:
                txn.set(chat_ref, {"participantIds": participants, "createdBy": sender_uid, "createdAt": ts, **summary})
            else:
                txn.update(chat_ref, summary)

            sender_inbox_updates: Dict[str, Any] = {
                "chatType": "DIRECT",
                "peerDisplayName": peer_display_name[:80] or "Makadon User",
                "peerUsername": peer_username[:40] or "user",
                "lastMessageText": preview,
                "lastMessageSenderId": sender_uid,
                "lastMessageType": message_type,
                "lastMessageStatus": "SENT",
                "lastMessageAt": ts,
                "unreadCount": 0,
                "updatedAt": ts,
            }
            if peer_photo_url:
                sender_inbox_updates["peerPhotoUrl"] = peer_photo_url[:1000]
            if not sender_inbox_snap.exists:
                txn.set(sender_inbox_ref, {"userId": sender_uid, "peerId": peer_uid, "muted": False, "pinned": False, **sender_inbox_updates})
            else:
                txn.update(sender_inbox_ref, sender_inbox_updates)

            if not peer_inbox_snap.exists:
                peer_inbox_doc: Dict[str, Any] = {
                    "userId": peer_uid,
                    "chatType": "DIRECT",
                    "peerId": sender_uid,
                    "peerDisplayName": sender_name[:80] or "Makadon User",
                    "peerUsername": f"user_{sender_uid[-4:]}"[:40],
                    "lastMessageText": preview,
                    "lastMessageSenderId": sender_uid,
                    "lastMessageType": message_type,
                    "lastMessageStatus": "SENT",
                    "lastMessageAt": ts,
                    "unreadCount": 1,
                    "muted": False,
                    "pinned": False,
                    "updatedAt": ts,
                }
                if sender_photo:
                    peer_inbox_doc["peerPhotoUrl"] = sender_photo[:1000]
                txn.set(peer_inbox_ref, peer_inbox_doc)
            else:
                txn.update(
                    peer_inbox_ref,
                    {
                        "lastMessageText": preview,
                        "lastMessageSenderId": sender_uid,
                        "lastMessageType": message_type,
                        "lastMessageStatus": "SENT",
                        "lastMessageAt": ts,
                        "unreadCount": gcp_firestore.Increment(1),
                        "updatedAt": ts,
                    },
                )

            event_payload: Dict[str, Any] = {
                "messageId": message_id,
                "chatId": chat_id,
                "chatType": "DIRECT",
                "senderId": sender_uid,
                "senderName": sender_name,
                "senderPhotoUrl": sender_photo,
                "receiverId": peer_uid,
                "text": text,
                "messageType": message_type,
                "serverStatus": "SENT",
                "createdAtMillis": created_ms,
                "attachmentName": attachment.get("name", "") if attachment else "",
                "attachmentMimeType": attachment.get("mimeType", "") if attachment else "",
                "attachmentSizeBytes": attachment.get("sizeBytes", 0) if attachment else 0,
                "attachmentThumbBase64": attachment.get("thumbnailBase64", "") if attachment else "",
            }
            return False, event_payload

        duplicate, event_payload = _txn(transaction)
        return duplicate, event_payload, participants

    def persist_group_message(
        self,
        *,
        sender_uid: str,
        sender_name: str,
        sender_photo: str,
        group_id: str,
        message_id: str,
        text: str,
        message_type: str,
        attachment: Optional[Dict[str, Any]],
    ) -> Tuple[bool, Dict[str, Any], List[str]]:
        group_ref = self._db.collection("groups").document(group_id)
        msg_ref = group_ref.collection("messages").document(message_id)
        preview = build_preview(text, message_type, attachment)
        created_ms = now_millis()
        ts = gcp_firestore.SERVER_TIMESTAMP

        transaction = self._db.transaction()

        @gcp_firestore.transactional
        def _txn(txn):
            group_snap = group_ref.get(transaction=txn)
            if not group_snap.exists:
                raise RelayError(404, "group_not_found", "Group no longer exists.")
            group_data = group_snap.to_dict() or {}
            member_ids: List[str] = list(dict.fromkeys(group_data.get("memberIds") or []))
            if sender_uid not in member_ids:
                raise RelayError(403, "not_group_member", "You are not a member of this group.")

            existing_msg = msg_ref.get(transaction=txn)
            if existing_msg.exists:
                data = existing_msg.to_dict() or {}
                if data.get("senderId") != sender_uid:
                    raise RelayError(409, "message_id_conflict", "messageId already belongs to another sender.")
                return True, {
                    "messageId": message_id,
                    "chatId": group_id,
                    "chatType": "GROUP",
                    "senderId": sender_uid,
                    "senderName": sender_name,
                    "senderPhotoUrl": sender_photo,
                    "receiverId": "",
                    "text": data.get("text", text),
                    "messageType": data.get("messageType", message_type),
                    "serverStatus": data.get("status", "SENT"),
                    "createdAtMillis": created_ms,
                }, member_ids

            inbox_refs = {
                member_id: self._db.collection("userChats").document(member_id).collection("conversations").document(group_id)
                for member_id in member_ids
            }
            inbox_snaps = {
                member_id: ref.get(transaction=txn)
                for member_id, ref in inbox_refs.items()
            }

            msg_doc: Dict[str, Any] = {
                "groupId": group_id,
                "memberIds": member_ids,
                "senderId": sender_uid,
                "senderName": sender_name[:80] or "Member",
                "text": text,
                "messageType": message_type,
                "status": "SENT",
                "edited": False,
                "deleted": False,
                "createdAt": ts,
                "updatedAt": ts,
            }
            if sender_photo:
                msg_doc["senderPhotoUrl"] = sender_photo[:1000]
            if attachment:
                msg_doc["attachmentName"] = attachment["name"]
                msg_doc["attachmentMimeType"] = attachment["mimeType"]
                msg_doc["attachmentSizeBytes"] = attachment["sizeBytes"]
                if attachment.get("thumbnailBase64"):
                    msg_doc["attachmentThumbBase64"] = attachment["thumbnailBase64"]

            txn.set(msg_ref, msg_doc)
            txn.update(
                group_ref,
                {
                    "lastMessageId": message_id,
                    "lastMessageText": preview,
                    "lastMessageSenderId": sender_uid,
                    "lastMessageSenderName": sender_name[:80] or "Member",
                    "lastMessageType": message_type,
                    "lastMessageStatus": "SENT",
                    "lastMessageAt": ts,
                    "updatedAt": ts,
                },
            )

            group_title = (group_data.get("title") or "Group")[:80]
            group_thumb = (group_data.get("avatarThumbBase64") or "")[:MAX_THUMB_BASE64_LEN]
            for member_id in member_ids:
                inbox_ref = inbox_refs[member_id]
                inbox_snap = inbox_snaps[member_id]
                if inbox_snap.exists:
                    updates: Dict[str, Any] = {
                        "peerDisplayName": group_title,
                        "memberCount": len(member_ids),
                        "lastMessageText": preview,
                        "lastMessageSenderId": sender_uid,
                        "lastMessageSenderName": sender_name[:80] or "Member",
                        "lastMessageType": message_type,
                        "lastMessageStatus": "SENT",
                        "lastMessageAt": ts,
                        "unreadCount": 0 if member_id == sender_uid else gcp_firestore.Increment(1),
                        "updatedAt": ts,
                    }
                    txn.update(inbox_ref, updates)
                else:
                    doc: Dict[str, Any] = {
                        "userId": member_id,
                        "chatType": "GROUP",
                        "peerId": group_id,
                        "peerDisplayName": group_title,
                        "peerUsername": "group",
                        "memberCount": len(member_ids),
                        "lastMessageText": preview,
                        "lastMessageSenderId": sender_uid,
                        "lastMessageSenderName": sender_name[:80] or "Member",
                        "lastMessageType": message_type,
                        "lastMessageStatus": "SENT",
                        "lastMessageAt": ts,
                        "unreadCount": 0 if member_id == sender_uid else 1,
                        "muted": False,
                        "pinned": False,
                        "updatedAt": ts,
                    }
                    if group_thumb:
                        doc["avatarThumbBase64"] = group_thumb
                    txn.set(inbox_ref, doc)

            event_payload: Dict[str, Any] = {
                "messageId": message_id,
                "chatId": group_id,
                "chatType": "GROUP",
                "senderId": sender_uid,
                "senderName": sender_name,
                "senderPhotoUrl": sender_photo,
                "receiverId": "",
                "text": text,
                "messageType": message_type,
                "serverStatus": "SENT",
                "createdAtMillis": created_ms,
                "attachmentName": attachment.get("name", "") if attachment else "",
                "attachmentMimeType": attachment.get("mimeType", "") if attachment else "",
                "attachmentSizeBytes": attachment.get("sizeBytes", 0) if attachment else 0,
                "attachmentThumbBase64": attachment.get("thumbnailBase64", "") if attachment else "",
            }
            return False, event_payload, member_ids

        return _txn(transaction)

    def acknowledge_direct_message(
        self,
        *,
        actor_uid: str,
        chat_id: str,
        message_id: str,
        target_status: str,
    ) -> Tuple[str, Dict[str, Any]]:
        msg_ref = self._db.collection("chats").document(chat_id).collection("messages").document(message_id)
        snap = msg_ref.get()
        if not snap.exists:
            raise RelayError(404, "message_not_found", "Message not found.")
        data = snap.to_dict() or {}
        if data.get("receiverId") != actor_uid:
            raise RelayError(403, "forbidden", "Only the recipient can acknowledge delivery/read status.")

        current = data.get("status", "SENT")
        order = {"SENT": 1, "DELIVERED": 2, "READ": 3}
        if order.get(target_status, 0) <= order.get(current, 0):
            return data.get("senderId", ""), {"messageId": message_id, "chatId": chat_id, "status": current}

        ts = gcp_firestore.SERVER_TIMESTAMP
        updates: Dict[str, Any] = {"status": target_status, "updatedAt": ts}
        if not data.get("deliveredAt"):
            updates["deliveredAt"] = ts
        if target_status == "READ" and not data.get("readAt"):
            updates["readAt"] = ts
        msg_ref.update(updates)

        sender_id = data.get("senderId", "")
        if sender_id:
            sender_inbox = self._db.collection("userChats").document(sender_id).collection("conversations").document(chat_id)
            if sender_inbox.get().exists:
                sender_inbox.update({"lastMessageStatus": target_status, "updatedAt": ts})
        chat_ref = self._db.collection("chats").document(chat_id)
        if chat_ref.get().exists:
            chat_ref.update({"lastMessageStatus": target_status, "updatedAt": ts})

        return sender_id, {"messageId": message_id, "chatId": chat_id, "status": target_status}


def build_preview(text: str, message_type: str, attachment: Optional[Dict[str, Any]]) -> str:
    if text:
        return text[:500]
    if message_type == "IMAGE":
        return "Photo"
    name = (attachment or {}).get("name", "")[:120]
    return f"File: {name}" if name else "Attachment"


def validate_attachment(raw: Any) -> Optional[Dict[str, Any]]:
    if raw is None:
        return None
    if not isinstance(raw, dict):
        raise RelayError(400, "invalid_attachment", "attachment must be an object.")
    name = str(raw.get("name", "")).strip()[:255]
    mime = str(raw.get("mimeType", "")).strip()[:128]
    size_bytes = raw.get("sizeBytes", 0)
    thumb = str(raw.get("thumbnailBase64", ""))
    if not isinstance(size_bytes, int) or isinstance(size_bytes, bool) or not (0 <= size_bytes <= MAX_FILE_SIZE_BYTES):
        raise RelayError(400, "invalid_attachment_size", "attachment sizeBytes is out of bounds.")
    if len(thumb) > MAX_THUMB_BASE64_LEN:
        raise RelayError(400, "attachment_too_large", "attachment thumbnail exceeds 120 KB limit.")
    if not name and not thumb:
        return None
    return {
        "name": name,
        "mimeType": mime,
        "sizeBytes": size_bytes,
        "thumbnailBase64": thumb,
    }


def default_verify_token(id_token: str) -> Dict[str, Any]:
    if fb_auth is None:
        raise RelayError(500, "auth_unavailable", "firebase-admin is not installed on the server.")
    try:
        try:
            return fb_auth.verify_id_token(id_token, check_revoked=False, clock_skew_seconds=10)
        except TypeError:
            # Older firebase-admin versions do not accept clock_skew_seconds
            return fb_auth.verify_id_token(id_token, check_revoked=False)
    except Exception as exc:
        exc_name = type(exc).__name__
        if "CertificateFetch" in exc_name or "Connection" in exc_name or "Timeout" in exc_name:
            raise RelayError(503, "auth_service_unavailable", "Temporary error verifying Firebase token; please retry.")
        if "Expired" in exc_name:
            raise RelayError(401, "token_expired", "Firebase ID token has expired.")
        if "Revoked" in exc_name:
            raise RelayError(401, "token_revoked", "Firebase ID token has been revoked.")
        raise RelayError(401, "invalid_token", "Invalid or expired Firebase ID token.")


def create_app(
    store: Optional[Any] = None,
    token_verifier: Optional[Callable[[str], Dict[str, Any]]] = None,
    event_hub: Optional[EventHub] = None,
    rate_limiter: Optional[RateLimiter] = None,
) -> Flask:
    app = Flask(__name__)
    app.config["MAX_CONTENT_LENGTH"] = 256 * 1024  # 256 KB max request payload

    allowed_origins_env = os.environ.get("ALLOWED_ORIGINS", "")
    allowed_origins = {o.strip() for o in allowed_origins_env.split(",") if o.strip()}

    hub = event_hub or EventHub()
    limiter = rate_limiter or RateLimiter()
    verifier = token_verifier or default_verify_token
    state: Dict[str, Any] = {"store": store}

    def get_store() -> Any:
        if state["store"] is None:
            state["store"] = FirestoreStore()
        return state["store"]

    def authenticate_request() -> Tuple[str, Dict[str, Any]]:
        auth_header = request.headers.get("Authorization", "")
        if not auth_header.startswith("Bearer "):
            raise RelayError(401, "missing_token", "Authorization Bearer Firebase ID token is required.")
        token = auth_header[len("Bearer "):].strip()
        if len(token) < 20:
            raise RelayError(401, "invalid_token", "Malformed Bearer token.")
        decoded = verifier(token)
        uid = decoded.get("uid") or decoded.get("sub")
        if not isinstance(uid, str) or not ID_REGEX.match(uid):
            raise RelayError(401, "invalid_uid", "Token does not contain a valid user ID.")
        if not limiter.allow(uid):
            raise RelayError(429, "rate_limited", "Too many requests; please retry shortly.")
        return uid, decoded

    @app.after_request
    def apply_security_headers(resp: Response) -> Response:
        resp.headers["X-Content-Type-Options"] = "nosniff"
        resp.headers["Cache-Control"] = "no-store"
        origin = request.headers.get("Origin", "")
        if origin and origin in allowed_origins:
            resp.headers["Access-Control-Allow-Origin"] = origin
            resp.headers["Vary"] = "Origin"
            resp.headers["Access-Control-Allow-Headers"] = "Authorization, Content-Type"
            resp.headers["Access-Control-Allow-Methods"] = "GET, POST, OPTIONS"
        return resp

    @app.errorhandler(RelayError)
    def handle_relay_error(err: RelayError):
        return jsonify({"error": err.code, "message": err.message}), err.status_code

    @app.errorhandler(413)
    def handle_too_large(_err):
        return jsonify({"error": "payload_too_large", "message": "Request body exceeds 256 KB limit."}), 413

    @app.get("/health")
    def health():
        configured = bool(
            state["store"] is not None
            or os.environ.get("FIREBASE_SERVICE_ACCOUNT_JSON")
            or os.environ.get("FIREBASE_SERVICE_ACCOUNT_PATH")
            or os.environ.get("GOOGLE_APPLICATION_CREDENTIALS")
        )
        return jsonify({
            "status": "ok",
            "service": "makadon-relay",
            "version": APP_VERSION,
            "transport": TRANSPORT_MODE,
            "websocketSupported": False,
            "firestoreConfigured": configured,
            "serverTimeMillis": now_millis(),
        })

    @app.post("/api/v1/messages/send")
    def send_message():
        uid, decoded = authenticate_request()
        body = request.get_json(silent=True)
        if not isinstance(body, dict):
            raise RelayError(400, "invalid_json", "JSON object body is required.")

        chat_type = str(body.get("chatType", "DIRECT")).upper()
        if chat_type not in ALLOWED_CHAT_TYPES:
            raise RelayError(400, "invalid_chat_type", "chatType must be DIRECT or GROUP.")

        message_id = str(body.get("messageId", "")).strip()
        if not MSG_ID_REGEX.match(message_id):
            raise RelayError(400, "invalid_message_id", "messageId must be 8-128 alphanumeric/_/- characters.")

        chat_id = str(body.get("chatId", "")).strip()
        if not ID_REGEX.match(chat_id):
            raise RelayError(400, "invalid_chat_id", "Invalid chatId format.")

        text = str(body.get("text", "")).strip()
        if len(text) > MAX_TEXT_LEN:
            raise RelayError(400, "text_too_long", f"Message exceeds {MAX_TEXT_LEN} characters.")

        attachment = validate_attachment(body.get("attachment"))
        if not text and not attachment:
            raise RelayError(400, "empty_message", "Message must include text or an attachment.")

        message_type = str(body.get("messageType", "TEXT")).upper()
        if message_type not in ALLOWED_MESSAGE_TYPES:
            raise RelayError(400, "invalid_message_type", "messageType must be TEXT, IMAGE, or FILE.")

        # Never trust client-supplied senderId!
        if "senderId" in body and body["senderId"] and not hmac.compare_digest(str(body["senderId"]), uid):
            raise RelayError(403, "sender_mismatch", "Authenticated user does not match senderId.")

        db_store = get_store()
        profile = db_store.get_public_profile(uid) or {}
        sender_name = (
            profile.get("displayName")
            or profile.get("username")
            or decoded.get("name")
            or str(body.get("senderName", "")).strip()
            or "Makadon User"
        )[:80]
        sender_photo = (profile.get("photoUrl") or decoded.get("picture") or "")[:1000]

        if chat_type == "DIRECT":
            peer_id = str(body.get("peerId", "")).strip()
            if not ID_REGEX.match(peer_id) or peer_id == uid:
                raise RelayError(400, "invalid_peer_id", "A valid recipient peerId different from sender is required.")
            expected_chat_id = build_direct_chat_id(uid, peer_id)
            if chat_id != expected_chat_id:
                raise RelayError(403, "chat_access_denied", "chatId does not match authenticated participants.")

            peer_display_name = str(body.get("peerDisplayName", "")).strip() or "Makadon User"
            peer_username = str(body.get("peerUsername", "")).strip() or "user"
            peer_photo_url = str(body.get("peerPhotoUrl", "")).strip()

            duplicate, event_payload, recipients = db_store.persist_direct_message(
                sender_uid=uid,
                sender_name=sender_name,
                sender_photo=sender_photo,
                peer_uid=peer_id,
                chat_id=chat_id,
                message_id=message_id,
                text=text,
                message_type=message_type,
                attachment=attachment,
                peer_display_name=peer_display_name,
                peer_username=peer_username,
                peer_photo_url=peer_photo_url,
            )
        else:
            duplicate, event_payload, recipients = db_store.persist_group_message(
                sender_uid=uid,
                sender_name=sender_name,
                sender_photo=sender_photo,
                group_id=chat_id,
                message_id=message_id,
                text=text,
                message_type=message_type,
                attachment=attachment,
            )

        cursor = 0
        if not duplicate:
            cursor = hub.publish(
                recipient_uids=recipients,
                event_type="message_created",
                chat_id=chat_id,
                chat_type=chat_type,
                message_id=message_id,
                payload=event_payload,
            )

        return jsonify({
            "ok": True,
            "messageId": message_id,
            "chatId": chat_id,
            "chatType": chat_type,
            "serverStatus": event_payload.get("serverStatus", "SENT"),
            "duplicateIgnored": duplicate,
            "cursor": cursor,
        }), 200

    @app.get("/api/v1/events/poll")
    def poll_events():
        uid, _ = authenticate_request()
        try:
            after_cursor = int(request.args.get("cursor", "0"))
            timeout = float(request.args.get("timeout", str(DEFAULT_POLL_TIMEOUT_SEC)))
        except ValueError:
            raise RelayError(400, "invalid_params", "cursor and timeout must be numeric.")
        if after_cursor < 0:
            after_cursor = 0

        events, next_cursor, resync_required = hub.wait_for_events(
            user_id=uid,
            after_cursor=after_cursor,
            timeout_sec=timeout,
        )
        return jsonify({
            "events": events,
            "nextCursor": next_cursor,
            "resyncRequired": resync_required,
            "serverTimeMillis": now_millis(),
        })

    @app.post("/api/v1/messages/ack")
    def ack_message():
        uid, _ = authenticate_request()
        body = request.get_json(silent=True)
        if not isinstance(body, dict):
            raise RelayError(400, "invalid_json", "JSON object body is required.")
        chat_id = str(body.get("chatId", "")).strip()
        message_id = str(body.get("messageId", "")).strip()
        status = str(body.get("status", "")).upper()
        if not ID_REGEX.match(chat_id) or not MSG_ID_REGEX.match(message_id):
            raise RelayError(400, "invalid_ids", "Invalid chatId or messageId.")
        if status not in ALLOWED_ACK_STATUSES:
            raise RelayError(400, "invalid_status", "status must be DELIVERED or READ.")

        sender_id, payload = get_store().acknowledge_direct_message(
            actor_uid=uid,
            chat_id=chat_id,
            message_id=message_id,
            target_status=status,
        )
        if sender_id:
            hub.publish(
                recipient_uids=[sender_id],
                event_type="message_status",
                chat_id=chat_id,
                chat_type="DIRECT",
                message_id=message_id,
                payload=payload,
            )
        return jsonify({"ok": True, **payload})

    return app


app = create_app()

if __name__ == "__main__":
    app.run(host="127.0.0.1", port=int(os.environ.get("PORT", "5050")), debug=False)
