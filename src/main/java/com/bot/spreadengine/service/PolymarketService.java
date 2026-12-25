package com.bot.spreadengine.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.ExchangeStrategies;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import com.fasterxml.jackson.databind.ObjectMapper;

@Service
@Slf4j
public class PolymarketService {

    private final WebClient webClient;
    private final AtomicInteger skippedMarketsCount = new AtomicInteger(0);
    private static final String GAMMA_BASE_URL = "https://gamma-api.polymarket.com";
    private static final String CLOB_BASE_URL = "https://clob.polymarket.com";

    @org.springframework.beans.factory.annotation.Value("${polymarket.api.key:}")
    private String apiKey;
    @org.springframework.beans.factory.annotation.Value("${polymarket.api.secret:}")
    private String apiSecret;
    @org.springframework.beans.factory.annotation.Value("${polymarket.api.passphrase:}")
    private String apiPassphrase;
    @org.springframework.beans.factory.annotation.Value("${polymarket.dry-run:true}")
    private boolean dryRun;

    public PolymarketService(WebClient.Builder webClientBuilder) {
        ExchangeStrategies strategies = ExchangeStrategies.builder()
                .codecs(configurer -> configurer.defaultCodecs().maxInMemorySize(16 * 1024 * 1024))
                .build();
        this.webClient = webClientBuilder.exchangeStrategies(strategies).build();
    }

    public int getSkippedMarketsCount() { return skippedMarketsCount.get(); }

    private String generateSignature(long timestamp, String method, String requestPath, String body) {
        try {
            String prehashString = timestamp + method.toUpperCase() + requestPath + (body != null ? body : "");
            javax.crypto.Mac sha256_HMAC = javax.crypto.Mac.getInstance("HmacSHA256");
            javax.crypto.spec.SecretKeySpec secret_key = new javax.crypto.spec.SecretKeySpec(
                java.util.Base64.getUrlDecoder().decode(apiSecret), "HmacSHA256");
            sha256_HMAC.init(secret_key);
            return java.util.Base64.getEncoder().encodeToString(sha256_HMAC.doFinal(prehashString.getBytes()));
        } catch (Exception e) {
            log.error("Failed to generate signature: {}", e.getMessage());
            return "";
        }
    }

    /**
     * Fetches top trending events from Polymarket Gamma API (keyset pagination).
     */
    public Mono<List<Map<String, Object>>> getTrendingEvents() {
        return webClient.get()
                .uri(GAMMA_BASE_URL + "/events/keyset?limit=10&active=true")
                .retrieve()
                .bodyToMono(Map.class)
                .map(map -> {
                    Object events = map.get("events");
                    return events instanceof List ? (List<Map<String, Object>>) events : Collections.<Map<String, Object>>emptyList();
                })
                .onErrorResume(e -> {
                    log.error("Error fetching trending events from Polymarket: {}", e.getMessage());
                    return Mono.just(Collections.emptyList());
                });
    }

    /**
     * Fetches active, non-closed markets from Gamma API ordered by liquidity (keyset pagination).
     */
    public Mono<List<Map<String, Object>>> fetchActiveMarkets() {
        return webClient.get()
                .uri(GAMMA_BASE_URL + "/markets/keyset?active=true&closed=false&limit=200&order=liquidity&ascending=false")
                .retrieve()
                .bodyToMono(Map.class)
                .map(map -> {
                    Object markets = map.get("markets");
                    return markets instanceof List ? (List<Map<String, Object>>) markets : Collections.<Map<String, Object>>emptyList();
                })
                .onErrorResume(e -> {
                    log.error("Error fetching active markets: {}", e.getMessage());
                    return Mono.just(Collections.emptyList());
                });
    }

