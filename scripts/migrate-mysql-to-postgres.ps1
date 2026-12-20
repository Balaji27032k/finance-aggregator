# One-off migration of the finance database from Aiven MySQL to Aiven PostgreSQL.
# Run from the repository root with the VPN off:
#   powershell -ExecutionPolicy Bypass -File scripts\migrate-mysql-to-postgres.ps1
# Modes: check (connect and count rows), migrate (default: create tables, copy, verify), verify (compare rows).
param(
    [ValidateSet('check', 'migrate', 'verify')][string]$Mode = 'migrate',
    [string]$CredsFile = 'db',
    [string]$CaPem = 'secrets\aiven-ca.pem'
)
$ErrorActionPreference = 'Stop'
$root = (Resolve-Path "$PSScriptRoot\..").Path
Set-Location $root

# Credentials come from the git-ignored creds file and live only in this process's environment.
$text = Get-Content (Join-Path $root $CredsFile) -Raw
$uri = '([^:/\s]+):([^@\s]+)@([^:/\s]+):(\d+)/([^?\s]+)'
$pg = [regex]::Match($text, "postgres(?:ql)?://$uri")
$my = [regex]::Match($text, "mysql://$uri")
if (-not $pg.Success -or -not $my.Success) { throw "Could not find both a postgres:// and a mysql:// URI in $CredsFile" }
$env:PG_USER = $pg.Groups[1].Value; $env:PG_PASSWORD = $pg.Groups[2].Value; $env:PG_HOST = $pg.Groups[3].Value
$env:PG_PORT = $pg.Groups[4].Value; $env:PG_DB = $pg.Groups[5].Value
$env:MYSQL_USER = $my.Groups[1].Value; $env:MYSQL_PASSWORD = $my.Groups[2].Value; $env:MYSQL_HOST = $my.Groups[3].Value
$env:MYSQL_PORT = $my.Groups[4].Value; $env:MYSQL_DB = $my.Groups[5].Value
$env:CA_PEM = (Resolve-Path (Join-Path $root $CaPem)).Path
$env:MIGRATIONS_DIR = Join-Path $root 'backend\src\main\resources\db\migration'

$m2 = Join-Path $env:USERPROFILE '.m2\repository'
$mvn = Get-ChildItem (Join-Path $env:USERPROFILE '.m2\wrapper\dists') -Recurse -Filter mvn.cmd -ErrorAction SilentlyContinue |
    Select-Object -First 1 -ExpandProperty FullName
if (-not $mvn) { $mvn = (Get-Command mvn -ErrorAction SilentlyContinue).Source }
if (-not $mvn) { $mvn = Join-Path $root 'backend\mvnw.cmd' }

# Classpath = the backend's own dependencies (Flyway + PostgreSQL driver) plus the MySQL driver.
$mysqlVersion = '9.4.0'
$cpFile = Join-Path $env:TEMP 'finance-migration-cp.txt'
Write-Host 'Resolving libraries with Maven ...'
& $mvn -B -q -f (Join-Path $root 'backend\pom.xml') dependency:build-classpath "-Dmdep.outputFile=$cpFile"
if ($LASTEXITCODE -ne 0) { throw 'Maven could not resolve the backend dependencies' }
& $mvn -B -q dependency:get "-Dartifact=com.mysql:mysql-connector-j:$mysqlVersion"
if ($LASTEXITCODE -ne 0) { throw 'Maven could not download the MySQL driver' }
$mysqlJar = Join-Path $m2 "com\mysql\mysql-connector-j\$mysqlVersion\mysql-connector-j-$mysqlVersion.jar"
$classpath = (Get-Content $cpFile -Raw).Trim() + ';' + $mysqlJar

try {
    java "-Duser.timezone=UTC" -cp $classpath (Join-Path $root 'scripts\MigrateMysqlToPostgres.java') $Mode
    if ($LASTEXITCODE -ne 0) { throw "Migration tool exited with code $LASTEXITCODE" }
} finally {
    Remove-Item $cpFile -ErrorAction SilentlyContinue
    'PG_USER', 'PG_PASSWORD', 'MYSQL_USER', 'MYSQL_PASSWORD' | ForEach-Object { Remove-Item "Env:$_" -ErrorAction SilentlyContinue }
}
