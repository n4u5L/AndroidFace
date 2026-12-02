# /// script
# requires-python = "==3.12.*"
# dependencies = ["numpy==1.26.4"]
# ///
import argparse
import json
from math import sqrt
from pathlib import Path

import numpy as np


def unit(vector):
    values = np.asarray(vector, dtype=np.float32)
    if values.shape != (512,) or not np.isfinite(values).all():
        raise ValueError("Expected 512 finite numbers")
    norm = np.linalg.norm(values.astype(np.float64))
    if norm < 1e-6:
        raise ValueError("Near-zero vector")
    return values / norm


def load(path):
    data = json.loads(path.read_text(encoding="utf-8"))
    if not data["consented"] or not data["templateSpace"].startswith("edgeface-xxs:"):
        raise ValueError("Require consented EdgeFace captures")
    people = {item["person"]: item for item in data["roster"]}
    if len(people) != len(data["roster"]) or len(people) > 128:
        raise ValueError("Duplicate roster ID or unsupported capacity")
    for record in people.values():
        if not 1 <= len(record["vectors"]) <= 8:
            raise ValueError("Expected 1–8 enrollment vectors per identity")
        record["vectors"] = np.stack([unit(vector) for vector in record["vectors"]])
    events = data["events"]
    trials = data.get("duplicates", [])
    if len({event["id"] for event in events}) != len(events):
        raise ValueError("Duplicate event IDs")
    for event in events:
        enrollment = people.get(event["person"])
        if enrollment is not None and enrollment["session"] == event["session"]:
            raise ValueError("Enrollment and probe must be from separate sessions")
        last = -1
        for sample in event["samples"]:
            if sample["ms"] <= last:
                raise ValueError("Probe times must increase")
            last = sample["ms"]
            if sample.get("vector") is not None:
                sample["vector"] = unit(sample["vector"])
    for event in trials:
        enrollment = people.get(event["person"])
        if enrollment is not None and enrollment["session"] == event["session"]:
            raise ValueError("Enrollment and duplicate trials must use separate sessions")
        if not 3 <= len(event["vectors"]) <= 8:
            raise ValueError("Duplicate trials require 3–8 accepted registration samples")
        event["vectors"] = [unit(vector) for vector in event["vectors"]]
    return data["templateSpace"], people, events, trials


def rank(vector, galleries):
    return sorted(((float(np.float32(np.clip(np.max(templates.astype(np.float64) @ vector), -1, 1))), identity)
                   for identity, templates in galleries.items()), key=lambda row: (-row[0], row[1]))


def identify(event, galleries, policy):
    active, count, first, last = None, 0, 0, 0
    usable, confirmed, elapsed = False, None, None
    start = event["samples"][0]["ms"] if event["samples"] else 0
    for sample in event["samples"]:
        time = sample["ms"]
        if sample.get("reset"):
            active = None
        if sample.get("vector") is None:
            if not sample.get("skipped"):
                active = None
            continue
        usable = True
        order = rank(sample["vector"], galleries)
        best, identity = order[0] if order else (-2, None)
        bound = order[1][0] if len(order) > 1 else None
        if (identity is None or best < policy["matchThreshold"] or
                (bound is not None and (best <= bound or float(np.float32(best - bound)) < policy["matchMargin"]))):
            active = None
            continue
        if active != identity or time - first > policy["confirmationWindowMs"] or time - last >= policy["labelAgeMs"]:
            active, first, count = identity, time, 0
        count += 1
        last = time
        if count == policy["confirmationFrames"]:
            confirmed, elapsed = identity, time - start
            break
    return confirmed, elapsed, usable


def wilson(successes, total):
    if not total:
        return None
    rate, z_score = successes / total, 1.959964
    factor = 1 + z_score**2 / total
    center = (rate + z_score**2 / (2 * total)) / factor
    window = z_score * sqrt(rate * (1 - rate) / total + z_score**2 / (4 * total**2)) / factor
    return {"count": successes, "total": total, "rate": rate,
            "wilson95": [max(0, center - window), min(1, center + window)]}


