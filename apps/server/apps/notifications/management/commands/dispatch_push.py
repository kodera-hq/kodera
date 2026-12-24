"""Dispatch a bounded batch of payload-free Web Push and DEC-3 native push jobs from an isolated worker."""

from __future__ import annotations

import os
from pathlib import Path
from typing import Any

from cryptography.exceptions import UnsupportedAlgorithm
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import ec
from django.core.management.base import BaseCommand, CommandError, CommandParser

from apps.notifications import providers, push
from apps.notifications.dispatcher import claim, dispatch_claim
from apps.notifications.services import public_key


class VapidKeyFile:
    """Load the mounted VAPID key on first Web Push use and keep it for this batch.

    The contact subject and the match with the discovery public key are checked before the key is
    kept, so a later Web Push job in the batch can still recover once the file is repaired.
    """

    def __init__(self, path: Path | None, subject: str) -> None:
        self._path = path
        self._subject = subject
        self._key: ec.EllipticCurvePrivateKey | None = None
        self.unavailable = False

    def __call__(self) -> ec.EllipticCurvePrivateKey:
        if self._key is None:
            try:
                self._key = self._load()
            except (OSError, ValueError, TypeError, UnsupportedAlgorithm):
                self.unavailable = True
                # Neither the path nor the parser's message may leave this worker.
                raise ValueError("the worker VAPID key is unavailable") from None
        return self._key

    def _load(self) -> ec.EllipticCurvePrivateKey:
        if self._path is None:
            raise ValueError
        push.validate_subject(self._subject)
        discovery = public_key()
        with self._path.open("rb") as source:
            raw = source.read(16385)
        if len(raw) > 16384:
            raise ValueError
        key = serialization.load_pem_private_key(raw, password=None)
        if not isinstance(key, ec.EllipticCurvePrivateKey):
            raise ValueError
        curve = key.curve
        if not isinstance(curve, ec.SECP256R1):
            raise ValueError
        # Browsers subscribed with the discovery key, so no other signer may be kept.
        if push.public_key(key) != discovery:
            raise ValueError
        return key


class Command(BaseCommand):
    help = __doc__

    def add_arguments(self, parser: CommandParser) -> None:
        # Only Web Push uses VAPID, so a native-only worker may omit both options.
        parser.add_argument("--key-file", type=Path, help="VAPID private key (Web Push only)")
        parser.add_argument("--subject", default="", help="VAPID contact URI (Web Push only)")
        parser.add_argument("--max-jobs", type=int, default=100)

    def handle(self, *args: Any, **options: Any) -> None:
        if not 1 <= options["max_jobs"] <= 1000:
            raise CommandError("max-jobs is between 1 and 1000")
        try:
            registry = providers.load_provider_registry_from_env(os.environ)
        except (OSError, ValueError, TypeError) as exc:
            raise CommandError(f"native push provider configuration failed: {exc}") from None

        vapid = VapidKeyFile(options["key_file"], options["subject"])
        processed = 0
        try:
            for _ in range(options["max_jobs"]):
                job = claim()
                if job is None:
                    break
                dispatch_claim(job, vapid, options["subject"], registry=registry)
                processed += 1
        finally:
            registry.close()
        self.stdout.write(f"Processed {processed} push outbox jobs")
        if vapid.unavailable:
            # Every claimed job is settled by now; the exit status still alerts the operator.
            raise CommandError("the worker VAPID key is unavailable")
