package com.mqttinsight.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mqttinsight.codec.CodecSupport;
import com.mqttinsight.config.Configuration;
import com.mqttinsight.config.ConnectionNode;
import com.mqttinsight.exception.VerificationException;
import com.mqttinsight.mqtt.ConnectionStatus;
import com.mqttinsight.mqtt.MqttMessage;
import com.mqttinsight.mqtt.PublishedMqttMessage;
import com.mqttinsight.mqtt.Subscription;
import com.mqttinsight.ui.component.SubscriptionItem;
import com.mqttinsight.ui.form.MainWindowForm;
import com.mqttinsight.ui.form.panel.MqttInstanceTabPanel;
import com.mqttinsight.util.TopicUtil;
import com.mqttinsight.util.Utils;

import javax.swing.SwingUtilities;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.Callable;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

final class McpTools {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int OPERATION_TIMEOUT_SECONDS = 15;
    private static final int MAX_PREVIEW_BYTES = 4096;
    private final BooleanSupplier stopped;

    McpTools(BooleanSupplier stopped) {
        this.stopped = stopped;
    }

    ObjectNode listTools() {
        ObjectNode result = JSON.createObjectNode();
        ArrayNode tools = result.putArray("tools");
        tools.add(tool("list_connections", "List saved MQTT connections and open tabs with their IDs, selection, status and subscriptions.", schema()));
        tools.add(tool("connect", "Open a saved connection or reconnect a tab by ID. Poll list_connections for the final state.", schema(field("id", "string"))));
        tools.add(tool("select_tab", "Select an open MQTT tab without connecting.", schema(field("tabId", "string"))));
        tools.add(tool("disconnect", "Disconnect an open MQTT tab without closing it.", schema(field("tabId", "string"))));
        tools.add(tool("subscribe", "Subscribe the connected tab to an MQTT topic filter.", schema(field("tabId", "string"), field("topic", "string"), optionalInteger("qos", 0, 2))));
        tools.add(tool("unsubscribe", "Unsubscribe an active topic filter without deleting its history.", schema(field("tabId", "string"), field("topic", "string"))));
        tools.add(tool("publish", "Publish a UTF-8 message through the connected tab.", schema(field("tabId", "string"), field("topic", "string"), field("payload", "string"), optionalInteger("qos", 0, 2), optionalBoolean("retained"))));
        tools.add(tool("recent_messages", "Read the newest messages from a tab, including bounded UTF-8 payload previews.", schema(field("tabId", "string"), optionalInteger("limit", 1, 50))));
        return result;
    }

    ObjectNode call(String name, ObjectNode args) throws ToolException {
        validateFields(name, args);
        validateTopicArgument(name, args);
        if (stopped.getAsBoolean()) {
            throw new ToolException("The local MCP service is stopping.");
        }
        if (SwingUtilities.isEventDispatchThread()) {
            throw new ToolException("MCP tool calls must run outside the Swing event thread.");
        }

        return switch (name) {
            case "subscribe" -> subscribe(args);
            case "unsubscribe" -> unsubscribe(args);
            case "publish" -> publish(args);
            default -> await(onEdt(() -> dispatchImmediate(name, args)),
                "Outcome unknown: the desktop operation did not complete within 15 seconds.");
        };
    }

    private ObjectNode dispatchImmediate(String name, ObjectNode args) throws ToolException {
        return switch (name) {
            case "list_connections" -> buildConnections();
            case "connect" -> connect(string(args, "id"));
            case "select_tab" -> selectTab(string(args, "tabId"));
            case "disconnect" -> disconnect(string(args, "tabId"));
            case "recent_messages" -> recentMessages(args);
            default -> throw new ToolException("Unknown tool: " + name);
        };
    }

