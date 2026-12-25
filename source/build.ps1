param([switch]$Debug, [switch]$Test)
# 打包 ZCode 手机版。
#   直接运行      = 正式版（ZCode.apk）
#   -Debug        = 调试版（build\ZCode-debug.apk）：多一个 android:debuggable，
#                   连着 adb 能用 Chrome 开发者工具看网页内部。装到手机上诊断用。
#   -Test         = 模拟器测试版（build\ZCode-test.apk）：调试版的基础上再允许明文 HTTP，
#                   这样能加载电脑上的测试网页。只给模拟器冒烟测试用，不装到手机上。
$ErrorActionPreference = 'Stop'

# 工具链放在 LocalAppData 下（JDK + Android build-tools + android.jar），项目目录里只放源码
$root = "$env:LOCALAPPDATA\ZCodeApkBuild"
$proj = 'C:\Users\wang0\Doubao\chats\2026-12-05\new-chat-9\zcode-app'
$build = "$proj\build"
$log = "$build\build.log"
function Log($m) { "$(Get-Date -Format 'HH:mm:ss')  $m" | Tee-Object -FilePath $log -Append | Out-Host }

# 跑一个外部工具：输出照常记进日志，返回它的退出码。
# 不直接用 2>&1 接管道 —— PowerShell 会把工具写在 stderr 上的普通提示（比如 javac 的"注:"）
# 当成错误，在 Stop 模式下直接把脚本掐断。
function Run($exe, [string[]]$argv) {
  $old = $ErrorActionPreference
  $ErrorActionPreference = 'Continue'
  try {
    $out = & $exe @argv 2>&1 | ForEach-Object { "$_" }
    $code = $LASTEXITCODE
  } finally { $ErrorActionPreference = $old }
  foreach ($line in $out) { Log $line | Out-Host }
  return $code
}

$JDK = (Get-ChildItem "$root\jdk17" -Directory | Select-Object -First 1).FullName
$BT = "$root\build-tools-34\android-14"
$AJ = "$root\platform-34\android-34\android.jar"
$env:JAVA_HOME = $JDK
$env:PATH = "$JDK\bin;$BT;$env:PATH"

Log "==== 开始打包（$(if ($Test) {'模拟器测试版'} elseif ($Debug) {'调试版'} else {'正式版'})）===="
Log "JDK=$JDK"
foreach ($f in @("$JDK\bin\javac.exe","$JDK\bin\keytool.exe","$BT\aapt2.exe","$BT\d8.bat","$BT\apksigner.bat","$BT\zipalign.exe",$AJ)) {
  if (-not (Test-Path $f)) { Log "缺失: $f"; exit 1 }
}
Log "工具齐全"

# 上次的中间产物清掉，免得新旧混在一起
foreach ($d in @("$build\gen","$build\classes","$build\dex")) {
  if (Test-Path $d) { Remove-Item $d -Recurse -Force }
}

# ---- 清单 ----
$manifest = "$proj\AndroidManifest.xml"
if ($Debug -or $Test) {
  $tag = if ($Test) { 'test' } else { 'debug' }
  $manifest = "$build\AndroidManifest.$tag.xml"
  $text = [IO.File]::ReadAllText("$proj\AndroidManifest.xml", [Text.Encoding]::UTF8)
  $text = $text.Replace('<application', '<application android:debuggable="true"')
  if ($Test) { $text = $text.Replace('android:usesCleartextTraffic="false"', 'android:usesCleartextTraffic="true"') }
  [IO.File]::WriteAllText($manifest, $text, (New-Object Text.UTF8Encoding($false)))
  Log "使用 $tag 版清单"
}

# ---- 签名钥匙（以后升级必须用同一把，别删）----
$ks = "$proj\zcode-app.keystore"
$pwFile = "$proj\签名钥匙-密码.txt"
if (-not (Test-Path $ks)) {
  $pw = -join ((48..57) + (97..122) | Get-Random -Count 20 | ForEach-Object { [char]$_ })
  & "$JDK\bin\keytool.exe" -genkeypair -keystore $ks -alias zcode -keyalg RSA -keysize 2048 `
    -validity 10950 -storepass $pw -keypass $pw `
    -dname "CN=ZCode Remote, OU=Personal, O=cc0298, L=Zhoukou, ST=Henan, C=CN" 2>&1 | Out-Null
  "钥匙文件: zcode-app.keystore`r`n密码: $pw`r`n`r`n以后给这个 App 升级必须用这把钥匙，删了就装不上新版（只能卸载重装，登录会掉）。" |
    Set-Content -LiteralPath $pwFile -Encoding UTF8
  Log "已生成签名钥匙"
} else {
  $pw = ((Get-Content -LiteralPath $pwFile -Raw -Encoding UTF8) -split "`n" | Where-Object { $_ -match '^密码:' }) -replace '^密码:\s*',''
  $pw = $pw.Trim()
  Log "沿用已有签名钥匙"
}

