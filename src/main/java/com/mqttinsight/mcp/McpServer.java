package com.mqttinsight.mcp;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

public final class McpServer implements AutoCloseable {
    private static final int MAX_BODY_SIZE = 256 * 1024;
    private static final String ENDPOINT = "/mcp";
    private static final String LATEST_PROTOCOL_VERSION = "2025-11-25";
    private static final Set<String> SUPPORTED_PROTOCOL_VERSIONS = Set.of(
        LATEST_PROTOCOL_VERSION, "2025-06-18", "2025-03-26"
    );
    private static final ObjectMapper JSON = new ObjectMapper(
        JsonFactory.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build()
    ).enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final SecureRandom RANDOM = new SecureRandom();

    private final HttpServer server;
    private final ThreadPoolExecutor executor;
    private final String tokenHash;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final McpTools tools;

    private McpServer(HttpServer server, String tokenHash) {
        this.server = server;
        this.tokenHash = tokenHash;
        this.executor = new ThreadPoolExecutor(
            4, 4, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(64), task -> {
                Thread thread = new Thread(task, "mqtt-insight-mcp");
                thread.setDaemon(true);
                return thread;
            }, new ThreadPoolExecutor.AbortPolicy()
        );
        this.tools = new McpTools(closed::get);
        server.setExecutor(executor);
        server.createContext(ENDPOINT, this::handle);
        server.start();
    }

    public static McpServer start(int port, String tokenHash) throws IOException {
        if (tokenHash == null || !tokenHash.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("A SHA-256 token digest is required.");
        }
        HttpServer server = HttpServer.create(
            new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 0
        );
        try {
            return new McpServer(server, tokenHash);
        } catch (RuntimeException exception) {
            server.stop(0);
            throw exception;
        }
    }

