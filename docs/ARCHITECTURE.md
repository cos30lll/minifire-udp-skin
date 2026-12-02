# 实现原理

人物美化在游戏接收人物同步数据时，替换 `PlayerInfo.AvatarSetting` 中的部件列表。客户端仍使用自己的资源和渲染流程，外观变化仅在本机可见，不改变账号拥有的物品。

这套代码沿用 MiniFire UDP 的 Root 后端，保留了追头、命中报告和 ACE 请求处理。美化开关与命中开关独立，整个应用还会处理外观以外的业务。

## 数据流

```text
游戏 IPv4 UDP
  → iptables 专用链 / NFQUEUE 47071
  → RootUdp.c
  → 本地 UNIX socket
  → RootService → PacketEngine → UtpCodec
  → InboundSkinReorder → InboundRequestStream → SkinEditor
  → 重算 IP / UDP 校验和
  → NFQUEUE 判决 → 游戏接收和渲染
```

后端直接处理内核队列里的原包，没有另外建立 UDP 代理连接，也不经过 VPN。OUTPUT 按目标游戏 UID 匹配流量，并设置连接标记；INPUT 按同一连接标记识别回包。TCP 不进入这条处理链。

后端通过随机命名的 abstract UNIX socket 与 Android 服务通信，两端核对对端身份。一个输入事件可以返回零个、一个或多个判决，以便等待缺失分段，或一次释放多个包。每个判决对应真实的 NFQUEUE 包 ID。

## 源码分工

Java 文件位于 [`src/app/src/main/java/local/minifire/root/`](../src/app/src/main/java/local/minifire/root/)。

| 文件 | 职责 |
|---|---|
| `MainActivity.java` | 开关、预设、使用范围和日志界面 |
| `RootService.java` | Root 授权、后端部署、前台服务、IPC 和停止 |
| `PacketEngine.java` | IPv4 / UDP 校验、流隔离、包 ID 管理和校验和 |
| `UtpCodec.java` | UTP 格式识别、连接状态和各条处理路径的衔接 |
| `InboundSkinReorder.java` | 入站乱序等待、跨包暂存和超时释放 |
| `InboundRequestStream.java` | 增量解析可靠业务流，记录消息到原包的映射并提交修改 |
| `SkinEditor.java` | 对象、归属与外观字段校验，生成 132 字节替换值 |
| `AvatarLayouts.java`、`RosterDeltaReader.java` | 模式布局和变长字段读取 |
| `PlayerRoster.java`、`ReliableObserver.java` | 只读玩家记录、创建结构和归属信息 |
| `SkinCatalog.java` | 外观预设加载 |
| `ReliableEditor.java` | 出站可靠流编辑，以及共用的结果和拼接结构 |
| `ColdStartState.java`、`AceRequestEditor.java` | 初始化状态和 ACE 请求处理 |
| `HitEngine.java`、`DamageCodec.java`、`Data2Codec.java`、`ServerDamageTrace.java` | 既有命中、伤害和关联状态处理 |
| `GunCatalog.java`、`WeaponParts.java` | 既有功能使用的武器配置 |
| [`src/native/RootUdp.c`](../src/native/RootUdp.c) | NFQUEUE、iptables 规则、IPC、单例锁和看门狗 |

## 外观替换

`SkinEditor` 处理初始化、对象创建和后续 Delta 三类消息。它先校验对象类型与字段布局，再确定外观位置。“仅自己”还要求对象 owner 与本端 owner 相同；“本机全部人物”处理本机收到的符合条件的人物对象。

外观值固定为 132 字节。修改保留原 `index`，只替换部件 CSV、长度和填充，因此不会改变消息长度或后续字段偏移。初始化与 Delta 都需要处理，否则后到的原始值可能覆盖已显示的外观。

不同模式会改变字段总数与外观字段号。运行时从 18 份布局中筛选候选；候选必须同意外观位置，未知对象或无法确定长度的字段停止解析。字段细节见[协议分析](PROTOCOL.md)。

## 乱序和跨包

顺序到达且不涉及跨包外观的分段立即处理。可靠序号有缺口时，最多等待 64 个序号、64 个包和 2500ms。

v0.21 增加了跨包外观提交：确认某个外观值跨过当前包尾后，暂存相关分段。尾部到齐时先检查 132 字节的完整覆盖和各段提交状态，再一起写入和释放。它只等待相关字段，不等待整批初始化消息。

同一可靠序号的重传复用首次提交结果。更换预设或关闭开关不会改写已提交的历史结果；恢复游戏原外观通常需要重新进局。

业务等待超时会回退尚未提交的段，放行并停止该连接的新外观编辑。后端在有待判决项时每 5ms 轮询一次，空闲时通过本地 tick 检查超时。

## 配置与停止

运行资产位于 [`src/app/src/main/assets/`](../src/app/src/main/assets/)。`avatar-presets.tsv` 保存 11 个预设，`avatar-layouts.tsv` 保存模式布局；武器目录和部件表供原有功能使用。静态布局的字段名称、宽度和 Reader 映射保存在 [`data/`](../data/)，由 `tools/generate_layouts.py` 核对运行表。

正常停止时，后端清理 `MFROOT01_OUT`、`MFROOT01_IN` 专用链并退出。IPC 断开、非法判决或进程异常退出时，仍待判决的包可能被丢弃；队列旁路和看门狗用于减少中断，不能保证异常退出时零丢包。

本版只处理已知格式的 IPv4 UDP；IPv6、IPv4 分片和未识别的消息不做人物美化。协议或资源版本改变后，需要重新核对布局与预设。
