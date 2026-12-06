# بينزّل gradle-wrapper.jar الرسمي لـ Gradle 8.7 وبيتحقق من SHA-256 المنشور على gradle.org
$ErrorActionPreference = "Stop"
$version = "8.7"
$dest = Join-Path $PSScriptRoot "gradle\wrapper\gradle-wrapper.jar"
$jarUrl = "https://raw.githubusercontent.com/gradle/gradle/v$version.0/gradle/wrapper/gradle-wrapper.jar"
$shaUrl = "https://services.gradle.org/distributions/gradle-$version-wrapper.jar.sha256"

Write-Host "Downloading checksum: $shaUrl"
$expected = (Invoke-WebRequest -UseBasicParsing $shaUrl).Content.Trim().ToLower()
$tmp = "$dest.download"
Write-Host "Downloading wrapper: $jarUrl"
Invoke-WebRequest -UseBasicParsing $jarUrl -OutFile $tmp
$actual = (Get-FileHash $tmp -Algorithm SHA256).Hash.ToLower()
if ($actual -ne $expected) {
    Remove-Item $tmp
    throw "Checksum mismatch! expected $expected got $actual"
}
Move-Item -Force $tmp $dest
Write-Host "OK: gradle-wrapper.jar verified ($actual)"
