"""The apps a phone has, by the name on its home screen (ADR-066).

A phone sends its list when it changes. Settings shows the names to choose from, and wherever the
server would print a package name it can print the app's own name as well. An app names itself, so
anything sent to partners carries the identifier too.
"""

from __future__ import annotations

import re
import sqlite3
from typing import Any

from app.services.context import Context
from app.services.errors import ApiError

MAX_APPS = 1000
MAX_NAME = 80
IDENTIFIER = re.compile(r"[A-Za-z0-9][A-Za-z0-9._-]{0,254}")
# The settings that hold lists of app identifiers.
LISTS = ("exempt_apps", "blocked_apps", "risky_apps", "realtime_apps", "checked_apps")


def save(ctx: Context, device: sqlite3.Row, body: dict) -> None:
    sent = body.get("apps")
    if not isinstance(sent, list):
        raise ApiError("apps must be a list")
    found: dict[str, str] = {}
    for app in sent[:MAX_APPS]:
        if not isinstance(app, dict) or not IDENTIFIER.fullmatch(str(app.get("id", ""))):
            continue
        # Unprintable and right-to-left marks could make one app's name look like another's.
        name = "".join(c for c in str(app.get("name") or "") if c.isprintable())
        found[str(app["id"])] = " ".join(name.split())[:MAX_NAME] or str(app["id"])
    with ctx.conn:
        ctx.devices.put_apps(device["id"], found)


def names(ctx: Context, person_id: str | None = None) -> dict[str, str]:
    """Identifier to name over every paired device, or one person's, sorted by name."""
    out: dict[str, str] = {}
    for found in ctx.devices.apps(person_id):
        for identifier, name in found.items():
            out.setdefault(identifier, name)
    return dict(sorted(out.items(), key=lambda a: (a[1].casefold(), a[0])))


def named(known: dict[str, str], identifier: str) -> str:
    """For partners: the name an app gives itself, and what it really is."""
    name = known.get(identifier)
    return f"{name} ({identifier})" if name and name != identifier else identifier


def named_list(known: dict[str, str], identifiers: list[Any]) -> str:
    return ", ".join(named(known, str(i)) for i in identifiers) or "none"


def chosen(old: list[str], fields: list[str]) -> list[str]:
    """One list from its ticked boxes and its typed lines, in the order it already had, so that
    saving the page unchanged is not a change."""
    new = {line.strip() for field in fields for line in field.splitlines() if line.strip()}
    kept = [i for i in old if i in new]
    return kept + sorted(new - set(kept))
