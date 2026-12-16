# 0.0.1 验证记录

版本码 19，Android 8.0+，ARM64。JDK 17、Android SDK 34、Go 1.26.8、Gradle 8.7。

- 本地 JVM 回归 53 套、1035 项通过，0 失败、0 跳过。完整 Release 构建及 Lint Vital 已通过。
- Go vet 通过。顶层 135 项通过、2 项跳过，含子项 187 项通过、8 项跳过。包含外网、辅助进程和权限环境相关的跳过。旧版 JS 终端 31 项通过。
- 本地测试使用临时证书。项目签名由 [GitHub Actions](https://github.com/DeepGPT9527/ProotDesk/actions) 在版本标签构建中完成。请用[发布附件](https://github.com/DeepGPT9527/ProotDesk/releases/tag/v0.0.1)中的 SHA256SUMS 核验下载的签名 APK。本地未签名构建的哈希仅用于开发核对。
- [机器可读报告](TEST-SUMMARY-0.0.1.json) · [真机验收待完成](NATIVE-VALIDATION-0.0.1.md)
