#!/usr/bin/env python3
"""Every Kafka topic is defined, written and read. For each channel in api/asyncapi/difme.asyncapi.yaml: a KafkaTopic
creates it (topics.yaml; brokers create none on their own), and the files named by x-written-by and x-read-by exist and
name the topic (or, for core's outbox, its aggregate type: "payments" -> payments.events.v1). A topic nobody reads says
"none: why". Topics without a channel must be a consumer's retry or dead-letter topic; a retry topic has at least its source's partitions. Usage: ci/topics-check.py"""
import pathlib
import re
import sys

import yaml

channels = {c["address"]: c for c in yaml.safe_load(open("api/asyncapi/difme.asyncapi.yaml"))["channels"].values()}
topics = {
    (d.get("spec") or {}).get("topicName", d["metadata"]["name"]): d["spec"]["partitions"]
    for d in yaml.safe_load_all(open("deploy/platform/streaming/kafka/topics.yaml"))
    if d and d.get("kind") == "KafkaTopic"
}
wrong = [f"{t}: no channel in the AsyncAPI contract" for t in topics.keys() - channels.keys() if not re.search(r"\.(retry_\d+|dlq|replay)$", t)]
wrong += [f"{t}: no KafkaTopic creates it" for t in channels.keys() - topics.keys()]
# SmallRye sends a retry to the partition number the record came from: "<consumer>.<source>.retry_<ms>", "payments" -> payments.events.v1
for t, n in topics.items():
    if m := re.search(r"\.([^.]+)\.retry_\d+$", t):
        source = topics.get(f"{m[1]}.events.v1", 0)
        if n < source or not source:
            wrong.append(f"{t}: {n} partitions, its source has {source or 'no topic'}")
for topic, c in channels.items():
    names = [topic] + ([f'aggregateType = "{topic.removesuffix(".events.v1")}"'] if topic.endswith(".events.v1") else [])
    for role in ("x-written-by", "x-read-by"):
        where = c.get(role, "")
        if role == "x-read-by" and re.match(r"none: \S", where):
            continue
        f = pathlib.Path(where)
        if not where or not f.is_file():
            wrong.append(f"{topic}: {role} names no file: {where!r}")
        elif not any(n in f.read_text() for n in names):
            wrong.append(f"{topic}: {role}: {where} does not mention it")
for w in wrong:
    print("✗", w)
print(f"{len(channels)} topics, {len(wrong)} wrong")
sys.exit(bool(wrong))
