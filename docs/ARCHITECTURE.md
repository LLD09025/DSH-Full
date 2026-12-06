# 架构说明

## 三条通道

```
┌──────────────────────────────────────────────┐
│  Android App（Java，原生 UI）                 │
│                                              │
│  ① SDK 通道：stdio JSON-RPC                  │
│     启动 proot → node → dsh --profile dsh-full│
│     initialize / session/query / session/wait │
│     ← session.event / approval/request        │
│                                              │
│  ② Host 通道：TCP 127.0.0.1 + token          │
│     local-dsh-full-host 插件在运行时内        │
│     session/fs/plugins/skills/tools/terminal  │
│                                              │
│  ③ 手机操控：TCP 127.0.0.1 + token            │
│     DshPhoneService（无障碍）读屏/点击/输入   │
└──────────────────────────────────────────────┘
```

## 为什么需要三条通道

- **SDK 通道**是官方协议，负责对话、审批、提问、会话事件
- **Host 通道**补足 SDK 没暴露的能力（文件改名/删除、插件启停、终端、工具清单）
- **手机操控**必须在 Android 侧做，运行时在 proot 里无法直接调无障碍 API

三者都用本机回环 + 随机 token，不监听外部网络。

## 运行时启动链

```
files/runtime/versions/<ver>/rootfs      ← 解包后的 Ubuntu + Node + DSH
nativeLibraryDir/libdsh_proot.so         ← proot（bionic，16KB 页对齐）
nativeLibraryDir/libdsh_loader.so        ← proot loader
files/runtime/lib/libtalloc.so.2         ← proot 依赖（从 assets 释放）
       ↓
proot --link2symlink --kill-on-exit -0 -r <rootfs>
      -b /dev -b /proc -b /sys
      -b <cache>/proot-tmp:/tmp
      -b files/dsh-home:/root/.dsh
      -b files/workspace:/root/workspace
      -w /root/workspace
      /opt/node/bin/node /opt/dsh/.../bin.js --profile dsh-full
```

## 关键约束

1. **targetSdk = 28**：Android 10+ 禁止高 targetSdk 应用执行私有目录二进制
2. **不打包在 APK 里**：运行时 362 MB，只能首次解包；APK 只带 79 MB 压缩包
3. **profile 播种**：`dsh-home` 绑定会盖住包内 profile，首次启动必须复制
4. **原子安装**：`versions/<ver>` + `current`/`previous` 文本指针，失败不改当前版本
