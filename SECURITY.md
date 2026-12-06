# 安全说明

## 密钥如何保存

- API Key 只写入 App 私有目录 `files/dsh-home/.credentials.yaml`，权限 0600
- 界面不回显、不写日志、不上传、不进安装包
- 日志（`/sdcard/Download/dsh-full/logs/`）自动脱敏 `token`/`api_key`/`secret`/`password`

## 本机通道

- Host API（`host/1`）与手机操控通道都只监听 `127.0.0.1` 随机端口，使用随机 32 字节 token
- token 由运行时写入 `dsh-home` 下的握手文件（0600），Android 侧读取后内存持有，不落日志

## 手机操控权限

- 使用无障碍服务，可读取当前界面文字并执行点击/输入/返回
- 不读取通知、不截图、不触碰密码与验证码输入框
- 用户可随时在系统设置里关闭；关闭后所有操控请求立即失败

## 报告问题

发现安全问题请开 issue 或在站点联系作者，不要公开贴出 Key 或完整日志。
