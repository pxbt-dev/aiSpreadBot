#!/usr/bin/env python3
"""Is a backtest win real, or noise / the luckiest of many tries?

Standard library only. Formulas follow the MIT-licensed quant-trading-math reference
(https://github.com/51bodila/quant-trading-math, levels 2 and 10); the bot's Java port is
src/main/java/com/bot/spreadengine/service/SignificanceMath.java.

  t       = SR * sqrt(n), SR = mean / sd of per-trade returns
  Bonferroni / Holm: with k tests, the best one needs p < alpha / k
  PSR z   = (SR - SR*) * sqrt(n - 1) / sqrt(1 - skew*SR + (kurt - 1)/4 * SR^2)
            (corrects t for skew and fat tails: buying favourites is strongly negatively skewed)
  SR0     = sd_SR * [(1 - g) * Phi^-1(1 - 1/N) + g * Phi^-1(1 - 1/(N e))]  expected max Sharpe of
            N worthless tries; Deflated Sharpe = PSR against SR0

Usage:
  significance.py trades FILE.csv --col edge_per_share [--trials N]
  significance.py kronos predictions-lookback512.csv
"""
import argparse, csv, math, statistics, sys

_N = statistics.NormalDist()
EULER_GAMMA = 0.5772156649015329


def moments(x):
    n = len(x)
    mean = sum(x) / n
    m2 = sum((v - mean) ** 2 for v in x) / n
    m3 = sum((v - mean) ** 3 for v in x) / n
    m4 = sum((v - mean) ** 4 for v in x) / n
    sd = math.sqrt(m2 * n / (n - 1)) if n > 1 else 0.0
    skew = m3 / m2 ** 1.5 if m2 > 0 else 0.0
    kurt = m4 / m2 ** 2 if m2 > 0 else 3.0
    return n, mean, sd, skew, kurt


def sharpe(x):
    n, mean, sd, *_ = moments(x)
    return mean / sd if sd > 0 else float("nan")


def t_stat(x):
    return sharpe(x) * math.sqrt(len(x))


def p_one_sided(z):
    return 1.0 - _N.cdf(z)


def bonferroni_t(alpha, k):
    return _N.inv_cdf(1.0 - alpha / max(1, k))


def holm(pvals):
    """Holm step-down adjusted p-values (same order as input)."""
    k = len(pvals)
    order = sorted(range(k), key=lambda i: pvals[i])
    adj, running = [0.0] * k, 0.0
    for rank, i in enumerate(order):
        running = max(running, min(1.0, (k - rank) * pvals[i]))
        adj[i] = running
    return adj


def psr_z(x, sr_benchmark=0.0):
    n, mean, sd, skew, kurt = moments(x)
    if n < 2 or sd == 0:
        return float("nan")
    sr = mean / sd
    var = 1.0 - skew * sr + (kurt - 1.0) / 4.0 * sr * sr
    return (sr - sr_benchmark) * math.sqrt(n - 1) / math.sqrt(var) if var > 0 else float("nan")


def psr(x, sr_benchmark=0.0):
    z = psr_z(x, sr_benchmark)
    return float("nan") if math.isnan(z) else _N.cdf(z)


def expected_max_sharpe(n_trials, sr_std):
    if n_trials <= 1:
        return 0.0
    a = _N.inv_cdf(1.0 - 1.0 / n_trials)
    b = _N.inv_cdf(1.0 - 1.0 / (n_trials * math.e))
    return sr_std * ((1.0 - EULER_GAMMA) * a + EULER_GAMMA * b)


def deflated_sharpe(x, n_trials, sr_std=None):
    """PSR against the expected best of n_trials. sr_std defaults to the null sd of SR, 1/sqrt(n-1)."""
    if sr_std is None:
        sr_std = 1.0 / math.sqrt(len(x) - 1)
    return psr(x, expected_max_sharpe(n_trials, sr_std))


