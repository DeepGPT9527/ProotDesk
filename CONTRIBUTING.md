# 贡献指南 · Contributing

[中文版首页](README.md) · [English build instructions](README.en.md#build-from-source) · [设计规范](docs/DESIGN.md)

## 问题与改动

请记录版本码、Android 版本、设备 ABI、复现步骤、预期与实际结果。涉及升级时注明原版本、是否覆盖安装、挂载类型和可用空间。使用可丢弃的测试容器。提交前移除令牌、环境变量值、私有路径、真实用户数据和签名材料。

Keep changes focused. Include the steps to reproduce a bug, a regression test when practical, the checks you ran and any skipped checks. Use disposable containers. Remove secrets, signing materials and private logs from reports. Document changes to the CLI, MCP contract, saved data or permissions. Include provenance, version and applicable license notices for new dependencies or assets.

## 构建与验证

按[源码构建](README.md#从源码构建)重编 `libcore.so` 和 Android 应用。本机 Gradle 构建默认生成未签名 release 包。GitHub 的受控签名任务负责正式分发签名。

在仓库根目录按需运行以下检查。Go 的 `-race` 需要支持的 Linux 主机和 C 工具链。旧终端 JS 测试需要支持 `node --test` 的 Node.js。截图套件需额外依赖，详见[界面设计](docs/DESIGN.md)。

```sh
(cd core-go && go test -race ./... && go vet ./...)
node --test android-app/app/src/test/js/terminal.test.cjs
(cd android-app && ./gradlew testDebugUnitTest)
(cd android-app && ./gradlew testDebugUnitTest -PuiShots --tests 'dev.prootdesk.UiShotsTest')
```

- JVM Engine 测试会操作临时文件、锁与状态，通常使用受控的 Process 和 Context。Go 测试可覆盖本机 PTY，旧 JS 测试仅覆盖相应的网页终端资源。请单独记录失败、跳过和环境限制。
- 安装验收请核实实际 APK 版本、签名、ABI 和校验值。在测试设备检查覆盖升级、导入导出、前台通知、终端、停止及恢复、MCP 的启停和批量设置。旧版验收记录仅对应各自的产物。
- 修改数据逻辑时，覆盖保存失败、进程中断、取消、共享挂载、重叠路径和回退。不要用真实数据库验证破坏性路径。对旧版 0.1.x 数据保留原引用，区分缺少挂载字段与显式空数组。历史 0.2 升级关系可能共享数据。
- 发布资料应与最终提交和安装包对应。核对[许可证](LICENSE)、[第三方声明](THIRD_PARTY_NOTICES.md)、[原生依赖清单](docs/runtime-dependencies.json)和[上游来源](third_party/sources.json)。将运行时及其对应源码、构建说明和许可材料一起审阅。

## 版本发布 · Releases

提交前同步 `versionName`、递增的 `versionCode`、两份首页、更新日志以及 `docs/` 中同版本的发布、验证、设备验收和测试摘要。只在从已通过检查的 `main` 明确发布时推送版本标签。标签必须是 `v` 加上 Gradle 的完整语义版本号。带预发布标识的标签（如 `v0.0.2-beta`）生成 Pre-release，普通标签（如 `v0.0.2`）生成正式 Release。两种流程均在独立任务中签名并验签。请勿移动已发布标签。

CI builds an unsigned APK and verifies release inputs. A matching version tag at the main branch tip signs and publishes the APK, source archive, manifest and SHA-256 list. A prerelease identifier selects GitHub Pre-release. For a fresh release, update the versioned documents and local test summary first. Use `python3 scripts/package_release.py --unsigned --check --ci` for an independent build whose checksum may differ from the recorded local candidate.

### 自动签名 / Automated signing

`release` 环境只允许 `v*` 标签。签名任务使用三项环境 Secrets，分别为 `ANDROID_KEYSTORE_BASE64`、`ANDROID_KEYSTORE_PASSWORD` 和 `ANDROID_KEY_ALIAS`。项目采用单密码 PKCS12，打开密钥库和解锁私钥都使用 `ANDROID_KEYSTORE_PASSWORD`。密钥库仅在签名步骤临时解码，禁止把真实密钥和密码写入仓库。可用环境变量 `ANDROID_CERT_SHA256` 固定预期证书指纹（64 位十六进制，无冒号）。推送版本标签前请核实 main、当前工作流和发布权限。

The signing job runs separately from the build and publishing jobs. Restrict release tag creation to trusted maintainers. A signing or verification error stops publication. Release artifacts include the signed APK, corresponding sources, manifest with the public certificate fingerprint, and SHA-256 list.

## 数据布局

以下为应用私有存储中的主要对象。优先通过 Engine 的操作接口访问。清除应用数据会删除这些对象。

```text
files/images/<uuid>/{rootfs,config.json}
files/containers/<uuid>/{rootfs,config.json,meta.json,meta.prev.json,container.log}
files/volumes/<uuid>/
files/volume-meta/<uuid>.json
files/mapping-root/<relative-source>
files/create-tasks/<uuid>.json
files/pull-tasks/<uuid>.json
files/upgrade-tasks/<uuid>.json
files/download-cache/sha256/<hex>[.part|.lock]
files/logs/engine-client.jsonl
files/runtime/<uuid>/resolv.conf
files/compatlib/libtalloc.so.2
files/mcp/settings.json
```

核心在同一文件系统暂存，通过 `RENAME_NOREPLACE` 发布新目标。guest 链接以 guest 根为解析边界。已有挂载必须复用真实来源，不应从被遮住的 rootfs 复制初始数据。无法确认引用时应拒绝删除卷。Android 不允许的硬链接可能展开为独立文件，无法保证所有者、ACL、xattr、capability 或设备节点保真。解包上限与容器运行中的磁盘占用分别处理。

## 核心 CLI

示例以 `core` 表示与当前平台匹配的 Go 可执行文件。新目标路径必须不存在。`metadata-refresh` 只更新现有镜像的元数据，固定原摘要并保留 rootfs。`verify` 不要求镜像提供 Shell。

```sh
core pull alpine:latest /new/image-directory
core clone /existing/image-directory /new/container-directory
core verify /rootfs
core volume-init /image-or-stopped-container /guest/data /new/host-volume
core mount-init /image-or-stopped-container /guest/config /new/host-file file
core copy-path /existing/file-or-directory /new/copied-source
core image-import /archive.tar.gz /new/image-directory [reference]
core image-export /image-directory /new/snapshot.tar.gz [docker|oci]
core metadata-refresh /existing/image-directory
```

CLI 通过 JSONL 报告阶段、消息与进度。下载按任务逐层进行，Docker Hub 镜像加速源按顺序回退，其他 registry 不改写。代理上游连接和 DNS 传输不受下载 TCP 地址族开关控制。Android 引擎会清空继承环境并设置 `PROOTDESK_DNS=223.5.5.5`。详细接口见[下载](docs/DOWNLOADER.md)、[网络](docs/NETWORK.md)、[归档](docs/IMAGE-ARCHIVES.md)、[终端](docs/TERMINAL.md)及 [MCP](docs/MCP.md)。
