# Android 版 Latchet

[English](README.md)

用 Android 10 或更高版本的移动设备访问私网服务。系统 VPN 接管 Latchet 地址段和私网 IPv4 路由。使用系统 DNS 的应用可以解析私网域名。

## 安装

从[发布页](https://github.com/latchet-dev/latchet-android/releases)下载 APK。64 位 ARM 设备选 `latchet-arm64-v8a.apk`，不清楚型号就选 `latchet-universal.apk`。打开安装包，按 Android 提示安装。

登录 Latchet 账号、扫描二维码或粘贴加入密钥，然后允许建立 VPN 连接。断开连接后，设备会保留节点身份。要删除身份，点「忘记网络」。

## 从源码构建

Git 子模块将 SDK、原生库和测试网络固定在同一次提交，开发机和 GitHub Actions 使用相同源码。切换分支后运行 `git submodule update --init`。

在 x86_64 Linux 上安装 Git、curl、unzip 和 C 编译器，然后在 Bash 中运行以下命令。`toolchain.sh` 会把 Android SDK 和 NDK 下载到 `.tools/`，并替你同意 [Android SDK 条款](https://developer.android.com/studio/terms)。

```bash
git clone --recurse-submodules https://github.com/latchet-dev/latchet-android.git
cd latchet-android
source ./toolchain.sh
./build.sh
```

`./build.sh` 会运行单元测试、Android Lint（`:app:lintDebug`），并在 `app/build/outputs/apk/release/` 中生成未签名的发布版 APK。要安装调试版，连接已开启 USB 调试的设备，运行 `gradle :app:installDebug`。

[Apache-2.0 许可](LICENSE) · [名称和图标使用说明](TRADEMARKS.md)
