# Copyright (c) Microsoft Corporation.
# SPDX-License-Identifier: MIT

"""Reviewed Maven lock provenance without running Maven or package code."""

import hashlib
import json
import urllib.error
from email.message import Message
from pathlib import Path
from xml.etree import ElementTree

import pytest

from compatibility import maven
from compatibility.contracts import ROOT

pytestmark = pytest.mark.unit

JAR = b"PK\x03\x04 reviewed jar"


class Response:
    def __init__(self, url, content):
        self.url, self.content = url, content

    def __enter__(self):
        return self

    def __exit__(self, *args):
        return False

    def geturl(self):
        return self.url

    def read(self, limit):
        return self.content[:limit]


@pytest.fixture
def reviewed(tmp_path, monkeypatch, registry):
    spec = registry["integrations"]["spring_data_mongodb"]
    adapter = tmp_path / "source" / Path(spec["test_file"]).parent
    adapter.mkdir(parents=True)
    lock = {
        "lockfile_version": 1,
        "artifacts": [
            {
                "group": spec["maven_group"],
                "artifact": spec["package"],
                "version": spec["default_version"],
                "sha256": hashlib.sha256(JAR).hexdigest(),
                "size": len(JAR),
            }
        ],
    }
    (adapter / "dependencies.lock.json").write_text(json.dumps(lock))
    monkeypatch.setattr(maven, "ROOT", tmp_path / "source")
    monkeypatch.setattr(maven, "suite_files", lambda integration: list(adapter.glob("*.json")))
    monkeypatch.setattr(maven, "central_bytes", central(JAR))
    return spec


def central(content, sha1=None):
    def fetch(url, limit):
        assert url.startswith(maven.CENTRAL + "/org/springframework/data/spring-data-mongodb/")
        if url.endswith(".sha1"):
            return (sha1 or hashlib.sha1(content).hexdigest()).encode() + b"  file.jar\n"
        return content

    return fetch


def prepare(tmp_path, spec, version=None):
    context = tmp_path / "context"
    context.mkdir()
    return context, maven.prepare_java_client(context, spec, version or spec["default_version"])


def test_locked_jar_is_verified_and_selected(tmp_path, reviewed):
    context, digest = prepare(tmp_path, reviewed)
    assert digest == hashlib.sha256(JAR).hexdigest()
    jar = f"org.springframework.data.spring-data-mongodb-{reviewed['default_version']}.jar"
    assert (context / "jars" / jar).read_bytes() == JAR


@pytest.mark.parametrize(
    ("content", "sha1", "message"),
    [
        (b"PK\x03\x04 tampered jar", None, "reviewed Maven lock"),
        (JAR, "0" * 40, "Maven Central checksum"),
    ],
)
def test_tampered_or_unpublished_jar_is_rejected(
    tmp_path, reviewed, monkeypatch, content, sha1, message
):
    monkeypatch.setattr(maven, "central_bytes", central(content, sha1))
    with pytest.raises(ValueError, match=message):
        prepare(tmp_path, reviewed)
    assert not list((tmp_path / "context" / "jars").glob("*.jar"))


def test_lock_must_select_the_requested_version(tmp_path, reviewed):
    with pytest.raises(ValueError, match="requested integration version"):
        prepare(tmp_path, reviewed, version="5.1.0")


def test_downloads_stay_on_central_without_redirects(monkeypatch):
    with pytest.raises(ValueError, match="outside Maven Central"):
        maven.central_bytes("https://example.test/maven2/a.jar", 10)
    url = maven.CENTRAL + "/org/example/a/1.0/a-1.0.jar"
    for response, message in [
        (Response("https://example.test/a.jar", b"jar"), "redirect"),
        (Response(url, b"x" * 11), "size limit"),
    ]:
        opener = type("Opener", (), {"open": lambda self, *args, r=response, **kw: r})()
        monkeypatch.setattr(maven.urllib.request, "build_opener", lambda *args, o=opener: o)
        with pytest.raises(ValueError, match=message):
            maven.central_bytes(url, 10)


def test_transient_central_responses_are_retried_within_a_bound(monkeypatch):
    url = maven.CENTRAL + "/org/example/a/1.0/a-1.0.jar"
    statuses = []

    class Opener:
        def __init__(self, status):
            self.status = status

        def open(self, address, timeout):
            statuses.append(self.status)
            if self.status is not None:
                raise urllib.error.HTTPError(address, self.status, "", Message(), None)
            return Response(address, b"jar")

    sequence = iter([429, 503, None])
    monkeypatch.setattr(maven.time, "sleep", lambda seconds: None)
    monkeypatch.setattr(maven.urllib.request, "build_opener", lambda *args: Opener(next(sequence)))
    assert maven.central_bytes(url, 10) == b"jar"
    assert statuses == [429, 503, None]
    statuses.clear()
    monkeypatch.setattr(maven.urllib.request, "build_opener", lambda *args: Opener(404))
    with pytest.raises(urllib.error.HTTPError):
        maven.central_bytes(url, 10)
    assert statuses == [404]


def test_dependency_list_rejects_unreviewed_entries(monkeypatch):
    monkeypatch.setattr(maven, "central_bytes", lambda *args: pytest.fail("Network was used"))
    with pytest.raises(ValueError, match="Unsupported dependency list entry"):
        maven.lock_from_dependency_list("   org.example:native:jar:linux-x86_64:1.0:compile\n")


def test_reference_pom_matches_the_reviewed_lock(registry):
    spec = registry["integrations"]["spring_data_mongodb"]
    adapter = ROOT / Path(spec["test_file"]).parent
    namespace = {"m": "http://maven.apache.org/POM/4.0.0"}
    declared = {
        (
            node.findtext("m:groupId", namespaces=namespace),
            node.findtext("m:artifactId", namespaces=namespace),
        ): node.findtext("m:version", namespaces=namespace)
        for node in ElementTree.parse(adapter / "pom.xml").findall(".//m:dependency", namespace)
    }
    lock = maven.read_lock(adapter / "dependencies.lock.json")
    locked = {(entry["group"], entry["artifact"]): entry["version"] for entry in lock["artifacts"]}
    assert declared.items() <= locked.items()
    assert maven.selected_entry(lock, spec, spec["default_version"])
