# core-go 镜像下载器

## CLI 与数据兼容

`core pull <reference> <new-image-directory>` 保持原接口；`clone`、`volume-init`、
现有 Config 字段、安全 extract 和 atomicDir 未改变。仅支持 `linux/arm64`。
最终对象仍为 `rootfs/` 与 `config.json`；失败不会把 staging 目录提交为镜像，
也不会覆盖已有目标。压缩层下载完成不等于镜像完成：只有原子提交后才输出
`stage: complete`。

环境变量：

- `PROOTDESK_CACHE`：共享缓存根目录。未指定时使用 Go `os.UserCacheDir()` 下的
  `prootdesk/`。建议 Android 调用方显式指定应用私有目录，所有下载任务共用。
- `PROOTDESK_MIRRORS`：最多 8 个 registry 域名的 JSON 数组，如
  `["mirror.example"]`。只重写 DockerHub 引用，保持候选顺序，原源最后尝试；
  不重写 GHCR 等其他 registry，不接受 URL、路径或凭据。没有额外内置镜像源。
- `PROOTDESK_PIN_DIGEST`：可选 `sha256:<64 lowercase hex>`，约束选中的
  **linux/arm64 平台 manifest**，与 Config.digest / JSONL imageDigest 一致，
  不是多架构 index 摘要。调用方应保存第一次返回的 imageDigest，重试旧任务时
  传回此变量。即使 tag 已移动，下载器也只请求该 manifest 摘要。
- `PROOTDESK_DNS`：保留原 DNS 行为。

## 旧镜像元数据刷新（不重新下载大层）

```sh
core metadata-refresh <existing-image-directory>
```

用于 0.1 旧镜像缺少 EXPOSE/VOLUME 等字段的升级。读取旧 Config.image 与合法
Config.digest（linux/arm64 **平台 manifest**），固定请求该摘要的 manifest/config；
即使 tag 移动也不猜 latest，忽略外部 PROOTDESK_PIN_DIGEST。缺失、非法、非 sha256
摘要或明确非 linux/arm64 平台直接拒绝，不发网络请求。

只补 absent/null 的 exposedPorts、volumes、platform、env、entrypoint、cmd、workingDir；
已有值（包括显式空数组）、原 image/digest 及未知未来 JSON 字段保留。rootfsBytes
从现有 rootfs 重新统计，不跟随 rootfs 内符号链接、不修改文件内容/权限/mtime。
刷新只访问 manifest 与小 config blob，**layer blob GET=0**；不会初始化/读写层缓存、
调用 mutate.Extract 或重建 rootfs。config 本身也来自 `/v2/.../blobs/<configdigest>`，
因此不是禁止所有 `/blobs/` 请求。镜像源及认证仍复用同一配置和库。

同镜像的刷新由持久 `.metadata-refresh.lock` flock 串行化；config.json 拒绝符号链接。
新 config 在原目录临时文件写入、fsync 后 rename，写入/校验/rename 失败保留旧 config；
检测到未持锁客户端改动旧内容也拒绝提交。提交后目录 fsync 异常输出 metadata-warning，
明确表示 config 已发布但目录持久性未确认，而不是谎称旧 config 保留。metadata 阶段仍是
stage/message JSONL，CLI 最终 success 输出 complete。10 MiB config 大小上限。

httptest 覆盖 tag 漂移只读旧摘要、零 layer GET/一次小 config GET、无层缓存访问、rootfs
内容/权限/mtime/链接不变、非法摘要零网络、既有字段/未知字段保留、缺失基本字段补齐、
manifest/config/错误摘要/注入 rename 失败保留旧字节、并发旧内容变化与 config symlink 拒绝。

## 缓存与校验

布局（没有压缩格式转换）：

```text
$PROOTDESK_CACHE/sha256/<blob-hex>       # 已验证完整压缩 blob
$PROOTDESK_CACHE/sha256/<blob-hex>.part  # 失败/中断后留下的字节
$PROOTDESK_CACHE/sha256/<blob-hex>.lock  # 持久 flock 锁文件
```

