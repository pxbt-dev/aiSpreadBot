package com.bot.spreadengine.controller;

import com.bot.spreadengine.service.BtcFairValueStrategy;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** GET /api/btc-fair-value — live state of the BTC Up/Down fair-price quoting strategy (paper). */
@RestController
@RequestMapping("/api")
public class BtcFairValueController {

    private final BtcFairValueStrategy strategy;

    public BtcFairValueController(BtcFairValueStrategy strategy) {
        this.strategy = strategy;
    }

    @GetMapping("/btc-fair-value")
    public Map<String, Object> status() {
        return strategy.status();
    }
}
