# ProotDesk 0.0.3 验证范围

本次发布目标为 Android 8.0 及以上的 ARM64 设备，包名 `dev.prootdesk`，版本码 21。安装包和源码归档的校验值以同版本发布附件中的 `SHA256SUMS` 和清单为准。签名证书指纹见清单中的 `signing.certificateSHA256`。

## 构建与检查

2026-12-20 在 Linux x86_64 服务器检查了 5 个固定运行时文件、上游源码和依赖许可。Go 1.26.8 执行模块校验、go vet 和竞态测试，144 个顶层测试通过，2 个按测试条件跳过。另有权限相关的子用例在特权用户环境下跳过。重编的 ARM64 核心与仓库内容一致。终端 JavaScript 测试通过 31 项。

Android Debug、未签名 Release 和 Lint Vital 通过。72 个 JVM 测试套件共 1,188 项通过，无失败、错误或跳过。首次离线构建缺少 Lint 依赖，首次许可测试缺少根目录的许可文件。补齐远程构建环境后已重新执行并通过。两个 APK 均为 ARM64 0.0.3（21），仅 Debug 使用 `dev.prootdesk.beta`。

[发布工作流](https://github.com/DeepGPT9527/ProotDesk/actions/workflows/ci.yml?query=branch%3Av0.0.3)在标签指向 main 当前提交时签名，并校验签名、原生运行时、许可和测试报告。正式签名结果可在发布清单与源码归档内的 [测试摘要](TEST-SUMMARY-0.0.3.json) 中核对。

## 设备覆盖

开发阶段已验证 MCP 备份、恢复和数据隔离，详细结果见[第十四轮记录](ROUND14-REPORT.md)。该记录使用开发签名。正式版从 0.0.2 覆盖安装、系统文件选择器、异常断电和 16 KiB 页设备仍需[单独验收](NATIVE-VALIDATION-0.0.3.md)。
