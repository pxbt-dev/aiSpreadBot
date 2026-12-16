package com.bot.spreadengine.controller;

import com.bot.spreadengine.service.NegRiskArbService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** GET /api/neg-risk-arb — last scan, nearest baskets to a lock, live book checks, paper baskets. */
@RestController
@RequestMapping("/api")
public class NegRiskArbController {

    private final NegRiskArbService service;

    public NegRiskArbController(NegRiskArbService service) {
        this.service = service;
    }

    @GetMapping("/neg-risk-arb")
    public Map<String, Object> summary() {
        return service.summary();
    }
}
