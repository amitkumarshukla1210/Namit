# Downloads Apache Maven once into %USERPROFILE%\.m2\dtc-maven and checks its SHA-512.
$ErrorActionPreference = 'Stop'
$v = '3.9.11'
$url = "https://repo.maven.apache.org/maven2/org/apache/maven/apache-maven/$v/apache-maven-$v-bin.zip"
$dir = Join-Path $env:USERPROFILE '.m2\dtc-maven'
New-Item -ItemType Directory -Force $dir | Out-Null
$zip = Join-Path $dir 'maven.zip'
$sum = Join-Path $dir 'maven.zip.sha512'
[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
$ProgressPreference = 'SilentlyContinue'
Invoke-WebRequest $url -OutFile $zip -UseBasicParsing
Invoke-WebRequest ($url + '.sha512') -OutFile $sum -UseBasicParsing
$want = ((Get-Content $sum -Raw).Trim() -split '\s+')[0].ToLower()
$got = (Get-FileHash $zip -Algorithm SHA512).Hash.ToLower()
if ($want -ne $got) { throw "Maven download is damaged (checksum mismatch). Please run build.cmd again." }
Expand-Archive $zip $dir -Force
Remove-Item $zip, $sum
Write-Host "Maven $v ready."
