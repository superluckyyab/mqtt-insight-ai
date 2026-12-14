<img src="assets/logo.png" alt="logo" width="32"/> MqttInsight
--
![JDK](https://img.shields.io/badge/JDK-17-blue.svg)
![Apache 2.0](https://img.shields.io/badge/Apache-2.0-blue.svg)
[![Release](https://img.shields.io/github/v/release/ptma/mqtt-insight.svg)](https://github.com/ptma/mqtt-insight/releases)
![](https://img.shields.io/github/downloads/ptma/mqtt-insight/total.svg)

MqttInsight 是开源跨平台的 MQTT 图形客户端.

## 主要功能

* 支持 MQTT3、MQTT5；
* 支持 Websocket；
* 支持表格和对话两种消息视图；
* 主题层次结构可视化；
* 支持 Node.js 脚本 (由 Javet 提供支持)；
* 内置 PlainText、JSON、XML、HEX、Base64、Protobuf、MessagePack、Avro、Hessian、Hessian2 和 Kryo 等消息编解码；
* 支持通过 SPI 扩展编解码器；
* 支持 Javascript 编解码器；
* 支持消息数量、消息负载、消息内容等统计图表；
* 消息搜索和过滤。

## DeepSeek Harness MCP 控制

选择 **MCP → 下载 MCP 配置 (dsh)...** 导出 `mqtt-insight.cordis.yml`。确认本机控制安全提示，并妥善保管此文件：持有者可以控制已保存和已打开的连接，也可以读取或发布 MQTT 消息。MCP 服务仅监听 `127.0.0.1`。

启动应用后，运行 `dsh web --patch "<mqtt-insight.cordis.yml 的绝对路径>"`。使用期间请保持 MqttInsight 运行。可调用 `list_connections`、`connect`、`select_tab`、`disconnect`、`subscribe`、`unsubscribe`、`publish` 和 `recent_messages` 工具；连接 ID 和标签页 ID 可通过 `list_connections` 获取。

从 DeepSeek Harness 源码树运行时，请在仓库根目录执行 `pnpm dsh web --patch "<绝对路径>"`。

**MCP → 启用本机 MCP 控制** 可立即关闭或恢复服务，启用状态会在应用重启后保留。关闭该选项即可停止本机控制。再次导出会替换当前配对并使先前令牌失效；请妥善保管新导出的文件。

## 界面截图

![Screenshot1](screenshots/table_view.png)
![Screenshot1](screenshots/dialogue_view.png)
![Chart1](screenshots/chart1.png)
![Chart2](screenshots/chart2.png)
![Chart3](screenshots/chart3.png)

## 文档

* [脚本说明](doc/Scripting.md)
* [版本记录](doc/Changelog.md)
