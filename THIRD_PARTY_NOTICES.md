# Third-party notices / 第三方许可

ProotDesk 原创源码采用 [MIT](LICENSE)。第三方组件保留各自的版权、许可和声明。应用内可通过「设置 → 开源许可」离线查看下列许可全文和依赖清单。对应文件位于 `android-app/app/src/main/assets/licenses/` 和 `assets/terminal/`。

MIT applies to original ProotDesk code. Third-party binaries, source archives, libraries, fonts and icons retain their own licenses. The release source archive includes upstream sources, license texts and build recipes.

## 原生运行时

Android 应用通过独立进程运行核心和 PRoot。Termux 包文件按 Android `jniLibs` 规则重命名，运行时为 libtalloc 复制补名。二进制版本、来源与 SHA-256 见 [runtime-dependencies.json](docs/runtime-dependencies.json)，提取映射见 [fetch_runtime.py](scripts/fetch_runtime.py)。

- [Termux PRoot 5.1.107.102](https://github.com/termux/proot/tree/v5.1.107.102) 的版权声明和 GPLv2 全文在归档 `COPYING` 中，也见 `COPYING-PRoot.txt`。部分源文件明确允许 GPLv2 或更高版本，请保留各文件许可头。
- [Samba talloc 2.5.0](https://www.samba.org/ftp/talloc/talloc-2.5.0.tar.gz) 的 `talloc.c` 与 `talloc.h` 标明 LGPLv3 或更高版本。归档 `LICENSE` 为 LGPLv3，应用内另附其引用的 GPLv3 全文。Termux 的 [libtalloc 包配方](third_party/termux-package-build/packages/libtalloc/build.sh) 标注 GPL-3.0。库源码许可和包元数据分别列示，分发时请核对实际构建内容。
- [libandroid-shmem 0.7](https://github.com/termux/libandroid-shmem/tree/v0.7) 采用 BSD-3-Clause，版权归 Sergii Pylypenko 与 Fredrik Fornwall 所有。归档 `LICENSE` 原文见 `LICENSE-libandroid-shmem.txt`。

源码包的 `third_party/` 目录保存这三个上游源码归档、Termux 配方和部分构建资料。[sources.json](third_party/sources.json) 记录下载地址与校验值。完整 Termux 构建框架请查阅[固定修订 a3683a0](https://github.com/termux/termux-packages/tree/a3683a0e594f1ab92cb7d6a6d1c23f2b0bee2856)。随源码提供的 [构建框架](third_party/termux-build-framework.zip) 从该修订的已校验归档抽取，含顶层文件、`scripts/`、`ndk-patches/` 和三份包目录。该修订这三份包目录内无独立补丁。构建框架按 Apache-2.0 授权，各包脚本与其包同许可，详见压缩包内 `LICENSE.md`。重建如需其余依赖包，使用上述完整修订。再分发时请遵守适用的 GPL 和 LGPL 条款。

### 来源复核与重新构建

2026-12-16 核对时，Termux 的 PRoot 5.1.107.102 原始安装包地址返回 HTTP 404。libtalloc 和 libandroid-shmem 的原包及提取文件与清单一致。构建应用时直接使用仓库中的 ARM64 运行库，运行 `python3 scripts/fetch_runtime.py --check` 和 `python3 scripts/bundle_sources.py --check` 可离线核对文件。不要省略 `--check`，下载旧包可能失败。

需要重新构建或替换原生库时，在受支持的 Linux 主机取得上述完整 Termux 修订，在其构建环境按 `./build-package.sh -a aarch64 libandroid-shmem libtalloc proot` 构建。使用随包源码及配方核对上游版本，在独立目录解包产物，按照 `scripts/fetch_runtime.py` 中的 `PACKAGES` 对应关系替换 `android-app/app/src/main/jniLibs/arm64-v8a/` 下的文件。重新构建应用、签名并验证。自建库可能与固定哈希不同，发布新二进制时需同步提供对应的源码、改动、构建步骤及新哈希。以上是重建指引，尚未独立复现历史 Termux 二进制。

The original PRoot package URL returned 404 on 2026-12-16. Offline checks cover the bundled binaries and source snapshots. To rebuild or relink, use the full Termux revision above with the three pinned recipes on a supported Linux host. Map the resulting libraries and loaders using `PACKAGES` in `scripts/fetch_runtime.py`, then rebuild and sign the Android app. Include corresponding sources, build instructions and changes when redistributing. Reproduction of the historical Termux binaries is unverified.

## Go 与 Android 依赖

- [Go](https://go.dev/LICENSE) 运行时和标准库采用 BSD 风格许可，见 `LICENSE-Go.txt`。Go 核心依赖含 [go-containerregistry](https://github.com/google/go-containerregistry)、Docker CLI、OCI、stargz、x509roots/fallback、x/sys、x/sync 等。版本见 [go.mod](core-go/go.mod)，各模块原始许可与声明在 [go-notices](third_party/go-notices/)。`go-modules.txt` 收录实际编入核心的模块及其已有 LICENSE、NOTICE、AUTHORS 和 PATENTS 等文件。
- [NanoHTTPD 2.3.1](https://github.com/NanoHttpd/nanohttpd) 用于本机 MCP HTTP 服务，采用 BSD-3-Clause。Copyright (c) 2012 - 2016, nanohttpd。许可原文来自依赖 JAR 的 `LICENSE.txt`，随应用提供为 `LICENSE-NanoHTTPD.txt`。
- [AndroidX、Compose、Material 3](https://developer.android.com/jetpack/androidx)、[Kotlin](https://github.com/JetBrains/kotlin)、[协程](https://github.com/Kotlin/kotlinx.coroutines)、JetBrains annotations 与 [Guava ListenableFuture](https://github.com/google/guava) 的运行时依赖图及 POM 许可标注见 `android-runtime.txt`。Apache License 2.0 原文见 `Apache-2.0.txt`。清单包括 Gradle 的平台映射和 BOM，不代表每个条目都含独立二进制。

## 界面资源

- [JetBrains Mono 2.304](https://github.com/JetBrains/JetBrainsMono) 的 Regular、Medium 和 Bold 字体采用 SIL Open Font License 1.1。未修改的字体位于 `res/font/`。许可原文见 `OFL-JetBrainsMono.txt`。上游文件及校验值见 `third_party/jetbrains-mono-2.304/` 与 `sources.json`。
- [Lucide 0.460.0](https://lucide.dev) 图标使用 ISC，部分源自 Feather 的图标使用 MIT。69 个 SVG 原文件在 `third_party/lucide-0.460.0/`，由 `scripts/gen_icons.py` 转成 Compose 矢量，线宽统一为 1.8。声明见 `LICENSE-lucide.txt`。
- [xterm.js 5.5.0 与 @xterm/addon-fit 0.10.0](https://github.com/xtermjs/xterm.js) 使用 MIT。当前主终端由 Compose 显示。历史终端资源仍随 `assets/terminal/` 打包，见 `LICENSE-xterm.txt`、`LICENSE-addon-fit.txt` 和 `THIRD-PARTY-NOTICES.txt`。

## 参考项目

RurimaGUI 提供界面风格参考，pocket-docker 提供技术路线参考。[Droid-Containers](https://github.com/nesror/Droid-Containers) 仅参考公开的 README 架构说明，未复用受 PolyForm Noncommercial 限制的源码、图标、品牌或商店模板。

## 更新离线许可

在仓库根目录运行以下命令。先完成对应变体构建和 Go 核心编译，保留 Gradle 依赖缓存。可将 `debugRuntimeClasspath` 换为实际发布变体的配置名。去掉 `--check` 即可重新生成许可。更新依赖后还需核对新增组件的版权与 NOTICE。

```sh
android-app/gradlew -p android-app --console=plain :app:dependencies --configuration debugRuntimeClasspath > /tmp/prootdesk-deps.txt
python3 scripts/collect_licenses.py --deps /tmp/prootdesk-deps.txt --check
```
