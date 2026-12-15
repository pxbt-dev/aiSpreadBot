#!/usr/bin/env python3
"""Backtest: in daily "Highest temperature in <city>" Polymarket events,
buy the highest-priced bucket shortly after the event opens and hold to resolution.

Data: Gamma (event + markets + resolution + fee schedule) and CLOB prices-history
(trade/mid price series). Price history has no order book, so the entry ask is
approximated as price + HALF_SPREAD. Taker fee per share = rate * p * (1 - p),
with rate read from each event's feeSchedule.

Usage:
  python favorite_at_open.py --cities wellington london seoul --start 2026-09-01 --end 2026-12-04
Options: --offset-min N   use the price N minutes after the first print (default 60)
         --half-spread X  added to the history price to approximate the ask (default 0.01)
         --trials N       variants tried so far (offsets, spreads, rules...); the significance check
                          multiplies this by the number of cities (default 1)
Writes trades_<city>.csv and prints a summary per city, with a significance check (t, skew-adjusted
PSR, Holm across cities, Deflated Sharpe over all trials) from ../significance/significance.py.
"""
import argparse, csv, datetime as dt, json, math, os, sys, time, urllib.parse, urllib.request

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "significance"))
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))  # significance.py copied alongside
import significance as sig  # noqa: E402

GAMMA = "https://gamma-api.polymarket.com"
CLOB = "https://clob.polymarket.com"


def get(url, params=None, tries=4):
    if params:
        url += "?" + urllib.parse.urlencode(params)
    for i in range(tries):
        try:
            req = urllib.request.Request(url, headers={"User-Agent": "backtest-script"})
            with urllib.request.urlopen(req, timeout=30) as r:
                return json.load(r)
        except Exception as e:  # noqa: BLE001
            if i == tries - 1:
                raise
            time.sleep(1.5 * (i + 1))


def slug_for(city, d):
    return f"highest-temperature-in-{city}-on-{d.strftime('%B').lower()}-{d.day}-{d.year}"


def as_list(v):
    return json.loads(v) if isinstance(v, str) else (v or [])


def price_at(token, start_ts, offset_min):
    """Price `offset_min` minutes after the first print (last print at or before that time)."""
    h = get(f"{CLOB}/prices-history", {"market": token, "startTs": start_ts,
                                       "endTs": start_ts + 6 * 3600, "fidelity": 1}).get("history", [])
    if not h:
        return None
    t0 = h[0]["t"]
    cut = t0 + offset_min * 60
    p = h[0]["p"]
    for pt in h:
        if pt["t"] <= cut:
            p = pt["p"]
        else:
            break
    return p


def run_event(city, d, offset_min, half_spread):
    evs = get(f"{GAMMA}/events", {"slug": slug_for(city, d)})
    if not evs:
        return None
    ev = evs[0]
    if not ev.get("closed"):
        return None
    fee = ev.get("feeSchedule") or {}
    if isinstance(fee, str):
        fee = json.loads(fee)
    rate = float(fee.get("rate", 0) or 0)
    start = ev.get("startDate") or ev.get("createdAt")
    start_ts = int(dt.datetime.fromisoformat(start.replace("Z", "+00:00")).timestamp()) - 600
    rows = []
    for m in ev.get("markets", []):
        toks = as_list(m.get("clobTokenIds"))
        outs = [float(x) for x in as_list(m.get("outcomePrices"))]
        if not toks or not outs:
            continue
        p = price_at(toks[0], start_ts, offset_min)
        rows.append({"bucket": m.get("groupItemTitle") or m.get("question"),
                     "p_open": p, "won": 1 if outs[0] > 0.5 else 0})
    priced = [r for r in rows if r["p_open"] is not None]
    if not priced or sum(r["won"] for r in rows) != 1:
        return None
    fav = max(priced, key=lambda r: r["p_open"])
    ask = min(0.999, fav["p_open"] + half_spread)
    fee_ps = rate * ask * (1 - ask)
    edge = fav["won"] - ask - fee_ps            # $ per share
    return {"city": city, "date": d.isoformat(), "fav_bucket": fav["bucket"],
            "p_open": fav["p_open"], "ask": round(ask, 4), "fee": round(fee_ps, 5),
            "won": fav["won"], "edge_per_share": round(edge, 5),
            "return_per_$": round(edge / (ask + fee_ps), 5),
            "winner": next(r["bucket"] for r in rows if r["won"]),
            "n_buckets": len(rows), "fee_rate": rate}


def summary(city, trades, n_trials):
    n = len(trades)
    if n == 0:
        print(f"{city}: no resolved events found"); return None
    e = [t["edge_per_share"] for t in trades]
    wr = sum(t_["won"] for t_ in trades) / n
    avg_ask = sum(t_["ask"] for t_ in trades) / n
    pnl = sum(t_["return_per_$"] for t_ in trades)
    print(f"{city:>14}: n={n:3d}  win={wr:5.1%}  avg_ask={avg_ask:.3f}  P&L staking $1 each={pnl:+.2f}")
    if n < 3:
        return None
    r = [t_["return_per_$"] for t_ in trades]
    print("                " + sig.report("edge/share", e, n_trials))
    print("                " + sig.report("return/$  ", r, n_trials) + " → " + sig.verdict(r, n_trials))
    return sig.p_one_sided(sig.t_stat(r))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--cities", nargs="+", default=["wellington"])
    ap.add_argument("--start", default="2026-09-01")
    ap.add_argument("--end", default=(dt.date.today() - dt.timedelta(days=1)).isoformat())
    ap.add_argument("--offset-min", type=int, default=60)
    ap.add_argument("--half-spread", type=float, default=0.01)
    ap.add_argument("--trials", type=int, default=1)
    a = ap.parse_args()
    n_trials = a.trials * len(a.cities)
    pvals = {}
    d0, d1 = dt.date.fromisoformat(a.start), dt.date.fromisoformat(a.end)
    for city in a.cities:
        trades, d = [], d0
        while d <= d1:
            try:
                r = run_event(city, d, a.offset_min, a.half_spread)
                if r:
                    trades.append(r)
            except Exception as e:  # noqa: BLE001
                print(f"  {city} {d}: {e}", file=sys.stderr)
            d += dt.timedelta(days=1)
        if trades:
            with open(f"trades_{city}.csv", "w", newline="") as f:
                w = csv.DictWriter(f, fieldnames=list(trades[0]))
                w.writeheader(); w.writerows(trades)
        p = summary(city, trades, n_trials)
        if p is not None:
            pvals[city] = p
    if len(pvals) > 1:
        adj = sig.holm(list(pvals.values()))
        print("Holm-adjusted p (return/$ > 0) across cities: " +
              ", ".join(f"{c}={q:.3g}" for c, q in zip(pvals, adj)))


if __name__ == "__main__":
    main()
