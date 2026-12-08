# Copyright (c) Microsoft Corporation.
# SPDX-License-Identifier: MIT

"""Prepare verified Maven Central jars without running Maven or package code."""

from __future__ import annotations

import argparse
import hashlib
import json
import random
import re
import shutil
import time
import urllib.error
import urllib.request
from pathlib import Path
from typing import Any

from jsonschema import Draft202012Validator

from compatibility.contracts import ROOT, NoRedirect, artifact_name, suite_files

CENTRAL = "https://repo1.maven.org/maven2"
MAX_JAR_BYTES = 16 * 1024 * 1024
MAX_LOCK_BYTES = 64 * 1024
# Central rate-limits bursts from shared CI runners; retry only transient responses.
RETRYABLE_STATUSES = {429, 500, 502, 503, 504}
ATTEMPTS = 4
MAX_RETRY_SECONDS = 30
GROUP = r"[a-z][a-z0-9_-]*(?:\.[a-z][a-z0-9_-]*)*"
ARTIFACT = r"[a-z0-9][a-z0-9_.-]*"
VERSION = r"[0-9]+\.[0-9]+(?:\.[0-9]+)?(?:[.-][A-Za-z0-9]+)*"
LOCK_SCHEMA = {
    "type": "object",
    "additionalProperties": False,
    "required": ["lockfile_version", "artifacts"],
    "properties": {
        "lockfile_version": {"const": 1},
        "artifacts": {
            "type": "array",
            "minItems": 1,
            "maxItems": 100,
            "items": {
                "type": "object",
                "additionalProperties": False,
                "required": ["group", "artifact", "version", "sha256", "size"],
                "properties": {
                    "group": {"type": "string", "pattern": f"^{GROUP}$", "maxLength": 60},
                    "artifact": {"type": "string", "pattern": f"^{ARTIFACT}$", "maxLength": 60},
                    "version": {"type": "string", "pattern": f"^{VERSION}$", "maxLength": 40},
                    "sha256": {"type": "string", "pattern": "^[a-f0-9]{64}$"},
                    "size": {"type": "integer", "minimum": 1, "maximum": MAX_JAR_BYTES},
                },
            },
        },
    },
}


def jar_url(entry: dict[str, Any], suffix: str = "") -> str:
    group = entry["group"].replace(".", "/")
    name = f"{entry['artifact']}-{entry['version']}.jar"
    return f"{CENTRAL}/{group}/{entry['artifact']}/{entry['version']}/{name}{suffix}"


def central_bytes(url: str, limit: int) -> bytes:
    """Keep downloads bounded and on Maven Central."""
    if not url.startswith(f"{CENTRAL}/"):
        raise ValueError("Artifact URL is outside Maven Central")
    for attempt in range(ATTEMPTS):
        try:
            with urllib.request.build_opener(NoRedirect()).open(url, timeout=30) as response:
                if response.geturl() != url:
                    raise ValueError("Unexpected Maven Central redirect")
                content: bytes = response.read(limit + 1)
            break
        except urllib.error.HTTPError as error:
            if error.code not in RETRYABLE_STATUSES or attempt == ATTEMPTS - 1:
                raise
            time.sleep(retry_delay(error.headers.get("Retry-After"), attempt))
    if len(content) > limit:
        raise ValueError("Maven Central response exceeded its size limit")
    return content


def retry_delay(retry_after: str | None, attempt: int) -> float:
    if retry_after is not None and retry_after.isdigit():
        return float(min(int(retry_after), MAX_RETRY_SECONDS))
    return float(min(2 ** (attempt + 1), MAX_RETRY_SECONDS)) + random.uniform(0, 1)


def published_sha1(entry: dict[str, Any]) -> str:
    """Read Central's SHA-1, which every jar publishes; SHA-256 files are not universal."""
    text = central_bytes(jar_url(entry, ".sha1"), 1024).decode("ascii").strip()
    digest = text.split()[0].lower() if text else ""
    if not re.fullmatch(r"[a-f0-9]{40}", digest):
        raise ValueError("Maven Central published an invalid SHA-1")
    return digest