    public static McpServer export(Path target, boolean replace) throws IOException {
        byte[] tokenBytes = new byte[32];
        RANDOM.nextBytes(tokenBytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(tokenBytes);
        String tokenHash = sha256(token);
        Path absoluteTarget = target.toAbsolutePath().normalize();
        Path parent = absoluteTarget.getParent();
        if (parent == null || !Files.isDirectory(parent)) {
            throw new IOException("The selected directory does not exist.");
        }
        if (Files.isSymbolicLink(absoluteTarget)) {
            throw new IOException("Symbolic-link targets are not supported.");
        }
        if (Files.exists(absoluteTarget) && !replace) {
            throw new IOException("The selected file already exists.");
        }

        McpServer newServer = start(0, tokenHash);
        Path temporary = null;
        try {
            temporary = Files.createTempFile(parent, ".mqtt-insight-", ".tmp");
            setPrivatePermissions(temporary);
            String config = String.format(Locale.ROOT, """
                - insert:
                    - id: mcp-mqtt-insight
                      name: '@deepseek-ai/dsh-mcp-client'
                      config:
                        serverName: mqtt_insight
                        transport: streamable-http
                        url: 'http://127.0.0.1:%d/mcp'
                        headers:
                          Authorization: 'Bearer %s'
                """, newServer.port(), token);
            Files.writeString(temporary, config, StandardCharsets.UTF_8);
            moveConfig(temporary, absoluteTarget, replace);
            temporary = null;
            return newServer;
        } catch (IOException | RuntimeException exception) {
            newServer.close();
            throw exception;
        } finally {
            if (temporary != null) {
                Files.deleteIfExists(temporary);
            }
        }
    }

    public int port() {
        return server.getAddress().getPort();
    }

    public String tokenHash() {
        return tokenHash;
    }

    private static void setPrivatePermissions(Path path) throws IOException {
        try {
            Files.setPosixFilePermissions(path, Set.of(
                PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE
            ));
        } catch (UnsupportedOperationException ignored) {
            // The platform does not expose POSIX file permissions.
        }
    }

    private static void moveConfig(Path temporary, Path target, boolean replace) throws IOException {
        if (!replace) {
            Files.move(temporary, target);
            return;
        }
        try {
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException exception) {
            Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static String sha256(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception exception) {
            throw new IllegalStateException("SHA-256 is unavailable.", exception);
        }
    }

    private void handle(HttpExchange exchange) throws IOException {
        try {
            if (exchange.getRequestHeaders().containsKey("Origin")) {
                respond(exchange, 403, null);
                return;
            }
            if (!authorized(exchange)) {
                respond(exchange, 401, null);
                return;
            }
            if (!ENDPOINT.equals(exchange.getRequestURI().getPath())) {
                respond(exchange, 404, null);
                return;
            }
            if (!"POST".equals(exchange.getRequestMethod())) {
                exchange.getResponseHeaders().set("Allow", "POST");
                respond(exchange, 405, null);
                return;
            }
            String contentType = exchange.getRequestHeaders().getFirst("Content-Type");
            if (contentType == null || !contentType.split(";", 2)[0].trim().equalsIgnoreCase("application/json")) {
                respond(exchange, 415, null);
                return;
            }
            byte[] body = readBounded(exchange.getRequestBody());
            if (body == null) {
                respond(exchange, 413, null);
                return;
            }
            process(exchange, body);
        } finally {
            exchange.close();
        }
    }

    private boolean authorized(HttpExchange exchange) {
        String authorization = exchange.getRequestHeaders().getFirst("Authorization");
        if (authorization == null || !authorization.startsWith("Bearer ")) {
            return false;
        }
        try {
            byte[] supplied = MessageDigest.getInstance("SHA-256")
                .digest(authorization.substring(7).getBytes(StandardCharsets.UTF_8));
            byte[] expected = HexFormat.of().parseHex(tokenHash);
            return MessageDigest.isEqual(expected, supplied);
        } catch (Exception exception) {
            return false;
        }
    }

    private byte[] readBounded(InputStream input) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int total = 0;
        int count;
        while ((count = input.read(buffer)) != -1) {
            total += count;
            if (total > MAX_BODY_SIZE) {
                return null;
            }
            output.write(buffer, 0, count);
        }
        return output.toByteArray();
    }

    private void process(HttpExchange exchange, byte[] body) throws IOException {
        JsonNode request;
        try {
            request = JSON.readTree(body);
        } catch (IOException exception) {
            respondJson(exchange, 400, error(null, -32700, "Parse error"));
            return;
        }
        if (request == null || !request.isObject()
            || !"2.0".equals(request.path("jsonrpc").asText())
            || !request.path("method").isTextual()) {
            respondJson(exchange, 400, error(null, -32600, "Invalid Request"));
            return;
        }

        boolean hasId = request.has("id");
        JsonNode id = request.get("id");
        if (!hasId) {
            respond(exchange, 202, null);
            return;
        }
        if (id == null || !(id.isTextual() || id.isNumber())) {
            respondJson(exchange, 400, error(null, -32600, "Invalid Request"));
            return;
        }
        if (request.has("params") && !request.get("params").isObject()) {
            respondJson(exchange, 200, error(id, -32602, "Invalid params"));
            return;
        }
        ObjectNode params = request.path("params").isObject()
            ? (ObjectNode) request.get("params") : JSON.createObjectNode();
        String method = request.path("method").asText();
        ObjectNode result;
        try {
            result = switch (method) {
                case "initialize" -> initialize(params);
                case "ping" -> JSON.createObjectNode();
                case "tools/list" -> tools.listTools();
                case "tools/call" -> callTool(params);
                default -> null;
            };
        } catch (InvalidParamsException exception) {
            respondJson(exchange, 200, error(id, -32602, "Invalid params"));
            return;
        }
        if (result == null) {
            respondJson(exchange, 200, error(id, -32601, "Method not found"));
            return;
        }
        ObjectNode response = JSON.createObjectNode();
        response.put("jsonrpc", "2.0");
        response.set("id", id);
        response.set("result", result);
        respondJson(exchange, 200, response);
    }

    private ObjectNode initialize(ObjectNode params) {
        String requested = params.path("protocolVersion").asText();
        String negotiated = SUPPORTED_PROTOCOL_VERSIONS.contains(requested)
            ? requested : LATEST_PROTOCOL_VERSION;
        ObjectNode result = JSON.createObjectNode();
        result.put("protocolVersion", negotiated);
        result.set("capabilities", JSON.createObjectNode().set("tools", JSON.createObjectNode()));
        ObjectNode serverInfo = JSON.createObjectNode();
        serverInfo.put("name", "mqtt_insight");
        serverInfo.put("version", "1.0.0");
        result.set("serverInfo", serverInfo);
        return result;
    }

    private ObjectNode callTool(ObjectNode params) throws InvalidParamsException {
        JsonNode name = params.get("name");
        JsonNode arguments = params.get("arguments");
        if (name == null || !name.isTextual() || arguments != null && !arguments.isObject()) {
            throw new InvalidParamsException();
        }
        ObjectNode toolArguments = arguments == null ? JSON.createObjectNode() : (ObjectNode) arguments;
        try {
            String serialized = JSON.writeValueAsString(tools.call(name.asText(), toolArguments));
            return toolResult(serialized, false);
        } catch (McpTools.ToolException exception) {
            return toolResult(exception.getMessage(), true);
        } catch (IOException exception) {
            return toolResult("The tool result could not be serialized.", true);
        }
    }

    private ObjectNode toolResult(String textValue, boolean isError) {
        ObjectNode result = JSON.createObjectNode();
        ArrayNode content = JSON.createArrayNode();
        ObjectNode text = JSON.createObjectNode();
        text.put("type", "text");
        text.put("text", textValue);
        content.add(text);
        result.set("content", content);
        if (isError) {
            result.put("isError", true);
        }
        return result;
    }

    private ObjectNode error(JsonNode id, int code, String message) {
        ObjectNode response = JSON.createObjectNode();
        response.put("jsonrpc", "2.0");
        if (id == null) {
            response.putNull("id");
        } else {
            response.set("id", id);
        }
        ObjectNode error = JSON.createObjectNode();
        error.put("code", code);
        error.put("message", message);
        response.set("error", error);
        return response;
    }

    private void respondJson(HttpExchange exchange, int status, ObjectNode response) throws IOException {
        byte[] bytes = JSON.writeValueAsBytes(response);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private void respond(HttpExchange exchange, int status, ObjectNode response) throws IOException {
        if (response == null) {
            exchange.sendResponseHeaders(status, -1);
        } else {
            respondJson(exchange, status, response);
        }
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            server.stop(0);
            executor.shutdownNow();
        }
    }

    private static final class InvalidParamsException extends Exception {
    }
}
