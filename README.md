# ZCode（手机端，自用备份）

从荣耀手机导出的 ZCode 手机端安装包 + 电脑上的源码工程，放 GitHub 当个人备份，方便以后换手机重新安装或继续修改。

> 这是**联网使用的 App**（和「排便日记」那种纯本地 App 不一样）：打开后是一个网页壳，加载 ZCode 的远程页面 `zcode.z.ai/remote`，需要登录账号使用。

## 下载安装

- 直接下载 APK：`apk/zcode-v1.8.apk`
- 或者点右侧 **Releases** → `v1.8` → 下载 `zcode-v1.8.apk`
- 手机上允许「安装未知来源应用」即可安装

## 基本信息

| 项目 | 内容 |
|---|---|
| 应用名 | ZCode |
| 包名 | `com.zcode.remote` |
| 版本 | v1.8（versionCode 9） |
| 最低系统 | Android 7.0（minSdk 24） |
| 安装包大小 | 58,357 字节（约 57 KB） |
| 导出时间 | 2026-12-25（从荣耀手机 `pm path` 只读导出） |
| 编译时间 | 2026-12-24 12:27（电脑工程里的 ZCode.apk 与手机里的完全一致） |
| 签名 | 原手机安装包原样导出，未改动 |

## 说明

- 主要功能：用 WebView 打开 ZCode 远程页面（`https://zcode.z.ai/remote`），带前台保活服务（`KeepAliveService`）和通知，支持把图片分享/粘贴进网页（`res/raw/inject.js`）
- 申请权限：联网、网络状态、前台服务、前台服务（数据同步）、通知
- 系统云备份关闭（`allowBackup=false`）

## 文件结构

```
apk/zcode-v1.8.apk          # 手机导出的安装包（与电脑工程打出来的哈希一致）
icon.png                    # 应用图标（从 APK 里提取）
source/src/...              # Java 源码（MainActivity、KeepAliveService）
source/res/...              # 资源文件（含 inject.js、图标等）
source/AndroidManifest.xml  # 清单
source/build.ps1            # 原来的 Windows 打包脚本
source/zcode-app.keystore   # 签名文件（覆盖升级要用同一签名）
source/签名钥匙-密码.txt      # 签名密码
source/重装后要做的事.txt      # 之前记的注意事项
```