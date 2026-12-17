#!/usr/bin/env python3
"""Train the app's on-device storm forecast from NOAA GOES lightning history.

    train.py DATA_DIR OUT_DIR

DATA_DIR holds train/*.bin and test/*.bin written by Collect.java.

Question answered, for a person at some spot with lightning inside 190 km:
what is the chance of a flash within 30 km of them in each quarter of the
next hour (0-15, 15-30, 30-45, 45-60 min), and at any time in that hour?

Input is a map centred on the person: 48 x 48 cells of 8 km, six 5-minute
frames, log1p(flash count). No date, time or place goes in, because with a
few dozen storm days the network could simply memorise them.

Every test window is later than every training window. Validation windows are
whole held-out days from the training period and pick the epoch, the
calibration and the notification threshold; the test set is only scored.

Writes OUT_DIR/storm.bin (weights), OUT_DIR/storm_check.bin (inputs and
expected outputs for the Kotlin unit test) and OUT_DIR/report.txt.
"""
import glob
import os
import struct
import sys

import numpy as np
import torch
import torch.nn as nn
import torch.nn.functional as F

CELLS, CELL_KM, FRAMES, FRAME_S = 48, 8.0, 6, 300
HALF = CELLS * CELL_KM / 2
REACH_KM = 30.0
BINS = 4
DEV = "cuda" if torch.cuda.is_available() else "cpu"
REC = np.dtype([("t", ">i8"), ("lat", ">f4"), ("lon", ">f4")])


def km_offsets(lat0, lon0, lat, lon):
    """Local flat projection; StormModel.kt uses the same constants."""
    return (lon - lon0) * 111.32 * np.cos(np.radians(lat0)), (lat - lat0) * 110.57


