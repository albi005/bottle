#!/usr/bin/env python3
"""
Correlate Android BLE advertisement logs (ble_adv_log.csv) with synced LARQ ToF and STATE logs
from bottle.db to look for sip-triggered ad patterns (payload diffs, interval bursts, silence
gaps, RPA MAC rotations, or RSSI shifts).

Usage:
  # Pull directly from connected Android device over adb and analyze:
  python3 scripts/correlate_ads.py --adb

  # Or analyze local files:
  python3 scripts/correlate_ads.py --csv tmp/ble_adv_log.csv --db tmp/bottle.db
"""

import argparse
import csv
import datetime
import os
import sqlite3
import statistics
import subprocess
import sys
import tempfile
from collections import Counter


def pull_from_adb(adb_bin: str, serial: str | None, out_dir: str) -> tuple[str, str]:
    base_cmd = [adb_bin]
    if serial:
        base_cmd += ["-s", serial]

    csv_path = os.path.join(out_dir, "ble_adv_log.csv")
    db_path = os.path.join(out_dir, "bottle.db")

    def pull_run_as(remote_rel: str, local_path: str, required: bool = True) -> bool:
        proc = subprocess.run(
            base_cmd + ["exec-out", "run-as", "hu.alb1.bottle", "cat", remote_rel],
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
        )
        if proc.returncode != 0 or (required and not proc.stdout):
            if required:
                raise RuntimeError(
                    f"Failed to pull {remote_rel}: {proc.stderr.decode('utf-8', 'replace').strip()}"
                )
            return False
        with open(local_path, "wb") as f:
            f.write(proc.stdout)
        return True

    pull_run_as("files/ble_adv_log.csv", csv_path, required=True)
    pull_run_as("databases/bottle.db", db_path, required=True)
    pull_run_as("databases/bottle.db-wal", db_path + "-wal", required=False)
    pull_run_as("databases/bottle.db-shm", db_path + "-shm", required=False)
    return csv_path, db_path


def fmt_ts(sec: float) -> str:
    return datetime.datetime.fromtimestamp(sec).strftime("%H:%M:%S.%f")[:-3]


def load_ads(csv_path: str) -> list[dict]:
    ads = []
    with open(csv_path, newline="") as f:
        reader = csv.DictReader(f)
        for row in reader:
            try:
                ads.append(
                    {
                        "epoch_s": int(row["epoch_ms"]) / 1000.0,
                        "ts_ns": int(row["timestamp_nanos"]),
                        "dt_ms": int(row["dt_ms"]) if row.get("dt_ms") else None,
                        "ble_name": row["ble_name"],
                        "mac": row["mac_address"],
                        "rssi": int(row["rssi"]),
                        "tx_power": int(row["tx_power"]),
                        "connectable": int(row["is_connectable"]),
                        "raw_hex": row["raw_hex"],
                    }
                )
            except (KeyError, ValueError):
                continue
    ads.sort(key=lambda r: r["epoch_s"])
    return ads


def load_events(db_path: str, min_sec: float, max_sec: float) -> tuple[list[dict], list[dict]]:
    conn = sqlite3.connect(db_path)
    tof_rows = [
        {
            "ts": r[0],
            "trigger": r[1],
            "dist_mm": r[2],
            "kcps": r[3],
        }
        for r in conn.execute(
            "SELECT timestamp, trigger_type, distance_mm, kcps FROM tof_log "
            "WHERE timestamp BETWEEN ? AND ? ORDER BY timestamp ASC",
            (int(min_sec) - 30, int(max_sec) + 30),
        )
    ]
    state_rows = [
        {
            "ts": r[0],
            "summary": r[1],
            "details": r[2],
        }
        for r in conn.execute(
            "SELECT timestamp, summary, details FROM debug_log "
            "WHERE category = 'STATE' AND timestamp BETWEEN ? AND ? ORDER BY timestamp ASC",
            (int(min_sec) - 30, int(max_sec) + 30),
        )
    ]
    conn.close()
    return tof_rows, state_rows


def summarize_intervals(dts: list[int]) -> str:
    if not dts:
        return "n=0"
    s = sorted(dts)
    p50 = statistics.median(s)
    p90 = s[int(0.9 * (len(s) - 1))]
    return f"n={len(s)} min={s[0]}ms med={p50:.0f}ms p90={p90}ms max={s[-1]}ms"


