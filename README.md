# QQBridge

一个把 **QQ 机器人（OneBot v11 / NapCat）** 和你的 **Minecraft 服务器** 连起来的 Mod：在 QQ 群里发消息就能管理服务器、申请白名单、查状态、玩点小功能。

支持的服务端版本：

| 服务端 | 目录 | 需要 |
|---|---|---|
| Forge 1.20.1 | `forge-1.20.1/` | JDK 17、Gradle 8.1.1 |
| NeoForge 1.21.1 | `neoforge-1.21.1/` | JDK 21、Gradle 8.10.2 |
| Forge 1.19.2 | `forge-1.19.2/` | JDK 17、Gradle 8.1.1 |
| Forge 1.18.2 | `forge-1.18.2/` | JDK 17、Gradle 7.6.4 |

> 服务端 Mod：只需要装在服务器上，玩家客户端无需安装。

## 架构

```
QQ 群 ── NapCat (OneBot WebSocket 服务端)
            ▲  ws:// / wss://
            │
Minecraft 服务器 ── QQBridge（WebSocket 客户端）
```

1. QQ 号登录 NapCat，开启「正向 WebSocket」。
2. NapCat 不在同一台机器时，用内网穿透（frp、cpolar 等）把它的端口暴露出来。
3. 在 `config/qqbridge.json` 里填好 `wsUrl`、`allowedGroups`、`adminQQs` 等。
4. 服务器启动后 QQBridge 会主动连到 NapCat。

## 安装

1. 把对应版本的 jar 放进服务端 `mods/`。
2. 启动一次服务器，确认日志出现：

   ```
   [QQBridge] QQ 连接已建立 (OneBot WS 在线)
   ```

3. 编辑 `config/qqbridge.json`（可参考各目录下的 `qqbridge.example.json`），重启服务器。

## 配置

配置文件：`config/qqbridge.json`，首次启动自动生成。主要字段：

| 字段 | 说明 |
|---|---|
| `wsUrl` | NapCat 正向 WebSocket 地址，例如 `ws://127.0.0.1:3001` |
| `accessToken` | OneBot 访问令牌，留空表示不鉴权 |
| `commandPrefix` | QQ 命令前缀，默认 `/` |
| `allowedGroups` | 允许响应的群号列表，留空表示不响应任何群 |
| `adminQQs` | 管理员 QQ 列表；管理员可用管理命令、免冷却等 |
| `allowPrivate` | 是否允许私聊命令 |
| `tlsCaFile` | wss 自签证书路径，可选 |
| `tlsInsecureSkipVerify` | 跳过证书校验，仅自签场景使用 |
| `restartMode` | `auto` / `panel_api` / `graceful_stop` |
| `panelBaseUrl`、`panelApiKey`、`panelServerIdentifier` | 翼龙面板 API 配置，用于重启服务器 |
| `walletCloudEnabled` | 钱包云同步，默认开启 |
| `sweepEnabled`、`sweepMobIntervalMinutes`、`sweepItemIntervalMinutes` | 自动清理开关与间隔 |
| `whitelistConfirmTimeoutSeconds` | 白名单/清档二次确认超时，默认 120 秒 |

> ⚠️ `qqbridge.json`、`whitelist.json` 等运行数据文件包含群号、QQ 号、令牌，不要提交到仓库。

## QQ 命令

普通群员：

| 命令 | 说明 |
|---|---|
| `/白名单 玩家名` | 申请白名单，之后还需 `/确认 玩家名` |
| `/确认 玩家名` | 确认上一步申请 |
| `/移除白名单 玩家名` | 移除自己绑定的白名单 |
| `/清档 玩家名` | 申请删除角色数据，需 `/确认清档` 再次确认；普通玩家只能清自己绑定的账号 |
| `/签到` | 每日硬币 |
| `/余额` | 查询硬币，可加 @某人 |
| `/转账 @某人 金额` | 把硬币转给别人 |
| `/发红包 金额 个数` | 发红包，60 分钟内有效 |
| `/抢` | 抢本群红包 |
| `/劈 @某人` | 消耗硬币召唤闪电 |
| `/状态` | 在线人数、白名单数量等 |
| `/帮助` | 查看可用命令 |

管理员额外可用：

| 命令 | 说明 |
|---|---|
| `/重启服务器` | 重启服务器（带防滥用） |
| `/设置清怪 20分钟` | 设置自动清理敌对生物间隔，`0` 表示停止 |
| `/设置清掉落物 5分钟` | 设置自动清理掉落物间隔 |
| `/ban 玩家名`、`/ban-ip IP或玩家名` | 封禁 |
| `/封禁物品 物品ID`、`/解禁物品 物品ID`、`/封禁物品列表` | 物品封禁管理 |
| `/删除区块 区块X 区块Z` | 登记删除主世界区块，重启后生效 |
| `/后台 <命令>` | 在服务端控制台执行命令 |
| `/移动记录 条数` | 查看异常移动记录 |

## 游戏内命令

| 命令 | 权限 | 说明 |
|---|---|---|
| `/扫地`、`/清理`、`/清怪`、`/sweep` | OP | 立即清理掉落物 + 敌对生物 |
| `/扫地 掉落物`、`/扫地 生物` | OP | 只清理其中一类 |
| `/扫地 列表` | OP | 查看敌对生物种类和数量 |
| `/扫地 白名单移除 <实体ID>` | OP | 从清理白名单中移除实体 |
| `/回收站`、`/垃圾桶`、`/trash` | 所有人 | 打开回收站，取回被清理的物品 |
| `/itemban ...` | OP | 物品封禁管理 |
| `/suicide`、`/自杀` | 所有人 | 自杀，3 秒冷却 |
| `/隐身`、`/现身` | OP | 隐身开关 |
| `/移动记录` | OP | 查看移动记录 |
| `/qqbridge status` | OP | 查看 Mod 和 QQ 连接状态 |

## 功能

- **白名单**：QQ 两步确认加白，一个 QQ 绑定一个游戏名，支持离线服 UUID 算法。
- **角色数据删除**：`/清档` + `/确认清档`，只能清自己绑定的账号，管理员/OP 例外。
- **经济系统**：签到、余额、转账、红包、管理员无限硬币；钱包支持云同步。
- **自动清理**：定时清理掉落物和敌对生物，带提醒、白名单、回收站。
- **服务器管理**：封禁、封禁 IP、物品封禁、删除区块、移动检测、块生成/加载监控、重启（支持翼龙面板 API）。
- **QQ 交互**：抢红包结果合并、欢迎语、群消息限速、昵称显示、`@` 解析等。
- **性能/管理工具**：隐身、自杀、`/后台` 执行控制台命令等。

## 构建

进入对应版本目录执行：

```bash
./gradlew build
# 或使用本机安装的 Gradle：
gradle build
```

- Forge 1.18.2 必须使用 **Gradle 7.6.x**（ForgeGradle 5.1 不兼容 Gradle 8）。
- 其余 Forge 版本使用 Gradle 8.x；NeoForge 需要 JDK 21。
- 构建产物位于各目录的 `build/libs/`。

## 目录结构

```
QQBridge/
├── forge-1.20.1/        Forge 1.20.1 源码
├── neoforge-1.21.1/     NeoForge 1.21.1 源码
├── forge-1.19.2/        Forge 1.19.2 源码
├── forge-1.18.2/        Forge 1.18.2 源码
├── qqbridge.example.json 配置示例（每个版本目录也有一份）
├── LICENSE              MIT
└── README.md
```

## 许可

[MIT](LICENSE) © 2026 MayBegonia
