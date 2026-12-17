#!/usr/bin/env python3
"""Replay test storms past fixed spots, the way the app experiences them.

    replay.py DATA_DIR MODEL_DIR [val|test]|test]

Snapshot scores in train.py ask "was this one forecast right?". This asks
what a user sees: of the storms that reached them, how many came with a
heads-up first, how early, and how many heads-ups were followed by nothing.
Spots are checked every 5 minutes; the heads-up repeats at most every 45
minutes and is not sent once the danger alert is on, as in AlertLogic.
"""
import glob
import os
import sys

import numpy as np
import torch

from train import CELL_KM, CELLS, FRAME_S, FRAMES, HALF, REC, DEV, Net, km_offsets, prep, split

ALERT_KM = 38.0  # 30 km danger radius plus the 8 km position margin


def load_net(path):
    net, raw = Net().to(DEV), open(os.path.join(path, "storm.bin"), "rb").read()
    pos = 4
    with torch.no_grad():
        for l in (net.c1, net.c2, net.c3, net.f1, net.f2):
            for p in (l.weight, l.bias):
                n = int.from_bytes(raw[pos:pos + 4], "big")
                p.copy_(torch.from_numpy(np.frombuffer(raw, ">f4", n, pos + 4).astype(np.float32)).view_as(p))
                pos += 4 + 4 * n
    return net.eval()


def main(data, model, which="test", spots=250):
    net = load_net(model)
    rng = np.random.default_rng(9)
    tracks = []
    for path in split(data)[1] if which == "val" else sorted(glob.glob(os.path.join(data, "test", "*.bin"))):
        a = np.fromfile(path, dtype=REC)
        if len(a) == 0:
            continue
        t = a["t"].astype(np.int64) / 1000.0
        o = np.argsort(t, kind="stable")
        t, lat, lon = t[o], a["lat"][o].astype(float), a["lon"][o].astype(float)
        start = np.datetime64(os.path.basename(path)[:-4].split("_")[1] + ":00").astype("datetime64[s]").astype(np.int64)
        nows = np.arange(start + 1800, start + 4 * 3600 + 1, 300)
        for _ in range(spots):
            la, lo = rng.uniform(24, 50), rng.uniform(-125, -67)
            dx, dy = km_offsets(la, lo, lat, lon)
            on = (np.abs(dx) < HALF) & (np.abs(dy) < HALF)
            if not on.any():
                continue
            tt, dx, dy = t[on], dx[on], dy[on]
            r = np.hypot(dx, dy)
            grids = np.zeros((len(nows), FRAMES, CELLS, CELLS), np.float32)
            for k, now in enumerate(nows):
                i0, i1 = np.searchsorted(tt, [now - 1800, now])
                f = np.minimum((now - tt[i0:i1]) // FRAME_S, FRAMES - 1).astype(int)
                np.add.at(grids[k], (f, ((dy[i0:i1] + HALF) // CELL_KM).astype(int),
                                     ((dx[i0:i1] + HALF) // CELL_KM).astype(int)), 1)
            with torch.no_grad():
                p = torch.sigmoid(net(prep(torch.from_numpy(np.minimum(grids, 255)).to(DEV))))[:, -1].cpu().numpy()
            p[grids.sum((1, 2, 3)) == 0] = 0
            tracks.append((nows, p, tt[r <= ALERT_KM], tt[r <= 30.0]))
    print(f"{len(tracks)} spots with lightning on the map")
    for thr in (0.2, 0.25, 0.3, 0.35, 0.4, 0.5, 0.6):
        fired = right = near = arrivals = warned = 0
        leads = []
        for nows, p, close, reach in tracks:
            sent = []
            for now, q in zip(nows, p):
                danger = ((close <= now) & (close > now - 1800)).any()
                if q >= thr and not danger and (not sent or now - sent[-1] >= 2700):
                    sent.append(now)
                    fired += 1
                    right += ((reach > now) & (reach <= now + 3600)).any()
                    near += ((close > now) & (close <= now + 3600)).any()
            # An arrival: the danger alert turning on after 30 quiet minutes.
            prev = nows[0] - 1800
            for c in close[(close > nows[0] - 1800)]:
                if c - prev > 1800 and nows[0] + 3600 <= c <= nows[-1]:
                    arrivals += 1
                    early = [c - s for s in sent if 0 < c - s <= 5400]
                    if early:
                        warned += 1
                        leads.append(max(early) / 60)
                prev = c
        print(f"heads-up at {thr:.0%}: {fired} sent, {right / max(fired, 1):.0%} had lightning within 30 km in the hour "
              f"({near / max(fired, 1):.0%} set off the danger alert); {warned / max(arrivals, 1):.0%} of {arrivals} "
              f"arrivals were announced, median {np.median(leads) if leads else 0:.0f} min ahead")


if __name__ == "__main__":
    if len(sys.argv) < 3:
        sys.exit(__doc__)
    main(*sys.argv[1:4])
