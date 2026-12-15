# ATP 1.0.1 实现与 API 评审

> 历史记录。本文描述修复前的 1.0.1，代码行号以该版本为准。新版结果见 [1.1.0 验证记录](verification-1.1.0.md)。

2026-12-15 · 基线 `5976c6b` · Minecraft Java 1.20.4 / Fabric · [下一轮开发提示词](ATP-prompt.md)

**结论**　核心传送流程已打通，适合小规模联机试用。最明显的玩法差异是有面积重叠的城市仍需两次 TP。正式接入站点模组前，还应优先解决世界身份、重启后过期自动道路、道路识别边界和按位置绑定站点的问题。无需重写图引擎。本文记录现状与改进建议，未改变运行行为。

## 对照原始目标

| 目标 | 结论 | 现有行为及边界 |
| --- | --- | --- |
| 限制普通玩家，保留管理员权限 | 已实现 | `/tp`、`/teleport` 受限模式只允许传送自己，权限等级 ≥ 2 沿用原版。`off` 恢复原版权限，普通玩家不会因此获得原版 TP 权限。其他模组直接传送实体不在拦截范围内。 |
| 按世界保存 SQLite | 部分满足 | 自动创建 `mods/../advanced_teleport`。使用地址、端口、存档路径和哈希区分目录。服务端 `graph.sqlite` 与客户端 `client-cache.sqlite` 分开。启动取端口的时机和同路径重建存档仍有问题。 |
| 城市、道路与站点几何 | 部分满足 | 城市用闭合 X/Z 多边形，含边界且不限制 Y。道路按三维折线处理，站点与指定道路同维度且距离 ≤ 0.1 格。注册道路还可首尾相同或退化成点。 |
| 动力双轨与蓝冰路 | 部分满足 | 有平行双轨、供电、坡道、普通弯轨、3–5 格蓝冰、护栏、同宽 L/T/十字路口判定。弯轨间隔和真实方块碰撞存在偏差。 |
| 修改、同步、进服、TP 复核 | 主流程已实现 | 客户端合并局部变化，上传候选路段。服务端按方块复核并补扫，进服全量同步，之后通常每 10 tick 检查增量。客户端在应用同步后更新连通图。并非每次放块都立即重建整图。 |
| 联结与传送门 | 部分满足 | 依照本次确认的玩法，重叠城市应整片互通，当前缺少该连接。道路穿城、三维距离和门面连接均可传递。下界门激活后查找已有出口，末地门依赖实际穿越记录。当前配对按双向连接处理。 |
| 三种传送模式 | 已实现 | 默认投影到起点网络在目标维度内的最近点。严格要求靠近有效站点，目标须属于已知区域，落在出发网络的站点。关闭用原版。`defaut` 兼容读取。 |
| 向其他模组开放接口 | 直接注册可用，自动找路需补齐 | 有受保护的城市、道路、站点、门注册和删除、不可变快照及客户端站点提案。当前调用者需要自己解决道路查找、失效重绑及提案结果关联。 |