缓存以层 blob 的 sha256 为键，不以镜像 tag、源域名或解压 DiffID 为键。
每次复用完整缓存都会重新检查 manifest 压缩 size 和整文件 SHA256，绝不只信任
文件名。仅接受 sha256 与 0..8 GiB 单层压缩 size；读写拒绝符号链接及非普通文件。
同一 blob 的校验、下载、part 替换与发布由跨进程 flock 串行保护。锁 inode 不删除，
避免删除锁后不同进程锁住不同 inode。被终止的进程由系统自动释放锁。

有效的完整 part 可直接校验后恢复发布。错误完整缓存降级为 part，校验失败的 part
在下一次实际尝试开始时重置；最终失败仍保留最后收到的字节，绝不以完整缓存发布。
下载完成后先 fsync blob，再同目录 rename，再 fsync 缓存目录。

## HTTP 续传与失败

- part 非空时发送 `Range: bytes=<part-size>-`。
- `206` 必须有严格 Content-Range：起点等于现有 offset、总大小等于 manifest size、
  终点有效；Content-Length（如有）必须等于本次范围长度。允许服务端只返回部分范围，
  剩余字节由下一次尝试继续请求。
- `200` 即使收到 Range 也按完整表示处理：校验响应长度后截断重下，**不追加**。
- `416` 不能当作“下载完毕”：验证 Content-Range 总大小（如有），并重新验证 part 的
  size 与 SHA256；不满足时下一次从零下载。正常完整 part 通常在发请求前已校验恢复。
- 强制 `Accept-Encoding: identity`，拒绝意外 HTTP Content-Encoding，避免解码后的字节
  与压缩 digest / offset 不一致。流式读写有大小上限；超长、短读、最终 digest 错误均失败。
- 每个层每个源最多 4 次请求，退避 250 / 500 / 1000 ms；保留可续传 part。
  元数据每源最多 2 分钟，blob 每次请求最多 2 分钟，响应头最多 30 秒；整个源下载流程
  最多 30 分钟。锁等待与退避响应 context 取消。CLI SIGKILL 后 part 可在下次任务恢复。

## 镜像源与库职责

go-containerregistry v0.20.3 继续负责 reference、多架构选择、manifest/config 校验和
registry Basic/Bearer 认证（使用 DefaultKeychain；公共仓库无需凭据 UI）。下载器使用库
认证 transport 获取压缩层，兼容 registry 的 CDN 重定向。

首次取得平台 manifest 后立即固定它的摘要。层下载失败才换源时，后续源请求
`repository@<selected-manifest-digest>`，不重新解析 mutable tag；不能把不同 manifest
的层或 config 混合。已验证层直接复用，只有同一个 blob digest 的 part 才跨源续传。
若原摘要在所有后续源都不可用，整个镜像失败，而不是悄悄切到其他 tag 内容。

下载完的层实现磁盘 CompressedLayer，经 `partial.CompressedToLayer` 包装，再交给
`mutate.Extract`。本地 Image 覆盖 Layers / LayerByDigest / LayerByDiffID；解包阶段
不会调用远程 layer 下载。flatten/whiteout 仍由原库处理，随后调用原安全 extract。

## stdout JSONL

每条都有 `stage` 和 `message`。manifest 尚未解析时无法提供层列表；一旦解析完成，
立即输出按 manifest 顺序的全量 layers 快照及 imageDigest，此后的下载/源失败/解包/
完成/最终错误均保留该快照。byte 更新最多每 250 ms 一条；状态转换、重试开始、失败和
最终事件不丢弃。size/downloaded 均为压缩字节，不是解压 rootfsBytes。

```json
{"stage":"download","message":"downloading sha256:...","imageDigest":"sha256:...","layers":[{"digest":"sha256:...","size":4190595,"downloaded":19013,"state":"downloading"}]}
```

state 为 `pending` / `downloading` / `cached` / `verifying` / `complete` / `failed`。
`cached` 表示本次从已校验完整缓存复用，`complete` 表示本次新下载或完整 part 恢复；
两者均已通过 size/SHA256 校验。遇错不把 downloaded 归零；它反映磁盘实际 part 字节。
已知损坏数据被重置或服务端忽略 Range 重下时，downloaded 可以下降。超长错误响应
最多保留 manifest size + 1 字节，错误快照可能略大于 size，UI 不应把它当成功。

