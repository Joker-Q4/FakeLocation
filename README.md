# 模拟定位（Fuck e）

Android 模拟定位工具：高德选点、多位置保存、前台服务持续模拟，附可选 LSPosed 反检测模块。

> ⚠️ 覆盖整台设备定位，仅供开发调试使用。

<img src="screenshots/home.png" width="320" alt="首页" />

## 特性

- 高德选点 / POI 搜索 / 逆地理编码，多位置保存
- 前台服务每 200 ms 写 GPS + NETWORK，息屏、切后台继续
- 位置漂移：10 m 内均匀取点，每帧 ≤0.3 m，到点停 2~6 s
- Xposed：隐藏 mock 标记、开发者模式 / ADB / USB 调试状态
- 被杀自动恢复、图标可换、深色模式（夜间瓦片）

## 环境

minSdk 31 / target & compile 37；JDK 17+、Gradle 9.8.1、AGP 9.4.1、Kotlin 2.4.21（AGP 9 内置）。高德 3D 地图
10.0.600 + 搜索 6.9.2（`app/libs`），libxposed 102.0.0。构建：`./gradlew assembleDebug`。

## 高德 Key

Key 认「包名 + 签名」。没有 Key 能编译，但地图白图、搜索和定位全挂（`errorCode=7`）。

```bash
keytool -genkeypair -v -keystore sign.keystore -alias fake -keyalg RSA -keysize 2048 -validity 10000 \
  -storepass '你的口令' -keypass '你的口令' -dname 'CN=FakeLocation, O=dev, C=CN'
keytool -list -v -keystore sign.keystore -alias fake   # 取 SHA1
```

`local.properties` 四项缺一即视为无签名配置，另加 `AMAP_KEY=你的32位key`：

```properties
SIGN_STORE_FILE=sign.keystore
SIGN_STORE_PASSWORD=***
SIGN_KEY_ALIAS=fake
SIGN_KEY_PASSWORD=***
```

[console.amap.com](https://console.amap.com) 创建 Key：包名 `com.fuck.e`、发布版 SHA1（debug 包另加调试
SHA1），清单 `com.amap.api.v2.apikey` 经 `manifestPlaceholders` 注入。换 keystore = Key 失效、APK
需卸载重装；地图 / 定位 / 搜索是三套 SDK，服务漏开只表现白图或 `code=1000`。

## 快速开始

1. 开发者选项 → 选择模拟位置信息应用 → 选本应用
2. 授予定位与通知（Android 13+）
3. 「选择位置」→「+ 从地图添加新位置」→ 选点 → ✔
4. 「Go Go Go」开始，建议允许忽略电池优化

## 开关

位置漂移 + 10 个 LSPosed hook 开关，拨完即存、3 秒内生效、目标应用无需重启。

| 分组              | 内容                                                                       |
|-------------------|----------------------------------------------------------------------------|
| 开发者模式（5）   | 隐藏开发者选项 / USB 调试 / 无线调试                                       |
| USB / ADB（4）    | ADB 服务、USB 配置、FFS 状态                                               |
| 模拟定位标记（1） | 隐藏 `isMock` / `isFromMockProvider`、`setMock`、`extras`、`mock_location` |

## 常见问题

- **切到别的 App 后失效**：检查模拟位置应用、定位权限、省电策略「无限制」。
- **地图页定位失败**：多为缺权限（`12`）或 Key/签名不匹配（`6/7`）。
- **地址 / 搜索不出来**：服务未开通或配额超限（`1000`、`1003/1004`）。
- **对方 App 仍是真实位置**：定位缓存、WiFi / 基站反推或检测到 mock 标记（把该 App 加进 LSPosed 作用域）。

## 致谢

- [https://github.com/xfqwdsj/IAmNotADeveloper](https://github.com/xfqwdsj/IAmNotADeveloper)
- [https://github.com/auag0/HideMockLocation](https://github.com/auag0/HideMockLocation)
- [https://github.com/anysoft/xposed-rimet](https://github.com/anysoft/xposed-rimet)
