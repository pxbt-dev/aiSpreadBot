package com.bot.spreadengine.controller;

import com.bot.spreadengine.service.RiskOfRuinService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** GET /api/risk-of-ruin — losing-streak, drawdown and kill-switch odds per strategy (same as the EDGE tab). */
@RestController
@RequestMapping("/api")
public class RiskOfRuinController {

    private final RiskOfRuinService service;

    public RiskOfRuinController(RiskOfRuinService service) {
        this.service = service;
    }

    @GetMapping("/risk-of-ruin")
    public Map<String, Object> summary() {
        return service.summary();
    }
}
