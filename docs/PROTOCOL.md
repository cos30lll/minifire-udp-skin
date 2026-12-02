# 协议分析

本文对应 `0.21-skin` 的固定游戏构建，主要说明人物美化路径。运行流程见[实现原理](ARCHITECTURE.md)，实机结果见[测试记录](VALIDATION.md)。

## 分析依据

外观字段来自 `NetPlayerData2`、`PlayerInfo.AvatarSetting` 和 `PlayerAvatarSettingItem` 的网络序列化；客户端通过 `ActorPlayerAvatar` 更新模型。字段位置取决于模式过滤、组件排序和 Reader / Writer，不能由 C# 内存偏移直接换算。

原分析记录的输入 SHA-256：

```text
libil2cpp.so         1579ca86f1e15215e9a78ef154454d80ced27c7f69bf8fa8bfc569855711e77c
global-metadata.dat  c08d9e91274e3b543876c519618667916e3f5186e7fe7f9d25aca99de26a5e6f
```

游戏 APK、动态库、metadata 和完整 SDK 不在仓库中，也不是编译依赖。其他构建需重新核对协议，不能直接沿用这些常量。

## 传输与批次

`PacketEngine` 校验 IPv4、UDP 长度和分片标志，以本地地址、端口和远端地址、端口隔离双向流。`UtpCodec` 通过连接 token 和断开事件管理会话状态。

可靠编辑路径使用以下头部，偏移相对 UDP 载荷：

| 偏移 | 大小 | 含义 |
|---|---:|---|
| `+0`、`+1` | 各 1 字节 | 格式标记 `4`、`2` |
| `+2` | 8 字节 | 连接 token |
| `+10` | 1 字节 | pipeline，可靠路径为 `3` |
| `+11` | 2 字节 | 小端值，当前编辑路径要求为 `0` |
| `+15` | 2 字节 | 小端可靠序号 |
| `+23` | 剩余载荷 | 可靠业务流 |

序号按 16 位模运算比较，编辑状态从序号 0 建立。历史缓存保留首次载荷和提交结果；同序号载荷冲突时停止新编辑。两个 UTP 块聚合在同一个载荷里时，只有头部 token 一致、两侧批次边界完整才拆开。

业务流格式：

```text
u32le batchLength
u16le messageCount
repeat messageCount:
    packed type
    packed payloadLength
    bytes payload
```

`batchLength` 是长度头之后的字节数。长度头、消息头和正文都可能跨可靠分段，`InboundRequestStream` 逐段保存解析进度。当前批次上限为 1 MiB，消息数上限为 2048；外观相关单条消息缓存上限为 65536 字节。

两种 packed 编码的规则不同：

- `type`：宽度为 `(first & 1) + 1`；按小端合并，右移 1 位，再做 ZigZag 解码。
- `payloadLength`：宽度为 `(first & 3) + 1`；按小端合并，右移 2 位得到长度。

这两种编码都不同于 Protobuf varint。人物美化只读取 `type=2` 的批准/初始化、`type=4` 的对象创建，以及 `type=8` 的网络变量 Delta。

## 外观字段

`PlayerAvatarSettingItem` 的网络值固定为 132 字节：

| 字段内偏移 | 大小 | 内容 |
|---|---:|---|
| `+0` | 4 字节 | 原始 `index` |
| `+4` | 2 字节 | ASCII 部件 CSV 长度，小端 |
| `+6` | 最多 125 字节 | `数字[,数字...]` 格式的部件列表 |
| 正文之后 | 剩余空间 | 零填充 |

替换保留 `index`，更新长度、正文和填充。正文使用 `avatar-presets.tsv` 的 `parts` 列；套装 ID 和部件列表不一定相同。例如乔伊的正文为 `50100300`，组合套装则可能包含多个部件 ID。

原值和新值都要通过长度、字符与结构校验。等长替换不改变可靠分段和后续字段位置；返回完整 IPv4 包时仍会重算 IPv4 头校验和与 UDP 校验和，UDP 计算结果为零时写成 `0xffff`。

## 对象与模式布局

初始化消息先读取本端 owner，再读取对象序列。对象头包含对象 ID、owner、prefab 标识和可选头。当前识别的 prefab：

| 对象 | 标识 |
|---|---|
| DATA | `0xac627087` |
| PLAYER | `0x4bbc580c` |
| WORLD | `0x573f2a82` |
| ROOM | `0xab00862f` |

DATA 的创建结构按 `u16le size + value` 逐字段读取，其他已知对象按其已恢复结构跳过。未知 prefab 会停止该链解析。单对象创建消息需要闭合消息尾部，初始化消息中的对象边界需要与已知后继头一致。

各模式的候选布局如下，字段号从 0 开始：

