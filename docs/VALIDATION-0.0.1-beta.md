# ProotDesk 0.0.1-beta · 本地验证

2026-12-16 · ARM64 · Android 版本码 18 · 未签名 Release · 未开启调试

[GitHub 预发布页](https://github.com/DeepGPT9527/ProotDesk/releases/tag/v0.0.1-beta)的 APK 由 [Actions 构建](https://github.com/DeepGPT9527/ProotDesk/actions/runs/49775965078)，SHA-256 为 `bef61a31ad67864a756c2c74ca4bdb2e4c83b3b723162b617ea5da411424057c`。下载后请使用同页的 [SHA256SUMS](https://github.com/DeepGPT9527/ProotDesk/releases/download/v0.0.1-beta/SHA256SUMS) 校验。

下面记录的是同版本的本地测试结果。本地构建 APK 的 SHA-256 为 `b42b4b3843532f407f64eca6b9a39c3b8376281713f72fe49fa1daf370c3708e`。自行签名会改变该值。源码包和构建清单的校验值见发行附件 `SHA256SUMS`。

| 检查 | 结果 |
| --- | --- |
| Android JVM 默认单元测试 | 53 套，1035 项通过，无失败、错误或跳过 |
| Go 1.26.8 linux/arm64 | vet 通过。顶层 135 项通过、2 项跳过。含子项 187 项通过、8 项跳过 |
| 旧版 JS 终端 | 31 项通过 |
| 包检查 | 包名、版本、ABI、原生文件、许可文件和 ZIP 完整性已核对。未签名，不能直接安装 |
| 许可文件 | Release 依赖 79 个坐标，Go 15 个模块、20 份材料，运行时文件与上游源码归档的固定摘要匹配 |

Go 跳过项目包括外网镜像拉取、辅助子进程及 6 个依赖文件权限环境的归档场景。本地未跑 Go race。使用 JDK 17、Android SDK 34、Gradle 8.7 和本机 AAPT2 离线构建，命令中的任务为 `:app:testDebugUnitTest :app:assembleRelease -x :app:lintVitalRelease`。首次补跑时缺少 `lint-gradle:31.5.2` 且 Google Maven 下载遇到 TLS 错误。随后在 `ac21c7a` 的独立检出中通过临时 Gradle 配置添加阿里云 Google Maven 镜像，单独执行 `:app:lintVitalRelease` 通过，24 个任务全部执行。镜像配置未加入仓库。远端 CI 使用完整 Release 构建，运行状态以 GitHub Actions 为准。

运行时源码和构建配方已随包提供，未独立重建全部 Termux 二进制。历史 PRoot 安装包曾无法从原地址获取。完整 APK 跨环境可复现性尚未验证。JVM 模拟进程测试不包含真实设备验收。

[测试摘要](TEST-SUMMARY-0.0.1-beta.json) · [设备验收](NATIVE-VALIDATION-0.0.1-beta.md) · [发布说明](RELEASE-0.0.1-beta.md)
