# Link2Agents

Link2Agents 让 AI 智能体能在你的 Android 手机上工作——安装和
卸载应用、启动应用、授予权限、运行一小组 shell 检查，以及查看
和触摸屏幕——全部通过一条只存在于你自己的
[Tailscale](https://tailscale.com) 网络之内的通道。端点就住在
手机本身上；你的智能体从它运行的任何地方连进来。

它为替代常见的无线 ADB 桥而建。那座桥的故障是结构性的：配对
端口会变、会话会在安装中途掉线、还得有一个转发进程一直活着。
在这里，工作在手机上执行，通道会自己重连，智能体的每一次操作
都会写进一份你能在手机上读到的历史记录。

[English README](README.md) · [README en español](README_ES.md) ·
[Deutsch](README_DE.md) · [Français](README_FR.md) ·
[Italiano](README_IT.md)

## 快速开始

你需要：一台装有 Tailscale 并已登录你的 tailnet 的 Android
手机（Android 8.0+，API 26），手机上运行着
[Shizuku](https://shizuku.rikka.app)，以及一台同样在 tailnet
内、能运行 Python 3.12+ 的机器给你的智能体用。

**你只需要做四步。其余的都由你的智能体完成。**

1. 在手机上安装这个应用（从本仓库构建，见下文，或使用由它
   构建出的 APK）。
2. 把应用连接到 Shizuku：打开 Link2Agents，启动它的服务，并
   授予它请求的 Shizuku 权限。如果你想让智能体查看和触摸
   屏幕，再启用 Link2Agents 的无障碍服务。
3. 在应用里为你的智能体创建一个*对端*。应用会显示一个
   令牌，只显示一次。
4. 把令牌交给你的智能体。完成。

**你的智能体的部分**（本仓库就是为让智能体能自己照着它完成
部署而写的——把 `AGENTS.md` 指给它看）：

```bash
git clone https://github.com/marodriguezd/Link2Agents.git
cd Link2Agents/server
uv sync
./install.sh   # 安装受监督的存在客户端（systemd）
```

`install.sh` 会创建一个状态目录
（`~/.local/share/enlace-server/`），其中有一个环境文件
（权限 0600）。智能体在其中把 `ENLACE_DEVICE_HOST` 设为手机的
Tailscale 地址——应用会在它的状态界面上显示这个地址——并把
对端令牌保存到环境文件所指向的令牌文件里。从那以后，存在
客户端会自己维持通道：它拨向手机、回应手机的心跳，并在任何
一端重启时以退避策略重连。

从智能体一侧驱动手机，是一套小巧的 Python API
（`server/enlace_server/device.py`）和一套带类型的 TypeScript
SDK（`ops/ts/`）：

```python
async with DeviceSession(config, token) as phone:
    await phone.install_apk("app.apk")          # 先校验，再静默安装
    await phone.order("launch_app", {"package": "com.example.app"})
    tree = await phone.order("screen_tree")     # 密码始终被遮蔽
```

## 构建应用

需要 JDK 21 和 Android SDK（compile SDK 37）。

```bash
./scripts/gauntlet.sh   # 唯一的关卡：秘密扫描、目录漂移
                        # 检查、单元测试、lint、assembleDebug
```

APK 位于 `app/build/outputs/apk/debug/`。包名为
`com.marodriguezd.enlace`；它在各版本间保持稳定，这样更新可以
覆盖安装并保留配对。

## 智能体能做什么

操作列表是**封闭的**——如果某个操作不在 `ops/catalog.json`
里，手机就不会执行它。版本 1：

- `ping`，以及每 30 秒一次的存在信息，包含电量、网络和
  队列状态。
- 安装通过通道本身上传的 APK（分块传输，安装前先校验大小和
  SHA-256）、卸载软件包、启动应用。
- 授予和撤销运行时权限。
- 一个具名的 shell 目录（`device_info`、`fleet_packages`、
  `battery`、`storage`）——都是模板，绝不是自由文本的 shell。
- 通过无障碍使用屏幕：节点树（密码内容永远不会离开手机）、
  点按、滑动、按键、截图，以及只在非密码字段里输入文字。

指令带有客户端 id 并会去重：重发一条指令会返回它已记录的
结果，而不是执行两次。指令可以成批发送；一批指令会先整体
校验，然后才执行其中任何一条。

## 安全模型

- **每个对端一个令牌，可单独撤销。** 你配对的每个智能体
  （或机器）都有自己的令牌，令牌在手机上以 Android Keystore
  加密保存。在应用里撤销某个对端，会立即切断那个智能体的
  访问，不影响其他任何东西。没有主令牌。
- **监听只绑定手机的 Tailscale 地址**，该地址在运行时于
  100.64.0.0/10 范围内发现。它从不绑定 0.0.0.0：在你的局域网
  或互联网上没有任何暴露面。
- **危险边缘设有护栏。** 智能体不能卸载 Link2Agents 本身，
  不能卸载你允许集合之外的应用，也根本不存在恢复出厂设置的
  操作。在密码字段里输入会被拒绝两次，分别在两个组件里。
- **一份可见的历史。** 每条被接受和执行的指令都记录在手机
  上、应用里，你可以随时查看。
- **一个急停开关。** 停止服务或撤销 Shizuku 权限，会立刻
  停下一切。
- **不需要 root。** 所用权限是 Shizuku（ADB 级别），仅此
  而已。

## 仓库结构

- `app/`——Android 应用（Kotlin、Jetpack Compose）。
- `server/`——智能体一侧的 Python 后端：存在客户端、设备
  会话、批量执行器。见 `server/README.md`。
- `ops/catalog.json`——封闭的操作列表，是应用、Python 客户端
  和 TypeScript SDK 都要对照校验的唯一事实来源。
- `ops/ts/`——TypeScript SDK。
- `docs/PROTOCOL.md`——通道协议，逐帧说明（西班牙语）。
- `docs/design-notes.md`——从 Buddy 和 aShell You 采纳了
  什么、没有采纳什么。
- `docs/dependencias.md`——依赖记录：用了什么，以及每个
  选择背后的漏洞检查（西班牙语）。
- `AGENTS.md`——为开发或部署本项目的智能体准备的工作契约。

## 许可证

GPL-3.0。见 `LICENSE`。
