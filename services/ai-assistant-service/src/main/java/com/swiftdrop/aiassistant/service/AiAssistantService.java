package com.swiftdrop.aiassistant.service;

import com.swiftdrop.aiassistant.dto.ChatResponse;
import com.swiftdrop.aiassistant.dto.ChatRequest;
import com.swiftdrop.aiassistant.dto.ActivePricingRate;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Slf4j
@Service
public class AiAssistantService {

    @Value("${gemini.api.key:}")
    private String geminiApiKey;

    @Value("${gemini.model:gemini-flash-latest}")
    private String geminiModel;

    @Value("${services.tracking.url:http://tracking-service:8086}")
    private String trackingServiceUrl;

    @Value("${services.pricing.url:http://pricing-service:8085}")
    private String pricingServiceUrl;

    private final RestClient restClient;

    private final LinkedHashMap<String, CachedResponse> responseCache = new LinkedHashMap<>(64, 0.75f, true);

    private record CachedResponse(String text, long expiresAt) {}

    public AiAssistantService() {
        this(createRestClient());
    }

    AiAssistantService(RestClient restClient) {
        this.restClient = restClient;
    }

    private static RestClient createRestClient() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(3));
        factory.setReadTimeout(Duration.ofSeconds(30));
        return RestClient.builder().requestFactory(factory).build();
    }

    private static final Pattern TRACKING_ID_PATTERN = Pattern.compile("\\b(SD|TRK|PKG)-[A-Za-z0-9-]+\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern PRICING_INTENT_PATTERN = Pattern.compile(
            "\\b(price|pricing|rate|rates|cost|costs|charge|charges|fee|fees|fare|how much|quote|quotation)\\b",
            Pattern.CASE_INSENSITIVE);

    public ChatResponse processQuery(String userMessage, String userEmail, List<String> roles) {
        return processQuery(userMessage, userEmail, roles, null);
    }
    public ChatResponse processQuery(String userMessage, String userEmail, List<String> roles, String authHeader) {
        return processQuery(userMessage, userEmail, roles, authHeader, List.of());
    }

    public ChatResponse processQuery(String userMessage, String userEmail, List<String> roles, String authHeader,
                                     List<ChatRequest.ConversationMessage> history) {
        if (geminiApiKey == null || geminiApiKey.isBlank()) {
            return new ChatResponse("AI Assistant is in offline mode (Gemini API key not configured).");
        }

        boolean pricingQuestion = asksAboutPricing(userMessage, history);
        boolean trackingQuestion = TRACKING_ID_PATTERN.matcher(userMessage).find();
        boolean cacheable = !pricingQuestion && !trackingQuestion && (history == null || history.isEmpty());
        String cacheKey = normalizeForCache(userMessage);
        CachedResponse cached = cacheable ? getCachedResponse(cacheKey) : null;
        if (cached != null) {
            return new ChatResponse(cached.text());
        }

        try {
            String model = geminiModel == null || geminiModel.isBlank() ? "gemini-flash-latest" : geminiModel.trim();
            String url = "https://generativelanguage.googleapis.com/v1beta/models/" + model
                    + ":generateContent?key=" + geminiApiKey;

            // Gather any relevant backend database/rate info or tracking data to feed as context to Gemini
            String backendContext = gatherGroundedBackendData(userMessage, authHeader, pricingQuestion);

            StringBuilder prompt = new StringBuilder(
                    "You are SwiftDrop AI, a helpful, friendly, and intelligent courier and general assistant for the SwiftDrop Courier Management system. "
                            + "You can answer courier questions, look up rates, help with general queries, and explain parcel procedures. "
                            + "Use live system context when relevant. Only state numeric prices that are present in live pricing context. "
                            + "Pricing rules are service-type based, not city-specific; do not invent city surcharges or final quotes.");

            if (!backendContext.isBlank()) {
                prompt.append("\n\n[Live System & Rate Context]:\n").append(backendContext);
            }

            if (history != null && !history.isEmpty()) {
                prompt.append("\n\nRecent conversation:");
                for (ChatRequest.ConversationMessage message : history) {
                    if (message.getRole() != null && message.getText() != null) {
                        prompt.append("\n").append(message.getRole()).append(": ")
                                .append(message.getText().replaceAll("\\s+", " ").trim());
                    }
                }
            }
            prompt.append("\nUser: ").append(userMessage);

            Map<String, Object> requestBody = new java.util.LinkedHashMap<>();
            requestBody.put("contents", List.of(Map.of("parts", List.of(Map.of("text", prompt.toString())))));
            requestBody.put("generationConfig", Map.of(
                    "temperature", 0.7,
                    "maxOutputTokens", 4096,
                    "candidateCount", 1
            ));

            Map<?, ?> response = restClient.post()
                    .uri(url)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(requestBody)
                    .retrieve()
                    .body(Map.class);

            String answer = extractTextFromGeminiResponse(response);
            if (cacheable) {
                putCachedResponse(cacheKey, answer);
            }

            Map<String, Object> usage = extractUsage(response);
            long inputTokens = ((Number) usage.getOrDefault("input", 0)).longValue();
            long outputTokens = ((Number) usage.getOrDefault("output", 0)).longValue();
            double estimatedCost = (inputTokens * 0.30 / 1_000_000.0)
                    + (outputTokens * 2.50 / 1_000_000.0);

            log.info("Gemini usage: inputTokens={} outputTokens={} estimatedCostUsd={}",
                    inputTokens, outputTokens, String.format("%.8f", estimatedCost));
            return new ChatResponse(answer, inputTokens, outputTokens, estimatedCost);

        } catch (ResponseStatusException e) {
            throw e;
        } catch (RestClientResponseException e) {
            if (e.getStatusCode().value() == 429) {
                throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
                        "The AI provider is busy. Please wait before retrying.");
            }
            log.warn("AI provider returned HTTP {}", e.getStatusCode().value());
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "AI provider request failed. Please try again later.");
        } catch (Exception e) {
            log.warn("AI provider request failed ({})", e.getClass().getSimpleName());
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "AI provider request failed. Please try again later.");
        }
    }

    private String normalizeForCache(String message) {
        return message.trim().toLowerCase().replaceAll("\\s+", " ");
    }

    private synchronized CachedResponse getCachedResponse(String key) {
        CachedResponse cached = responseCache.get(key);
        if (cached == null) return null;
        if (cached.expiresAt() < System.currentTimeMillis()) {
            responseCache.remove(key);
            return null;
        }
        return cached;
    }

    private synchronized void putCachedResponse(String key, String answer) {
        while (responseCache.size() >= 200) {
            String oldest = responseCache.entrySet().iterator().next().getKey();
            responseCache.remove(oldest);
        }
        responseCache.put(key, new CachedResponse(answer, System.currentTimeMillis() + 5 * 60 * 1000));
    }

    private Map<String, Object> extractUsage(Map<?, ?> response) {
        Map<String, Object> usage = new java.util.LinkedHashMap<>();
        try {
            Map<?, ?> metadata = (Map<?, ?>) response.get("usageMetadata");
            usage.put("input", metadata.get("promptTokenCount") == null ? 0 : metadata.get("promptTokenCount"));
            usage.put("output", metadata.get("candidatesTokenCount") == null ? 0 : metadata.get("candidatesTokenCount"));
        } catch (Exception ignored) {
            usage.put("input", 0);
            usage.put("output", 0);
        }
        return usage;
    }

    private boolean asksAboutPricing(String message, List<ChatRequest.ConversationMessage> history) {
        if (hasPricingIntent(message)) {
            return true;
        }
        return history != null && history.stream()
                .filter(item -> "user".equalsIgnoreCase(item.getRole()))
                .map(ChatRequest.ConversationMessage::getText)
                .anyMatch(this::hasPricingIntent);
    }

    private boolean hasPricingIntent(String message) {
        return message != null && PRICING_INTENT_PATTERN.matcher(message).find();
    }

    private String gatherGroundedBackendData(String message, String authHeader, boolean pricingQuestion) {
        StringBuilder context = new StringBuilder();
        if (pricingQuestion) {
            context.append(fetchLivePricingRates(authHeader));
        }

        // Check for Tracking ID lookup
        Matcher matcher = TRACKING_ID_PATTERN.matcher(message);
        if (matcher.find()) {
            String trackingId = matcher.group().toUpperCase();
            context.append(fetchTrackingStatus(trackingId, authHeader));
        }

        return context.toString().trim();
    }

    private String fetchLivePricingRates(String authHeader) {
        if (authHeader == null || !authHeader.startsWith("Bearer ")) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,
                    "Sign in to get live pricing information.");
        }
        try {
            List<ActivePricingRate> rates = restClient.get()
                    .uri(pricingServiceUrl + "/api/v1/pricing/rules/active")
                    .header("Authorization", authHeader)
                    .retrieve()
                    .body(new ParameterizedTypeReference<>() {});
            if (rates == null) {
                throw new RestClientException("Pricing service returned no rate data");
            }
            if (rates.isEmpty()) {
                return "No active delivery service rates are configured. Do not provide a numeric price.";
            }

            StringJoiner formattedRates = new StringJoiner("; ");
            for (ActivePricingRate rate : rates) {
                formattedRates.add(String.format(
                        "%s: base fare LKR %s includes %s kg; extra weight LKR %s/kg; distance rate LKR %s/km; "
                                + "service multiplier %sx; volumetric divisor %s",
                        rate.serviceType(),
                        formatAmount(rate.baseFare()),
                        formatAmount(rate.baseWeightKg()),
                        formatAmount(rate.perKgRate()),
                        formatAmount(rate.perKmRate()),
                        formatAmount(rate.urgencyMultiplier()),
                        rate.volumetricDivisor()));
            }
            return "Live active service pricing rules (LKR): " + formattedRates
                    + ". These are service-tier rates, not city-specific prices or a final quote.";
        } catch (RestClientResponseException e) {
            log.warn("Pricing service returned HTTP {}", e.getStatusCode().value());
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "Live pricing information is temporarily unavailable.");
        } catch (RestClientException e) {
            log.warn("Pricing service request failed ({})", e.getClass().getSimpleName());
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "Live pricing information is temporarily unavailable.");
        }
    }

    private String formatAmount(BigDecimal amount) {
        return amount == null ? "unknown" : amount.stripTrailingZeros().toPlainString();
    }

    private String fetchTrackingStatus(String trackingId, String authHeader) {
        if (authHeader == null || !authHeader.startsWith("Bearer ")) {
            return "Note: User authorization header missing when attempting to track parcel " + trackingId + ".";
        }
        try {
            String response = restClient.get()
                    .uri(trackingServiceUrl + "/api/v1/tracking/" + trackingId)
                    .header("Authorization", authHeader)
                    .retrieve()
                    .body(String.class);
            return "Live Tracking Service record for " + trackingId + ": " + response;
        } catch (Exception e) {
            log.warn("Could not fetch tracking info for {}: {}", trackingId, e.getMessage());
            return "Live Tracking Service record for " + trackingId + ": No active record found.";
        }
    }

    private String extractTextFromGeminiResponse(Map<?, ?> response) {
        try {
            if (response != null && response.containsKey("candidates")) {
                var candidates = (List<?>) response.get("candidates");
                if (candidates != null && !candidates.isEmpty()) {
                    var firstCandidate = (Map<?, ?>) candidates.get(0);
                    var content = (Map<?, ?>) firstCandidate.get("content");
                    var parts = (List<?>) content.get("parts");
                    if (parts != null && !parts.isEmpty()) {
                        var firstPart = (Map<?, ?>) parts.get(0);
                        return (String) firstPart.get("text");
                    }
                }
            }
        } catch (Exception e) {
            log.error("Failed to parse Gemini response structure", e);
        }
        throw new IllegalStateException("AI provider returned no answer");
    }
}