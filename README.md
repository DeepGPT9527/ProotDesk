<h1 align="center">ProotDesk</h1>

<p align="center">
  <a href="README.en.md">English</a> &nbsp;·&nbsp;
  <a href="CHANGELOG.md">更新日志</a> &nbsp;·&nbsp;
  <a href="CONTRIBUTING.md">贡献指南</a> &nbsp;·&nbsp;
  <a href="THIRD_PARTY_NOTICES.md">第三方声明</a>
</p>

<p align="center">
  ProotDesk 在<strong>免 Root</strong> 的 Android 手机上拉取 <code>linux/arm64</code> 镜像，用 PRoot 运行 Linux 用户空间。<br>
  每个容器有独立的可写根文件系统，可通过终端、文件管理、日志和可选的 MCP 本机服务管理。
</p>

<p align="center">
  <code>0.0.4（22）</code> · <code>Android 8.0 及以上</code> · <code>ARM64</code> · <code>dev.prootdesk</code>
</p>

<p align="center">
  <strong><a href="https://github.com/DeepGPT9527/ProotDesk/releases/download/v0.0.4/ProotDesk-0.0.4-final-arm64-release.apk">下载</a></strong> &nbsp;·&nbsp;
  <a href="https://github.com/DeepGPT9527/ProotDesk/releases/tag/v0.0.4">发行说明</a> &nbsp;·&nbsp;
  <a href="docs/VALIDATION-0.0.4.md">测试记录</a> &nbsp;·&nbsp;
  <a href="https://github.com/DeepGPT9527/ProotDesk/issues">反馈问题</a>
</p>

> PRoot 容器共享手机内核和网络，不能提供安全沙箱。**请只运行可信镜像。**

## 界面预览

[![上排浅色：容器列表、拉取镜像、编辑配置、终端会话、文件管理。下排深色：应用设置、下载设置、数据卷、MCP 本机服务、批量授权确认。](docs/screenshots/overview-zh.png)](docs/screenshots/overview-zh.png)

## 常用功能与限制

- **镜像**<br>
  暂停、续传、失败重试、摘要校验、本地缓存（无自动配额回收）。请为 rootfs、归档和升级预留空间。<br>
  [下载策略](docs/DOWNLOADER.md) · [镜像归档](docs/IMAGE-ARCHIVES.md)

- **网络**<br>
  容器共享手机端口，「打开」访问 `http://127.0.0.1:端口`；不支持 NAT、端口转发或修改监听地址。<br>
  [网络与代理](docs/NETWORK.md)

- **终端**<br>
  默认打开原生彩色终端记录，可切换至 xterm.js 交互模式运行全屏程序。**普通输入框为明文，请勿输入密码。** 受保护的单行输入仅在原生模式下可用，适用条件见[终端说明](docs/TERMINAL.md)。

- **资源与诊断**<br>
  运行中容器的「更多」菜单可查看 [CPU、内存和进程数](docs/RESOURCE-USAGE.md)。异常退出后可核对任务、查看日志或[预览诊断摘要](docs/DIAGNOSTICS.md)。

- **容器自动化**<br>
  可按容器设置[启动策略、异常退出重试和每日任务](docs/AUTOMATION.md)，默认关闭。Android 后台限制可能延迟或阻止执行。

- **不支持**<br>
  Docker daemon / API、Dockerfile 构建、Compose、CPU 或内存限额。

## 备份与升级

备份和恢复按阶段显示字节进度。应用进程存活时，切换应用或旋转屏幕后仍可查看同一任务。若应用意外退出，请先到「设置 → 数据卷」核对结果，再决定是否重试。

停止容器及共享数据的其他容器，在「更多」中选择「备份容器和数据」。在容器页选择「恢复」，输入新名称。备份未加密，请妥善保存。[操作和限制](docs/CONTAINER-BACKUP.md)

0.0.4 可从停止的容器[克隆独立副本](docs/CONTAINER-BACKUP.md)，并对当前目录最多 64 项执行复制、移动、归档或删除。[存储管理](docs/RESOURCE-USAGE.md)可查看容器和卷的用量、清理下载缓存。[第十五轮真机复测](docs/ROUND15-REPORT.md)使用 0.0.3（21）开发包，未覆盖 0.0.4 正式包。

> **卸载应用或清除应用数据会删除全部私有数据；**<br>
> 镜像导出只是根文件系统的扁平快照，不含可写层、数据卷和映射内容。

- 把要保留的数据挂在**命名卷或应用私有映射来源**，按应用要求导出数据库并存到应用外，验证可恢复。[文件管理](docs/FILES.md)

- 覆盖安装前核对**包名、签名和版本码**。

- 升级容器会停止旧容器并复制符合条件的本地挂载；共享卷、重叠映射或整个 `.` 映射可能阻止复制，**未挂载的改动不会迁移**。保留独立备份并验证新实例。[升级与回退](docs/UPGRADES.md)

## MCP 本机服务

新安装时**服务、自动启动和工具权限全部关闭**，认证默认免密。

0.0.4 沿用 58 个工具和 56 项权限。从 0.0.2 升级时，`container_backup` 和 `container_restore` 默认关闭。备份可读取全部挂载内容。即使只开放读取，也请限制为可信客户端。见 [MCP 使用说明](docs/MCP.md)。

默认地址 `http://127.0.0.1:9108/mcp`，只供同设备客户端使用；局域网模式为**明文 HTTP**，免密时能连接的客户端可能调用已授权工具。

## 从源码构建

需要 `Linux`、`JDK 17`、`Android SDK Platform 34 / Build-Tools 34` 和 `Go 1.26` 工具链，设置 `ANDROID_HOME` 或在 `android-app/local.properties` 指定 `sdk.dir`。

仓库已含固定的 ARM64 运行时文件，可用 `python3 scripts/fetch_runtime.py --check` 离线校验。

```sh
cd core-go
go test ./...
go vet ./...
CGO_ENABLED=0 GOOS=linux GOARCH=arm64 go build -mod=readonly -trimpath -buildvcs=false -ldflags='-s -w' \
  -o ../android-app/app/src/main/jniLibs/arm64-v8a/libcore.so .
cd ../android-app
./gradlew testDebugUnitTest assembleRelease
```

Go 核心与 Android 端需配套构建，细节见[贡献指南](CONTRIBUTING.md)。

## 许可与致谢

原创代码以 [MIT](LICENSE) 授权，`Copyright (c) 2026 ProotDesk contributors`；第三方程序、库、字体和图标各自保留原许可，见[第三方声明](THIRD_PARTY_NOTICES.md)、[运行时来源和校验值](docs/runtime-dependencies.json)及[上游资料](third_party/)。

界面设计参考 RurimaGUI，技术路线参考 pocket-docker；[Droid-Containers](https://github.com/nesror/Droid-Containers) 仅参考其公开 README 的架构说明，未复用其受限源码、图标、品牌或商店模板。