    private ObjectNode buildConnections() {
        ObjectNode result = JSON.createObjectNode();
        ArrayNode connections = result.putArray("connections");
        for (ConnectionNode node : savedConnections()) {
            ObjectNode connection = connections.addObject();
            connection.put("id", node.getId());
            connection.put("name", node.getName());
        }

        ArrayNode tabs = result.putArray("tabs");
        MainWindowForm window = MainWindowForm.instance();
        MqttInstanceTabPanel selected = window.getSelectedMqttTab();
        for (MqttInstanceTabPanel tab : window.getMqttTabs()) {
            ObjectNode value = tabs.addObject();
            value.put("tabId", tab.getMcpTabId());
            value.put("connectionId", tab.getProperties().getId());
            value.put("name", tab.getProperties().getName());
            value.put("selected", tab == selected);
            value.put("status", tab.getConnectionStatus().name());
            ArrayNode subscriptions = value.putArray("subscriptions");
            for (SubscriptionItem item : tab.getMcpSubscriptions()) {
                ObjectNode subscription = subscriptions.addObject();
                subscription.put("topic", item.getSubscription().getTopic());
                subscription.put("qos", item.getSubscription().getQos());
                subscription.put("subscribed", item.isSubscribed());
            }
        }
        return result;
    }

    private ObjectNode connect(String id) throws ToolException {
        MainWindowForm window = MainWindowForm.instance();
        List<MqttInstanceTabPanel> tabs = window.getMqttTabs();
        MqttInstanceTabPanel directTab = tabs.stream()
            .filter(tab -> tab.getMcpTabId().equals(id)).findFirst().orElse(null);
        if (directTab != null) {
            window.selectMqttTab(directTab);
            return requestConnect(directTab);
        }

        ConnectionNode connection = savedConnections().stream()
            .filter(node -> node.getId().equals(id)).findFirst().orElse(null);
        if (connection == null) {
            throw new ToolException("No saved connection or open tab has that ID.");
        }
        List<MqttInstanceTabPanel> matches = tabs.stream()
            .filter(tab -> tab.getProperties().getId().equals(id)).toList();
        if (matches.size() > 1) {
            throw new ToolException("Multiple open tabs use this connection. Use a tabId from list_connections.");
        }
        if (!matches.isEmpty()) {
            MqttInstanceTabPanel tab = matches.get(0);
            window.selectMqttTab(tab);
            return requestConnect(tab);
        }
        window.addTabActionPerformed(connection.getProperties(), () -> { });
        return status("opening", "connectionId", id);
    }

    private ObjectNode requestConnect(MqttInstanceTabPanel tab) throws ToolException {
        ConnectionStatus state = tab.getConnectionStatus();
        if (state == ConnectionStatus.DISCONNECTING) {
            throw new ToolException("The MQTT tab is disconnecting; retry after it becomes disconnected.");
        }
        if (state == ConnectionStatus.CONNECTING) {
            return status("connecting", "tabId", tab.getMcpTabId());
        }
        if (state == ConnectionStatus.CONNECTED && tab.isConnected()) {
            return status("connected", "tabId", tab.getMcpTabId());
        }
        tab.connect();
        return status("requested", "tabId", tab.getMcpTabId());
    }

    private ObjectNode selectTab(String tabId) throws ToolException {
        MqttInstanceTabPanel tab = findTab(tabId);
        MainWindowForm.instance().selectMqttTab(tab);
        return status("selected", "tabId", tabId);
    }

    private ObjectNode disconnect(String tabId) throws ToolException {
        MqttInstanceTabPanel tab = connectedTab(tabId);
        tab.disconnect(false);
        return status("requested", "tabId", tabId);
    }

    private ObjectNode subscribe(ObjectNode args) throws ToolException {
        String tabId = string(args, "tabId");
        String topic = string(args, "topic");
        int qos = integer(args, "qos", 0);
        return awaitAcknowledgement("subscribe", tabId, (tab, done) -> {
            SubscriptionItem existing = tab.getMcpSubscriptions().stream()
                .filter(item -> item.getSubscription().getTopic().equals(topic)).findFirst().orElse(null);
            if (existing != null) {
                if (existing.isSubscribed()) {
                    throw new ToolException("The topic filter is already active.");
                }
                if (existing.getSubscription().getQos() != qos) {
                    throw new ToolException("Close the inactive subscription item in the UI before changing QoS.");
                }
            }
            Subscription subscription = existing == null
                ? new Subscription(tab, topic, qos, CodecSupport.DEFAULT, Utils.generateRandomColor())
                : existing.getSubscription();
            tab.subscribe(subscription, done);
        });
    }