def read_lock(path: Path) -> dict[str, Any]:
    if path.is_symlink() or not path.is_file() or path.stat().st_size > MAX_LOCK_BYTES:
        raise ValueError("Maven lock must be a bounded regular file")
    lock: dict[str, Any] = json.loads(path.read_text())
    if next(Draft202012Validator(LOCK_SCHEMA).iter_errors(lock), None) is not None:
        raise ValueError("Invalid Maven dependency lock")
    names = [f"{entry['group']}:{entry['artifact']}" for entry in lock["artifacts"]]
    if len(set(names)) != len(names):
        raise ValueError("Maven lock names an artifact more than once")
    return lock


def selected_entry(lock: dict[str, Any], spec: dict[str, Any], version: str) -> dict[str, Any]:
    """The reviewed lock is the only accepted dependency tree for the requested version."""
    matches: list[dict[str, Any]] = [
        entry
        for entry in lock["artifacts"]
        if f"{entry['group']}:{entry['artifact']}" == artifact_name(spec)
    ]
    if len(matches) != 1 or matches[0]["version"] != version:
        raise ValueError("Maven lock does not select the requested integration version")
    return matches[0]


def verify_jar(content: bytes, entry: dict[str, Any], sha1: str) -> None:
    if len(content) != entry["size"] or hashlib.sha256(content).hexdigest() != entry["sha256"]:
        raise ValueError("Jar does not match the reviewed Maven lock")
    if hashlib.sha1(content, usedforsecurity=False).hexdigest() != sha1:
        raise ValueError("Jar does not match its Maven Central checksum")


def prepare_java_client(context: Path, spec: dict[str, Any], version: str) -> str:
    """Download and verify every locked jar before an offline image build."""
    integration = Path(spec["test_file"]).parent.name
    for source in suite_files(integration):
        destination = context / source.relative_to(ROOT)
        destination.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(source, destination)
    lock = read_lock(context / Path(spec["test_file"]).parent / "dependencies.lock.json")
    selected = selected_entry(lock, spec, version)
    jars = context / "jars"
    jars.mkdir()
    for entry in lock["artifacts"]:
        content = central_bytes(jar_url(entry), MAX_JAR_BYTES)
        verify_jar(content, entry, published_sha1(entry))
        (jars / f"{entry['group']}.{entry['artifact']}-{entry['version']}.jar").write_bytes(content)
    return str(selected["sha256"])


def lock_from_dependency_list(text: str) -> dict[str, Any]:
    """Pin the output of `mvn dependency:list` to Central's published artifacts."""
    pattern = re.compile(rf"({GROUP}):({ARTIFACT}):jar:({VERSION}):(?:compile|runtime)(?: -- .*)?")
    artifacts = []
    for line in text.splitlines():
        line = line.strip()
        if not line or line == "The following files have been resolved:":
            continue
        match = pattern.fullmatch(line)
        if match is None:
            raise ValueError(f"Unsupported dependency list entry: {line[:200]}")
        group, artifact, version = match.groups()
        entry: dict[str, Any] = {"group": group, "artifact": artifact, "version": version}
        content = central_bytes(jar_url(entry), MAX_JAR_BYTES)
        if hashlib.sha1(content, usedforsecurity=False).hexdigest() != published_sha1(entry):
            raise ValueError(f"{group}:{artifact} does not match its Maven Central checksum")
        entry.update(sha256=hashlib.sha256(content).hexdigest(), size=len(content))
        artifacts.append(entry)
    lock = {
        "lockfile_version": 1,
        "artifacts": sorted(artifacts, key=lambda entry: (entry["group"], entry["artifact"])),
    }
    if next(Draft202012Validator(LOCK_SCHEMA).iter_errors(lock), None) is not None:
        raise ValueError("Dependency list did not produce a valid Maven lock")
    return lock


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    lock = commands.add_parser("lock", help="Write a lock from `mvn dependency:list` output")
    lock.add_argument("--dependency-list", type=Path, required=True)
    lock.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    value = lock_from_dependency_list(args.dependency_list.read_text())
    args.output.write_text(json.dumps(value, indent=2) + "\n")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
