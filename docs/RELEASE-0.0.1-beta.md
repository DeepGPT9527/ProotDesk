# ProotDesk 0.0.1-beta

面向 Android 8.0 及以上 ARM64 设备的首个对外测试版本。包名 `dev.prootdesk`，版本码 18。历史开发版本的显示版本号较高，本次沿用递增的 Android 版本码。

**APK 未签名，Android 需要先签名才能安装。** 请先核对下载文件的 SHA-256。自行签名会改变文件哈希，后续覆盖更新要求证书兼容。现有用户请先将重要数据备份到应用外。尚未完成真机验收。

本版更新了容器创建中断恢复、异步创建任务清理、终端退出时的输出接收、无提示符输入和 MCP 分页。PRoot 与宿主共享内核和网络，仅运行可信镜像。

## 校验和源码

请将发行附件下载到同一目录后运行 `sha256sum -c SHA256SUMS`。源码归档含项目源码、运行时原生文件、对应上游源码归档、许可和构建资料。清单还记录了本次测试和本地构建校验值。

## 第三方组件

原创代码适用 MIT。PRoot 5.1.107.102 的配方标注 GPL-2.0，具体源文件保留各自许可。PRoot 动态使用 talloc 2.5.0。talloc 的库源码标注 LGPLv3 或更高版本，Termux 包配方标注 GPL-3.0。请保留相应声明及源码。源码包中 `third_party/` 下含三个原生项目的归档、构建配方和框架快照，完整构建框架见 [Termux 固定版本](https://github.com/termux/termux-packages/tree/a3683a0e594f1ab92cb7d6a6d1c23f2b0bee2856)。构建时请参照对应配方、[上游来源和版本](../third_party/sources.json)及[运行时文件映射](../scripts/fetch_runtime.py)，重编替换运行库后重新构建 Android 包并自行签名。历史 PRoot 二进制包的上游下载曾失效，当前核验以随包文件和固定摘要为准。尚未从完整 Termux 工具链独立重建原生运行库。

[许可与来源](../THIRD_PARTY_NOTICES.md) · [测试记录](VALIDATION-0.0.1-beta.md) · [设备验收](NATIVE-VALIDATION-0.0.1-beta.md)

## English

Unsigned ARM64 release build for Android 8.0+, version code 18. Verify all assets with `sha256sum -c SHA256SUMS` before signing. Android requires a signature to install the APK. Back up existing data first. Device acceptance is pending. This beta includes container recovery, terminal input and exit handling, and file pagination fixes. The matching source archive includes the runtime source archives, build recipes, licenses and checksums. See the third-party notices for details.
