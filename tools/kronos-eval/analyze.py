"""Score predictions.csv from kronos_eval.py. Usage: python analyze.py predictions.csv > report.txt"""
import sys
import numpy as np
import pandas as pd
from scipy import stats, optimize

EPS = 1e-4


def ll(p, y):
    p = np.clip(p, EPS, 1 - EPS)
    return -(y * np.log(p) + (1 - y) * np.log(1 - p))


def auc(p, y):
    r = stats.rankdata(p)
    n1 = y.sum(); n0 = len(y) - n1
    return (r[y == 1].sum() - n1 * (n1 + 1) / 2) / (n1 * n0)


def ece(p, y, bins=10):
    idx = np.minimum((p * bins).astype(int), bins - 1)
    return sum(abs(p[idx == b].mean() - y[idx == b].mean()) * (idx == b).mean() for b in range(bins) if (idx == b).any())


def paired(a, b):
    d = a - b
    t = d.mean() / (d.std(ddof=1) / np.sqrt(len(d)))
    return d.mean(), d.std(ddof=1) / np.sqrt(len(d)), 2 * stats.t.sf(abs(t), len(d) - 1)


def logit(p):
    p = np.clip(p, EPS, 1 - EPS)
    return np.log(p / (1 - p))


def fit_logistic(X, y):
    X1 = np.column_stack([np.ones(len(X)), X])
    f = lambda w: ll(1 / (1 + np.exp(-X1 @ w)), y).mean()
    return optimize.minimize(f, np.zeros(X1.shape[1]), method="BFGS").x


def cv_logloss(X, y, folds=5):
    out = np.empty(len(y))
    for k, te in enumerate(np.array_split(np.arange(len(y)), folds)):  # time-ordered blocks
        tr = np.setdiff1d(np.arange(len(y)), te)
        w = fit_logistic(X[tr], y[tr])
        out[te] = 1 / (1 + np.exp(-np.column_stack([np.ones(len(te)), X[te]]) @ w))
    return out


def main(path):
    df = pd.read_csv(path).sort_values("start")
    df["p_kr"] = (df.k_up + 0.5) / (df.n + 1)
    for (period, left), g in df.groupby(["period", "left"], sort=False):
        y = g.y.to_numpy(); pn = g.p_nd2.to_numpy(); pk = g.p_kr.to_numpy()
        print(f"\n=== {period}-minute windows, {left} min left: n={len(g)}, Up rate={y.mean():.3f} ===")
        for name, p in [("coin flip 0.5", np.full(len(y), 0.5)), ("N(d2)", pn), ("Kronos-mini", pk)]:
            print(f"  {name:14s} Brier {((p - y) ** 2).mean():.4f}  logloss {ll(p, y).mean():.4f}  AUC {auc(p, y):.3f}  ECE {ece(p, y):.3f}")
        m, se, pv = paired((pk - y) ** 2, (pn - y) ** 2)
        print(f"  Brier Kronos-N(d2): {m:+.4f} ± {se:.4f} (p={pv:.3g})  [negative = Kronos better]")
        m, se, pv = paired(ll(pk, y), ll(pn, y))
        print(f"  LogLoss Kronos-N(d2): {m:+.4f} ± {se:.4f} (p={pv:.3g})")
        # does Kronos add information on top of N(d2)? out-of-sample stacking
        base = cv_logloss(logit(pn)[:, None], y)
        both = cv_logloss(np.column_stack([logit(pn), logit(pk)]), y)
        m, se, pv = paired(ll(both, y), ll(base, y))
        w = fit_logistic(np.column_stack([logit(pn), logit(pk)]), y)
        print(f"  CV logloss recalibrated N(d2) {ll(base, y).mean():.4f} vs N(d2)+Kronos {ll(both, y).mean():.4f}: diff {m:+.4f} ± {se:.4f} (p={pv:.3g}); weights nd2={w[1]:.2f} kronos={w[2]:.2f}")
        bins = np.linspace(0, 1, 6)
        for name, p in [("N(d2)", pn), ("Kronos", pk)]:
            cells = []
            for lo, hi in zip(bins[:-1], bins[1:]):
                s = (p >= lo) & (p < hi if hi < 1 else p <= hi)
                if s.sum():
                    cells.append(f"[{lo:.1f},{hi:.1f}) n={s.sum()} pred={p[s].mean():.2f} obs={y[s].mean():.2f}")
            print(f"  calibration {name}: " + "; ".join(cells))


if __name__ == "__main__":
    main(sys.argv[1])
