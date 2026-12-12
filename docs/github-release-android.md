# 在 GitHub 发布安卓版

## 1. 推送源码和版本标签

在 `D:\project\app\JC` 打开 PowerShell。将本地的安卓版发布提交和标签推送到现有 CleanCrop 仓库。按 Git 提示登录 GitHub。

```powershell
git push --atomic origin main refs/tags/净裁_v1.4.1
```

## 2. 填写 Release

打开 [CleanCrop 新建 Release 页面](https://github.com/kenaziuuu/CleanCrop/releases/new)，按下表填写。 [GitHub 官方发布指南](https://docs.github.com/en/repositories/releasing-projects-on-github/managing-releases-in-a-repository)

| 表单项 | 填法 |
| --- | --- |
| **Choose a tag** | 选已有的 `净裁_v1.4.1` |
| **Previous tag** | 如果显示此项，选 `净裁_v1.2.1` |
| **Release title** | `净裁CleanCrop v1.4.1 · Android` |
| **Describe this release** | 粘贴 [发布正文](releases/android-v1.4.1.md) 的全文 |
| **Attach binaries** | 上传项目「发布」目录里的 `Jingcai-1.4.1-android.apk` 和 `SHA256SUMS.txt` |
| **This is a pre-release** | 保持未勾选 |
| **Set as the latest release** | 如果显示此项，勾选 |

可以先点 **Save draft** 检查两个附件都已上传，再点 **Publish release**。发布页面的 **Assets** 会提供 APK 下载。

## 3. 后续版本

更新 `app/build.gradle` 里的 `versionName` 和 `versionCode` 后，用 JDK 17 运行 `scripts/build-android-release.ps1`。例如在当前电脑上运行以下命令。

```powershell
.\scripts\build-android-release.ps1 -JavaHome 'D:\jdk\jdk17'
```

签名文件位于本机 `%LOCALAPPDATA%\Jingcai\android-signing`。为之后发布保留 `jingcai-android.p12`、`android-signing-lineage.bin` 和对应密码。密码的本机 DPAPI 文件绑定当前 Windows 用户。将来换电脑时可用原签名文件和密码，向脚本传入 `-SigningDirectory` 和安全字符串 `-SigningPassword`。

发布页的附件只上传 APK 和校验清单。签名私钥和密码留在本机。
