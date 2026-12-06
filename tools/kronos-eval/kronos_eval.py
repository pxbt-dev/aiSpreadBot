"""Offline test: Kronos-mini vs N(d2) for Polymarket BTC Up/Down 5m/15m windows.

Usage: python kronos_eval.py --kronos-src DIR --weights DIR --bars DIR --out DIR [--n5 N --n15 N --samples S]

Label: window resolves Up if the settlement proxy (OHLC/4 of the window's last 1-minute bar,
standing in for Chainlink's 60s TWAP) >= K (open of the window's first bar). Ties count as Up.
"""
import argparse, glob, json, math, os, sys, time
import numpy as np
import pandas as pd
import torch
from safetensors.torch import load_file

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import kronos_fast

MIN_PER_YEAR = 525_600.0
TOK_CFG = dict(d_in=6, d_model=256, n_heads=4, ff_dim=512, n_enc_layers=4, n_dec_layers=4,
               ffn_dropout_p=0.0, attn_dropout_p=0.0, resid_dropout_p=0.0, s1_bits=10, s2_bits=10,
               beta=0.05, gamma0=1.0, gamma=1.1, zeta=0.05, group_size=5)
MODEL_CFG = dict(s1_bits=10, s2_bits=10, n_layers=4, d_model=256, n_heads=4, ff_dim=512,
                 ffn_dropout_p=0.2, attn_dropout_p=0.0, resid_dropout_p=0.2, token_dropout_p=0.0, learn_te=True)


