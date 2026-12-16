# ProotDesk

[English](README.en.md) · [更新日志](CHANGELOG.md) · [贡献指南](CONTRIBUTING.md) · [第三方声明](THIRD_PARTY_NOTICES.md)

ProotDesk 让你在免 Root 的 Android 手机上拉取 `linux/arm64` 镜像，用 PRoot 运行 Linux 用户空间。每个容器有独立的可写根文件系统，可通过终端、文件管理器、日志和可选的 MCP 本机服务进行管理。

**0.0.1-beta · Android 8.0 及以上 · arm64-v8a · 版本码 18 · `dev.prootdesk`**

[下载 v0.0.1-beta 预发布版](https://github.com/DeepGPT9527/ProotDesk/releases/tag/v0.0.1-beta) · [本地测试报告](docs/VALIDATION-0.0.1-beta.md) · [反馈问题](https://github.com/DeepGPT9527/ProotDesk/issues)

**本版 APK 未签名，需要自行签名后才能安装。** 如需在手机上试用，也可[从源码构建调试包](#从源码构建)。更换签名证书前请备份应用数据。真机验收尚未完成。

## 核对下载文件

GitHub Actions 和本地分别构建了 APK，文件哈希有所不同。请用 [v0.0.1-beta 的 SHA256SUMS](https://github.com/DeepGPT9527/ProotDesk/releases/download/v0.0.1-beta/SHA256SUMS) 校验从 GitHub 下载的文件。测试报告中标为本地构建的哈希仅适用于本地 APK。

将同一版本的未签名 APK、[配套源码包](https://github.com/DeepGPT9527/ProotDesk/releases/download/v0.0.1-beta/ProotDesk-0.0.1-beta-final-source.tar.gz)、[构建清单](https://github.com/DeepGPT9527/ProotDesk/releases/download/v0.0.1-beta/ProotDesk-0.0.1-beta-manifest.json)和 `SHA256SUMS` 放在同一目录，签名前执行 `sha256sum -c SHA256SUMS`。GitHub 自动生成的 Source code 压缩包不在清单中。

> PRoot 容器共享手机内核和网络，无法提供安全沙箱。请只运行可信镜像，先用可丢弃的数据测试。

## 界面预览

以下预览来自早期模拟场景，容器、镜像和任务均使用示例数据。当前版本的实际界面可能有所不同。

[![上排浅色：容器列表、拉取镜像、编辑配置、终端会话、文件管理。下排深色：应用设置、下载设置、数据卷、MCP 本机服务、批量授权确认。](docs/screenshots/overview-zh.png)](docs/screenshots/overview-zh.png)

## 第一次运行

1. 打开「镜像」，拉取 `alpine:latest`，等待任务完成。也可以通过系统文件选择器导入 Docker-save 或 OCI 镜像归档。
2. 从该镜像新建容器，填入名称 `demo`。在 **Cmd · JSON argv** 中输入 `["/bin/sleep", "3600"]`，暂时不添加挂载，保存配置。
3. 到「容器」启动 `demo`。示例主进程会运行约一小时，方便你打开终端。进入「终端」，使用默认的 `/bin/sh`，发送 `cat /etc/os-release` 查看发行版信息。
4. 在「文件」选择 `demo` 查看文件，在「日志」查看主进程输出。完成后停止容器。主进程退出时容器也会停止，退出终端页面不会替你停止容器。

`Cmd` 按参数数组传给程序，保留镜像的 `Entrypoint`。留空继承默认值，`[]` 表示不追加参数。运行中保存配置需要确认重启。镜像没有 Shell 时仍可运行其中的可执行程序，无法使用上面的交互示例。

## 常用功能与限制

- **镜像** 支持暂停、续传、失败重试、摘要校验和本地缓存。服务器不支持 Range 时重新下载。移除拉取任务会保留镜像和共享缓存。请为 rootfs 副本、归档和升级预留空间，缓存没有自动配额回收。[下载策略](docs/DOWNLOADER.md) · [镜像归档](docs/IMAGE-ARCHIVES.md)
- **网络** 容器共享手机端口。请自行配置应用监听空闲端口，优先使用 1024 以上的 TCP 端口。「打开」访问 `http://127.0.0.1:端口`，可记住默认端口，无法设置 NAT、转发或修改监听地址。下载默认开启 IPv4、关闭 IPv6，设置只影响新的镜像下载连接。Android 核心使用 `PROOTDESK_DNS=223.5.5.5`。[网络与代理](docs/NETWORK.md)
- **终端** 适合普通 Shell、日志和交互式输入。「日志」中的 `exec` 仅执行非交互命令。原生终端初始为 24 行 × 80 列，使用 `TERM=dumb`，不保证全屏程序、样式或自动调整尺寸。**输入框始终显示明文，请勿输入密码。** 输入确认只表示 PTY 收到字节，超时后先核对结果，避免重复执行。[终端说明](docs/TERMINAL.md)
- **界面与后台** 设置中可选择跟随系统、简体中文或英语，部分界面仍可能显示中文。点圈问号查看说明。Android 可能终止前台服务，通知和后台运行受系统设置影响。应用不提供开机启动、自动重启、CPU 或内存限额、Docker daemon、Docker API、Dockerfile 构建或 Docker Compose。

## 备份与升级

**镜像导出只生成镜像根文件系统的扁平快照。** 它不含容器可写层、数据卷或映射内容，也不保留原始分层与摘要。卸载应用或清除应用数据会移除私有存储。

- **先备份**。把应用实际使用的数据目录挂载到命名卷或应用私有映射来源。工作目录与持久化位置分开，不能假定所有应用都写入 `/data`。停止写入，按应用要求导出数据库，将必要文件和配置另存到应用外，并验证能恢复。[文件管理](docs/FILES.md)
- **更新 APK**。核对包名、签名和版本码。自行构建的 debug 包通常使用不同证书，可能无法覆盖安装。遇到签名冲突先保留原安装并核实备份。
- **升级容器**。可选仓库引用或本地镜像。升级会停止旧容器并复制符合条件的本地挂载。共享中的卷、重叠映射或整个映射根 `.` 可能阻止复制。内部测试版 0.2 的升级关系可能仍共享数据。切回旧容器不会合并新增写入，也不会回退外部服务。未挂载的改动不会迁移。保留独立备份，验证新实例后再处理旧实例。[升级与回退](docs/UPGRADES.md)

## MCP 本机服务

新安装时**服务、自动启动和工具权限全部关闭**，认证默认免密。建议保留本机地址 `http://127.0.0.1:9108/mcp`，先配置令牌和所需工具，再启动服务。手机本机地址只供同设备客户端使用。局域网模式使用明文 HTTP，免密时能连接的客户端可能调用已授权工具。

「设置 → MCP 本机服务 → 工具权限」按 10 组展示 54 项权限，对应 56 个工具。创建容器、查询创建任务和取消创建共用一项。清空搜索后可对全部或本组批量设置。

| 全局选项 | 可用范围（服务正常并通过认证时） |
| --- | --- |
| 全部关闭 | 不授权工具 |
| 仅允许读取 | 允许 22 个读取工具，关闭 34 个写入工具 |
| 全部开放 | 允许全部 56 个工具，包括终端命令及文件写入 |

只读工具仍可能返回敏感信息。变更授权会中断在途请求，清理 MCP 创建的终端，已提交的写入无法撤回。手动启动服务不会开启「打开应用时自动启动 MCP」。手动停服或撤销访问会关闭此偏好。[客户端配置、权限及全部工具](docs/MCP.md)

## 从源码构建

在 Linux 上准备 JDK 17、Android SDK Platform 34 和 Build-Tools 34、Go 1.26 工具链。设置 `ANDROID_HOME` 或在 `android-app/local.properties` 指定 `sdk.dir`。首次解析依赖需要网络。工作树已有固定的 ARM64 运行时文件。可从根目录运行 `python3 scripts/fetch_runtime.py --check` 离线校验。上游可能撤下旧版 PRoot 安装包，构建无需重新下载它。

```sh
cd core-go
go test ./...
go vet ./...
CGO_ENABLED=0 GOOS=linux GOARCH=arm64 go build -mod=readonly -trimpath -buildvcs=false -ldflags='-s -w' \
  -o ../android-app/app/src/main/jniLibs/arm64-v8a/libcore.so .
cd ../android-app
./gradlew testDebugUnitTest assembleRelease
./gradlew assembleDebug
```

无签名发布包输出到 `android-app/app/build/outputs/apk/release/app-release-unsigned.apk`。最后一行是可选的调试构建，生成 `android-app/app/build/outputs/apk/debug/app-debug.apk`。Go 核心和 Android 端需配套构建。测试边界、私有数据布局和核心命令见[贡献指南](CONTRIBUTING.md)。

## 许可与致谢

原创代码以 [MIT 许可证](LICENSE) 授权，版权声明为 `Copyright (c) 2026 ProotDesk contributors`。第三方程序、库、字体和图标各自保留原许可。详见[第三方声明](THIRD_PARTY_NOTICES.md)、[运行时来源和校验值](docs/runtime-dependencies.json)及[上游资料](third_party/)。

感谢 RurimaGUI 提供紧凑界面设计参考，pocket-docker 提供技术路线参考。[Droid-Containers](https://github.com/nesror/Droid-Containers) 仅参考其公开 README 的架构说明，未复用其受限源码、图标、品牌或商店模板。
