# 第三方组件清单（DSH 完整版）

本 App 打包了以下开源组件。完整许可证文本随组件发布，来源与版本如下。

| 组件 | 版本 | 许可证 | 来源 |
|---|---|---|---|
| Node.js | 24.22.1 | MIT | https://nodejs.org / https://github.com/nodejs/node |
| DSH（DeepSeek Harness） | 0.2.2-rc.1 | MIT | https://www.npmjs.com/package/@deepseek-ai/dsh |
| @deepseek-ai/* 运行时包 | 0.2.2-rc.1 | MIT | npm registry（各自 LICENSE 见包内） |
| proot | 5.1.107.95（Android 移植版） | GPL-2.0-or-later | https://github.com/termux/proot / https://proot-me.github.io |
| talloc | 2.4.x | LGPL-3.0-or-later | https://talloc.samba.org |
| libandroid-shmem | 1.x | BSD-2-Clause | https://github.com/termux/libandroid-shmem |
| Ubuntu base（24.04.3 arm64） | 24.04.3 | 各包自带（多为 GPL/LGPL/MIT/BSD） | https://cdimage.ubuntu.com/ubuntu-base |
| 其余 npm 依赖 | 见包内 package.json | 见各自 LICENSE | npm registry |

## 图标素材

应用图标：`Cute girl`（Wikimedia Commons，CC0 1.0 公有领域），
作者已放弃全部权利，可自由商用，无需署名。原图经裁切、抠白底、缩放后
用于 launcher 图标与自适应图标前景。

## 上游署名

DSH 运行时与协议由 DeepSeek 团队开源（MIT）。本产品为独立定制宿主，
保留上游版权声明，定制与界面由「爱偷懒的端」完成。

## 获取对应源码

- Node.js、@deepseek-ai/* ：`npm pack <包名>` 或对应 GitHub 仓库
- proot：https://github.com/termux/proot（含 Android 构建脚本）
- talloc：https://git.samba.org/?p=talloc.git
- Ubuntu base：https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/

如需要，可向作者索取与安装包完全对应的源码快照。