    private ObjectNode unsubscribe(ObjectNode args) throws ToolException {
        String tabId = string(args, "tabId");
        String topic = string(args, "topic");
        return awaitAcknowledgement("unsubscribe", tabId, (tab, done) -> {
            SubscriptionItem item = tab.getMcpSubscriptions().stream()
                .filter(value -> value.getSubscription().getTopic().equals(topic) && value.isSubscribed())
                .findFirst().orElse(null);
            if (item == null) {
                throw new ToolException("No active subscription has that exact topic filter.");
            }
            tab.unsubscribe(item.getSubscription(), success -> SwingUtilities.invokeLater(() -> {
                if (success) {
                    item.setSubscribed(false);
                }
                done.accept(success);
            }));
        });
    }

    private ObjectNode publish(ObjectNode args) throws ToolException {
        String tabId = string(args, "tabId");
        String topic = string(args, "topic");
        String payload = string(args, "payload");
        int qos = integer(args, "qos", 0);
        boolean retained = bool(args, "retained", false);
        byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
        PublishedMqttMessage message = PublishedMqttMessage.of(
            topic, bytes, qos, retained, CodecSupport.PLAIN
        );
        return awaitAcknowledgement("publish", tabId,
            (tab, done) -> tab.publishMessage(message, done));
    }

    private ObjectNode recentMessages(ObjectNode args) throws ToolException {
        String tabId = string(args, "tabId");
        int limit = integer(args, "limit", 10);
        MqttInstanceTabPanel tab = findTab(tabId);
        List<MqttMessage> messages = tab.getMessage();
        ObjectNode result = JSON.createObjectNode();
        ArrayNode output = result.putArray("messages");
        synchronized (messages) {
            for (int index = messages.size() - 1; index >= 0 && output.size() < limit; index--) {
                MqttMessage message = messages.get(index);
                byte[] payload = message.payloadAsBytes();
                ObjectNode value = output.addObject();
                value.put("topic", message.getTopic());
                value.put("type", message.getMessageType().name());
                value.put("timestamp", message.getTimestamp());
                value.put("qos", message.getQos());
                value.put("retained", message.isRetained());
                value.put("payloadPreview", preview(payload));
                value.put("truncated", payload.length > MAX_PREVIEW_BYTES);
            }
        }
        return result;
    }

    private ObjectNode awaitAcknowledgement(
        String operation,
        String tabId,
        MqttSubmission submission
    ) throws ToolException {
        CompletableFuture<Boolean> acknowledgement = new CompletableFuture<>();
        SwingUtilities.invokeLater(() -> {
            if (acknowledgement.isDone() || stopped.getAsBoolean()) {
                acknowledgement.cancel(false);
                return;
            }
            try {
                submission.submit(connectedTab(tabId), acknowledgement::complete);
            } catch (Exception exception) {
                acknowledgement.completeExceptionally(exception instanceof ToolException
                    ? exception : new ToolException("The MQTT " + operation + " request could not be started."));
            }
        });
        Boolean success = await(acknowledgement,
            "Outcome unknown: the MQTT " + operation + " request was not confirmed within 15 seconds.");
        if (!Boolean.TRUE.equals(success)) {
            throw new ToolException("The MQTT " + operation + " request failed; success was not confirmed.");
        }
        return status("confirmed", "tabId", tabId);
    }

    private CompletableFuture<ObjectNode> onEdt(Callable<ObjectNode> operation) {
        CompletableFuture<ObjectNode> result = new CompletableFuture<>();
        SwingUtilities.invokeLater(() -> {
            if (result.isDone() || stopped.getAsBoolean()) {
                result.cancel(false);
                return;
            }
            try {
                result.complete(operation.call());
            } catch (Exception exception) {
                result.completeExceptionally(exception instanceof ToolException
                    ? exception : new ToolException("The requested desktop operation could not be completed."));
            }
        });
        return result;
    }

