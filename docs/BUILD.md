# 构建与使用

## 环境与版本

| 项目 | 要求 |
| --- | --- |
| 构建系统 | 推荐 Linux 或 WSL2 Ubuntu |
| 编译工具 | Python 3.10+、JDK 17、`aarch64-linux-gnu-gcc` 和 ARM64 静态 libc |
| Android SDK | Platform 35、Build Tools 35.0.0 |
| 运行设备 | Android 8.0+（API 26）、ARM64、Root、内核支持 NFQUEUE |
| 游戏包名 | `com.miniworldroyale.sparkgame` |
| 应用包名 / 版本 | `local.minifire.root` / `0.21-skin`（versionCode 21） |

协议针对固定游戏构建，样本指纹见[协议分析](PROTOCOL.md)。已在 Android 本机 Ubuntu ARM64 和 GitHub Actions 的 Linux x86_64 环境完成构建；Windows 通过源码检查，WSL 未单独验证。结果见[测试记录](VALIDATION.md)。

Ubuntu 环境可按以下方式准备：

```sh
sudo apt-get update
sudo apt-get install python3 openjdk-17-jdk gcc-aarch64-linux-gnu libc6-dev-arm64-cross
sdkmanager "platforms;android-35" "build-tools;35.0.0"
export ANDROID_HOME="$HOME/Android/Sdk"
```

`sdkmanager` 由 Android 官方 command-line tools 提供，SDK 路径按实际安装位置设置。WSL 使用 Linux 版 SDK，并将 `java`、`javac`、`keytool` 加入 PATH。

## 构建

仓库已包含四份运行所需的 TSV 和布局记录。在仓库根目录执行：

```sh
python3 tools/generate_layouts.py
python3 tools/build.py --sdk "$ANDROID_HOME"
```

第一条命令核对 18 种模式布局与运行表是否一致，默认不写文件。构建脚本直接调用 GCC、JDK 和 Android SDK，依次生成静态 ARM64 后端、DEX 和签名 APK，无需 Gradle。

| 参数 | 用途 |
| --- | --- |
| `--sdk` | SDK 路径；未指定时读取 `ANDROID_HOME` 或 `ANDROID_SDK_ROOT` |
| `--build-tools` | Build Tools 版本，默认 `35.0.0` |
| `--api` | 编译用 Android Platform，默认 `35` |
| `--native-cc` | C 编译器，默认读取 `NATIVE_CC`，否则使用 `aarch64-linux-gnu-gcc` |
| `--native-binary` | 使用自行编译的静态 ARM64 后端，跳过 C 编译 |

例如，复用从本仓库 `RootUdp.c` 编译的后端：

```sh
python3 tools/build.py --sdk "$ANDROID_HOME" \
  --native-binary /path/to/mf_root_udp
```

后端作为 APK 资产保存，由 `su` 启动。构建器检查它是无动态解释器的 ELF64/AArch64 文件。原生 Windows 的 C 交叉编译环境需另行配置，推荐在 WSL 完成整个构建。

## 产物与签名

| 输出 | 内容 |
| --- | --- |
| `dist/minifire-udp-skin-v0.21-selfbuild.apk` | 本地签名 APK |
| `dist/*.apk.sha256` | APK 校验值 |
| `dist/build-manifest.json` | APK、后端摘要和构建信息 |
| `build/portable/build.log` | 编译、封装及签名日志 |
| `.local/debug.keystore` | 首次构建时生成的调试密钥 |

本地调试签名使用默认密码 `android`，与原版成品签名不同，不能直接覆盖原签名应用。若决定卸载旧版后安装，先停止服务并保存需要的设置；卸载会清除应用数据。保留本地密钥，后续构建才能沿用同一签名。

`build/`、`dist/`、`.local/` 已加入忽略规则。构建通过表示源码能够编译、封装和签名，自编译 APK 的运行效果仍需在设备上确认。向他人分发 APK 时，相关运行时和数据说明见[第三方工具与数据](../THIRD_PARTY.md)。

## 设备使用

本版保留追头、命中模块和出站编辑路径；关闭“追头候选”会恢复原命中模式。

1. 停止旧工具、关闭旧 VPN 并退出游戏，安装自己构建的 APK。
2. 勾选“启用人物美化”，选择外观预设。勾选“本机全部人物套用同一外观”会修改本机看到的人物外观，不勾选则仅处理自己。
3. 点击“一键启动（Root，无 VPN）”，授予 Root 权限，等待“Root 已运行”。
4. 手动进入新对局。可先用“西部警长乔伊”全身模型观察变化。
5. 结束时点击“立即停止并撤销本工具规则”，等待服务退出。

美化仅本机可见，游戏账号拥有的内容不变。切换预设从下一次完整外观同步开始生效，局中不一定立即刷新；关闭美化后重新进入对局可恢复原貌。

“暂停命中候选”会保留连接的可靠映射，服务仍在运行。正常停止失败时，等待服务退出后再点“应急清理”。各版本使用相同的队列和专用规则，不要同时启动多个后端。

## 常见问题

| 情况 | 检查方式 |
| --- | --- |
| SDK 不完整 | 确认 Platform 35、Build Tools 35.0.0 已安装，WSL 使用 Linux 版工具 |
| C 编译失败 | 检查 `aarch64-linux-gnu-gcc -dumpmachine` 和 ARM64 静态开发库 |
| APK 无法覆盖安装 | 核对旧版与本地构建的签名 |
| 没有入站记录 | 核对游戏包名、Root 授权、NFQUEUE 支持，以及连接是否走 IPv4 |
| 可靠流起点缺失 | 先启动工具，再重新进入对局 |
| 部分人物没有变化 | 检查美化范围、模式布局、客户端资源，以及日志中的跳过和超时记录 |
| 切换或关闭后没有立即变化 | 等待下一次完整外观同步，或重新进入对局 |

界面中的替换计数用于排查报文处理情况，实际外观以游戏画面为准。日志可能包含端点和玩家标识，提交问题前删去个人信息。实机验收与已有检查结果见[测试记录](VALIDATION.md)。
