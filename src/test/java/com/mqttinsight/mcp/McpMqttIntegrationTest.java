package com.mqttinsight.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.formdev.flatlaf.FlatLightLaf;
import com.mqttinsight.config.Configuration;
import com.mqttinsight.config.ConnectionNode;
import com.mqttinsight.mqtt.ConnectionStatus;
import com.mqttinsight.mqtt.MqttProperties;
import com.mqttinsight.ui.form.MainWindowForm;
import com.mqttinsight.util.LangUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import javax.swing.SwingUtilities;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.fail;

class McpMqttIntegrationTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient CLIENT = HttpClient.newHttpClient();
    private static final String TOKEN = "mqtt-insight-local-broker-test-token";

    @Test
    @EnabledIfEnvironmentVariable(named = "MQTT_INSIGHT_TEST_PORT", matches = "[0-9]+")
    void controlsAnOpenConnectionThroughMcpAndCleansUp() throws Exception {
        Locale previousLocale = Locale.getDefault();
        int brokerPort = Integer.parseInt(System.getenv("MQTT_INSIGHT_TEST_PORT"));
        List<ConnectionNode> connections = Configuration.instance().getConnections();
        List<ConnectionNode> previous = new ArrayList<>(connections);
        ConnectionNode group = new ConnectionNode("MCP integration test");
        MqttProperties properties = new MqttProperties();
        properties.setName("MCP local broker");
        properties.setHost("127.0.0.1");
        properties.setPort(brokerPort);
        properties.setClientId("MqttInsight_" + UUID.randomUUID());
        properties.setRandomClientId(false);
        ConnectionNode profile = new ConnectionNode(properties);
        group.addChild(profile);
        connections.clear();
        connections.add(group);

        SwingUtilities.invokeAndWait(() -> {
            FlatLightLaf.setup();
            LangUtil.setLocale(Locale.ENGLISH);
            MainWindowForm.instance();
        });

        String tokenHash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
            .digest(TOKEN.getBytes(StandardCharsets.UTF_8)));
        McpServer server = null;
        String tabId = null;
        try {
            server = McpServer.start(0, tokenHash);
            JsonNode opened = callTool(server.port(), "connect", object("id", profile.getId()));
            assertEquals("opening", opened.path("status").asText());

            JsonNode tab = awaitConnectedTab(server.port(), profile.getId());
            tabId = tab.path("tabId").asText();
            JsonNode selected = callTool(server.port(), "select_tab", object("tabId", tabId));
            assertEquals("selected", selected.path("status").asText());

            String topic = "mqtt-insight/mcp-test/" + UUID.randomUUID();
            callTool(server.port(), "subscribe", object("tabId", tabId, "topic", topic, "qos", 1));
            String payload = "MCP UTF-8 ✓ 漢字";
            callTool(server.port(), "publish", object(
                "tabId", tabId, "topic", topic, "payload", payload, "qos", 1, "retained", false
            ));
            awaitReceivedMessage(server.port(), tabId, topic, payload);
            JsonNode unsubscribed = callTool(server.port(), "unsubscribe", object("tabId", tabId, "topic", topic));
            assertEquals("confirmed", unsubscribed.path("status").asText());
            JsonNode disconnected = callTool(server.port(), "disconnect", object("tabId", tabId));
            assertEquals("requested", disconnected.path("status").asText());
        } finally {
            if (server != null) {
                server.close();
            }
            String createdTabId = tabId;
            SwingUtilities.invokeAndWait(() -> {
                if (createdTabId != null) {
                    MainWindowForm.instance().getMqttTabs().stream()
                        .filter(tab -> tab.getMcpTabId().equals(createdTabId))
                        .findFirst()
                        .ifPresent(tab -> MainWindowForm.instance().closeMqttTab(tab));
                }
                connections.clear();
                connections.addAll(previous);
                LangUtil.setLocale(previousLocale);
            });
        }
    }

    private static JsonNode awaitConnectedTab(int port, String connectionId) throws Exception {
        long deadline = System.nanoTime() + 30_000_000_000L;
        while (System.nanoTime() < deadline) {
            JsonNode listed = callTool(port, "list_connections", object());
            for (JsonNode tab : listed.path("tabs")) {
                if (connectionId.equals(tab.path("connectionId").asText())
                    && ConnectionStatus.CONNECTED.name().equals(tab.path("status").asText())) {
                    return tab;
                }
            }
            Thread.sleep(200);
        }
        fail("The local broker connection did not reach CONNECTED.");
        return null;
    }

    private static void awaitReceivedMessage(int port, String tabId, String topic, String payload) throws Exception {
        long deadline = System.nanoTime() + 15_000_000_000L;
        while (System.nanoTime() < deadline) {
            JsonNode listed = callTool(port, "recent_messages", object("tabId", tabId, "limit", 20));
            for (JsonNode message : listed.path("messages")) {
                if (topic.equals(message.path("topic").asText())
                    && "RECEIVED".equals(message.path("type").asText())
                    && payload.equals(message.path("payloadPreview").asText())) {
                    assertFalse(message.path("truncated").asBoolean());
                    return;
                }
            }
            Thread.sleep(200);
        }
        fail("The published UTF-8 message was not received through the subscribed tab.");
    }

    private static JsonNode callTool(int port, String name, ObjectNode arguments) throws Exception {
        ObjectNode request = JSON.createObjectNode();
        request.put("jsonrpc", "2.0");
        request.put("id", UUID.randomUUID().toString());
        request.put("method", "tools/call");
        ObjectNode params = JSON.createObjectNode();
        params.put("name", name);
        params.set("arguments", arguments);
        request.set("params", params);
        HttpRequest httpRequest = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/mcp"))
            .header("Content-Type", "application/json; charset=utf-8")
            .header("Authorization", "Bearer " + TOKEN)
            .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(request)))
            .build();
        HttpResponse<String> response = CLIENT.send(httpRequest, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());
        JsonNode rpc = JSON.readTree(response.body());
        assertFalse(rpc.path("result").path("isError").asBoolean(),
            rpc.path("result").path("content").path(0).path("text").asText());
        return JSON.readTree(rpc.path("result").path("content").path(0).path("text").asText());
    }

    private static ObjectNode object(Object... values) {
        ObjectNode result = JSON.createObjectNode();
        for (int index = 0; index < values.length; index += 2) {
            Object value = values[index + 1];
            if (value instanceof String text) {
                result.put((String) values[index], text);
            } else if (value instanceof Integer number) {
                result.put((String) values[index], number);
            } else if (value instanceof Boolean bool) {
                result.put((String) values[index], bool);
            }
        }
        return result;
    }
}