def metrics(split, policy):
    _, roster, events, trials = split
    galleries = {identity: entry["vectors"] for identity, entry in roster.items()}
    projected = galleries if policy["templates"] == "multiple" else {
        identity: unit(samples.sum(axis=0, dtype=np.float64))[None] for identity, samples in galleries.items()}
    known, unknown, fp, fn, wrong, quality = 0, 0, 0, 0, 0, 0
    latencies = []
    for event in events:
        expected = event["person"]
        found, duration, usable = identify(event, projected, policy)
        quality += not usable
        if expected not in galleries:
            unknown += 1
            fp += found is not None
        else:
            known += 1
            fn += found != expected
            wrong += found is not None and found != expected
            if found == expected:
                latencies.append(duration)
    missed, spurious, duplicates, newcomers = 0, 0, 0, 0
    for trial in trials:
        scores = {}
        for sample in trial["vectors"] + [unit(np.sum(trial["vectors"], axis=0, dtype=np.float64))]:
            for score, identity in rank(sample, galleries):
                scores[identity] = max(scores.get(identity, -2), score)
        near = sorted((score for score in scores.values()
                       if score >= policy["duplicateThreshold"] - policy["matchMargin"]), reverse=True)
        blocked = bool(near and (near[0] >= policy["duplicateThreshold"] or
                                 (len(near) > 1 and near[0] - near[1] <= policy["matchMargin"])))
        if trial["person"] in roster:
            duplicates += 1
            missed += not blocked
        else:
            newcomers += 1
            spurious += blocked
    return {"identities": len(roster), "templates": sum(len(vectors) for vectors in projected.values()),
            "fpir": wilson(fp, unknown), "fnir": wilson(fn, known), "wrong_identity": wrong,
            "no_usable_samples": wilson(quality, len(events)),
            "confirmation_ms_p50_p95": np.percentile(latencies, [50, 95]).tolist() if latencies else None,
            "duplicate_missed": wilson(missed, duplicates), "duplicate_false_block": wilson(spurious, newcomers)}


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("calibration", type=Path)
    parser.add_argument("holdout", type=Path)
    parser.add_argument("policies", type=Path, help="JSON list of candidate recognition parameter sets")
    parser.add_argument("--max-fpir", required=True, type=float)
    args = parser.parse_args()
    calibration, holdout = load(args.calibration), load(args.holdout)
    participants = lambda split: set(split[1]) | {event["person"] for event in [*split[2], *split[3]]}
    if calibration[0] != holdout[0] or participants(calibration) & participants(holdout):
        raise ValueError("Use disjoint participants and the same template space")
    policies = json.loads(args.policies.read_text(encoding="utf-8"))
    if not 0 < args.max_fpir < 1 or not policies:
        raise ValueError("Expected an FPIR operating target and one or more policies")
    for policy in policies:
        if (policy["templates"] not in ("center", "multiple") or
                not 1 <= policy["confirmationFrames"] <= 8 or policy["labelAgeMs"] <= 0 or
                policy["confirmationWindowMs"] < 0 or not -1 <= policy["matchThreshold"] <= 1 or
                not 0 <= policy["matchMargin"] <= 2 or not -1 <= policy["duplicateThreshold"] <= 1):
            raise ValueError("Invalid candidate parameters")
    results = [metrics(calibration, policy) for policy in policies]
    feasible = [index for index, result in enumerate(results) if result["fpir"] and result["fnir"] and
                result["fpir"]["wilson95"][1] <= args.max_fpir]
    best = min(feasible, key=lambda index: (results[index]["fnir"]["count"], results[index]["wrong_identity"], index)) if feasible else None
    final = metrics(holdout, policies[best]) if best is not None else None
    print(json.dumps({"templateSpace": calibration[0], "target_fpir": args.max_fpir, "selected_index": best,
                      "candidates": [{"policy": policy, "calibration": result}
                                     for policy, result in zip(policies, results)], "holdout": final,
                      "holdout_fpir_bound_met": bool(final and final["fpir"] and
                                                      final["fpir"]["wilson95"][1] <= args.max_fpir)}, indent=2))


if __name__ == "__main__":
    main()