核心入口可见 [命令拦截](../src/main/java/advanced_teleport/modid/mixin/TeleportCommandMixin.java#L20)、[图引擎](../src/main/java/advanced_teleport/graph/GraphEngine.java#L37)、[服务端请求与复核](../src/main/java/advanced_teleport/runtime/AtpServer.java#L416) 和 [客户端应答](../src/client/java/advanced_teleport/modid/client/Advanced_teleportClient.java#L156)。

## 优先处理的问题

### 1. 重叠城市应一次直达，现有测试却要求第一次止于城界

**已用图引擎复现。** 两城同维度、Z 均为 0–10，A 城 X 为 0–10，B 城 X 为 8–30，没有道路。从 X=1 请求 X=29，第一次只能到 X=10。再发一次请求才会到 X=29。你确认的目标是第一次就到 X=29。

[GraphEngine.connectCities](../src/main/java/advanced_teleport/graph/GraphEngine.java#L154) 只连接城市与道路。[起点查询](../src/main/java/advanced_teleport/graph/GraphEngine.java#L132) 会返回当前位置所属的全部网络，所以站在重叠处才可换乘。建议在建图时对同维度且包围盒相交的城市检查多边形交集面积。正面积重叠就合并连通分量，保留各自的城市 ID 和边界。默认和严格模式使用同一份关联。只共边或共点时按没有面积重叠处理。

需要同时改 [默认模式旧测试](../src/test/java/advanced_teleport/graph/GraphEngineTest.java#L50)、[严格模式旧测试](../src/test/java/advanced_teleport/graph/GraphEngineTest.java#L236)、README 和 API 文档。增加完全包含、十字交叠、凹多边形、边界接触、跨维度同坐标、连锁重叠和删除中间城市后的断开测试。

### 2. 旧道路可能跨重启继续生效

**依据为代码路径，尚未做跨重启联机复现。** 运行时 `/atp reload` 会比较检测参数，改变时撤销自动路并重扫。冷启动直接读取快照，数据库的 metadata 只存图版本。停服时把冰路最小宽度从 3 改成 5，远处未加载的三格冰路仍可能参与 TP。另一个窗口是玩家刚拆路就正常停服，尚未处理的方块变化没有随快照保存。

建议将检测规则版本、配置指纹和待复核范围与快照一起持久化。启动时规则不一致或有未决拆除时，先停用受影响的自动路，再随区块加载重建。保留 API 数据，只暂停失去依附道路的站点。

见 [启动与重载](../src/main/java/advanced_teleport/runtime/AtpServer.java#L83)、[变化队列](../src/main/java/advanced_teleport/runtime/AtpServer.java#L310)、[停服](../src/main/java/advanced_teleport/runtime/AtpServer.java#L505) 和 [数据库元数据](../src/main/java/advanced_teleport/storage/GraphStore.java#L63)。

### 3. 同一世界可能换库，同路径新世界也可能沿用旧库

ATP 在 `SERVER_STARTING` 读取服务器绑定信息。本机对应版本的 Fabric 字节码显示此事件早于 `setupServer()`，专用服务端在后者才从配置填入地址和未指定的端口。因此正常端口和显式 `--port` 启动可能生成不同目录。GameTest 目录中可见 `0_0_0_0_-1+world-…`，实际专用服切换启动参数尚未实测。

另一个问题与端口无关。地址和存档路径完全相同时，名称哈希也相同，删档后同名重建会指向原库。跨盘存档还可能把服务器绝对路径作为世界名下发。

建议把稳定世界 ID 保存在存档内，用实际地址和世界名作为易读目录标签。客户端只接收显示名与不含文件路径的 ID。升级时识别旧目录，保留备份，遇到多个候选不自动合并。调整初始化时机时须保留早期区块加载事件。

见 [初始化](../src/main/java/advanced_teleport/modid/Advanced_teleport.java#L40)、[目录算法](../src/main/java/advanced_teleport/storage/DataPaths.java#L33)、[服务端选库](../src/main/java/advanced_teleport/runtime/AtpServer.java#L86) 和 [同步编码](../src/main/java/advanced_teleport/runtime/AtpServer.java#L346)。

### 4. 默认直轨间隔下，弯轨配置允许 2，几何只能认出 3

当前弯道间隔为 `|Δx| + |Δz| − 1`。两个方向的引轨又分别要求 `|Δx| = |Δz| = 直轨间隔 + 1`，因此能识别的弯道间隔只能是 `2 × 直轨间隔 + 1`。默认直轨间隔 1 时只能得到 3。限制弯道间隔为 2 可以通过配置校验，却无法识别任何成对弯道。

建议给间隔 2 和 3 各画一组有效方块坐标，包含两端如何接回并行动力轨，再按样例实现过渡。若只支持等距双线，至少要在加载配置时解释不兼容的组合，文档也要改为实际支持范围。

见 [弯轨与两臂验证](../src/main/java/advanced_teleport/detection/RoadDetector.java#L288) 和 [配置校验](../src/main/java/advanced_teleport/config/AtpConfig.java#L49)。

### 5. 冰路护栏和通行空间共用一个方块判定

方块适配层把普通玻璃归为空气。本地 1.20.4 的普通玻璃 `solidBlock` 谓词为 `never`。因此玻璃护栏会被拒绝，挡在路面的玻璃又可能被当作净空。现有纯 Java 测试主要使用简化的 `SOLID` 和 `AIR`，无法验证该映射。

建议分别判断护栏是否能阻挡横向通行、冰面上方是否有碰撞。增加真实玻璃、石头、半砖和栅栏的 GameTest。玻璃作为完整护栏有效是本评审的建议。

见 [方块映射](../src/main/java/advanced_teleport/detection/MinecraftBlockSource.java#L21)、[净空](../src/main/java/advanced_teleport/detection/RoadDetector.java#L222) 和 [护栏](../src/main/java/advanced_teleport/detection/RoadDetector.java#L403)。

### 6. 开启安全落点后，合法的严格模式请求可能被误拒

默认站点使用半径 3 格，道路接入半径 2 格。假设玩家在城外，距直线道路及其站点均为 2.5 格，周围没有其他路。严格模式会允许出发，但[安全落点搜索](../src/main/java/advanced_teleport/runtime/AtpServer.java#L469)在第 478 行用默认模式重新检查起点，所有候选都会因玩家距道路超过 2 格而失败。这是代码推导，默认关闭安全检查时不会触发。

建议复用本次严格模式已验证的出发站网络和选中站点，单独校验落脚空间及允许的高度偏移。添加起点距站 2.5 格、终点站有安全平台的回归测试。

## API 评审

**建议保留既有调用，新增面向站点的查询和回执。** 服务端强制保护注册记录，禁止使用 `auto:` 注册，重复写相同内容不增加版本。道路消失时保留受保护站点，图引擎会过滤失效站点。客户端提案由接入模组的处理器核验玩家与设施，ATP 复核几何。处理器仍须校验同名更新时的所有权，命名空间本身无法证明玩家有权覆盖旧站。

| 接入场景 | 现在如何做 | 建议增加的能力 |
| --- | --- | --- |
| 站点模组自建道路 | 在服务端先 `registerRoad` 再 `registerStation`，已知 ID 和线上坐标即可 | 保留原签名，可增加原子批量注册，避免后一个站点失败时保留半条线路 |
| 在自动铁路或冰路旁建站 | 服务端遍历 `AdvancedTeleportApi.snapshot(server).roads()`，先筛同维度，再逐条用 `Geometry.closestOnRoad` 投影。客户端公开 API 没有查询路网的入口 | `findRoadCandidates` 返回同维度候选的道路 ID、类型、投影点、距离和图版本。客户端可预览，服务端提交时复算。多路命中显式选路 |
| 路拆除、改线、恢复 | 保护记录会保留。相同 ID 且位置重新合格可恢复，不同 ID 需要接入方自行改绑 | `getStationStatus` 提供有效、缺路、偏离道路等状态及变更通知。改绑前重验归属，避免自动跳到邻线 |
| 客户端提交站点 | `requestStationRegistration` 返回是否发出，批准或拒绝通过聊天反馈 | 增加请求 ID 和结构化回执，区分已登记、无变化、无权限、道路已变、候选不唯一等情况。保留原布尔方法 |
| 删除与更新 | `unregister(server, type, id)` 使用字符串。服务端直接注册按类型与 ID 覆盖 | 增加枚举或专用删除方法，保留旧重载。明确受保护只约束自动检测，显式 API 调用仍须接入方管理所有权 |

上表新增的方法名仅为设计示例。自动铁轨的[中心线高度](../src/main/java/advanced_teleport/detection/RoadDetector.java#L246)为 `方块 Y + 0.125`，直接使用方块 Y 会超过现有 0.1 格注册容差。四格冰路的中心又在两列之间。将站牌方块与线路投影点分开保存，可以保留站点必须位于折线上的约束，避免站点模组重复计算每种道路的几何形状。接入模组保存站牌方块位置及归属，ATP 保存投影点与道路关联。

另外三项建议随 API 一并处理。

- **注册耗时。** [GraphEditor.registerStation](../src/main/java/advanced_teleport/graph/GraphEditor.java#L63) 每次构造完整 [GraphEngine](../src/main/java/advanced_teleport/graph/GraphEngine.java#L23)，重复注册也一样。改成按 ID 取一条道路校验投影，原值相同且仍有效时直接返回。批量操作只提交一次快照。
- **几何约束。** [Road 构造器](../src/main/java/advanced_teleport/graph/GraphData.java#L35) 允许 `A→A` 和 `A→B→C→A`，点状道路甚至可挂站。按原提示词要求，新注册应拒绝零长度段和首尾闭合。若已有存档包含此类记录，先诊断再迁移，避免整个数据库无法读取。
- **管理命令。** [城市命令](../src/main/java/advanced_teleport/runtime/AtpCommands.java#L46) 的 `word()` 无法完整解析 [API 示例](API.md) 中的 `example:west_city`。让创建与删除命令都支持带命名空间的 ID，同时保留旧短 ID。

另需注意 [全量同步限制](../src/main/java/advanced_teleport/network/SyncCodec.java#L30)。当前容量主要按记录数控制，单条道路的点数没有对应上限。很多次小增量可能累积成无法给新玩家发送的完整图。建议在提交前限制几何总量或支持分批完整同步，并验证接近上限时新玩家仍可加入和 TP。

## 验证记录

在 JDK 21 上执行 `.\gradlew.bat test --rerun build runGametest --offline --console=plain`。构建成功，95 项单元测试和 16 项服务端 GameTest 全部通过。另用本次构建的类做了以下独立实验，未把这些探针加入正式测试套件。

| 实验 | 观察结果 |
| --- | --- |
| 双线动力轨位于 Z=0、2，无其他道路和城市，从 X=−5.5 请求 5.5 | 两线同时缺一排，两端距离 2，落到 5.5。缺两排，两端距离 3，落到 −0.5。符合允许小缺口的要求 |
| 同一条 Y=64 自动铁路，X/Z 对齐中心 | 用 Y=64 校验站点失败，改为 64.125 成功 |
| 两座城市 X 范围为 [0,10] 与 [8,30]，Z 均为 [0,10]，无路 | 从 (1,5) 请求 (29,5)，第一次落在 (10,5)，再次请求可达 (29,5)。两个城市未永久合并，重叠处同时属于两者 |
| 城内请求 Y=300 | 图引擎保留 300。按确认的玩法，默认保留精确坐标，安全检查由服主开启 |
| 向图编辑器注册退化道路和闭合道路 | 两条均被接受，点状道路也能注册站点 |
| 10,000 条单段路，重复注册同一有效站点，预热 4 次，每组重复 21 次 | 两组单次耗时中位数约 7.8 与 5.5 毫秒，图版本保持不变。仅用于提示重复建图的开销，无法据此估算联机 TPS |

GameTest 使用无界面服务端与内存网络处理器。此次没有进行双客户端图形界面联机、专用服跨启动方式迁移、跨重启旧路复现或大型服务器压力测试。