    private <T> T await(CompletableFuture<T> future, String timeoutMessage) throws ToolException {
        try {
            return future.get(OPERATION_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (TimeoutException exception) {
            future.cancel(false);
            throw new ToolException(timeoutMessage);
        } catch (InterruptedException exception) {
            future.cancel(false);
            Thread.currentThread().interrupt();
            throw new ToolException("The request was interrupted before completion.");
        } catch (ExecutionException exception) {
            if (exception.getCause() instanceof ToolException toolException) {
                throw toolException;
            }
            throw new ToolException("The requested MQTT operation could not be completed.");
        } catch (CancellationException exception) {
            throw new ToolException("The local MCP service stopped before the request completed.");
        }
    }

    private MqttInstanceTabPanel connectedTab(String tabId) throws ToolException {
        MqttInstanceTabPanel tab = findTab(tabId);
        if (!tab.isConnected() || tab.getConnectionStatus() != ConnectionStatus.CONNECTED) {
            throw new ToolException("The selected MQTT tab is not connected.");
        }
        return tab;
    }

    private MqttInstanceTabPanel findTab(String tabId) throws ToolException {
        return MainWindowForm.instance().getMqttTabs().stream()
            .filter(tab -> tab.getMcpTabId().equals(tabId)).findFirst()
            .orElseThrow(() -> new ToolException("No open MQTT tab has that tabId."));
    }

    private List<ConnectionNode> savedConnections() {
        List<ConnectionNode> result = new ArrayList<>();
        for (ConnectionNode node : Configuration.instance().getConnections()) {
            collectConnections(node, result);
        }
        return result;
    }

    private void collectConnections(ConnectionNode node, List<ConnectionNode> result) {
        if (node.isGroup()) {
            for (ConnectionNode child : node.getChildren()) {
                collectConnections(child, result);
            }
        } else {
            result.add(node);
        }
    }

    private static void validateTopicArgument(String name, ObjectNode args) throws ToolException {
        if ("subscribe".equals(name) || "unsubscribe".equals(name)) {
            validateTopic(string(args, "topic"), true);
        } else if ("publish".equals(name)) {
            validateTopic(string(args, "topic"), false);
        }
    }

    private static void validateTopic(String topic, boolean filter) throws ToolException {
        if (topic.isEmpty() || topic.indexOf('\0') >= 0
            || topic.getBytes(StandardCharsets.UTF_8).length > 65535) {
            throw new ToolException("The MQTT topic must be non-empty, contain no NUL, and be at most 65,535 UTF-8 bytes.");
        }
        if (!filter && (topic.indexOf('#') >= 0 || topic.indexOf('+') >= 0)) {
            throw new ToolException("Published topic names cannot contain MQTT wildcards.");
        }
        if (filter) {
            try {
                TopicUtil.validate(topic);
            } catch (VerificationException exception) {
                throw new ToolException("The MQTT topic filter is invalid.");
            }
        }
    }

    private static String preview(byte[] payload) {
        int length = Math.min(payload.length, MAX_PREVIEW_BYTES);
        if (length < payload.length && length > 0) {
            int start = length - 1;
            while (start > 0 && (payload[start] & 0xc0) == 0x80) {
                start--;
            }
            int lead = payload[start] & 0xff;
            int sequenceLength = lead >= 0xf0 ? 4 : lead >= 0xe0 ? 3 : lead >= 0xc2 ? 2 : 1;
            if (start + sequenceLength > length) {
                length = start;
            }
        }
        return new String(payload, 0, length, StandardCharsets.UTF_8);
    }

    private void validateFields(String name, ObjectNode args) throws ToolException {
        Map<String, String> required = switch (name) {
            case "list_connections" -> Map.of();
            case "connect" -> Map.of("id", "string");
            case "select_tab", "disconnect", "recent_messages" -> Map.of("tabId", "string");
            case "subscribe", "unsubscribe" -> Map.of("tabId", "string", "topic", "string");
            case "publish" -> Map.of("tabId", "string", "topic", "string", "payload", "string");
            default -> throw new ToolException("Unknown tool: " + name);
        };
        List<String> allowed = new ArrayList<>(required.keySet());
        switch (name) {
            case "subscribe" -> allowed.add("qos");
            case "publish" -> {
                allowed.add("qos");
                allowed.add("retained");
            }
            case "recent_messages" -> allowed.add("limit");
            default -> { }
        }
        List<String> keys = new ArrayList<>();
        args.fieldNames().forEachRemaining(keys::add);
        for (String key : keys) {
            if (!allowed.contains(key)) {
                throw new ToolException("Unknown argument: " + key);
            }
        }
        for (Map.Entry<String, String> field : required.entrySet()) {
            if (!args.has(field.getKey()) || !args.get(field.getKey()).isTextual()) {
                throw new ToolException("Required field '" + field.getKey() + "' must be a string.");
            }
        }
        if (args.has("qos") && (!args.get("qos").isIntegralNumber() || !args.get("qos").canConvertToInt()
            || args.get("qos").asInt() < 0 || args.get("qos").asInt() > 2)) {
            throw new ToolException("qos must be an integer from 0 to 2.");
        }
        if (args.has("limit") && (!args.get("limit").isIntegralNumber() || !args.get("limit").canConvertToInt()
            || args.get("limit").asInt() < 1 || args.get("limit").asInt() > 50)) {
            throw new ToolException("limit must be an integer from 1 to 50.");
        }
        if (args.has("retained") && !args.get("retained").isBoolean()) {
            throw new ToolException("retained must be a boolean.");
        }
    }

    private static String string(ObjectNode args, String name) throws ToolException {
        if (!args.has(name) || !args.get(name).isTextual()) {
            throw new ToolException("Required field '" + name + "' must be a string.");
        }
        return args.get(name).asText();
    }

    private static int integer(ObjectNode args, String name, int defaultValue) {
        return args.path(name).asInt(defaultValue);
    }

    private static boolean bool(ObjectNode args, String name, boolean defaultValue) {
        return args.path(name).asBoolean(defaultValue);
    }

    private static ObjectNode status(String state, String field, String id) {
        ObjectNode result = JSON.createObjectNode();
        result.put("status", state);
        result.put(field, id);
        return result;
    }

    private static ObjectNode tool(String name, String description, ObjectNode inputSchema) {
        ObjectNode tool = JSON.createObjectNode();
        tool.put("name", name);
        tool.put("description", description);
        tool.set("inputSchema", inputSchema);
        return tool;
    }

    private static ObjectNode schema(ObjectNode... fields) {
        ObjectNode schema = JSON.createObjectNode();
        schema.put("type", "object");
        ObjectNode properties = schema.putObject("properties");
        ArrayNode required = schema.putArray("required");
        for (ObjectNode field : fields) {
            String name = field.path("name").asText();
            boolean optional = field.path("optional").asBoolean();
            field.remove("name");
            field.remove("optional");
            properties.set(name, field);
            if (!optional) {
                required.add(name);
            }
        }
        schema.put("additionalProperties", false);
        return schema;
    }

    private static ObjectNode field(String name, String type) {
        ObjectNode field = JSON.createObjectNode();
        field.put("name", name);
        field.put("type", type);
        return field;
    }

    private static ObjectNode optionalInteger(String name, int minimum, int maximum) {
        ObjectNode field = field(name, "integer");
        field.put("minimum", minimum);
        field.put("maximum", maximum);
        field.put("optional", true);
        return field;
    }

    private static ObjectNode optionalBoolean(String name) {
        ObjectNode field = field(name, "boolean");
        field.put("optional", true);
        return field;
    }

    @FunctionalInterface
    private interface MqttSubmission {
        void submit(MqttInstanceTabPanel tab, Consumer<Boolean> done) throws ToolException;
    }

    static final class ToolException extends Exception {
        ToolException(String message) {
            super(message);
        }
    }
}