## 测试与已验证证据

默认测试全部使用专用临时目录与 httptest loopback registry，上传的仅为即时生成的
测试 OCI 内容；不上传现有用户文件、不建公网服务、不操作手机运行中的容器。
新增测试覆盖：真实断流后 206、200 替换、416 正/反校验和重启、坏摘要/长度/范围、
503 有界退避、失败字节保留、损坏缓存、完整 part 恢复、8 goroutine 与 2 子进程锁重用、
取消锁等待、符号链接拒绝、JSONL 节流、三层 whiteout/覆盖与缓存无二次下载、
源失效后同摘要跨源续传且 tag 漂移、不同 manifest 拒绝、pin 及 Basic 认证。

远程 box main 实测（2026-11-23，Go 1.26.0）：

- 原有基线 `go test ./...` 通过；最终全套 `go test -count=5 ./...` 通过（23.487s）。
- 最终 `go test -race -count=1 ./...` 通过（7.177s）：50 个测试/子场景通过，
  0 失败、2 默认跳过（公共 smoke 与子进程 helper）；`go vet ./...` 通过。
- `GOOS=linux GOARCH=arm64 CGO_ENABLED=0 go build` 通过；ELF e_machine=183。
- opt-in 真实公共镜像 `nginx:alpine` 通过（8 层，26,267,536 压缩字节，
  rootfsBytes=62,687,857，1.521s）；平台 manifest 为
  `sha256:d9c353d322c3c8bf7247f2c432e5dedc82792bd6c361589cf6b4b9aef5eae29c`。
- 编译后的 amd64 CLI 对该平台摘要执行两次独立原子 pull：第一次全部 complete，
  第二次全部 cached，均返回相同 Config.digest/rootfsBytes；stdout 每行 JSON 有效。
- 后续 metadata-refresh 新增后全套 race：60 PASS / 0 FAIL / 2 SKIP，7.525s；
  普通全套 4.709s、umask 077 全套 4.840s、vet 与 stripped ARM64 CLI 构建通过。
- metadata-refresh 编译 CLI 实际公共 smoke：固定上述 nginx 平台摘要，只补出
  exposedPorts=["80/tcp"]、volumes=[]，保留本地 cmd；现有 19 字节测试 rootfs 不变，
  未创建层缓存，JSONL complete 正确。零层 GET 另由 httptest 请求计数严格验证。

复现（仓库 core-go 目录）：

```sh
TMPDIR=/tmp/prootdesk-core-go-tests /workspace/prootdocker/tools/go/bin/go test -race ./...
PROOTDESK_TEST_PUBLIC_IMAGE=nginx:alpine PROOTDESK_MIRRORS='[]' \
  /workspace/prootdocker/tools/go/bin/go test -run '^TestPublicMultiLayerImage$' -v
```

公共 smoke 默认跳过；显式启用会下载公共仓库，tag 内容随时间变化，应以当次日志为准。
证据日志放远程 `/tmp/prootdesk-core-go-tests/`，不作为产品文件或手机运行数据。

## 当前边界

- 层按顺序下载，无并行下载、缓存配额/GC、带宽限速、ETA 或持久任务记录。
- manifest/config 仍由库获取，不缓存到上述层目录；因此纯离线 pull 不支持。
- 没有凭据管理 UI；已有 DefaultKeychain 可用，私有 registry/云凭据助手未作全矩阵测试。
- OCI foreign-layer 外部 URLs 与 descriptor 内嵌 Data 不单独回退；主要覆盖常规 Linux
  registry blob、gzip/zstd/未压缩层（解码由库处理）。
- Pin 仅保证指定平台摘要，不验证发行方签名/信任策略。未传 pin 的全新任务仍解析当前 tag。
- flock/rename/fsync 需要私有普通 Linux 文件系统语义，不保证网络文件系统行为。
- SIGTERM/SIGINT 没有额外 CLI signal/context 桥接；强停时 OS 释放锁，已写 part 保留，
  下一次下载校验后恢复。未修改原 atomicDir/extract 的既有语义或手机/JNI/scripts。
