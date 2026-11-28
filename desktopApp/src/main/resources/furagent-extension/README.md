# FurAgent Browser Bridge

这个扩展**随 FurAgent 一起打包**（在 desktopApp 的 jar 资源里），FurAgent 每次启动都会自动释放到
用户的 dataDir（`<dataDir>/playwright/extension`）；`browser(op=extension_install)` 会打开目录和浏览器扩展页。
不需要单独分发扩展文件，也不会只有某台机器才有。

## 工作原理

Playwright MCP 的 `--extension` 模式会启动一个本地 CDP relay，打开
`chrome-extension://mmlmfjhmonkocbjadbfplnigmagldckm/connect.html?mcpRelayUrl=...`，
等待扩展回送 `extension.initialized`，之后把 CDP 命令转成 `chrome.debugger.*` 消息。
扩展不碰 cookie，直接驱动用户已经登录的浏览器标签页，登录态天然就在。

本扩展实现了这套协议：`background.js` 负责 WebSocket channel 与 `chrome.debugger` 命令/事件转发；
`connect.html` **自动新建一个专用空白标签页并立即连接**（不复用已有页面，避免复用到会被关闭的页
导致导航时报 "Target page has been closed"），随后由 relay 关闭连接页，用户无需点击；
`manage.html` 查看/断开连接。

`manifest.json` 里的 `key` 与 Playwright 官方扩展一致，让 Playwright 能按固定扩展 ID 找到 `connect.html`。
该 key 来自 microsoft/playwright `packages/extension/manifest.json`（Apache-2.0），
完整许可证见 `LICENSE-APACHE-2.0.txt`。图标来自 FurAgent 自身资源 `desktopApp/src/main/resources/icon.png`。

## 安装（每个用户一次）

Chrome/Edge 不允许任何程序静默安装扩展，所以每位用户需要在自己的浏览器里加载一次：

1. FurAgent 里执行 `browser(op=extension_install)`（会打开扩展目录和 `chrome://extensions`）
2. 打开「开发者模式」
3. 点「加载已解压的扩展程序」，选择释放出的目录
4. 之后 FurAgent 用 `browser(op=extension_tools)` 查看可用工具，再用
   `browser(op=extension_call, tool=..., mcp_args=...)` 控制已登录标签页（Edge 传 `channel=msedge`）

浏览器每次启动后，扩展会随 profile 自动加载，连接也会自动完成，用户不用再管。

## 安全边界

- 一次连接只控制自动选中的活动标签页（或新建的空白页）
- 浏览器会显示「开始调试」提示条，用户可随时点「取消」断开
- 扩展不读取系统浏览器密码、不解密 cookie，登录态来自用户当前已登录的标签页本身
- MCP 启动时带 `--allow-unrestricted-file-access`，截图/PDF 可直接写入 FurAgent 的临时目录
- 如果同一浏览器里装过官方 Playwright Extension（扩展 ID 相同），先停用它，避免两个扩展抢同一个 ID
