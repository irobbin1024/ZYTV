# 第三方依赖

本项目在构建产物中打包了以下第三方库，均以 Apache License 2.0 授权。
随 APK 分发时应保留本文件与对应的许可证声明。

| 库 | 版本 | 许可 | 地址 |
|---|---|---|---|
| AndroidX Media3（ExoPlayer / UI） | 1.5.1 | Apache-2.0 | https://github.com/androidx/media |
| ZXing Core | 3.5.3 | Apache-2.0 | https://github.com/zxing/zxing |
| Kotlin Standard Library | 2.x | Apache-2.0 | https://github.com/JetBrains/kotlin |
| kotlinx.coroutines | 1.10.2 | Apache-2.0 | https://github.com/Kotlin/kotlinx.coroutines |

Apache License 2.0 全文：https://www.apache.org/licenses/LICENSE-2.0

本项目自身代码以 [GPL-3.0](LICENSE) 授权。

Apache-2.0 与 GPL-3.0 兼容（Apache-2.0 的专利条款可作为额外许可附加），因此依赖组合在许可上没有冲突。
## 红果短剧（hg_d 分支）

以下代码原样引入自 [OOIUa/hongguo-android](https://github.com/OOIUa/hongguo-android)
（commit `7b2d4547a788e5f9a9481da38fbdc5f0adbfd075`，GPL-3.0-only），保留原作者版权与 SPDX 声明：

| 路径 | 说明 |
|---|---|
| `app/src/main/java/com/hongguo/api/**` | 协议、签名、片源解析与媒体核心，未改动 |
| `app/src/main/java/com/hongguo/android/danmaku/*` | 弹幕拉取与绘制（不含上游的 Compose 外壳 DanmakuOverlay），未改动 |
| `app/src/main/java/com/hongguo/android/ProgressiveVideoDataSource.kt` | 只保留同名类，类体未改 |
| `app/src/main/assets/upstream.json` | 上游接口配置，未改动 |
| `app/src/main/java/com/hongguo/account/protocol/*` | 上游协议包（取「相关作品」即分季列表用，源自 tsukiyo-zero/hongguoTV），未改动；登录相关代码未被调用 |

上游自身的来源说明（hongguo-web MIT、jackotom/hongguo-drama GPL-3.0、hongguoTV GPL-3.0 等）
见上游 THIRD_PARTY_NOTICES.md；随附的许可文本放在 `docs/licenses/`。

ZYTV 侧的接入代码（`Hongguo.kt`、`DanmakuLayer.kt`、`com/hongguo/android/BuildConfig.kt` 兼容垫片）
以 GPL-3.0 授权。

新增运行时依赖：OkHttp 4.12.0（Apache-2.0）、AndroidX Core 1.13.1（Apache-2.0）、
desugar_jdk_libs 2.1.5（GPL-2.0 with Classpath Exception）。

## 夸克网盘接入（QuarkApi / QuarkLibrary / QuarkShares）

没有引入第三方代码。接口约定（drive-pc.quark.cn 的 /file/sort、/file/download、/share/sharepage/*、/task 等）
参考了 OpenList 的夸克驱动和 quark-auto-save（均为 AGPL-3.0）的公开实现，ZYTV 里的代码是按这些约定重新写的。
只访问当前登录账号自己的网盘，以及用户自己提供的分享链接；不对接任何第三方资源搜索站。