    /**
     * Fetches weather/science category markets regardless of liquidity rank (keyset pagination).
     * Weather markets are niche and often outside the top-200 by liquidity.
     */
    public Mono<List<Map<String, Object>>> fetchWeatherMarkets() {
        // /markets/keyset ignores tag_slug (it returned the same election markets as the main
        // fetch), so weather markets were never fetched. /events honours it; flatten its markets.
        return webClient.get()
                .uri(GAMMA_BASE_URL + "/events?tag_slug=weather&active=true&closed=false&limit=50")
                .retrieve()
                .bodyToMono(List.class)
                .map(events -> {
                    List<Map<String, Object>> out = new java.util.ArrayList<>();
                    for (Object e : (List<Object>) events) {
                        if (!(e instanceof Map<?, ?> event)) continue;
                        Object ms = event.get("markets");
                        if (!(ms instanceof List<?> list)) continue;
                        for (Object m : list) {
                            if (m instanceof Map<?, ?> market && !Boolean.TRUE.equals(market.get("closed"))) {
                                out.add((Map<String, Object>) market);
                            }
                        }
                    }
                    log.debug("⛅ Weather fetch: {} markets", out.size());
                    return out;
                })
                .onErrorResume(e -> {
                    Throwable root = e;
                    while (root.getCause() != null && root.getCause() != root) root = root.getCause();
                    log.warn("Weather-category fetch unavailable: {} ({}: {})", e.getMessage(),
                        root.getClass().getSimpleName(), root.getMessage());
                    return Mono.just(Collections.emptyList());
                });
    }

    /** One page of open Gamma events, each with its markets inline. */
    public record EventsPage(List<Map<String, Object>> events, String nextCursor) {}

    /** The Gamma event and market fields {@link NegRiskEvent} reads; everything else is dropped while parsing. */
    private static final java.util.Set<String> EVENT_FIELDS = java.util.Set.of("events", "next_cursor", "markets",
        "id", "title", "slug", "endDate", "closed", "active", "negRisk", "enableNegRisk", "negRiskAugmented", "negRiskOther",
        "groupItemTitle", "question", "outcomePrices", "acceptingOrders", "enableOrderBook", "clobTokenIds",
        "orderMinSize", "bestBid", "bestAsk", "feesEnabled", "feeSchedule");
    private static final com.fasterxml.jackson.core.filter.TokenFilter EVENT_FILTER =
        new com.fasterxml.jackson.core.filter.TokenFilter() {
            @Override
            public com.fasterxml.jackson.core.filter.TokenFilter includeProperty(String name) {
                if ("feeSchedule".equals(name)) return INCLUDE_ALL;
                return EVENT_FIELDS.contains(name) ? this : null;
            }
        };
    private static final com.fasterxml.jackson.databind.ObjectMapper EVENT_MAPPER = new com.fasterxml.jackson.databind.ObjectMapper();
    private static final int SMALL_PAGE = 5;