def load_bars(bars_dir):
    cols = ["ot", "open", "high", "low", "close", "volume", "ct", "amount", "n", "tbv", "tbq", "ign"]
    dfs = [pd.read_csv(f, header=None, names=cols) for f in sorted(glob.glob(os.path.join(bars_dir, "*.csv")))]
    df = pd.concat(dfs).drop_duplicates("ot").sort_values("ot")
    unit = "us" if df["ot"].iloc[-1] > 1e14 else "ms"
    # older monthly files may be in ms, newer in us
    ot = df["ot"].astype("int64")
    ot = np.where(ot > 1e14, ot // 1000, ot)
    df["ts"] = pd.to_datetime(ot, unit="ms", utc=True)
    df = df.set_index("ts")[["open", "high", "low", "close", "volume", "amount"]].astype("float64")
    full = pd.date_range(df.index[0], df.index[-1], freq="1min")
    missing = len(full) - len(df)
    df = df.reindex(full)
    df[["open", "high", "low", "close"]] = df[["open", "high", "low", "close"]].ffill()
    df[["volume", "amount"]] = df[["volume", "amount"]].fillna(0.0)
    return df, missing


def load_kronos(src, wdir):
    sys.path.insert(0, src)
    from model.kronos import Kronos, KronosTokenizer
    tok = KronosTokenizer(**TOK_CFG)
    tok.load_state_dict(load_file(os.path.join(wdir, "tok", "model.safetensors")), strict=True)
    mdl = Kronos(**MODEL_CFG)
    mdl.load_state_dict(load_file(os.path.join(wdir, "mini", "model.safetensors")), strict=True)
    return tok.eval(), mdl.eval()


def time_feats(idx):
    return np.stack([idx.minute, idx.hour, idx.day_of_week, idx.day, idx.month], axis=1).astype(np.float32)


@torch.no_grad()
def kronos_paths(tok, mdl, x, xs, ys, pred_len, samples, T=1.0, top_p=0.9, clip=5):
    """Like model.kronos.auto_regressive_inference but returns every sampled path, not the mean.
    x: (B, L, 6) normalised; xs: (B, L, 5); ys: (B, pred_len, 5). Returns (B, S, pred_len, 6)."""
    from model.kronos import sample_from_logits
    B, L, _ = x.shape
    x = torch.clip(torch.from_numpy(x), -clip, clip)
    x = x.repeat_interleave(samples, 0)
    xs = torch.from_numpy(xs).repeat_interleave(samples, 0)
    ys = torch.from_numpy(ys).repeat_interleave(samples, 0)
    pre, post = tok.encode(x, half=True)
    stamp = torch.cat([xs, ys], 1)
    for i in range(pred_len):
        cur = L + i
        s1_logits, ctx = mdl.decode_s1(pre, post, stamp[:, :cur])
        sp = sample_from_logits(s1_logits[:, -1, :], temperature=T, top_k=0, top_p=top_p, sample_logits=True)
        s2_logits = mdl.decode_s2(ctx, sp)
        sq = sample_from_logits(s2_logits[:, -1, :], temperature=T, top_k=0, top_p=top_p, sample_logits=True)
        pre = torch.cat([pre, sp], 1)
        post = torch.cat([post, sq], 1)
    z = tok.decode([pre, post], half=True)[:, -pred_len:, :]
    return z.reshape(B, samples, pred_len, 6).numpy()


def ndtr(x):
    return 0.5 * (1.0 + np.vectorize(math.erf)(np.asarray(x) / math.sqrt(2.0)))


def prob_up_twap(S, K, sigma, sec_left, w=60.0):
    """Same as FairPriceModel.probUpTwap for secondsLeft >= w (all eval points here)."""
    tau = (sec_left - 2.0 * w / 3.0) / (MIN_PER_YEAR * 60.0)
    d2 = (np.log(S / K) - 0.5 * sigma ** 2 * tau) / (sigma * np.sqrt(tau))
    return ndtr(d2)


def run(args):
    torch.set_num_threads(args.threads)
    torch.manual_seed(0)
    rng = np.random.default_rng(0)
    df, missing = load_bars(args.bars)
    print(f"bars {df.index[0]} .. {df.index[-1]} n={len(df)} missing_filled={missing}", flush=True)
    tok, mdl = load_kronos(args.kronos_src, args.weights)
    arr = df[["open", "high", "low", "close", "volume", "amount"]].to_numpy(np.float64)
    tf = time_feats(df.index)
    pos = {t: i for i, t in enumerate(df.index)}
    start_eval = df.index[0] + pd.Timedelta(days=args.warmup_days)
    rows = []
    for period, n_win, lefts in [(5, args.n5, [5, 2, 1]), (15, args.n15, [15, 5, 2])]:
        starts = [t for t in df.index[df.index >= start_eval] if t.minute % period == 0]
        starts = [t for t in starts if pos[t] + period <= len(df)]
        pick = sorted(rng.choice(len(starts), size=min(n_win, len(starts)), replace=False))
        starts = [starts[i] for i in pick]
        for left in lefts:
            elapsed = period - left
            t0 = time.time()
            for b in range(0, len(starts), args.batch):
                chunk = starts[b:b + args.batch]
                X, XS, YS, meta = [], [], [], []
                for ws in chunk:
                    i0 = pos[ws]
                    now = i0 + elapsed                       # index of first bar not yet seen
                    ctx = arr[now - args.lookback:now]
                    mu, sd = ctx.mean(0), ctx.std(0)
                    X.append(((ctx - mu) / (sd + 1e-5)).astype(np.float32))
                    XS.append(tf[now - args.lookback:now]); YS.append(tf[now:i0 + period])
                    K = arr[i0, 0]
                    last = arr[i0 + period - 1]
                    settle = last[:4].mean()
                    S = arr[now - 1, 3]
                    r = np.diff(np.log(arr[now - 31:now, 3]))
                    sigma = max(math.sqrt((r ** 2).mean() * MIN_PER_YEAR), args.vol_floor)
                    meta.append((ws, K, S, sigma, settle, mu, sd))
                paths = kronos_fast.sample_paths(tok, mdl, np.stack(X), np.stack(XS), np.stack(YS), left, args.samples)
                for j, (ws, K, S, sigma, settle, mu, sd) in enumerate(meta):
                    p = paths[j] * (sd + 1e-5) + mu              # (S, left, 6)
                    path_settle = p[:, -1, :4].mean(1)
                    k_up = int((path_settle >= K).sum())
                    rows.append(dict(period=period, left=left, start=ws.isoformat(), K=K, S=S, sigma=sigma,
                                     y=int(settle >= K), p_nd2=float(prob_up_twap(S, K, sigma, left * 60.0)),
                                     k_up=k_up, n=args.samples,
                                     kronos_mean_settle=float(path_settle.mean())))
            dt = time.time() - t0
            print(f"{period}m left={left}: {len(starts)} windows in {dt:.0f}s", flush=True)
            pd.DataFrame(rows).to_csv(os.path.join(args.out, "predictions.csv"), index=False)
    return pd.DataFrame(rows)


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("--kronos-src", required=True)
    ap.add_argument("--weights", required=True)
    ap.add_argument("--bars", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--n5", type=int, default=2000)
    ap.add_argument("--n15", type=int, default=1000)
    ap.add_argument("--samples", type=int, default=64)
    ap.add_argument("--lookback", type=int, default=512)
    ap.add_argument("--batch", type=int, default=8)
    ap.add_argument("--threads", type=int, default=4)
    ap.add_argument("--warmup-days", type=int, default=31)
    ap.add_argument("--vol-floor", type=float, default=0.15)
    a = ap.parse_args()
    os.makedirs(a.out, exist_ok=True)
    run(a)
