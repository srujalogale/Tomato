package com.tomato.support;

import com.tomato.order.Order;
import com.tomato.order.OrderStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.*;

/**
 * Calls the Gemini Interactions API (v1beta/interactions) with function calling so the LLM
 * chooses which read-only support tool(s) to call and phrases the reply strictly from tool outputs.
 * Returns Optional.empty() whenever GEMINI_API_KEY is unset or any error occurs, letting
 * SupportService fall back to the deterministic rule-based answer.
 */
@Component
public class GeminiSupportClient {

    private static final Logger log = LoggerFactory.getLogger(GeminiSupportClient.class);
    private static final String INTERACTIONS_URL = "https://generativelanguage.googleapis.com/v1beta/interactions";

    private static final String SYSTEM_INSTRUCTION = """
            You are a food delivery support assistant.
            Answer ONLY using facts returned by the provided tools.
            Never invent, guess, or change an order status, rider ID, ETA, or delay reason.
            If the data does not show why an order is late, say "unknown".
            Keep your reply concise (1 to 3 sentences).
            """;

    private final SupportTools tools;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;
    private final String apiKey;
    private final String model;
    private final Duration timeout;

    public GeminiSupportClient(
            SupportTools tools,
            ObjectMapper objectMapper,
            @Value("${app.gemini.api-key:}") String apiKey,
            @Value("${app.gemini.model:gemini-3.5-flash-lite}") String model,
            @Value("${app.gemini.timeout-seconds:8}") long timeoutSeconds
    ) {
        this.tools = tools;
        this.objectMapper = objectMapper;
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        this.model = model;
        this.timeout = Duration.ofSeconds(Math.max(1, timeoutSeconds));
        this.httpClient = HttpClient.newBuilder().connectTimeout(this.timeout).build();
    }

    public boolean isConfigured() {
        return !apiKey.isEmpty();
    }

    public Optional<LlmReply> answerWithTools(String question, Order order) {
        if (!isConfigured()) {
            return Optional.empty();
        }
        try {
            // Turn 1: ask Gemini which tool(s) to call.
            Map<String, Object> turn1 = new LinkedHashMap<>();
            turn1.put("model", model);
            turn1.put("store", false);
            turn1.put("system_instruction", SYSTEM_INSTRUCTION);
            turn1.put("tools", toolDeclarations());
            turn1.put("input", "Order ID: " + order.getId() + "\nCustomer question: " + question);

            JsonNode resp1 = postInteraction(turn1);
            List<String> requestedTools = extractRequestedToolNames(resp1);
            if (requestedTools.isEmpty()) {
                return Optional.empty();
            }

            List<String> usedTools = new ArrayList<>();
            Map<String, Object> toolResults = new LinkedHashMap<>();
            for (String toolName : requestedTools) {
                if (!usedTools.contains(toolName) && isKnownTool(toolName)) {
                    usedTools.add(toolName);
                    toolResults.put(toolName, tools.executeTool(toolName, order));
                }
            }
            if (usedTools.isEmpty()) {
                return Optional.empty();
            }

            // Turn 2: give Gemini the exact real tool results to phrase the final reply.
            String toolJson = objectMapper.writeValueAsString(toolResults);
            Map<String, Object> turn2 = new LinkedHashMap<>();
            turn2.put("model", model);
            turn2.put("store", false);
            turn2.put("system_instruction", SYSTEM_INSTRUCTION);
            turn2.put("input",
                    "Customer question: " + question + "\n"
                            + "Real tool results (source of truth):\n" + toolJson + "\n"
                            + "Write a short, accurate answer using ONLY those facts."
            );

            JsonNode resp2 = postInteraction(turn2);
            String text = extractOutputText(resp2);
            if (text == null || text.isBlank() || contradictsRealStatus(text, order.getStatus())) {
                return Optional.empty();
            }

            return Optional.of(new LlmReply(text.trim(), usedTools));
        } catch (Exception ex) {
            log.warn("Gemini support call failed; falling back to rules: {}", ex.getMessage());
            return Optional.empty();
        }
    }

    private JsonNode postInteraction(Map<String, Object> body) throws Exception {
        String json = objectMapper.writeValueAsString(body);
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(INTERACTIONS_URL))
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .header("x-goog-api-key", apiKey)
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build();

        HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IllegalStateException("Gemini HTTP " + resp.statusCode());
        }
        return objectMapper.readTree(resp.body());
    }

    private List<String> extractRequestedToolNames(JsonNode root) {
        List<String> names = new ArrayList<>();
        JsonNode steps = root.path("steps");
        if (steps.isArray()) {
            for (JsonNode step : steps) {
                String type = step.path("type").asString("");
                if ("function_call".equals(type) && step.has("name")) {
                    names.add(step.get("name").asString());
                }
            }
        }
        return names;
    }

    private String extractOutputText(JsonNode root) {
        if (root.has("output_text") && !root.get("output_text").isNull()) {
            return root.get("output_text").asString();
        }
        JsonNode steps = root.path("steps");
        if (steps.isArray()) {
            StringBuilder sb = new StringBuilder();
            for (JsonNode step : steps) {
                if ("model_output".equals(step.path("type").asString(""))) {
                    JsonNode content = step.path("content");
                    if (content.isArray()) {
                        for (JsonNode part : content) {
                            if (part.has("text")) {
                                sb.append(part.get("text").asString());
                            }
                        }
                    }
                }
            }
            return sb.toString();
        }
        return null;
    }

    private boolean contradictsRealStatus(String text, OrderStatus actualStatus) {
        String upper = text.toUpperCase(Locale.ROOT);
        for (OrderStatus other : OrderStatus.values()) {
            if (other != actualStatus && upper.contains(other.name())) {
                // Only reject if the model mentions another status word without mentioning the real status.
                if (!upper.contains(actualStatus.name())) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean isKnownTool(String name) {
        return SupportTools.TOOL_STATUS.equals(name)
                || SupportTools.TOOL_RIDER_ETA.equals(name)
                || SupportTools.TOOL_TIMELINE.equals(name);
    }

    private List<Map<String, Object>> toolDeclarations() {
        Map<String, Object> orderIdSchema = Map.of(
                "type", "object",
                "properties", Map.of("order_id", Map.of("type", "integer", "description", "The order ID")),
                "required", List.of("order_id")
        );
        return List.of(
                Map.of("type", "function", "name", SupportTools.TOOL_STATUS,
                        "description", "Get the real current status, payment status, and total for an order",
                        "parameters", orderIdSchema),
                Map.of("type", "function", "name", SupportTools.TOOL_RIDER_ETA,
                        "description", "Get the assigned rider ID, current location, and straight-line ETA in seconds",
                        "parameters", orderIdSchema),
                Map.of("type", "function", "name", SupportTools.TOOL_TIMELINE,
                        "description", "Get the order status events, rider offer history, and classified delay reason",
                        "parameters", orderIdSchema)
        );
    }

    public record LlmReply(String answer, List<String> toolsUsed) {
    }
}