# ---- 1. 编译资源 ----
Log "aapt2 compile"
if (Test-Path "$build\res.zip") { Remove-Item "$build\res.zip" -Force }
if ((Run "$BT\aapt2.exe" @('compile','--dir',"$proj\res",'-o',"$build\res.zip")) -ne 0) { Log "资源编译失败"; exit 1 }

# ---- 2. 链接资源 + 生成 R.java ----
Log "aapt2 link"
New-Item -ItemType Directory -Force -Path "$build\gen" | Out-Null
if ((Run "$BT\aapt2.exe" @('link','-o',"$build\base.apk",'-I',$AJ,'--manifest',$manifest,
    '-R',"$build\res.zip",'--java',"$build\gen",'--auto-add-overlay',
    '--min-sdk-version','24','--target-sdk-version','34')) -ne 0) { Log "资源链接失败"; exit 1 }

# ---- 3. 编译 Java ----
Log "javac"
New-Item -ItemType Directory -Force -Path "$build\classes" | Out-Null
$javaFiles = @()
$javaFiles += (Get-ChildItem "$proj\src" -Recurse -Filter '*.java').FullName
$javaFiles += (Get-ChildItem "$build\gen" -Recurse -Filter '*.java').FullName
Log "源文件 $($javaFiles.Count) 个"
if ((Run "$JDK\bin\javac.exe" (@('-source','1.8','-target','1.8','-bootclasspath',$AJ,'-encoding','UTF-8',
    '-d',"$build\classes",'-nowarn','-Xlint:none') + $javaFiles)) -ne 0) { Log "Java 编译失败"; exit 1 }

# ---- 4. 转 dex ----
Log "d8"
New-Item -ItemType Directory -Force -Path "$build\dex" | Out-Null
$classFiles = @(Get-ChildItem "$build\classes" -Recurse -Filter '*.class' | ForEach-Object { $_.FullName })
Log "class $($classFiles.Count) 个"
if ((Run "$BT\d8.bat" (@('--release','--lib',$AJ,'--min-api','24','--output',"$build\dex") + $classFiles)) -ne 0) { Log "dex 失败"; exit 1 }
if (-not (Test-Path "$build\dex\classes.dex")) { Log "没生成 classes.dex"; exit 1 }

# ---- 5. 把 dex 塞进 apk ----
Log "打包 dex"
$unalign = "$build\unaligned.apk"
Copy-Item "$build\base.apk" $unalign -Force
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [IO.Compression.ZipFile]::Open($unalign, 'Update')
$old = $zip.GetEntry('classes.dex')
if ($old) { $old.Delete() }
[IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, "$build\dex\classes.dex", 'classes.dex') | Out-Null
$zip.Dispose()

# ---- 6. 对齐 ----
Log "zipalign"
$aligned = "$build\aligned.apk"
if (Test-Path $aligned) { Remove-Item $aligned -Force }
if ((Run "$BT\zipalign.exe" @('-f','-p','4',$unalign,$aligned)) -ne 0) { Log "对齐失败"; exit 1 }

# ---- 7. 签名（几个版本都用同一把钥匙，所以可以直接覆盖安装、登录不丢）----
Log "apksigner sign"
$out = if ($Test) { "$build\ZCode-test.apk" } elseif ($Debug) { "$build\ZCode-debug.apk" } else { "$proj\ZCode.apk" }
if (Test-Path $out) { Remove-Item $out -Force }
if ((Run "$BT\apksigner.bat" @('sign','--ks',$ks,'--ks-key-alias','zcode','--ks-pass',"pass:$pw",'--key-pass',"pass:$pw",
    '--v1-signing-enabled','true','--v2-signing-enabled','true','--v3-signing-enabled','true',
    '--out',$out,$aligned)) -ne 0) { Log "签名失败"; exit 1 }

# ---- 8. 验签 ----
Log "verify"
Run "$BT\apksigner.bat" @('verify','--print-certs',$out) | Out-Null
Log "APK 大小 $([math]::Round((Get-Item $out).Length/1KB,1)) KB"
Log "完成: $out"
