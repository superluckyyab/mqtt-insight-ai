package com.mqttinsight.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.formdev.flatlaf.FlatLightLaf;
import com.mqttinsight.config.Configuration;
import com.mqttinsight.config.ConnectionNode;
import com.mqttinsight.mqtt.MqttProperties;
import com.mqttinsight.ui.form.MainWindowForm;
import com.mqttinsight.util.LangUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.swing.SwingUtilities;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

class McpServerTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient CLIENT = HttpClient.newHttpClient();
    private static final String TEST_TOKEN = "mqtt-insight-test-bearer";

    @TempDir
    Path temporaryDirectory;

    @Test
    void exportsAuthenticatedMcpEndpointAndHandlesJsonRpc() throws Exception {
        Path configFile = temporaryDirectory.resolve("mqtt-insight.cordis.yml");
        try (McpServer server = McpServer.export(configFile, false)) {
            String config = Files.readString(configFile, StandardCharsets.UTF_8);
            int configuredPort = Integer.parseInt(capture(config, "url: 'http://127\\.0\\.0\\.1:(\\d+)/mcp'"));
            String token = capture(config, "Authorization: 'Bearer ([^']+)'");
            assertEquals(server.port(), configuredPort);
            assertFalse(token.equals(server.tokenHash()));
            String expected = String.format(Locale.ROOT, """
                - insert:
                    - id: mcp-mqtt-insight
                      name: '@deepseek-ai/dsh-mcp-client'
                      config:
                        serverName: mqtt_insight
                        transport: streamable-http
                        url: 'http://127.0.0.1:%d/mcp'
                        headers:
                          Authorization: 'Bearer <token>'
                """, server.port());
            assertEquals(expected, config.replace(token, "<token>"));

            assertEquals(401, post(server.port(), null, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}", null).statusCode());
            assertEquals(401, post(server.port(), token + "wrong", "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}", null).statusCode());
            assertEquals(403, post(server.port(), token, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}", "http://127.0.0.1").statusCode());
            assertEquals(405, request(server.port(), token, "GET", "", null).statusCode());
            assertEquals("POST", request(server.port(), token, "GET", "", null).headers().firstValue("Allow").orElse(""));

            JsonNode initialize = json(post(server.port(), token,
                "{\"jsonrpc\":\"2.0\",\"id\":\"init\",\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-06-18\"}}", null));
            assertEquals("init", initialize.path("id").asText());
            assertEquals("2025-06-18", initialize.path("result").path("protocolVersion").asText());
            assertTrue(initialize.path("result").path("capabilities").has("tools"));

            HttpResponse<String> notification = post(server.port(), token,
                "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}", null);
            assertEquals(202, notification.statusCode());
            assertEquals("", notification.body());

            JsonNode ping = json(post(server.port(), token, "{\"jsonrpc\":\"2.0\",\"id\":42,\"method\":\"ping\"}", null));
            assertEquals(42, ping.path("id").asInt());
            JsonNode toolList = json(post(server.port(), token, "{\"jsonrpc\":\"2.0\",\"id\":\"tools\",\"method\":\"tools/list\"}", null));
            assertEquals(8, toolList.path("result").path("tools").size());
            assertFalse(toolList.toString().contains(token));

            JsonNode unknownMethod = json(post(server.port(), token,
                "{\"jsonrpc\":\"2.0\",\"id\":\"unknown\",\"method\":\"unsupported\"}", null));
            assertEquals(-32601, unknownMethod.path("error").path("code").asInt());
            JsonNode invalidParams = json(post(server.port(), token,
                "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tools/call\",\"params\":{\"name\":\"list_connections\",\"arguments\":[]}}", null));
            assertEquals(-32602, invalidParams.path("error").path("code").asInt());
            JsonNode unknownTool = json(post(server.port(), token,
                "{\"jsonrpc\":\"2.0\",\"id\":\"tool\",\"method\":\"tools/call\",\"params\":{\"name\":\"missing\",\"arguments\":{}}}", null));
            assertTrue(unknownTool.path("result").path("isError").asBoolean());
            assertTrue(unknownTool.path("result").path("content").get(0).path("text").asText().contains("Unknown tool"));
            JsonNode unknownField = json(post(server.port(), token,
                "{\"jsonrpc\":\"2.0\",\"id\":\"field\",\"method\":\"tools/call\",\"params\":{\"name\":\"list_connections\",\"arguments\":{\"password\":\"secret\"}}}", null));
            assertTrue(unknownField.path("result").path("isError").asBoolean());
            JsonNode invalidTopic = json(post(server.port(), token,
                "{\"jsonrpc\":\"2.0\",\"id\":\"topic\",\"method\":\"tools/call\",\"params\":{\"name\":\"publish\",\"arguments\":{\"tabId\":\"missing\",\"topic\":\"a/+\",\"payload\":\"x\"}}}", null));
            assertTrue(invalidTopic.path("result").path("isError").asBoolean());

            JsonNode fallback = json(post(server.port(), token,
                "{\"jsonrpc\":\"2.0\",\"id\":\"fallback\",\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"unsupported\"}}", null));
            assertEquals("2025-11-25", fallback.path("result").path("protocolVersion").asText());
        }
    }

    @Test
    void resumesWithSavedPortAndTokenHash() throws Exception {
        Path configFile = temporaryDirectory.resolve("resume.yml");
        String token;
        int port;
        String tokenHash;
        try (McpServer first = McpServer.export(configFile, false)) {
            String config = Files.readString(configFile);
            token = capture(config, "Authorization: 'Bearer ([^']+)'");
            port = first.port();
            tokenHash = first.tokenHash();
        }
        try (McpServer resumed = McpServer.start(port, tokenHash)) {
            JsonNode ping = json(post(resumed.port(), token,
                "{\"jsonrpc\":\"2.0\",\"id\":\"resumed\",\"method\":\"ping\"}", null));
            assertEquals("resumed", ping.path("id").asText());
        }
    }

    @Test
    void refusesUnconfirmedOverwrite() throws Exception {
        Path configFile = temporaryDirectory.resolve("existing.yml");
        Files.writeString(configFile, "keep this pairing");
        assertThrows(IOException.class, () -> McpServer.export(configFile, false));
        assertEquals("keep this pairing", Files.readString(configFile));
    }

    @Test
    void listsNestedSavedProfilesWithoutCredentialsAndReportsUsefulToolErrors() throws Exception {
        Locale previousLocale = Locale.getDefault();
        SwingUtilities.invokeAndWait(() -> {
            FlatLightLaf.setup();
            LangUtil.setLocale(Locale.ENGLISH);
            MainWindowForm.instance();
        });
        List<ConnectionNode> connections = Configuration.instance().getConnections();
        List<ConnectionNode> previous = new ArrayList<>(connections);
        ConnectionNode group = new ConnectionNode("Nested test group");
        MqttProperties properties = new MqttProperties();
        properties.setName("Nested test profile");
        properties.setPassword("profile-secret-for-test");
        ConnectionNode profile = new ConnectionNode(properties);
        group.addChild(profile);
        connections.clear();
        connections.add(group);

        String tokenHash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
            .digest(TEST_TOKEN.getBytes(StandardCharsets.UTF_8)));
        try (McpServer server = McpServer.start(0, tokenHash)) {
            JsonNode toolCall = json(post(server.port(), TEST_TOKEN,
                "{\"jsonrpc\":\"2.0\",\"id\":\"list\",\"method\":\"tools/call\",\"params\":{\"name\":\"list_connections\",\"arguments\":{}}}", null));
            String content = toolCall.path("result").path("content").get(0).path("text").asText();
            JsonNode listed = JSON.readTree(content);
            assertEquals(profile.getId(), listed.path("connections").get(0).path("id").asText());
            assertEquals("Nested test profile", listed.path("connections").get(0).path("name").asText());
            assertEquals(0, listed.path("tabs").size());
            assertFalse(content.contains("profile-secret-for-test"));
            JsonNode numericId = json(post(server.port(), TEST_TOKEN,
                "{\"jsonrpc\":\"2.0\",\"id\":19,\"method\":\"tools/call\",\"params\":{\"name\":\"list_connections\"}}", null));
            assertEquals(19, numericId.path("id").asInt());
            assertTrue(numericId.path("result").has("content"));

            JsonNode missingTab = json(post(server.port(), TEST_TOKEN,
                "{\"jsonrpc\":\"2.0\",\"id\":\"missing\",\"method\":\"tools/call\",\"params\":{\"name\":\"select_tab\",\"arguments\":{\"tabId\":\"not-open\"}}}", null));
            assertTrue(missingTab.path("result").path("isError").asBoolean());
            assertTrue(missingTab.path("result").path("content").get(0).path("text").asText().contains("No open MQTT tab"));
        } finally {
            connections.clear();
            connections.addAll(previous);
            SwingUtilities.invokeAndWait(() -> LangUtil.setLocale(previousLocale));
        }
    }

    private static String capture(String text, String expression) {
        Matcher matcher = Pattern.compile(expression).matcher(text);
        assertTrue(matcher.find());
        return matcher.group(1);
    }

    private static JsonNode json(HttpResponse<String> response) throws IOException {
        return JSON.readTree(response.body());
    }

    private static HttpResponse<String> post(int port, String token, String body, String origin) throws Exception {
        return request(port, token, "POST", body, origin);
    }

    private static HttpResponse<String> request(int port, String token, String method, String body, String origin) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/mcp"))
            .header("Content-Type", "application/json; charset=utf-8");
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }
        if (origin != null) {
            builder.header("Origin", origin);
        }
        if ("POST".equals(method)) {
            builder.POST(HttpRequest.BodyPublishers.ofString(body));
        } else {
            builder.GET();
        }
        return CLIENT.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }
}
