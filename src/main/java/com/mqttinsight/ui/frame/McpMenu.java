package com.mqttinsight.ui.frame;

import com.mqttinsight.config.ConfKeys;
import com.mqttinsight.config.Configuration;
import com.mqttinsight.mcp.McpServer;
import com.mqttinsight.util.LangUtil;
import com.mqttinsight.util.Utils;

import javax.swing.JCheckBoxMenuItem;
import javax.swing.JFileChooser;
import javax.swing.JLabel;
import javax.swing.JMenu;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;
import javax.swing.SwingConstants;
import javax.swing.filechooser.FileNameExtensionFilter;
import java.awt.BorderLayout;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

public final class McpMenu extends JMenu {
    private final JCheckBoxMenuItem enabledItem;
    private McpServer server;

    public McpMenu() {
        super(LangUtil.getString("McpMenu"));

        add(Utils.UI.createMenuItem(LangUtil.getString("McpDownload"), event -> exportConfig()));
        enabledItem = new JCheckBoxMenuItem();
        Utils.UI.buttonText(enabledItem, LangUtil.getString("McpEnable"));
        enabledItem.setSelected(Configuration.instance().getBoolean(ConfKeys.MCP_ENABLED, false));
        enabledItem.addActionListener(event -> toggleEnabled());
        add(enabledItem);
        updateEnabledItem();
    }

    public void resumeIfEnabled() {
        if (!Configuration.instance().getBoolean(ConfKeys.MCP_ENABLED, false)) {
            return;
        }
        try {
            server = McpServer.start(savedPort(), savedTokenHash());
            enabledItem.setSelected(true);
        } catch (IOException | IllegalArgumentException exception) {
            enabledItem.setSelected(false);
            showError("McpResumeFailed");
        }
    }

    public void stop() {
        if (server != null) {
            server.close();
            server = null;
        }
    }

    private void exportConfig() {
        if (!confirmSecurityWarning()) {
            return;
        }
        JFileChooser chooser = new JFileChooser();
        chooser.setDialogTitle(LangUtil.getString("McpDownload"));
        chooser.setSelectedFile(new java.io.File("mqtt-insight.cordis.yml"));
        chooser.setAcceptAllFileFilterUsed(false);
        chooser.addChoosableFileFilter(new FileNameExtensionFilter(
            LangUtil.getString("McpYamlFilter"), "yml", "yaml"
        ));
        if (chooser.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) {
            return;
        }

        Path target = withYamlExtension(chooser.getSelectedFile().toPath());
        boolean replace = false;
        if (Files.exists(target)) {
            int answer = Utils.Message.confirm(String.format(
                LangUtil.getString("FileExists"), target.getFileName()
            ));
            if (answer != JOptionPane.YES_OPTION) {
                return;
            }
            replace = true;
        }

        try {
            McpServer newServer = McpServer.export(target, replace);
            McpServer previous = server;
            server = newServer;
            Configuration.instance().set(ConfKeys.MCP_PORT, server.port());
            Configuration.instance().set(ConfKeys.MCP_TOKEN_HASH, server.tokenHash());
            Configuration.instance().set(ConfKeys.MCP_ENABLED, true);
            Configuration.instance().save();
            if (previous != null) {
                previous.close();
            }
            enabledItem.setSelected(true);
            updateEnabledItem();
            showCommand(target);
        } catch (IOException | RuntimeException exception) {
            showError("McpExportFailed");
        }
    }

    private void toggleEnabled() {
        if (enabledItem.isSelected()) {
            if (!confirmSecurityWarning()) {
                enabledItem.setSelected(false);
                return;
            }
            try {
                server = McpServer.start(savedPort(), savedTokenHash());
                Configuration.instance().set(ConfKeys.MCP_ENABLED, true);
                Configuration.instance().save();
            } catch (IOException | IllegalArgumentException exception) {
                enabledItem.setSelected(false);
                Configuration.instance().set(ConfKeys.MCP_ENABLED, false);
                Configuration.instance().save();
                showError("McpResumeFailed");
            }
        } else {
            stop();
            Configuration.instance().set(ConfKeys.MCP_ENABLED, false);
            Configuration.instance().save();
        }
        updateEnabledItem();
    }

    private int savedPort() {
        Integer port = Configuration.instance().getInt(ConfKeys.MCP_PORT, 0);
        if (port == null || port < 1 || port > 65535) {
            throw new IllegalArgumentException("No saved MCP pairing is available.");
        }
        return port;
    }

    private String savedTokenHash() {
        String hash = Configuration.instance().getString(ConfKeys.MCP_TOKEN_HASH, "");
        if (hash == null || !hash.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("No saved MCP pairing is available.");
        }
        return hash;
    }

    private void updateEnabledItem() {
        Integer port = Configuration.instance().getInt(ConfKeys.MCP_PORT, 0);
        boolean paired = port != null && port > 0 && savedHashAvailable();
        enabledItem.setEnabled(paired);
        if (!paired) {
            enabledItem.setSelected(false);
        }
    }

    private boolean savedHashAvailable() {
        String hash = Configuration.instance().getString(ConfKeys.MCP_TOKEN_HASH, "");
        return hash != null && hash.matches("[0-9a-f]{64}");
    }

    private boolean confirmSecurityWarning() {
        return Utils.Message.confirm(LangUtil.getString("McpSecurityWarning")) == JOptionPane.YES_OPTION;
    }

    private void showCommand(Path target) {
        String command = "dsh web --patch " + shellQuote(target.toAbsolutePath().normalize().toString());
        JTextArea commandArea = new JTextArea(command, 2, 56);
        commandArea.setEditable(false);
        commandArea.setLineWrap(true);
        commandArea.setWrapStyleWord(true);
        commandArea.setBorder(javax.swing.BorderFactory.createEmptyBorder(8, 8, 8, 8));
        JPanel panel = new JPanel(new BorderLayout(0, 8));
        JLabel guidance = new JLabel(LangUtil.getString("McpRunGuidance"), SwingConstants.LEADING);
        panel.add(guidance, BorderLayout.NORTH);
        panel.add(new JScrollPane(commandArea), BorderLayout.CENTER);
        JOptionPane.showMessageDialog(this, panel, LangUtil.getString("McpDownload"), JOptionPane.INFORMATION_MESSAGE);
    }

    private static String shellQuote(String value) {
        if (System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win")) {
            return "'" + value.replace("'", "''") + "'";
        }
        return "'" + value.replace("'", "'\"'\"'") + "'";
    }

    private Path withYamlExtension(Path path) {
        String fileName = path.getFileName().toString();
        if (fileName.toLowerCase().endsWith(".yml") || fileName.toLowerCase().endsWith(".yaml")) {
            return path;
        }
        return path.resolveSibling(fileName + ".yml");
    }

    private void showError(String key) {
        JOptionPane.showMessageDialog(this, LangUtil.getString(key),
            LangUtil.getString("McpMenu"), JOptionPane.ERROR_MESSAGE);
    }
}