| mode | 字段数 | 外观字段号 | mode | 字段数 | 外观字段号 |
|---:|---:|---:|---:|---:|---:|
| 0 | 168 | 80 | 9 | 184 | 96 |
| 1 | 184 | 94 | 10 | 178 | 90 |
| 2 | 179 | 87 | 11 | 188 | 100 |
| 3 | 227 | 137 | 12 | 193 | 105 |
| 4 | 176 | 88 | 13 | 168 | 80 |
| 5 | 176 | 88 | 14 | 220 | 124 |
| 6 | 177 | 89 | 15 | 235 | 147 |
| 7 | 212 | 105 | 16 | 211 | 123 |
| 8 | 178 | 87 | 17 | 193 | 105 |

mode 18 的 Auction 分支不保留 `PlayerInfo`，未纳入人物美化。上述 18 份布局来自静态分析，不表示每个模式都已逐项实测。

[`avatar-layout-profiles.json`](../data/avatar-layout-profiles.json) 保存字段名、大小和 Reader 映射，[`mode-filter-branches.json`](../data/mode-filter-branches.json) 保存模式过滤分支。运行时使用紧凑的 `avatar-layouts.tsv`：

- `sizes >= 0`：已知固定网络宽度。
- `sizes = -1`：变长字段，调用对应 Reader。
- `sizes = -2`：Delta 类型尚未恢复，停止读取。
- `legacyReaders`：Reader 分派索引，与当前模式字段号分别存储。

候选布局必须对外观边界达成一致，才能记录对象 ID、owner 和可用布局。“仅自己”还要求 owner 已知且匹配本端。`tools/generate_layouts.py` 从现有静态记录核对 TSV，不会自动分析新版游戏。

## Delta 读取

Delta 在对象 ID 和头部之后依次携带递增字段号及字段数据，没有创建消息中每字段的 `u16le size` 槽。固定字段按布局跨过，变长字段由 `RosterDeltaReader` 读取，未知类型停止解析。

存在多个布局候选时，所有未排除的候选必须同意外观位置。某个候选缺少 Reader 时不能直接将其排除。若编辑器漏掉初始化信息，`PlayerRoster.cosmeticSource()` 可提供原始创建结构，再按相同规则重新识别对象。

两处影响外观定位的变长字段：

- `ListTalentData` 的 `BattleBagTalent` 条目为 3 个 int32，共 12 字节。
- 学院列表条目为 3 个 int32 和 2 个 ushort，共 16 字节；内存中的 `DynamicIndex` 不写入该网络格式。

全量列表和 NetworkList Delta 事件使用不同格式。前置字段读取失败会阻断后续外观定位，不能通过搜索皮肤 ID 补跳。

## 乱序、跨包与重传

`InboundSkinReorder` 对可靠序号缺口有限等待，窗口为 64 个序号，待处理包最多 64 个，最长 2500ms。缺口补齐后按可靠顺序解析；普通顺序段立即处理。

v0.21 的跨包替换分为两步：

1. `SkinEditor` 确认所有候选定位到同一外观字段，且 132 字节值跨过当前包尾，标记需要保留的范围。
2. `InboundRequestStream` 通过 `Piece` 映射核对该范围是否完整、连续，且相关 `Segment` 均未提交。检查全部通过后再写入各段，统一提交。

`Segment` 保存原始字节、结果、解析状态和提交状态。若任一部分已放行或映射不完整，该字段不再修改。缺尾或乱序等待超时会回退整个未提交段，释放等待包，并停止本连接的新外观编辑。

已提交可靠序号的结果继续用于重传，不随开关或预设变化而改变。后端有待判决项时每 5ms 轮询一次，通过本地 IPC tick 触发超时检查，因此网络空闲也会释放超时包。

## 后端通信

后端发往 Java 的帧：

```text
u32be length          # 后续帧长度，普通包为 5 + IPv4 包长
u8    kind            # 0 入站，1 出站，2 空闲 tick
4B    packetId        # NFQUEUE ID
bytes IPv4Packet      # tick 无包体，ID 为 0
```

Java 返回的判决：

```text
u32be decisionCount
repeat decisionCount:
    4B    packetId
    u8    action      # 0 原包 ACCEPT，1 替换 ACCEPT，2 DROP
    u32be size
    bytes replacement # 仅替换时携带完整 IPv4 包
```

零个判决表示继续等待。包 ID 按两端现有的字节约定传递，Java 使用 `reverseBytes` 配对；每个 ID 只能判决一次。

业务超时的原包回退与后端异常退出不同：IPC 半帧、非法判决或退出清理可能丢弃仍待判决的包。源码中部分“不扣包”“待判决=0”字样沿自旧版，v0.21 的实际等待行为以 `InboundSkinReorder`、`spanPending()` 和 `commit()` 为准。
