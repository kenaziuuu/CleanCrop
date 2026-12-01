# 在 GitHub 发布安卓版

## 1. 上传源码

在 GitHub 点 **New repository**，仓库名可填 **Jingcai**。如果希望任何人都能下载安装包，选择 **Public**。创建空仓库，保留现有项目中的 README 和 `.gitignore`。 [GitHub 官方上传指南](https://docs.github.com/en/migrations/importing-source-code/using-the-command-line-to-import-source-code/adding-locally-hosted-code-to-github?platform=windows)

在 `D:\project\app\JC` 打开 PowerShell。把示例里的 `你的用户名` 换成自己的 GitHub 用户名，再运行以下命令。按 Git 提示登录 GitHub。

```powershell
git remote add origin https://github.com/你的用户名/Jingcai.git
git push -u origin main
```

## 2. 填写 Release

在仓库打开 **Releases → Draft a new release**。按下面的值填写。 [GitHub 官方发布指南](https://docs.github.com/en/repositories/releasing-projects-on-github/managing-releases-in-a-repository)

| 表单项 | 填法 |
| --- | --- |
| **Choose a tag** | 输入 `v1.2.1`，点 **Create new tag** |
| **Target** | 选 `main` |
| **Release title** | `净裁 v1.2.1 · Android` |
| **Describe this release** | 粘贴 [发布正文](releases/android-v1.2.1.md) 的全文 |
| **Attach binaries** | 上传项目「发布」目录里的 `Jingcai-1.2.1-android.apk` 和 `SHA256SUMS.txt` |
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