def report(name, x, n_trials=1, alpha=0.05):
    n, mean, sd, skew, kurt = moments(x)
    t = t_stat(x)
    line = (f"{name}: n={n} mean={mean:+.4f} sd={sd:.4f} skew={skew:+.2f} kurt={kurt:.1f}  "
            f"t={t:+.2f} p={p_one_sided(t):.3g}  PSR(>0)={psr(x):.3f}")
    if n_trials > 1:
        line += (f"  | {n_trials} trials: need t>={bonferroni_t(alpha, n_trials):.2f}, "
                 f"DSR={deflated_sharpe(x, n_trials):.3f}")
    return line


def verdict(x, n_trials=1, alpha=0.05):
    z = psr_z(x)
    need = bonferroni_t(alpha, n_trials)
    if math.isnan(z):
        return "n/a"
    return "SIGNIFICANT" if min(z, t_stat(x)) >= need else "not significant"


# ─── CLI ────────────────────────────────────────────────────────────────────

def cmd_trades(a):
    with open(a.file, newline="") as f:
        x = [float(r[a.col]) for r in csv.DictReader(f) if r.get(a.col) not in (None, "")]
    print(report(a.file, x, a.trials, a.alpha), "→", verdict(x, a.trials, a.alpha))


def cmd_kronos(a):
    """Trade Kronos against N(d2): treat N(d2) as the price, buy the side Kronos prefers when the
    gap beats a buffer, hold to settlement. P&L per $1 share = y - p (Up) or p - y (Down).
    Every checkpoint x buffer is one trial; the best-looking one is then deflated."""
    rows = list(csv.DictReader(open(a.file, newline="")))
    groups = {}
    for r in rows:
        groups.setdefault((int(r["period"]), int(r["left"])), []).append(r)
    buffers = [0.0, 0.02, 0.05, 0.10]
    results = []
    for key in sorted(groups):
        for buf in buffers:
            pnl = []
            for r in groups[key]:
                p, y = float(r["p_nd2"]), int(r["y"])
                pk = (int(r["k_up"]) + 0.5) / (int(r["n"]) + 1)
                if pk > p + buf:
                    pnl.append(y - p)
                elif pk < p - buf:
                    pnl.append(p - y)
            if len(pnl) >= 30:
                results.append((key, buf, pnl))
    k = len(results)
    pvals = [p_one_sided(t_stat(x)) for *_, x in results]
    adj = holm(pvals)
    print(f"Kronos-vs-N(d2) trading test: {k} variants (checkpoint x buffer), family alpha {a.alpha}")
    print(f"  Bonferroni bar for the best variant: t >= {bonferroni_t(a.alpha, k):.2f}")
    for ((per, left), buf, x), p_raw, p_adj in zip(results, pvals, adj):
        print(f"  {per:>2}m, {left:>2} min left, buffer {buf:.2f}: n={len(x):5d} mean={sum(x)/len(x):+.4f} "
              f"t={t_stat(x):+6.2f} p={p_raw:.3g} Holm p={p_adj:.3g} PSR={psr(x):.3f}")
    best = max(results, key=lambda r: t_stat(r[2]))
    (per, left), buf, x = best
    print(f"  best: {per}m/{left} left/buffer {buf:.2f} t={t_stat(x):+.2f}, "
          f"DSR over {k} trials = {deflated_sharpe(x, k):.3f} → {verdict(x, k, a.alpha)}")


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = ap.add_subparsers(dest="cmd", required=True)
    t = sub.add_parser("trades", help="per-trade return column of a CSV")
    t.add_argument("file"); t.add_argument("--col", default="edge_per_share")
    t.add_argument("--trials", type=int, default=1, help="variants tried (cities x offsets x ...)")
    t.add_argument("--alpha", type=float, default=0.05)
    t.set_defaults(fn=cmd_trades)
    k = sub.add_parser("kronos", help="Kronos-vs-N(d2) trading test on predictions CSV")
    k.add_argument("file"); k.add_argument("--alpha", type=float, default=0.05)
    k.set_defaults(fn=cmd_kronos)
    a = ap.parse_args()
    a.fn(a)


if __name__ == "__main__":
    sys.exit(main())