def analyze(csv_path: str, db_path: str, window_before: float, window_after: float) -> None:
    ads = load_ads(csv_path)
    if not ads:
        print("No advertisement packets found in CSV.")
        return

    t_start = ads[0]["epoch_s"]
    t_end = ads[-1]["epoch_s"]
    duration_min = (t_end - t_start) / 60.0

    print(f"=== BLE ADVERTISEMENT SUMMARY ({len(ads)} packets over {duration_min:.1f} min) ===")
    print(f"Range: {fmt_ts(t_start)} -> {fmt_ts(t_end)}")

    payload_counts = Counter(a["raw_hex"] for a in ads)
    print(f"\nUnique raw payloads: {len(payload_counts)}")
    for hex_val, cnt in payload_counts.most_common():
        print(f"  count={cnt:<6} len={len(hex_val)//2:>2}B  {hex_val}")

    mac_changes = []
    for i in range(1, len(ads)):
        if ads[i]["mac"] != ads[i - 1]["mac"]:
            mac_changes.append((ads[i]["epoch_s"], ads[i - 1]["mac"], ads[i]["mac"]))
    print(f"\nUnique RPA MACs: {len(set(a['mac'] for a in ads))} ({len(mac_changes)} rotations)")
    for ts, old_m, new_m in mac_changes[:15]:
        print(f"  {fmt_ts(ts)}: {old_m} -> {new_m}")

    all_dts = [a["dt_ms"] for a in ads if a["dt_ms"] is not None and 0 < a["dt_ms"] < 60_000]
    print(f"\nOverall inter-packet intervals (<60s): {summarize_intervals(all_dts)}")

    big_gaps = [
        (ads[i]["epoch_s"], ads[i]["dt_ms"])
        for i in range(1, len(ads))
        if ads[i]["dt_ms"] is not None and ads[i]["dt_ms"] >= 5000
    ]
    if big_gaps:
        print(f"Notable silence gaps (>=5s): {len(big_gaps)} (showing up to 15)")
        for ts, dt in sorted(big_gaps, key=lambda x: -x[1])[:15]:
            print(f"  ended at {fmt_ts(ts)}: gap={dt/1000.0:.2f}s")

    tof_events, state_events = load_events(db_path, t_start, t_end)
    print(f"\n=== CORRELATION WITH BOTTLE EVENTS ({len(tof_events)} ToF, {len(state_events)} STATE) ===")

    if not tof_events:
        print("No ToF events overlapped the advertisement log window. Sync the bottle first!")
        return

    event_ts_set = [e["ts"] for e in tof_events]

    def in_any_event_window(t: float) -> bool:
        return any((et - window_before) <= t <= (et + window_after) for et in event_ts_set)

    idle_dts = [
        a["dt_ms"]
        for a in ads
        if a["dt_ms"] is not None and 0 < a["dt_ms"] < 60_000 and not in_any_event_window(a["epoch_s"])
    ]
    event_dts = [
        a["dt_ms"]
        for a in ads
        if a["dt_ms"] is not None and 0 < a["dt_ms"] < 60_000 and in_any_event_window(a["epoch_s"])
    ]
    print(f"Idle baseline Δt : {summarize_intervals(idle_dts)}")
    print(f"Near-ToF window Δt: {summarize_intervals(event_dts)}")

    for ev in tof_events:
        ts = ev["ts"]
        win_ads = [a for a in ads if (ts - window_before) <= a["epoch_s"] <= (ts + window_after)]
        win_dts = [a["dt_ms"] for a in win_ads if a["dt_ms"] is not None and 0 < a["dt_ms"] < 60_000]
        win_rssis = [a["rssi"] for a in win_ads]
        win_payloads = set(a["raw_hex"] for a in win_ads)
        win_macs = set(a["mac"] for a in win_ads)
        near_states = [s for s in state_events if abs(s["ts"] - ts) <= 15]
        print(
            f"\nToF @ {fmt_ts(ts)} trigger={ev['trigger']} dist={ev['dist_mm']}mm kcps={ev['kcps']} "
            f"(states±15s={len(near_states)})"
        )
        print(
            f"  Ads [-{window_before:.0f}s..+{window_after:.0f}s]: {summarize_intervals(win_dts)} | "
            f"RSSI={min(win_rssis) if win_rssis else 'n/a'}..{max(win_rssis) if win_rssis else 'n/a'} dBm | "
            f"payloads={len(win_payloads)} | macs={len(win_macs)}"
        )
        for label, lo, hi in [("pre  [-15..0s]", -15, 0), ("post [0..+15s]", 0, 15), ("late [+15..+45s]", 15, 45)]:
            bucket = [
                a["dt_ms"]
                for a in win_ads
                if lo <= (a["epoch_s"] - ts) < hi and a["dt_ms"] is not None and 0 < a["dt_ms"] < 60_000
            ]
            if bucket:
                print(f"    {label}: {summarize_intervals(bucket)}")
        for s in near_states[:5]:
            print(f"    STATE {s['ts'] - ts:+4.0f}s: {s['summary']}")


def main() -> None:
    parser = argparse.ArgumentParser(description="Correlate LARQ BLE ads with ToF/STATE logs.")
    parser.add_argument("--adb", action="store_true", help="Pull CSV and DB from connected Android device")
    parser.add_argument("--adb-bin", default=os.environ.get("ADB", "adb"), help="Path to adb binary")
    parser.add_argument("--serial", default=None, help="Android device serial for adb -s")
    parser.add_argument("--csv", default=None, help="Path to local ble_adv_log.csv")
    parser.add_argument("--db", default=None, help="Path to local bottle.db")
    parser.add_argument("--before", type=float, default=15.0, help="Seconds before ToF event")
    parser.add_argument("--after", type=float, default=45.0, help="Seconds after ToF event")
    args = parser.parse_args()

    if args.adb:
        with tempfile.TemporaryDirectory(prefix="bottle_adv_") as tmpdir:
            csv_path, db_path = pull_from_adb(args.adb_bin, args.serial, tmpdir)
            analyze(csv_path, db_path, args.before, args.after)
    else:
        if not args.csv or not args.db:
            parser.error("Provide either --adb or both --csv and --db")
        analyze(args.csv, args.db, args.before, args.after)


if __name__ == "__main__":
    main()
