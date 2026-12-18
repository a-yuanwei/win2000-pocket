# assets/ — 运行时资产（需自备，不入库）

| 文件/目录 | 说明 |
|---|---|
| `disk.qcow2.zst` | Windows 2000 简体中文磁盘镜像（zstd，约 376 MB），SHA256 校验 + `--long=27` 解压 |
| `q/` | bionic 版 QEMU 运行库闭包，见 `q/README.md` |

两者均不进 Git（镜像超 GitHub 100MB 单文件限制，运行库以 Release 附件分发）。
自备镜像后压缩：`zstd -19 disk.qcow2 -o disk.qcow2.zst --long=27`。
