# EXP2 相机 · 双重曝光

一台只做一件事的安卓相机：**分两次曝光，把两张画面叠成一张**。

[![最新版本](https://img.shields.io/github/v/release/allenhoophoto/EXP2-Camera?label=%E4%B8%8B%E8%BD%BD&color=black)](https://github.com/allenhoophoto/EXP2-Camera/releases/latest)
[![许可](https://img.shields.io/badge/license-Apache--2.0-blue)](LICENSE)

不想编译？直接下 [最新 APK](https://github.com/allenhoophoto/EXP2-Camera/releases/latest) 装到手机（debug 签名，自用/测试）。

拍完第一张后画面定格，你可以在同一场景里移动机位、换前景、找明暗关系，再拍第二张——两张自动配准、按混合模式和叠加强度合成为一张成片。走的是胶片多重曝光的思路，不是后期滤镜。

## 功能

**拍摄**
- 竖屏全屏取景，点按焦段：`0.6x` / `1x` / `2x` / `3x` / `6x`
- 顶部：闪光灯、网格、画幅比例（3:4 / 4:3 / 1:1 / 16:9 / 9:16）、EV 补偿
- 两段式快门：第一张拍底图 → 定格 → 第二张拍叠加层
- 第二张阶段自动锁定 AE/AWB，两张的曝光与白平衡保持一致
- 叠加层可单指拖动、双指缩放，取景器内实时预览合成结果

**合成**
- 11 种混合模式：加法、正片叠底、滤色、叠加、柔光、正常、强光、变亮、深色、颜色加深、平均
  - 「加法」= 第二张按 −1EV 折半后亮度累加（模拟胶片多次曝光的高光堆积）
  - 「平均」= 两张各占一半，安全稳妥的叠法
- 叠加强度 0–100% 连续可调（齿纹拨轮 + 刻度条）
- **自动配准**：梯度投影 + 一维归一化互相关，估出两张之间的整体平移量并补偿，手持拍也能对齐
- **亮度蒙版**：高光区域自动降低叠加比例，避免叠加后高光糊死——「暗衬亮」
- 预览与成片同一套公式，所见即所得

**管理与编辑**
- 拍摄记录保留最近 20 组（底图 / 叠加层 / 成片 + meta）
- 相册网格浏览、单张查看、双击放大、删除
- 蒙版编辑器：笔刷涂抹控制第二张可见区域
- 成片写入相册，并带上机身、镜头、ISO、快门、焦距、GPS 等 EXIF

## 技术栈

| 层 | 实现 |
|---|---|
| 相机 | Camera2（手动选物理镜头、AE/AWB 锁定、变焦请求） |
| 预览合成 | OpenGL ES 2.0 + 自定义 GLSL（Fragment Shader 内完成混合与蒙版） |
| 成片合成 | Kotlin CPU 管线（与 GLSL 同源公式，保证一致） |
| 配准 | 纯 Kotlin，梯度投影 + 1D NCC |
| UI | 原生 View + ViewBinding，无第三方 UI 库 |

- Kotlin，minSdk 24 / targetSdk 36，竖屏
- AGP 9.5.1 / Gradle 9.9.1 / JDK 17 语言级别

## 构建

```bash
git clone <本仓库地址>
cd DoubleExposureApp
./gradlew assembleDebug
# 产物：app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

需要 Android SDK Platform 36。`local.properties` 里的 `sdk.dir` 由 Android Studio 自动生成，不纳入版本管理。

## 目录结构

```
app/src/main/java/com/doubleexposure/
├── MainActivity.kt              取景 / 两段式快门 / 焦段 / 混合模式 / 保存
├── MaskEditorActivity.kt        蒙版笔刷编辑
├── ViewerActivity.kt            相册网格与单张查看
├── camera/Camera2Engine.kt      Camera2 封装：选镜、AE/AWB 锁定、变焦、重连看门狗
├── gl/CameraBlendRenderer.kt    GL 渲染、纹理上传、读帧
├── util/PhotoBlender.kt         成片合成：配准 → 摆层 → 条带 LUT 混合
├── util/MaskBlender.kt          编辑器蒙版合成
├── util/AutoAligner.kt          梯度投影 + 1D NCC 平移估计
├── util/WorkStore.kt            作品目录与 meta 读写
└── ui/                          变焦胶囊、程度拨轮、网格、缩放视图等自绘控件
app/src/main/res/raw/
├── camera_fragment_shader.glsl  取景实时合成（混合公式 + 亮度蒙版 + 锐化）
└── fragment_shader.glsl         离屏渲染用同一套公式
docs/CHANGELOG.md                版本记录（含每一版真机验证结论）
docs/TECHNICAL_NOTES.md          构建、装机、排障备忘
```

## 已知限制

- **6x 落在哪颗镜头由平台 HAL 决定。** 请求的是 6.0 变焦倍数，但部分机型（例如 OPPO Find X8 Ultra）在室内/弱光下会把请求判给 3x 长焦做数码裁切，而不是潜望。这属于厂商策略层，应用侧无法完全控制。
- 自动配准只处理**整体平移**（手持双曝 99% 的错位形态），不处理旋转与缩放。
- 合成仅支持两张；三张以上多重曝光尚未实现。
- 后期模块（光影 / 色彩 / 细节）目前是占位，只接入了「合成」一项真实功能。

## 隐私

- **不联网**：Manifest 里没有任何网络权限，不上传任何数据。
- 照片与作品目录全部存在应用私有目录和系统相册里。
- 申请定位权限的唯一用途：把 GPS 写进成片的 EXIF（与系统相机一致）。不授权也能正常拍摄，只是成片没有位置信息。

## 许可

Apache License 2.0，见 [LICENSE](LICENSE)。