def samples(path, rng, per_time, step_s=300):
    """Natural sample: uniform spots in the region, kept if lightning is on the map."""
    a = np.fromfile(path, dtype=REC)
    if len(a) == 0:
        return None
    t = a["t"].astype(np.int64) / 1000.0
    order = np.argsort(t, kind="stable")
    t, lat, lon = t[order], a["lat"][order].astype(np.float64), a["lon"][order].astype(np.float64)
    # The window start comes from the file name; a quiet first hour must not shift it.
    start = np.datetime64(os.path.basename(path)[:-4].split("_")[1] + ":00").astype("datetime64[s]").astype(np.int64)
    X, Y, D, E = [], [], [], []
    for now in np.arange(start + 1800, start + 5 * 3600 - 3600 + 1, step_s):
        i0, i1, i2 = np.searchsorted(t, [now - 1800, now, now + 3600])
        if i1 == i0:
            continue
        got = 0
        for _ in range(per_time * 12):
            if got == per_time:
                break
            la, lo = rng.uniform(24, 50), rng.uniform(-125, -67)
            dx, dy = km_offsets(la, lo, lat[i0:i2], lon[i0:i2])
            n = i1 - i0
            on = (np.abs(dx[:n]) < HALF) & (np.abs(dy[:n]) < HALF)
            if not on.any():
                continue
            got += 1
            f = np.minimum((now - t[i0:i1][on]) // FRAME_S, FRAMES - 1).astype(int)
            cx = ((dx[:n][on] + HALF) // CELL_KM).astype(int)
            cy = ((dy[:n][on] + HALF) // CELL_KM).astype(int)
            g = np.zeros((FRAMES, CELLS, CELLS), np.int32)
            np.add.at(g, (f, cy, cx), 1)
            X.append(np.minimum(g, 255).astype(np.uint8))
            r = np.hypot(dx, dy)
            hit = r[n:] <= REACH_KM
            b = ((t[i1:i2][hit] - now) // 900).astype(int)
            y = np.zeros(BINS + 1, np.uint8)
            y[np.clip(b, 0, BINS - 1)] = 1
            y[BINS] = y[:BINS].any()
            Y.append(y)
            rn = r[:n]
            age = now - t[i0:i1]
            new, old = rn[(age <= 600) & (rn < 300)], rn[(age > 600) & (age <= 1200) & (rn < 300)]
            edge_new = np.percentile(new, 10) if len(new) >= 8 else np.nan
            edge_old = np.percentile(old, 10) if len(old) >= 8 else np.nan
            D.append([rn.min(), edge_new, edge_old, np.log1p(len(new)), np.log1p(len(old))])
            first = t[i1:i2][hit]
            E.append((first.min() - now) / 60 if len(first) else np.nan)
    if not X:
        return None
    return np.stack(X), np.stack(Y), np.array(D, np.float32), np.array(E, np.float32)


def load(paths, seed, per_time):
    rng = np.random.default_rng(seed)
    parts = [s for s in (samples(p, rng, per_time) for p in paths) if s is not None]
    return [np.concatenate(c) for c in zip(*parts)]


class Net(nn.Module):
    """Small enough to run in plain Kotlin in a few milliseconds."""

    def __init__(self):
        super().__init__()
        self.c1 = nn.Conv2d(FRAMES, 16, 3, stride=2, padding=1)
        self.c2 = nn.Conv2d(16, 24, 3, stride=2, padding=1)
        self.c3 = nn.Conv2d(24, 24, 3, stride=2, padding=1)
        self.f1 = nn.Linear(24 * 6 * 6, 32)
        self.f2 = nn.Linear(32, BINS + 1)
        self.drop = nn.Dropout(0.3)

    def forward(self, x):
        x = F.relu(self.c1(x))
        x = F.relu(self.c2(x))
        x = F.relu(self.c3(x))
        x = F.relu(self.f1(self.drop(x.flatten(1))))
        return self.f2(self.drop(x))


def prep(x):
    return torch.log1p(x.float())


def thin(x):
    """Randomly thin the flashes, so the network copes with ones the satellite missed."""
    keep = torch.rand(x.shape[0], 1, 1, 1, device=x.device) * 0.4 + 0.6
    return torch.binomial(x.float(), keep.expand_as(x).float())


def predict(net, X):
    net.eval()
    with torch.no_grad():
        return torch.cat([net(prep(torch.from_numpy(X[i:i + 4096]).to(DEV))) for i in range(0, len(X), 4096)]).cpu()


def auc(p, y):
    order = np.argsort(p, kind="stable")
    ranks = np.empty(len(p))
    ranks[order] = np.arange(1, len(p) + 1)
    # average ranks of ties
    _, inv, cnt = np.unique(p, return_inverse=True, return_counts=True)
    ranks = (np.bincount(inv, ranks) / cnt)[inv]
    pos = y.sum()
    return (ranks[y == 1].sum() - pos * (pos + 1) / 2) / (pos * (len(y) - pos))


def brier(p, y):
    return float(np.mean((p - y) ** 2))


def logistic(Xtr, ytr, Xte):
    """Baselines get the same data and a fitted, calibrated link."""
    mu, sd = Xtr.mean(0), Xtr.std(0) + 1e-6
    A = torch.tensor((Xtr - mu) / sd, dtype=torch.float64)
    B = torch.tensor((Xte - mu) / sd, dtype=torch.float64)
    A, B = (torch.cat([z, z ** 2, torch.ones(len(z), 1, dtype=z.dtype)], 1) for z in (A, B))
    y = torch.tensor(ytr, dtype=torch.float64)
    w = torch.zeros(A.shape[1], dtype=torch.float64, requires_grad=True)
    opt = torch.optim.LBFGS([w], max_iter=200, line_search_fn="strong_wolfe")

    def closure():
        opt.zero_grad()
        loss = F.binary_cross_entropy_with_logits(A @ w, y) + 1e-4 * (w ** 2).sum()
        loss.backward()
        return loss

    opt.step(closure)
    return torch.sigmoid(B @ w).detach().numpy()


def trend_features(D):
    """What the previous version used: leading edge now, and how fast it closes."""
    edge_new = np.where(np.isnan(D[:, 1]), D[:, 0], D[:, 1])
    edge_old = np.where(np.isnan(D[:, 2]), edge_new, D[:, 2])
    speed = (edge_old - edge_new) * 6
    return np.stack([D[:, 0], edge_new, np.clip(speed, -150, 150), D[:, 3], D[:, 4]], 1)


def main(data, out):
    torch.manual_seed(1)
    files = sorted(glob.glob(os.path.join(data, "train", "*.bin")))
    val_files = files[3::6]
    train_files = [f for f in files if f not in val_files]
    test_files = sorted(glob.glob(os.path.join(data, "test", "*.bin")))
    Xtr, Ytr, Dtr, _ = load(train_files, 1, 90)
    Xva, Yva, Dva, _ = load(val_files, 2, 60)
    Xte, Yte, Dte, Ete = load(test_files, 3, 60)
    lines = []

    def say(s=""):
        print(s, flush=True)
        lines.append(s)

    say(f"windows: {len(train_files)} train, {len(val_files)} validation, {len(test_files)} test (all later)")
    say(f"samples: {len(Xtr)} / {len(Xva)} / {len(Xte)}; reached within the hour: "
        f"{Ytr[:, -1].mean():.1%} / {Yva[:, -1].mean():.1%} / {Yte[:, -1].mean():.1%}")

    net = Net().to(DEV)
    say(f"parameters: {sum(p.numel() for p in net.parameters())}")
    opt = torch.optim.AdamW(net.parameters(), lr=2e-3, weight_decay=2e-2)
    epochs, bs = 30, 512
    sched = torch.optim.lr_scheduler.OneCycleLR(opt, 4e-3, total_steps=epochs * (len(Xtr) // bs))
    Xg, Yg = torch.from_numpy(Xtr), torch.from_numpy(Ytr).float().to(DEV)
    best, state = 9e9, None
    yv = torch.from_numpy(Yva).float()
    for ep in range(epochs):
        net.train()
        perm = torch.randperm(len(Xg))
        for i in range(len(Xg) // bs):
            idx = perm[i * bs:(i + 1) * bs]
            loss = F.binary_cross_entropy_with_logits(net(prep(thin(Xg[idx].to(DEV)))), Yg[idx.to(DEV)])
            opt.zero_grad()
            loss.backward()
            opt.step()
            sched.step()
        v = F.binary_cross_entropy_with_logits(predict(net, Xva), yv).item()
        if v < best:
            best, state = v, {k: t.detach().clone() for k, t in net.state_dict().items()}
        print(f"epoch {ep + 1}: train {loss.item():.4f} val {v:.4f}", flush=True)
    net.load_state_dict(state)

    # Temperature + offset per output, fitted on validation and folded into the last layer.
    lv = predict(net, Xva)
    a = torch.ones(BINS + 1, requires_grad=True)
    b = torch.zeros(BINS + 1, requires_grad=True)
    cal = torch.optim.LBFGS([a, b], max_iter=100, line_search_fn="strong_wolfe")

    def closure():
        cal.zero_grad()
        loss = F.binary_cross_entropy_with_logits(lv * a + b, yv)
        loss.backward()
        return loss

    cal.step(closure)
    with torch.no_grad():
        net.f2.weight.mul_(a.to(DEV)[:, None])
        net.f2.bias.mul_(a.to(DEV)).add_(b.to(DEV))
    pv = torch.sigmoid(predict(net, Xva)).numpy()
    pt = torch.sigmoid(predict(net, Xte)).numpy()

    say("\nTEST, chance of a flash within 30 km (AUC higher is better, Brier lower)")
    say(f"{'':14s}{'base rate':>10s}{'nearest only':>22s}{'old trend logic':>22s}{'this model':>22s}")
    names = ["0-15 min", "15-30 min", "30-45 min", "45-60 min", "within 1 h"]
    for k, name in enumerate(names):
        y = Yte[:, k]
        row = f"{name:14s}{y.mean():10.1%}"
        for p in (logistic(Dtr[:, :1], Ytr[:, k], Dte[:, :1]),
                  logistic(trend_features(Dtr), Ytr[:, k], trend_features(Dte)), pt[:, k]):
            row += f"   auc {auc(p, y):.3f} br {brier(p, y):.4f}"
        say(row)

    say("\nCalibration on test, 'within 1 h': forecast chance vs what happened")
    edges = [0, .02, .05, .1, .2, .3, .4, .5, .6, .7, .8, .9, 1.0001]
    for lo, hi in zip(edges, edges[1:]):
        m = (pt[:, -1] >= lo) & (pt[:, -1] < hi)
        if m.sum() >= 30:
            say(f"  {lo:4.0%}-{min(hi, 1):4.0%}: said {pt[m, -1].mean():5.1%}, happened {Yte[m, -1].mean():5.1%}  (n={m.sum()})")

    # Heads-up notification: only matters when the danger alert (30 km + 8 km margin) is not already on.
    far_v, far_t = Dva[:, 0] > 38, Dte[:, 0] > 38
    trend_v = logistic(trend_features(Dtr), Ytr[:, -1], trend_features(Dva))
    trend_t = logistic(trend_features(Dtr), Ytr[:, -1], trend_features(Dte))
    say("\nHeads-up when lightning is still more than 38 km away (threshold picked on validation)")
    chosen = None
    for want in (0.5, 0.6, 0.7):
        for label, v, t in (("old trend", trend_v, trend_t), ("model", pv[:, -1], pt[:, -1])):
            thr = next((c for c in np.arange(0.1, 0.96, 0.01)
                        if (far_v & (v >= c)).sum() > 20 and Yva[far_v & (v >= c), -1].mean() >= want), None)
            if thr is None:
                say(f"  aim {want:.0%} right, {label:9s}: never reaches that on validation")
                continue
            m = far_t & (t >= thr)
            hits = m & (Yte[:, -1] == 1)
            say(f"  aim {want:.0%} right, {label:9s}: threshold {thr:.2f}, right {Yte[m, -1].mean():.0%} of the time, "
                f"catches {hits.sum() / (far_t & (Yte[:, -1] == 1)).sum():.0%} of arrivals, "
                f"median lead {np.nanmedian(Ete[hits]):.0f} min")
            if label == "model" and want == 0.6:
                chosen = thr
    say(f"\nnotification threshold: {chosen}")

    os.makedirs(out, exist_ok=True)
    layers = [net.c1, net.c2, net.c3, net.f1, net.f2]
    with open(os.path.join(out, "storm.bin"), "wb") as f:
        f.write(b"LWM1")
        for l in layers:
            for p in (l.weight, l.bias):
                arr = p.detach().cpu().numpy().astype(">f4").ravel()
                f.write(struct.pack(">i", len(arr)))
                f.write(arr.tobytes())
    # A spread of cases for checking the Kotlin port against PyTorch.
    pick = np.argsort(pt[:, -1])[np.linspace(0, len(pt) - 1, 12).astype(int)]
    with open(os.path.join(out, "storm_check.bin"), "wb") as f:
        f.write(struct.pack(">i", len(pick)))
        for i in pick:
            f.write(Xte[i].tobytes())
            f.write(pt[i].astype(">f4").tobytes())
    with open(os.path.join(out, "report.txt"), "w") as f:
        f.write("\n".join(lines) + "\n")


if __name__ == "__main__":
    if len(sys.argv) != 3:
        sys.exit(__doc__)
    main(sys.argv[1], sys.argv[2])
