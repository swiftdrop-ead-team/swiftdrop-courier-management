package com.swiftdrop.aiassistant.service;

import com.swiftdrop.aiassistant.dto.ChatRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class AiAssistantServiceTest {

    private static final String PRICING_URL = "http://pricing-service:8085/api/v1/pricing/rules/active";
    private static final String GEMINI_URL =
            "https://generativelanguage.googleapis.com/v1beta/models/test-model:generateContent?key=test-key";

    private MockRestServiceServer server;
    private AiAssistantService aiAssistantService;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        aiAssistantService = new AiAssistantService(builder.build());
        ReflectionTestUtils.setField(aiAssistantService, "geminiApiKey", "test-key");
        ReflectionTestUtils.setField(aiAssistantService, "geminiModel", "test-model");
        ReflectionTestUtils.setField(aiAssistantService, "pricingServiceUrl", "http://pricing-service:8085");
    }

    @Test
    void pricingAnswersUseFreshAuthenticatedRatesFromPricingService() {
        expectPricingAndGemini("310.00", "base fare LKR 310");
        expectPricingAndGemini("420.00", "base fare LKR 420");

        var firstResponse = askAboutKandy();
        var secondResponse = askAboutKandy();

        assertEquals("Grounded reply", firstResponse.getResponse());
        assertEquals("Grounded reply", secondResponse.getResponse());
        server.verify();
    }

    @Test
    void pricingUnavailableReturnsServiceUnavailableInsteadOfGuessing() {
        server.expect(requestTo(PRICING_URL))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withServerError());

        ResponseStatusException error = assertThrows(ResponseStatusException.class, this::askAboutKandy);

        assertEquals(503, error.getStatusCode().value());
        server.verify();
    }

    private void expectPricingAndGemini(String baseFare, String expectedPromptText) {
        server.expect(requestTo(PRICING_URL))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header("Authorization", "Bearer customer-token"))
                .andRespond(withSuccess("""
                        [{
                          "serviceType": "STANDARD",
                          "baseFare": %s,
                          "perKgRate": 80.00,
                          "perKmRate": 2.00,
                          "baseWeightKg": 1.00,
                          "volumetricDivisor": 5000,
                          "urgencyMultiplier": 1.00,
                          "active": true
                        }]
                        """.formatted(baseFare), MediaType.APPLICATION_JSON));
        server.expect(requestTo(GEMINI_URL))
                .andExpect(method(HttpMethod.POST))
                .andExpect(jsonPath("$.contents[0].parts[0].text").value(
                        org.hamcrest.Matchers.containsString(expectedPromptText)))
                .andRespond(withSuccess("""
                        {
                          "candidates": [{
                            "content": {"parts": [{"text": "Grounded reply"}]}
                          }],
                          "usageMetadata": {
                            "promptTokenCount": 1,
                            "candidatesTokenCount": 1
                          }
                        }
                        """, MediaType.APPLICATION_JSON));
    }

    private com.swiftdrop.aiassistant.dto.ChatResponse askAboutKandy() {
        return aiAssistantService.processQuery(
                "What is the delivery charge to Kandy?",
                "customer@swiftdrop.com",
                List.of("ROLE_CUSTOMER"),
                "Bearer customer-token",
                List.<ChatRequest.ConversationMessage>of());
    }
}
