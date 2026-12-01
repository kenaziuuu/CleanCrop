# 净裁 Jingcai

净裁从手机截图中找出目标图片的边缘，支持逐张确认、局部放大重识别和批量导出 PNG。裁剪和编码在设备上执行。

## Android

适用于 Android 10 及以上。到仓库的 **Releases** 页面下载 `Jingcai-版本号-android.apk` 并在手机上安装。

- 在应用内图库按住圆圈滑选，最多选择 99 张。点右下角放大图标可左右浏览，左栏支持拖动排序。
- 在「检查裁剪」中拖边框或按像素微调。目标很小时，点「局部重识别」，粗框目标后点「放大并识别」。
- 可逐张确认或使用「全部确认」。导出时可保存到「相册 › 净裁」或预设的其他文件夹。

源码在 `app`。使用 JDK 17 和 Android SDK 35，从仓库根目录运行 `gradlew.bat :app:assembleDebug` 可构建调试包，输出位于 `app/build/outputs/apk/debug`。

## iOS

`ios/Jingcai.xcodeproj` 是 SwiftUI 工程，面向 iOS 17 及以上的 iPhone。应用内图库使用 iOS 的照片访问权限，也提供系统选图入口。

在 Mac 上打开 Xcode 工程，选择 **Jingcai** 和一个 iPhone 模拟器，按 **Run**。若要安装到自己连接的 iPhone，在目标的 **Signing & Capabilities** 选择自己的 Team，并使用可注册的 Bundle Identifier。 [Apple 的运行与签名说明](https://developer.apple.com/documentation/xcode/running-your-app-on-simulated-or-physical-devices)

iOS 的默认保存位置是「文件 › 在我的 iPhone › 净裁 › 净裁」。也可通过文件夹选择器保存到其他目录，或在「裁剪成果」中分享 PNG。iOS 目前交付为 Xcode 工程。上传代码后，可以在 GitHub Actions 手动运行 **Build iOS Simulator** 检查构建。

## 版本与发布

- [更新日志](CHANGELOG.md)
- [Android GitHub 发布步骤](docs/github-release-android.md)
- [Android v1.2.1 发布正文](docs/releases/android-v1.2.1.md)
