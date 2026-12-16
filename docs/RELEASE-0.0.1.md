# ProotDesk 0.0.1

Android 8.0 及以上 · ARM64 · 版本码 19 · `dev.prootdesk`

首个使用项目发布证书签名的安装包。下载 `ProotDesk-0.0.1-final-arm64-release.apk`，无需自行签名。正式版保持 Beta 的容器、文件、终端与 MCP 功能。PRoot 与手机共享内核和网络，仅运行可信镜像。

从自行签名的 Beta 或 debug 包迁移时，不同证书通常无法直接覆盖安装。请先在应用外备份容器内修改、卷与数据库并核实能恢复。卸载会删除私有数据。真机验收待完成。

发布附件包括签名 APK、配套源码、构建清单和 SHA256SUMS。清单记录 APK 签名方案和证书 SHA-256。原生运行时保留各自许可，源码归档内附对应上游源码、Termux 构建资料与声明。

[验证结果](VALIDATION-0.0.1.md) · [真机验收](NATIVE-VALIDATION-0.0.1.md) · [许可与来源](../THIRD_PARTY_NOTICES.md)

## English

First signed ARM64 release for Android 8.0+. Install the release APK directly after verifying its checksum. A different signing certificate may prevent upgrades from debug or self-signed beta builds. Back up and verify your data outside the app before uninstalling. Device acceptance is pending. The manifest records signing schemes and the certificate fingerprint. The matching source archive includes upstream materials and notices.
