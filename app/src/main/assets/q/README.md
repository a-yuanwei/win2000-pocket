# q/ — QEMU 运行库（需自备）

此目录放置 Termux bionic 版 QEMU i386 运行库闭包，应用首次启动时释放到应用私有目录：

```
q/
├── qemu-system-i386      # QEMU 11.x i386 系统模拟器（bionic 构建）
├── lib/                  # 依赖闭包（约 60+ 个 .so，glibc-build bionic 版本）
├── share/                # QEMU 固件与键位表（share/keymaps 等）
└── zt/
    ├── zstd              # bionic 版 zstd（解压磁盘镜像必须用它，--long=27）
    └── lib/              # libzstd.so.1 / libz.so.1 / liblzma.so.5
```

获取方式：
- 打包成品见 GitHub Release 附件 `q-runtime.tar.zst`，解压到本目录即可；
- 或自行从 Termux 打包 qemu-system-i386 及依赖闭包。

注意：必须使用 bionic 版本。glibc 版 QEMU 在安卓应用域会被 seccomp 判 SIGSYS 159 杀死；
可执行文件必须位于应用私有目录（filesDir），/sdcard 为 noexec。
