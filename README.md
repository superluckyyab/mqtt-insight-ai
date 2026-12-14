<img src="assets/logo.png" alt="logo" width="32"/> MqttInsight - MQTT Client GUI
--
![JDK](https://img.shields.io/badge/JDK-17-blue.svg)
![Apache 2.0](https://img.shields.io/badge/Apache-2.0-blue.svg)
[![Release](https://img.shields.io/github/v/release/ptma/mqtt-insight.svg)](https://github.com/ptma/mqtt-insight/releases)
![](https://img.shields.io/github/downloads/ptma/mqtt-insight/total.svg)

MqttInsight is an open source cross platform MQTT desktop client.

## Features:

* Supports MQTT3 and MQTT5;
* Supports Websocket;
* Switchable table and dialogue message views;
* Topic hierarchy visualization;
* Supports Node.js JavaScript (Supported by [Javet](https://github.com/caoccao/Javet));
* Built in message codecs such as PlainText, JSON, XML, HEX, Base64, Protobuf, Message Pack, Avro, Hessian, Hessian2,
  and Kryo;
* Supports codecs through Java SPI;
* Supports codecs written in JavaScript;
* Provides charts such as message quantity statistics, message load statistics, and message content statistics;
* Message search and filtering.

## DeepSeek Harness MCP control

Choose **MCP → Download MCP Configuration (dsh)...** to export `mqtt-insight.cordis.yml`. Confirm the local-control warning and keep this file private: its bearer token lets a holder control saved and open connections and read or publish MQTT messages. The MCP endpoint listens only on `127.0.0.1`.

Start the app, then run `dsh web --patch "<absolute-path-to-mqtt-insight.cordis.yml>"`. Keep MqttInsight open while using the `list_connections`, `connect`, `select_tab`, `disconnect`, `subscribe`, `unsubscribe`, `publish`, and `recent_messages` tools. Connection IDs and tab IDs are available from `list_connections`.

When running DeepSeek Harness from its source tree, run `pnpm dsh web --patch "<absolute-path>"` from the repository root.

**MCP → Enable local MCP control** closes or resumes the listener and its enabled state persists across app restarts. Turn it off to stop local control immediately. Exporting another configuration replaces the active pairing and invalidates the previous token; keep the newly exported file private.

## Screenshots

![Screenshot1](screenshots/table_view.png)
![Screenshot1](screenshots/dialogue_view.png)
![Chart1](screenshots/chart1.png)
![Chart2](screenshots/chart2.png)
![Chart3](screenshots/chart3.png)

## Documents

* [Scripting](doc/Scripting.md)
* [Changelog](doc/Changelog.md)