    /**
     * Parses a Gamma events response, either {@code {"events":[...],"next_cursor":...}} or a plain list,
     * keeping only {@link #EVENT_FIELDS}. A page of big events (NBA games have 500+ markets) is up to
     * 15 MB of JSON, far too much to hold as maps in the container's ~190 MB heap.
     */
    @SuppressWarnings("unchecked")
    static EventsPage parseEventsPage(byte[] json) {
        try (var parser = new com.fasterxml.jackson.core.filter.FilteringParserDelegate(
                EVENT_MAPPER.getFactory().createParser(json), EVENT_FILTER,
                com.fasterxml.jackson.core.filter.TokenFilter.Inclusion.INCLUDE_ALL_AND_PATH, true)) {
            Object root = EVENT_MAPPER.readValue(parser, Object.class);
            if (root instanceof List<?> list) return new EventsPage((List<Map<String, Object>>) list, null);
            Map<String, Object> map = (Map<String, Object>) root;
            Object next = map.get("next_cursor");
            return new EventsPage(map.get("events") instanceof List<?> l ? (List<Map<String, Object>>) l : List.of(),
                next == null ? null : next.toString());
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private Mono<EventsPage> fetchEvents(String pathAndQuery) {
        return webClient.get().uri(java.net.URI.create(GAMMA_BASE_URL + pathAndQuery)).retrieve()
                .bodyToMono(byte[].class)
                .map(PolymarketService::parseEventsPage);
    }

    /**
     * Fetches one page of open events ending after {@code endsAfter} from Gamma's keyset endpoint,
     * markets included. Pass the previous page's {@code nextCursor} (or null for the first page).
     * A page that fails, for example because it is over the buffer limit, is retried as a smaller
     * one; if that fails too the error is passed on, so a cut-short listing can't look complete.
     */
    public Mono<EventsPage> fetchOpenEventsPage(String afterCursor, int limit, java.time.Instant endsAfter) {
        String query = "&end_date_min=" + endsAfter.truncatedTo(java.time.temporal.ChronoUnit.SECONDS)
                + (afterCursor == null || afterCursor.isBlank() ? "" : "&after_cursor=" + java.net.URLEncoder.encode(afterCursor, java.nio.charset.StandardCharsets.UTF_8));
        return fetchEvents("/events/keyset?closed=false&limit=" + limit + query)
                .onErrorResume(e -> {
                    log.warn("Error fetching Gamma events page, retrying smaller: {}", e.getMessage());
                    return Mono.delay(java.time.Duration.ofSeconds(1))
                        .then(fetchEvents("/events/keyset?closed=false&limit=" + SMALL_PAGE + query));
                });
    }

    /** Fetches these Gamma events, markets included. */
    public Mono<List<Map<String, Object>>> fetchEventsByIds(List<String> ids) {
        return fetchEvents("/events?limit=" + ids.size() + "&id=" + String.join("&id=", ids)).map(EventsPage::events);
    }

    /** Fetches one Gamma event by id, markets included (open or closed). Empty if unavailable. */
    @SuppressWarnings("unchecked")
    public Mono<Map<String, Object>> fetchEventById(String eventId) {
        return webClient.get()
                .uri(GAMMA_BASE_URL + "/events/" + eventId)
                .retrieve()
                .bodyToMono(Map.class)
                .map(map -> (Map<String, Object>) map)
                .onErrorResume(e -> {
                    log.debug("Gamma event lookup failed for {}: {}", eventId, e.getMessage());
                    return Mono.empty();
                });
    }

    /**
     * Fetches one Gamma market by slug (e.g. {@code btc-updown-5m-1765000800}).
     * Empty when the market doesn't exist (yet) or Gamma can't be reached.
     */
    @SuppressWarnings("unchecked")
    public Mono<Map<String, Object>> fetchMarketBySlug(String slug) {
        return fetchMarketBySlug(slug, false);
    }

    /**
     * Gamma's {@code /markets?slug=} only returns open markets; once a market closes it answers
     * {@code []} unless {@code closed=true} is passed. Use {@code closed = true} to read a
     * resolved market's outcome prices.
     */
    public Mono<Map<String, Object>> fetchMarketBySlug(String slug, boolean closed) {
        return webClient.get()
                .uri(GAMMA_BASE_URL + "/markets?slug=" + slug + (closed ? "&closed=true" : ""))
                .retrieve()
                .bodyToMono(List.class)
                .flatMap(list -> list.isEmpty() || !(list.get(0) instanceof Map)
                        ? Mono.<Map<String, Object>>empty()
                        : Mono.just((Map<String, Object>) list.get(0)))
                .onErrorResume(e -> {
                    log.debug("Gamma lookup failed for slug {}: {}", slug, e.getMessage());
                    return Mono.empty();
                });
    }

    /**
     * Fetches live prices for a specific market asset.
     */
    public Mono<Map<String, Object>> getMarketPrice(String assetId) {
        return webClient.get()
                .uri(CLOB_BASE_URL + "/price?token_id=" + assetId + "&side=buy")
                .retrieve()
                .bodyToMono(Map.class)
                .map(map -> (Map<String, Object>) map)
                .onErrorResume(e -> {
                    log.error("Error fetching price for asset {}: {}", assetId, e.getMessage());
                    return Mono.empty();
                });
    }

    /**
     * Fetches the current mid-price for a specific token.
     */
    public Mono<Double> getMidpoint(String tokenId) {
        String path = "/midpoint?token_id=" + tokenId;
        WebClient.RequestHeadersSpec<?> request = webClient.get().uri(CLOB_BASE_URL + path);
        if (apiKey != null && !apiKey.isEmpty()) {
            long ts = System.currentTimeMillis() / 1000;
            request = request.header("POLY_API_KEY", apiKey)
                    .header("POLY_PASSPHRASE", apiPassphrase)
                    .header("POLY_TIMESTAMP", String.valueOf(ts))
                    .header("POLY_SIGNATURE", generateSignature(ts, "GET", "/midpoint?token_id=" + tokenId, null));
        }

        return request.retrieve()
                .onStatus(status -> status.value() == 404, response -> Mono.error(new RuntimeException("NOT_FOUND")))
                .bodyToMono(Map.class)
                .map(map -> {
                    Object mid = map.get("mid");
                    return mid != null ? Double.parseDouble(mid.toString()) : 0.0;
                })
                .onErrorResume(e -> {
                    boolean isNotFound = "NOT_FOUND".equals(e.getMessage())
                            || (e instanceof org.springframework.web.reactive.function.client.WebClientResponseException wcre
                                && wcre.getStatusCode().value() == 404);
                    if (isNotFound) {
                        log.warn("Market not found or no orderbook for token {}", tokenId);
                        skippedMarketsCount.incrementAndGet();
                        return Mono.empty();
                    }
                    log.error("Error fetching midpoint for token {}: {}", tokenId, e.getMessage());
                    return Mono.error(e);
                });
    }

    /**
     * Fetches the full order book for a specific token.
     */
    public Mono<Map<String, Object>> getOrderBook(String tokenId) {
        return webClient.get()
                .uri(CLOB_BASE_URL + "/book?token_id=" + tokenId)
                .retrieve()
                .bodyToMono(Map.class)
                .map(map -> (Map<String, Object>) map)
                .onErrorResume(e -> {
                    log.error("Error fetching order book for token {}: {}", tokenId, e.getMessage());
                    return Mono.empty();
                });
    }

    /**
     * Fetches currently active markets from the CLOB.
     */
    /**
     * Places a live order on the Polymarket CLOB.
     */
    public Mono<Map<String, Object>> placeOrder(Map<String, Object> orderPayload) {
        String path = "/order";
        long timestamp = System.currentTimeMillis() / 1000;
        String body = ""; // Stringify orderPayload
        try {
            body = new ObjectMapper().writeValueAsString(orderPayload);
        } catch (Exception e) {
            return Mono.error(e);
        }
        
        String signature = generateSignature(timestamp, "POST", path, body);
        
        if (dryRun) {
            log.info("[DRY RUN] Simulating order placement: {}", orderPayload);
            Map<String, Object> mockResponse = new java.util.HashMap<>();
            mockResponse.put("status", "OK");
            mockResponse.put("orderID", "SIM-" + System.currentTimeMillis());
            return Mono.just(mockResponse);
        }

        return webClient.post()
                .uri(CLOB_BASE_URL + path)
                .header("POLY_API_KEY", apiKey)
                .header("POLY_PASSPHRASE", apiPassphrase)
                .header("POLY_TIMESTAMP", String.valueOf(timestamp))
                .header("POLY_SIGNATURE", signature)
                .bodyValue(orderPayload)
                .retrieve()
                .bodyToMono(Map.class)
                .map(map -> (Map<String, Object>) map)
                .onErrorResume(e -> {
                    log.error("Error placing order: {}", e.getMessage());
                    return Mono.empty();
                });
    }

    public Mono<Map<String, Object>> getClobMarkets(String cursor) {
        String path = "/markets";
        String fullPath = path + (cursor != null && !cursor.isEmpty() ? "?next_cursor=" + cursor : "");
        
        WebClient.RequestHeadersSpec<?> request = webClient.get().uri(CLOB_BASE_URL + fullPath);
        if (apiKey != null && !apiKey.isEmpty()) {
            long ts = System.currentTimeMillis() / 1000;
            request = request.header("POLY_API_KEY", apiKey)
                    .header("POLY_PASSPHRASE", apiPassphrase)
                    .header("POLY_TIMESTAMP", String.valueOf(ts))
                    .header("POLY_SIGNATURE", generateSignature(ts, "GET", fullPath, null));
        }

        return request.retrieve()
                .bodyToMono(Map.class)
                .map(map -> (Map<String, Object>) map)
                .onErrorResume(e -> {
                    log.error("Error fetching CLOB markets: {}", e.getMessage());
                    return Mono.empty();
                });
    }
}
