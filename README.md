# 双重曝光相机 (Double Exposure)

一款用「两张画面叠加」拍出胶片感双重曝光的安卓 App。

- 相机：Jetpack CameraX 实时取景 + 拍照
- 合成：OpenGL ES 2.0（Fragment Shader 实时混合，60fps 预览）
- 混合模式：滤色（胶片）/ 正常 / 正片叠底 / 柔光 / 叠加
- 叠加强度 0-100% 实时调节
- 叠加层支持单指拖动、双指缩放（1x-5x）
- 保存：OpenGL 读帧输出 JPG 到 Pictures/DoubleExposure，并刷新进系统相册

## 使用流程
1. 「拍第一张」拍底图
2. 「拍第二张」拍叠加画面（也可以点「相册选图」选一张）
3. 自动进入合成预览：拖滑块调强度，Spinner 换混合模式，手指拖动/双指缩放叠加层
4. 「保存」写入相册；「预览/拍摄」来回切换；「复位」还原叠加层位置

## 工程结构
```
app/src/main/java/com/doubleexposure/
├── MainActivity.kt                 界面 / 相机 / 手势 / 保存
├── gl/DoubleExposureRenderer.kt    GL 渲染、纹理上传、读帧
├── gl/GlUtil.kt                    着色器编译
├── util/ImageLoader.kt             图片解码（降采样 + EXIF 摆正）
└── util/ImageSaver.kt              保存到相册（Q+ / 旧版本分支）
app/src/main/res/raw/
├── vertex_shader.glsl
└── fragment_shader.glsl            5 种混合模式的算法都在这里
```

## 编译运行
1. Android Studio 打开本目录（`~/AndroidStudioProjects/DoubleExposureApp`）
2. 首次打开会提示安装 Android SDK Platform 36 —— 点同意让它下载
3. 连接手机（打开 USB 调试）或建一个模拟器（模拟器需要 Camera 支持才看得到取景）
4. 点 Run ▶

最低版本 Android 7.0（API 24），目标版本 API 36。

## 想继续加的功能
- 前后摄像头切换
- 保存时带上 EXIF / 水印
- 三张以上多重曝光
- 叠加层边框提示（拖动时高亮）
