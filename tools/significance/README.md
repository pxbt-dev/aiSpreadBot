# Significance checks for backtests

`significance.py` (standard library only) answers "is this win real, or noise / the luckiest of many
tries?" Formulas follow the MIT-licensed [quant-trading-math](https://github.com/51bodila/quant-trading-math)
reference; the bot's live gate uses the Java port in `SignificanceMath`.

```
python3 significance.py trades trades_wellington.csv --col return_per_$ --trials 6
python3 significance.py kronos predictions-lookback512.csv
```

- **t** = Sharpe·√n. Fine for one test, too generous for many.
- **Bonferroni / Holm**: with k variants tried (cities × offsets × spreads…), the best one needs t ≥ Φ⁻¹(1 − 0.05/k).
- **PSR** corrects t for skew and fat tails. Buying favourites wins small and loses big, so plain t overstates it.
- **Deflated Sharpe**: PSR against the Sharpe the luckiest of k worthless tries is expected to show.

Count every variant you looked at in `--trials`, including ones you discarded.
