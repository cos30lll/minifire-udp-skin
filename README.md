# MiniFire UDP Skin [ECAPI 中转站](https://ecmod.zhake.win)的许愿编程完成。

《迷你枪战精英》Android 版的 Root UDP 人物美化工具，基于 [MiniFire UDP](https://github.com/cos30lll/minifire-udp) 开发。通过 NFQUEUE 处理游戏的 IPv4 UDP 流量，替换本机收到的人物外观数据，提供 11 套预设，可选择仅自己或本机全部人物。

当前版本为 `0.21-skin`，人物美化已完成实机验收。本版修复了外观字段跨包时部分人物漏改的问题。美化仅本机可见，不改变账号拥有的外观；完整工具仍包含原有追头、命中功能。

## 怎么用

运行需要 Android 8.0+、ARM64、Root 和内核 NFQUEUE 支持。人物美化默认关闭，开启后从新对局观察效果；本版不含枪皮功能。

构建使用 Linux / WSL2、JDK 17、Python 3.10+、Android SDK 35 / Build Tools 35.0.0，以及 `aarch64-linux-gnu-gcc`。在仓库根目录执行：

```sh
python3 tools/generate_layouts.py
python3 tools/build.py --sdk "$ANDROID_HOME"
```

APK 输出到 `dist/`，采用本地调试签名。本仓库发布源码，详细步骤见[构建与使用](docs/BUILD.md)。

## 文档

- [构建与使用](docs/BUILD.md) · [实现原理](docs/ARCHITECTURE.md)
- [协议分析](docs/PROTOCOL.md) · [测试记录](docs/VALIDATION.md)
- [第三方工具与数据](THIRD_PARTY.md)

整个项目都通过 [ECAPI 中转站](https://ecmod.zhake.win)的许愿编程完成。

Copyright (C) 2026 cos30lll。源码与文档采用 [GPL-3.0-only](LICENSE)。
