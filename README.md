# LunaMotion

面向 **Insta360 Luna Ultra** 的开源 Android 头追云台控制、实时监看与相机相册客户端（Kotlin + Jetpack Compose）。

An open-source Android companion app for **Insta360 Luna Ultra** featuring 30 Hz head-tracking gimbal control, live 720p HEVC viewfinder, digital zoom control, lens flip with mirrored yaw follow, and an integrated camera album.

---

## 核心特性 / Features

- **BLE 引导与 Wi-Fi/TCP 会话**：Scheme 3（P-256 ECDH + AES-GCM）BLE 鉴权并读取相机热点凭据，自动接入相机 Wi-Fi AP，建立 UCD2 TCP `6666` 长连接并支持断线自动重连。
- **30 Hz 头追云台控制**：
  - 支持 **Sony WF-1000XM5** 等兼容 `#AndroidHeadTracker#1.0` 的蓝牙 HID 头追耳机（通过 `native/hidtracker_helper.cpp` 读取，需 Root）。
  - 无耳机或非 Root 设备自动回退至**手机陀螺仪 + 重力融合 IMU**。
  - 包含大俯仰角偏航解耦、速度门控防漂移、自适应平滑滤波、85°/s 限速与俯仰硬限位（`-57.3° ~ +90°`）。
  - 支持耳机 AVRCP 媒体键快捷操作。
- **实时监看与对数变焦**：
  - 720p HEVC 实时图传（内嵌竖屏、横屏自适应、全屏沉浸模式）。
  - 1×～15× 对数刻度变焦滑条，并与相机 `ZOOM_SCALE`（option 53）双向回读同步。
- **云台与拍摄控制**：
  - 一键回正（`BACK_CENTER`）、180° 镜头翻转（`GIMBAL_ACTION_FLIP` cmd 226 action 3）。
  - 翻转后自动等待姿态收敛重绑零点，并在朝后半球自动启用 **YAW 镜像跟随**（俯仰保持正向）。
  - 拍照、录像启停与实时计时状态同步（含 `8201` 停止通知日志）。
- **相机相册与原片下载**：
  - 基于 `cmd 38` 的混排网格、NV12 缩略图解码、长按连续多选。
  - 全屏大图双指缩放平移、视频播放器（实心圆点进度条、优先本地原片或代理播放）。
  - 断点续传 HTTP 原片下载至 `DCIM/Insta360Download/`（按权威 HTTP `Content-Range` / `Content-Length` 校验并持久化进度）。
  - 二次确认删除相机端文件（保留手机已保存副本）。

## 目录结构 / Project Layout

```text
LunaMotion/
├── app/
│   └── src/
│       ├── main/java/com/xsh/lunamotion/
│       │   ├── core/          # BLE/TCP 传输、UCD2/Protobuf 协议、加密、相机会话、媒体下载与存储
│       │   ├── feature/       # connect / control / motion / album
│       │   └── ui/            # 页面路由与消息提示
│       ├── main/jniLibs/      # 预编译 arm64-v8a libhidtracker_helper.so
│       ├── debug/assets/      # 离线演示模式示例素材（mock 模式）
│       └── test/              # JVM 单元测试（协议、会话、媒体、云台与变焦）
├── native/
│   ├── hidtracker_helper.cpp  # 蓝牙 HID 头追原生辅助程序
│   └── build_helper.py        # NDK 编译脚本
├── build.gradle.kts
├── settings.gradle.kts
├── detekt.yml
├── LICENSE
└── README.md
```

## 构建与测试 / Build & Test

### 环境要求 / Prerequisites

- JDK 17
- Android SDK（`compileSdk 35`、`minSdk 28`、`targetSdk 35`）
- （可选）Android NDK 27：仅在需要重新编译 `native/hidtracker_helper.cpp` 时使用

### 本地配置 / Local Configuration

在仓库根目录创建 `local.properties`（已 gitignore）：

```properties
sdk.dir=/path/to/Android/Sdk
```

如需构建 `release` 签名包，请创建 `keystore.properties`（已 gitignore）：

```properties
storeFile=/path/to/your.jks
storePassword=...
keyAlias=...
keyPassword=...
```

> `settings.gradle.kts` 默认优先配置了国内 Maven 镜像以加速依赖拉取，海外网络环境可按需调整仓库顺序。

### 常用命令 / Commands

Windows PowerShell：

```powershell
.\gradlew.bat detekt :app:lintDebug :app:testDebugUnitTest :app:assembleDebug
```

macOS / Linux：

```bash
./gradlew detekt :app:lintDebug :app:testDebugUnitTest :app:assembleDebug
```

无实体相机时可启动内置离线模拟模式预览 UI 与交互：

```bash
adb shell am start -n com.xsh.lunamotion/.MainActivity --ez aad_mock true
```

重新编译原生蓝牙 HID 头追辅助程序：

```bash
python native/build_helper.py
```

## 说明与致谢 / Notes & Acknowledgments

- **Root 权限说明**：通过蓝牙 HID 直接读取 Sony WF-1000XM5 等耳机的 `#AndroidHeadTracker#1.0` 报文需要 Android Root 权限；无 Root 设备仍可正常使用手机 IMU 体感控制、实时监看、变焦、拍照/录像与相机相册。
- **兼容性**：实机验证环境为 OPPO Ace2（Android 13 / ColorOS 13.1）+ Insta360 Luna Ultra（固件 `v1.2.7`）+ Sony WF-1000XM5。
- **参考项目 / References**：
  - [OpenInstaCine](https://github.com/erik-sutton95/OpenInstaCine)
  - [Luna-Ultra-Monitor](https://github.com/song-pt/Luna-Ultra-Monitor)
  - [sony-head-tracker](https://github.com/NicholasSlattery/sony-head-tracker)

## 许可 / License

本项目采用 [MIT License](LICENSE) 开源。本项目为非官方社区工具，与 Insta360（影石）无任何隶属或官方合作关系。
