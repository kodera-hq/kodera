"""Loopback test module that pauses one named login between deactivation check and device creation."""

from __future__ import annotations

from collections.abc import Collection
from pathlib import Path
from typing import Any


class OverlapGate:
    """Pause one matching device login only while explicitly armed by the local proof harness."""

    def __init__(self, config: dict[str, Any], api: Any) -> None:
        self._dir = Path(config.get("gate_dir", "/data"))
        self._api = api
        api.register_spam_checker_callbacks(check_login_for_spam=self.check_login_for_spam)

    async def check_login_for_spam(
        self,
        user_id: str,
        device_id: str | None,
        initial_display_name: str | None,
        request_info: Collection[tuple[str | None, str]],
        auth_provider_id: str | None = None,
    ) -> str:
        del user_id, initial_display_name, request_info, auth_provider_id
        hold_file = self._dir / "hold-login"
        if device_id is None or not hold_file.exists():
            return "NOT_SPAM"
        if hold_file.read_text(encoding="utf-8").strip() != device_id:
            return "NOT_SPAM"
        (self._dir / "login-held").write_text(device_id, encoding="utf-8")
        release_file = self._dir / "release-login"
        for _ in range(300):
            if release_file.exists():
                break
            await self._api.sleep(0.05)
        return "NOT_SPAM"
