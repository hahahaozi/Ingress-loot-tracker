# 本机工具链路径模板
#
# 用法：复制本文件为 scripts/local-env.ps1（已在 .gitignore，不会进版本库），按本机情况填写。
# 脚本会按「环境变量 > local-env.ps1 > 占位符」的顺序取值，所以也可以用
# JAVA_HOME / ANDROID_HOME 环境变量代替本文件。
#
# 提示：改完先跑 scripts\m0.ps1 check 确认四项都认到了。

$LocalJdkHome    = '<JDK 17 安装目录，如 C:\path\to\jdk-17>'
$LocalAndroidSdk = '<Android SDK 目录，如 C:\path\to\android-sdk>'
$LocalGradleBin  = '<gradle.bat 全路径，如 C:\path\to\gradle-8.13\bin\gradle.bat>'
$LocalAdb        = '<adb.exe 全路径，留空则从 Android SDK 的 platform-tools 找>'