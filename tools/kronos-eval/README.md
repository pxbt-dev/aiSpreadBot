# Kronos vs N(d2) offline test

Offline check of whether [Kronos](https://github.com/shiyu-coder/Kronos)-mini gives a better
P(Up) than the bot's N(d2) fair price for the Polymarket BTC Up/Down 5m and 15m windows.
Nothing here is used by the bot.

**Result (Dec 2026):** Kronos-mini was worse than N(d2) at every checkpoint (Brier and log loss,
p < 1e-6 everywhere) and added no significant information when stacked on top of N(d2).
See `results-lookback512.txt` (6,000 5m + 3,000 15m windows, Sep 1 to Dec 4 2026) and
`results-lookback128.txt` (robustness run, 2,000 + 1,000 windows).

## Setup

- Bars: Binance BTCUSDT 1m from the public archive (data.binance.vision, also reachable as
  `https://s3-ap-northeast-1.amazonaws.com/data.binance.vision/data/spot/...`). Unzip the CSVs into one folder.
- Kronos code: `model/` from the Kronos repo (needs torch, einops, safetensors, huggingface_hub, tqdm).
- Weights: `NeoQuasar/Kronos-mini` and `NeoQuasar/Kronos-Tokenizer-2k` safetensors, laid out as
  `WEIGHTS/mini/model.safetensors` and `WEIGHTS/tok/model.safetensors`.

```
python kronos_eval.py --kronos-src KRONOS_REPO --weights WEIGHTS --bars BARS --out OUT \
    --n5 6000 --n15 3000 --samples 100 --lookback 512
python analyze.py OUT/predictions.csv
```

`kronos_fast.py` is a KV-cached version of Kronos's sampler (same outputs as the original under
greedy decoding, about 100x faster) that returns every sampled path instead of their mean.

## Method

- Label: Up if OHLC/4 of the window's last 1m bar (proxy for Chainlink's 60s TWAP) >= open of the
  window's first bar. Ties are Up.
- N(d2): same as `FairPriceModel.probUpTwap` (60s TWAP), sigma from the last 30 one-minute returns, floor 0.15.
- Kronos: 100 sampled paths per decision (T=1, top_p=0.9); P(Up) = share of paths whose last bar's OHLC/4 >= K.
- Checkpoints: 5m windows at 5, 2 and 1 min left; 15m windows at 15, 5 and 2 min left.
- Tests: paired t-test on per-window Brier/log loss; stacking = logistic on logit(N(d2)) and
  logit(Kronos) with 5 time-ordered CV folds vs N(d2) alone.
