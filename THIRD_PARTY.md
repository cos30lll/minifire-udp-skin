# 第三方工具与数据

本仓库源码和文档由 cos30lll 以 [GPL-3.0-only](LICENSE) 发布，沿用 [MiniFire UDP](https://github.com/cos30lll/minifire-udp) 的许可。游戏内容、第三方工具及编译器运行时各自遵循原许可。

## 代码与构建工具

Java 使用 Android 平台 API，未打包第三方 Java 库；C 通过 Linux UAPI / Netlink 使用 NFQUEUE，不依赖 libnetfilter_queue。构建使用 Python、JDK、Android SDK 和 GCC，仓库不包含这些工具本体。

后端采用 GCC / glibc 静态链接。分发 APK 或 ELF 时，需按实际工具链提供运行时许可、对应源码或获取方式，以及适用的重链接材料；相关条件包括 glibc 的 LGPL 和 GCC Runtime Library Exception。本仓库仅发布源码。

## 配置与协议记录

- `avatar-presets.tsv`、`gun-catalog.tsv`、`weapon-parts.tsv`：固定游戏版本的外观、枪械及配件配置。
- `avatar-layouts.tsv`、`data/avatar-layout-profiles.json`、`data/mode-filter-branches.json`：按模式整理的字段布局和过滤分支记录。
- [SOURCE_BASELINE.json](SOURCE_BASELINE.json)：v0.21 源码、原成品及后端摘要。

上述配置和记录用于对应固定版本的协议实现。项目许可不授予游戏资源、商标或其他游戏内容的权利。本项目与游戏官方无关联。

仓库不包含游戏 APK、SO、metadata、完整 SDK Dump、原始抓包、实际会话日志和签名私钥。

## 可选分析工具

原工程使用 [Il2CppDumper 6.7.46](https://github.com/Perfare/Il2CppDumper/releases/tag/v6.7.46) 导出类型声明，使用 IDA / Ghidra 分析序列化实现。这些工具不是构建依赖，也未随仓库分发。
