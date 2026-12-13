# MC 存档背包同步器 (MC Save Host & Inventory Switcher)

解决「Minecraft 单人开局域网 + 互传存档」时，接收方打开存档会继承上一任房主背包与权限的问题。

## 快速下载使用（免装 Java）

直接前往 [GitHub Releases](https://github.com/DuiDeDuiDe103/minecraft-save-switcher/releases) 下载最新打包产物：

1. **推荐下载（免装 Java）**：`MCSaveSwitcher-v1.0.0-win64-portable.zip`
   - 内置精简 Java 17 运行环境，朋友电脑**无需安装任何 Java 环境**。
   - 解压到任意目录后，双击 `启动-MC存档背包同步器.bat` 或 `MCSaveSwitcher\MCSaveSwitcher.exe` 即可自动在浏览器打开操作界面并在系统托盘常驻。
2. **轻量单文件（需 Java 17+）**：`mc-save-switcher-v1.0.0.jar`
   - 适合电脑已安装 Java 17 及以上的用户，通过 `java -jar mc-save-switcher-v1.0.0.jar` 启动。

## 核心能力
- **无损二进制 NBT 引擎（Java 后端）**：直接对 `level.dat` 的 `Data.Player` 进行字节级读取、替换与移除，100% 保留所有 Mod 数据与世界 NBT 结构。
- **单人房主背包一键切换**：点击任意玩家即可将其 `playerdata/<UUID>.dat` 写入 `level.dat`，切换前自动把上一任房主的最新数据同步回其个人文件并生成自动备份（支持一键还原）。
- **通用无房主发档模式**：清除 `level.dat` 中的 `Data.Player` 并打包成可分享 `.zip`，任何人收到解压后都会自动按自己的登录 UUID 读取自己的背包。
- **真实玩家皮肤头像渲染**：支持从本机 `.minecraft/assets/skins/`、Mojang 档案与本地客户端默认皮肤渲染 **3D 立体** / **2D 正脸** 玩家头像。
- **一键解压、部署与记忆上次存档**：支持直接识别并解压 `.rar` / `.zip` / `.7z` 存档压缩包，一键部署到各游戏版本 `saves` 目录，并在下次启动时自动恢复最后一次打开的存档。
- **定点浅层扫描，绝不全盘扫盘**：仅检查常见 `.minecraft` 路径下的 `saves`、`versions/*/saves`、`logs/latest.log` 与 `usercache.json`。

## 项目结构
- `backend/`：Java 17 + Spring Boot 3.3.5 后端源码（NBT 编解码、皮肤渲染、存档管理与 REST API）
- `frontend/`：Vue 3 + TypeScript + Vite 前端源码（`<script setup lang="ts">`）
- `build-package.ps1`：一键构建前后端并打包便携版 Windows 应用的脚本

## 开发与重新打包
- 环境要求：Node.js 18+、JDK 17+（带 `jpackage`）、Maven 3.9+
- 一键全量构建并重新打包到 `dist/`：
  ```powershell
  powershell -ExecutionPolicy Bypass -File .\build-package.ps1
  ```
