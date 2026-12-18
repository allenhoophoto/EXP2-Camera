# EXP2相机 技术备忘（升级前必读）

## 一、构建与装机

```bash
cd /Users/hdx/AndroidStudioProjects/DoubleExposureApp
JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home" ./gradlew assembleDebug
export PATH="$HOME/Library/Android/sdk/platform-tools:$PATH"   # 必须，否则 adb: command not found
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am start -S -n com.doubleexposure/.MainActivity
# 确认前台：
adb shell dumpsys activity activities | grep -m1 topResumedActivity
```

- Gradle 前台命令约 15s 会自动转后台，长任务用 `run_in_background: true` + `TaskOutput`。
- AGP 9.5.1 内置 Kotlin，**禁止** `apply org.jetbrains.kotlin.android`。
- 交付前：`cp app-debug.apk "app/build/outputs/apk/debug/EXP2-1.0.apk"`。

## 二、调试手段（第三方 App 的 Log.d 不落 logcat）

一律写文件再读：

```bash
adb shell "run-as com.doubleexposure cat files/engine.txt"
adb shell "run-as com.doubleexposure rm -f files/engine.txt"   # 注意要整体加引号，sh -c 会被吃掉参数
```

现存调试文件：`engine.txt`（已加 128KB 上限，超限自动清空）、`timing.txt`（拍摄各阶段耗时）。

## 三、核心架构

| 组件 | 职责 |
|---|---|
| `MainActivity` | UI、快门状态机、镜头切换、混合模式与叠加程度、变焦、对焦 |
| `camera/Camera2Engine.kt` | Camera2 封装：open/close、switchLens、captureJpeg、zoom/EV/torch/focus |
| `gl/CameraBlendRenderer.kt` | GLSurfaceView 渲染：相机纹理 + 叠加纹理 + 混合模式着色器、截图 `requestCapture` |
| `PhotoBlender.kt` | 分条带（stripRows=64）像素混合，控制峰值内存 |
| `res/raw/camera_fragment_shader.glsl` | `uTexCamera/uTexOverlay/uHasOverlay/uAlpha/uBlendMode/uTexel/uZoom/uBlur/uOffset`，函数 `sharpen()`、`blurSample()`、`blendColor()` |
| `res/raw/camera_vertex_shader.glsl` | 含 `uFlipV` |

### 关键字段
`flipping`（切换闸门，首帧到达即解除）、`flipAnim`、`stage`（STAGE_FIRST/SECOND）、`shotQueue`、`shotRunning`、`shotToken`、`cameraReady`、`isFrontCamera`。

### Camera2Engine 关键点
- `switchLens`：**严格串行** close → open；异步并发关闭会导致卡死（已验证，勿回退）。
- `closeInternal`：先把 `session/device/jpegReader/request` 置空再 close。
- `openInternal`：4:3 预览尺寸优先、`maxJpeg` 取最大 JPEG 尺寸、1.5s 看门狗（`openGen` 代际号 + 最多 5 次重连；会话成功后重置计数）。
- `onDisconnected / onError` 都有 `cam !== device` 守卫，避免关旧相机时误触发重连。
- 相机错误由引擎与 `MainActivity` 两层最多各恢复 5 次；看门狗耗尽后会回调错误交给外层恢复，不再静默停在黑屏。
- 重开后会按字段重新下发 zoom / EV / torch。

## 四、已知事实与坑

1. **取景尺寸**：必须 4:3（1920×1440），否则画面发虚/窄条。
2. **成片尺寸**：3072×4096，JPEG 质量 95，保留 EXIF + GPS。
3. **自拍方向**：前置需 `(sensorOrientation+180)%360` + `flipVertical` + 解码 `postRotate 270`；后置 `90`。
4. **切镜头耗时**：物理下限约 0.15–0.2s（必须关旧开新）。
5. **残影**：切镜头后新纹理未出帧时，`onDrawFrame` 直接 return 黑屏，绝不贴旧纹理。
6. **黑屏 vs 残影排查**：先分清①手机反面扣桌面后摄被遮（成片亮度 ~3、~550KB）②截图落在系统相册页 ③相机启动前 1~2 秒未出帧。
7. **预览/成片一致性验证法**：取景截图与成片做 4 种旋转/镜像组合，取最小差异。
8. **iOS 参考图 UI**：三分线 + 顶部功能图标 + 底部大白圆快门 + 变焦胶囊，界面保持不变。

## 五、验证脚本思路（截图指标）

```bash
adb shell input tap 928 2171        # 切换镜头按钮
for i in 1 2 3 4 5; do sleep 0.07; adb exec-out screencap -p > /tmp/f$i.png; done
```

裁剪取景区 `[0,410][1080,1850]`，用 PIL 算：
- `mean`：黑屏 1–2；正常实时画面 60–130。
- `FIND_EDGES` 边缘均值：清晰帧 ~7–16，模糊帧明显下降。

## 六、坐标表（1080×2376）

| 控件 | 坐标 |
|---|---|
| 快门 | (540, 2172) |
| 镜头切换 | 中心约 (928, 2171) |
| 相册 | 左下方圆形 |
| 取景区 | [0,410][1080,1850] |
| 变焦 chips | x = 336/416/496/576/656，y = 1757 |
| 顶栏图标 | y ≈ 190（闪光灯 x≈57 / 网格 x≈270 / 比例 x≈540 / EV x≈1023） |

## 七、升级时的注意事项

- 改着色器 uniform 时，记得同步两处绘制（约 449 行与 537 行附近的 `glUniform` 调用）。
- 改 `flipCamera` 时不要移除 `flipping` 闸门，否则会连点重复开相机。
- 不要在同一次切换里并发 `close` 与 `open`。
- 每次 release 前跑一遍：10 次快速切换 + 连拍 2 张 + 冷启动，确认无黑屏、无崩溃、`engine.txt` 无异常。
