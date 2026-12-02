"""Resume a bounded source archive import as its authenticated current owner/admin."""

from typing import Any
from uuid import UUID

from django.core.management.base import BaseCommand, CommandError, CommandParser

from apps.orgs.management.operator import require_operator_profile


class Command(BaseCommand):
    help = "Import native docs/Collections from a local export; customer token on stdin."

    def add_arguments(self, parser: CommandParser) -> None:
        parser.add_argument("--organisation", type=UUID, required=True)
        parser.add_argument(
            "--source",
            choices=(
                "slack",
                "discord",
                "notion",
                "markdown",
                "google_drive",
                "microsoft_teams",
            ),
            required=True,
        )
        parser.add_argument("--archive", type=str, required=True)
        parser.add_argument("--max-objects", type=int, default=25)
        parser.add_argument(
            "--dry-run",
            action="store_true",
            default=False,
            help="Validate and preview the archive without persisting import records or dispatching external events.",
        )

    def handle(self, *args: Any, **options: Any) -> None:
        require_operator_profile()
        import json

        from apps.docs.errors import RefusalError
        from apps.extensions.import_archive_io import read_archive
        from apps.extensions.import_parsers import MAX_ARCHIVE
        from apps.extensions.imports import execute
        from apps.extensions.management.caller import caller
        from apps.extensions.wire import ExtensionRefusedError

        verified = caller()
        try:
            capture = read_archive(options["archive"], max_bytes=MAX_ARCHIVE)
            result = execute(
                verified=verified,
                organisation_id=options["organisation"],
                source=options["source"],
                raw=capture.data,
                limit=options["max_objects"],
                dry_run=options["dry_run"],
            )
        except (OSError, ExtensionRefusedError, RefusalError):
            raise CommandError(
                "workspace import refused; inspect bounded local input and current authority"
            ) from None
        self.stdout.write(json.dumps(result, sort_keys=True))
