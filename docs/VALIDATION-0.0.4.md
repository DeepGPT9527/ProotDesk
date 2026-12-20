# ProotDesk 0.0.4 验证记录

正式包为 `dev.prootdesk`，版本码 22，支持 Android 8.0 及以上的 ARM64 设备。安装包、源码归档和清单的 SHA-256 见发布附件 `SHA256SUMS`。证书指纹见清单的 `signing.certificateSHA256`。

## 2026-12-21 服务器构建

Linux x86_64，Go 1.26.8、JDK 21、Gradle 8.7、Node.js 22.24.0。原生核心交叉编译为 Linux ARM64，重编结果与仓库中的 `libcore.so` 一致。

| 检查 | 结果 |
| --- | --- |
| 依赖 | 5 个固定运行时文件、上游源码、字体、图标、Go 模块和 Android 依赖许可核验通过 |
| Go | `go vet` 通过。常规和竞态检测各通过 152 个顶层测试，跳过公网拉取和由父测试启动的缓存子进程辅助用例。普通用户补测两组归档权限用例和 6 个批量文件用例通过 |
| Android | 75 个 JVM 套件共 1235 项通过，无失败、错误或跳过。使用真实 Linux 核心验证克隆后根文件系统、卷与映射独立写入 |
| 终端 | 34 项 JavaScript 测试通过，包括历史回放期间禁止输入和切换会话 |
| 界面 | Robolectric API 34、360×780 dp，中英文与深浅主题共 24 项通过，生成 52 张界面快照。每日任务横向滚动并切换容器后，选中状态正确，按钮尺寸不变，可见高度 36 dp |
| APK | Debug 与未签名 Release 构建及 zipalign 通过。仅 Debug 包名带 `.beta`。Release Lint Vital 通过，Debug Lint 为 0 个错误、30 个警告，包含未使用资源、复数文案、状态装箱和平台兼容提示 |

[测试摘要](TEST-SUMMARY-0.0.4.json)的 `localCandidateApkSha256` 对应服务器未签名包。[标签发布工作流](https://github.com/DeepGPT9527/ProotDesk/actions/workflows/ci.yml?query=branch%3Av0.0.4)核对主分支提交后使用正式证书签名。发布清单和源码归档内的测试摘要会记录正式签名包的摘要。

## 设备验证范围

[第十五轮开发包](ROUND15-REPORT.md)完成了真机 MCP 复测，用户另行测试了克隆、文件多选和全屏终端。该包沿用 0.0.3（21）。0.0.4 正式版覆盖升级、自动化按钮真机复测、后台任务、受保护输入和缓存回收等仍待[设备验收](NATIVE-VALIDATION-0.0.4.md)。
