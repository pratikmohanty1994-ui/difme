#!/usr/bin/env python3
"""Trains the phone's score for offline payments (ADR-016) and writes it for edge/core/src/ml.rs.

There are no real labelled offline payments yet, so these are SIMULATED: customers who pay in their own way, and thieves
who empty a found phone. The model's name says so, and core never refuses a payment because of a model it was not told to
trust (difme.edge-scores.refusing-models). To train on real ones, replace `payments()`.

A logistic regression: four signals the phone already has, a sum the phone can work out itself, and weights a person can read.

  python ml/edge/train.py            writes edge/core/model/offline-risk.json
  python ml/edge/train.py --check    fails when that file is not what this script makes
"""
import argparse, json, pathlib, sys
import numpy as np

OUT = pathlib.Path(__file__).parents[2] / "edge/core/model/offline-risk.json"
NAME = "offline-risk-0.1-simulated"
# In the order of `Features::inputs` in edge/core/src/ml.rs.
FEATURES = ["times_usual_log2", "payments_last_hour", "new_payee", "reserve_used"]
HOUR = 3_600.0
RESERVE = 500_000.0  # INR 5,000, the most a phone holds


def inputs(amount, before, at, payee, spent, held):
    """The same four numbers as the phone's: `before` is (amount, time, payee) of its earlier payments."""
    usual = np.mean([a for a, _, _ in before]) if len(before) >= 3 else amount
    return [float(np.clip(np.log2(amount / usual), -3, 5)), float(min(sum(0 <= at - t < HOUR for _, t, _ in before), 10)),
            float(all(p != payee for _, _, p in before)), float(spent / (spent + held)) if spent + held > 0 else 0.0]


def payments(rng, customers=2_500):
    X, y = [], []
    for _ in range(customers):
        usual, shops, before, at = rng.lognormal(np.log(15_000), 0.6), int(rng.integers(2, 9)), [], 0.0
        for _ in range(int(rng.integers(4, 14))):
            at += rng.exponential(18 * HOUR) if rng.random() > 0.15 else rng.uniform(60, 1_800)
            amount = min(max(100.0, usual * rng.lognormal(0, 0.7)), RESERVE)
            payee = f"s{rng.integers(shops)}" if rng.random() > 0.12 else f"n{rng.integers(10**6)}"
            spent = amount + rng.uniform(0, 0.5) * RESERVE * (rng.random() < 0.4)  # what waits for a sync, this one included
            X.append(inputs(amount, before, at, payee, spent, max(RESERVE - spent, 0)))
            y.append(0)
            before.append((amount, at, payee))
        if rng.random() < 0.25:  # the phone is stolen
            left, spent = RESERVE, 0.0
            at += rng.exponential(12 * HOUR)
            while left > 5_000 and len(X) < 10**7:
                amount = left * rng.uniform(0.25, 0.9)
                left, spent = left - amount, spent + amount
                payee = f"t{rng.integers(3)}"
                X.append(inputs(amount, before, at, payee, spent, left))
                y.append(1)
                before.append((amount, at, payee))
                at += rng.uniform(30, 900)
    return np.array(X), np.array(y, float)


def fit(X, y, steps=60, ridge=1.0):
    """Newton's method: the same answer every time."""
    A, w = np.column_stack([np.ones(len(X)), X]), np.zeros(X.shape[1] + 1)
    R = np.diag([0.0] + [ridge] * X.shape[1])
    for _ in range(steps):
        p = 1 / (1 + np.exp(-A @ w))
        step = np.linalg.solve((A * (p * (1 - p))[:, None]).T @ A + R, A.T @ (y - p) - R @ w)
        w += step
        if np.abs(step).max() < 1e-10:
            break
    return w


def model():
    rng = np.random.default_rng(16)
    X, y = payments(rng)
    test = rng.random(len(X)) < 0.25
    w = np.round(fit(X[~test], y[~test]), 4)
    score = lambda x: 1 / (1 + np.exp(-(w[0] + np.asarray(x) @ w[1:])))
    p, t = score(X[test]), y[test]
    order = np.argsort(p)
    ranks = np.empty(len(p)); ranks[order] = np.arange(1, len(p) + 1)
    n1, n0 = t.sum(), (1 - t).sum()
    ask = [[0.0, 0.0, 0.0, 0.03], [0.5, 1.0, 1.0, 0.2], [4.5, 0.0, 1.0, 0.9], [3.0, 4.0, 0.0, 1.0]]
    return {"name": NAME, "simulated": True, "features": FEATURES, "bias": w[0], "weights": list(w[1:]),
            "tested": {"payments": int(test.sum()), "thefts": int(n1), "auc": round(float((ranks[t == 1].sum() - n1 * (n1 + 1) / 2) / (n1 * n0)), 3),
                       "caught_above_0.85": round(float((p[t == 1] > 0.85).mean()), 3), "honest_above_0.85": round(float((p[t == 0] > 0.85).mean()), 4)},
            "examples": [{"inputs": x, "score": round(float(score(x)), 6)} for x in ask]}


if __name__ == "__main__":
    a = argparse.ArgumentParser()
    a.add_argument("--check", action="store_true")
    text = json.dumps(model(), indent=1) + "\n"
    if a.parse_args().check:
        same = OUT.read_text() == text
        print("the phone's model is what ml/edge/train.py makes" if same else f"{OUT} is not what ml/edge/train.py makes")
        sys.exit(not same)
    OUT.parent.mkdir(exist_ok=True)
    OUT.write_text(text)
    print(text)
