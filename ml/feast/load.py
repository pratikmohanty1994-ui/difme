"""Copies the latest feature rows from Iceberg (Trino) to the online store the fraud scorer reads, then reads one row back.

Waits for Trino, which may still be starting. Exits 0 when there is no lakehouse to load from.
"""
import json
import socket
import sys
import time
import urllib.request
from datetime import datetime, timezone

import yaml

cfg = yaml.safe_load(open("feature_store.yaml"))["offline_store"]
TRINO, PORT = cfg["host"], cfg["port"]


def trino_ready():
    try:
        with urllib.request.urlopen(f"http://{TRINO}:{PORT}/v1/info", timeout=5) as r:
            return not json.load(r)["starting"]
    except OSError:
        return False


def main():
    try:
        socket.getaddrinfo(TRINO, PORT)
    except socket.gaierror as e:
        if e.errno != socket.EAI_NONAME:      # a DNS failure is not a missing lakehouse
            raise
        print(f"nothing to load: no {TRINO} (lakehouse not deployed)")
        return 0
    for _ in range(100):
        if trino_ready():
            break
        time.sleep(3)
    else:
        print("Trino did not answer within 300 s", file=sys.stderr)
        return 1

    from feast import FeatureStore

    store = FeatureStore(repo_path=".")
    store.materialize_incremental(end_date=datetime.now(timezone.utc))

    # one entity per view, read back the way the scorer reads it
    failed = False
    for view in store.list_feature_views():
        key = view.entity_columns[0].name
        from trino.dbapi import connect

        cur = connect(host=TRINO, port=PORT, user=cfg["user"], catalog=cfg["catalog"]).cursor()
        cur.execute(f"select {key} from {view.batch_source.table} limit 1")
        row = cur.fetchone()
        if row is None:
            print(f"{view.name}: no rows yet")
            continue
        features = [f"{view.name}:{f.name}" for f in view.features]
        got = store.get_online_features(features=features, entity_rows=[{key: row[0]}]).to_dict()
        present = [f.name for f in view.features if got[f.name][0] is not None]
        print(f"{view.name}: loaded, {len(present)} of {len(features)} features set for a sample row")
        failed |= not present
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
