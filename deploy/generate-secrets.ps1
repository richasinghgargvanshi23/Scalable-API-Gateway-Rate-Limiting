<#
.SYNOPSIS
    Creates the secret files for deploy/compose.yml (Phase 11).

.DESCRIPTION
    Writes one file per secret into a folder OUTSIDE the repository and outside OneDrive, by default
    %USERPROFILE%\.apigw-secrets. The script refuses a folder inside the repository or inside any OneDrive folder
    (cloud-synced files would leave this machine). Values come from the operating system's cryptographic random
    generator; no value is ever printed. Files are written as UTF-8 without a BOM and without a trailing newline.
    The folder and every file are restricted to the current Windows user (inheritance removed), so other local
    accounts cannot read them; Docker Desktop, running as this user, still can.

    deploy/compose.yml finds the folder through APIGW_SECRETS_DIR in deploy/.env (git-ignored). The script writes
    that line (a path, not a secret): it creates deploy/.env from .env.example if needed, adds the line if it is
    missing, and refuses to change a different existing value.

    Existing files are kept, so running the script again is safe. To rotate a value, delete its file first and
    restart the stack; note that the PostgreSQL role passwords are set only when the database volume is first
    created (see deploy/postgres/01-roles.sh), so changing them later also needs ALTER ROLE or a new volume.

    Files:
      POSTGRES_PASSWORD          PostgreSQL superuser (used only inside the postgres container)
      ADMIN_DB_PASSWORD          role apigw_admin (admin-service, db-grants job)
      GATEWAY_DB_PASSWORD        role apigw_gateway (gateways)
      REDIS_PASSWORD             Redis default user (admin-service, gateways)
      redis_users.acl            Redis ACL file: the SHA-256 hash of REDIS_PASSWORD and the permitted commands
      API_KEY_PEPPER             API-key HMAC pepper: standard Base64 of 32 random bytes
      ADMIN_JWT_SECRET           admin JWT HMAC key: standard Base64 of 32 random bytes
      ADMIN_MANAGEMENT_TOKEN     admin management-port token: Base64 of 32 random bytes
      GATEWAY_MANAGEMENT_TOKEN   gateway management-port token: Base64 of 32 random bytes
      BOOTSTRAP_ADMIN_USERNAME   first administrator's user name (-BootstrapUsername, default "admin")
      BOOTSTRAP_ADMIN_PASSWORD   first administrator's password: 32 random URL-safe characters

.EXAMPLE
    .\deploy\generate-secrets.ps1
.EXAMPLE
    .\deploy\generate-secrets.ps1 -SecretsDirectory D:\apigw-secrets
#>
[CmdletBinding()]
param(
    [string] $SecretsDirectory = (Join-Path $env:USERPROFILE '.apigw-secrets'),
    [ValidatePattern('^[a-z0-9._-]{3,50}$')]
    [string] $BootstrapUsername = 'admin'
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

# Commands the applications send to Redis, including those inside their Lua scripts; everything else is refused.
# Keys and Pub/Sub channels are limited to the apigw: prefix the applications use.
$RedisCommands = @(
    'auth', 'hello', 'ping', 'client|setinfo', 'client|setname', 'info',
    'get', 'incr', 'del', 'pexpire', 'pttl', 'hmget', 'hset', 'time',
    'eval', 'evalsha', 'publish', 'subscribe', 'unsubscribe'
)

$Utf8NoBom = New-Object System.Text.UTF8Encoding($false)
$CurrentUser = [System.Security.Principal.WindowsIdentity]::GetCurrent().User

function New-RandomBytes([int] $Count) {
    $bytes = New-Object byte[] $Count
    $generator = [System.Security.Cryptography.RandomNumberGenerator]::Create()
    try { $generator.GetBytes($bytes) } finally { $generator.Dispose() }
    return ,$bytes
}

function ConvertTo-Base64Url([byte[]] $Bytes) {
    return [Convert]::ToBase64String($Bytes).TrimEnd('=').Replace('+', '-').Replace('/', '_')
}

function Set-OwnerOnlyAccess([string] $Path) {
    $isDirectory = Test-Path -LiteralPath $Path -PathType Container
    $acl = if ($isDirectory) { New-Object System.Security.AccessControl.DirectorySecurity }
           else { New-Object System.Security.AccessControl.FileSecurity }
    $acl.SetAccessRuleProtection($true, $false)
    $inheritance = if ($isDirectory) { 'ContainerInherit, ObjectInherit' } else { 'None' }
    $rule = New-Object System.Security.AccessControl.FileSystemAccessRule(
        $CurrentUser, 'FullControl', $inheritance, 'None', 'Allow')
    $acl.AddAccessRule($rule)
    $acl.SetOwner($CurrentUser)
    # SetAccessControl writes only the owner and the access list (Set-Acl would also try the audit list, which
    # needs a privilege ordinary users do not hold).
    (Get-Item -LiteralPath $Path -Force).SetAccessControl($acl)
}

function Write-SecretFile([string] $Name, [string] $Value) {
    $path = Join-Path $SecretsDirectory $Name
    [System.IO.File]::WriteAllText($path, $Value, $Utf8NoBom)
    Set-OwnerOnlyAccess $path
}

# ----- Where the secrets may live -----

function Get-NormalizedPath([string] $Path) {
    return [System.IO.Path]::GetFullPath($Path).TrimEnd('\') + '\'
}

function Get-OneDriveRoots {
    $roots = @($env:OneDrive, $env:OneDriveConsumer, $env:OneDriveCommercial)
    $accounts = 'HKCU:\Software\Microsoft\OneDrive\Accounts'
    if (Test-Path $accounts) {
        foreach ($account in Get-ChildItem $accounts) {
            $folder = (Get-ItemProperty $account.PSPath -ErrorAction SilentlyContinue).PSObject.Properties['UserFolder']
            if ($folder) { $roots += $folder.Value }
            $mounts = Join-Path $account.PSPath 'ScopeIdToMountPointPathCache'
            if (Test-Path $mounts) {
                $roots += (Get-ItemProperty $mounts).PSObject.Properties |
                    Where-Object { $_.Name -notlike 'PS*' } | ForEach-Object { $_.Value }
            }
        }
    }
    return $roots | Where-Object { $_ } | ForEach-Object { Get-NormalizedPath $_ } | Sort-Object -Unique
}

$RepositoryRoot = Get-NormalizedPath (Join-Path $PSScriptRoot '..')
$SecretsDirectory = [System.IO.Path]::GetFullPath($SecretsDirectory).TrimEnd('\')
$target = Get-NormalizedPath $SecretsDirectory
if ($target.StartsWith($RepositoryRoot, [StringComparison]::OrdinalIgnoreCase)) {
    throw "Refusing $SecretsDirectory : it is inside the repository ($RepositoryRoot). Choose a folder outside it."
}
foreach ($root in Get-OneDriveRoots) {
    if ($target.StartsWith($root, [StringComparison]::OrdinalIgnoreCase)) {
        throw "Refusing $SecretsDirectory : it is inside the OneDrive folder $root, which is synced to the cloud."
    }
}

if (-not (Test-Path -LiteralPath $SecretsDirectory)) {
    New-Item -ItemType Directory -Path $SecretsDirectory | Out-Null
}
# Cloud placeholders (OneDrive "Files On-Demand") carry these attributes; a plain local folder has none of them.
$cloudAttributes = 0x00400000 -bor 0x00080000 -bor 0x00100000 -bor 0x00000400  # recall, pinned, unpinned, reparse
if (([int](Get-Item -LiteralPath $SecretsDirectory -Force).Attributes) -band $cloudAttributes) {
    throw "Refusing $SecretsDirectory : it is a reparse point or a cloud-synced folder."
}
Set-OwnerOnlyAccess $SecretsDirectory

$generators = [ordered]@{
    POSTGRES_PASSWORD        = { ConvertTo-Base64Url (New-RandomBytes 32) }
    ADMIN_DB_PASSWORD        = { ConvertTo-Base64Url (New-RandomBytes 32) }
    GATEWAY_DB_PASSWORD      = { ConvertTo-Base64Url (New-RandomBytes 32) }
    REDIS_PASSWORD           = { ConvertTo-Base64Url (New-RandomBytes 32) }
    API_KEY_PEPPER           = { [Convert]::ToBase64String((New-RandomBytes 32)) }
    ADMIN_JWT_SECRET         = { [Convert]::ToBase64String((New-RandomBytes 32)) }
    ADMIN_MANAGEMENT_TOKEN   = { [Convert]::ToBase64String((New-RandomBytes 32)) }
    GATEWAY_MANAGEMENT_TOKEN = { [Convert]::ToBase64String((New-RandomBytes 32)) }
    BOOTSTRAP_ADMIN_USERNAME = { $BootstrapUsername }
    BOOTSTRAP_ADMIN_PASSWORD = { ConvertTo-Base64Url (New-RandomBytes 24) }
}

$created = @()
foreach ($name in $generators.Keys) {
    $path = Join-Path $SecretsDirectory $name
    if (Test-Path -LiteralPath $path -PathType Leaf) {
        Set-OwnerOnlyAccess $path
        Write-Host "kept     $name"
        continue
    }
    if (Test-Path -LiteralPath $path) {
        # Docker creates an empty directory when a secret file is missing at "docker compose up".
        throw "$path exists but is not a file; remove it and run this script again"
    }
    Write-SecretFile $name (& $generators[$name])
    $created += $name
    Write-Host "created  $name"
}

# The ACL file always follows the current REDIS_PASSWORD (it is rewritten if the password was just created).
$aclPath = Join-Path $SecretsDirectory 'redis_users.acl'
if (($created -contains 'REDIS_PASSWORD') -or -not (Test-Path -LiteralPath $aclPath -PathType Leaf)) {
    $redisPassword = [System.IO.File]::ReadAllText((Join-Path $SecretsDirectory 'REDIS_PASSWORD'), $Utf8NoBom)
    $sha = [System.Security.Cryptography.SHA256]::Create()
    try { $hash = $sha.ComputeHash($Utf8NoBom.GetBytes($redisPassword)) } finally { $sha.Dispose() }
    $hex = -join ($hash | ForEach-Object { $_.ToString('x2') })
    $permissions = ($RedisCommands | ForEach-Object { "+$_" }) -join ' '
    $acl = "user default on #$hex resetkeys ~apigw:* resetchannels &apigw:* -@all $permissions`n"
    Write-SecretFile 'redis_users.acl' $acl
    Write-Host "created  redis_users.acl"
} else {
    Set-OwnerOnlyAccess $aclPath
    Write-Host "kept     redis_users.acl"
}

# ----- deploy/.env: APIGW_SECRETS_DIR (a path, not a secret) -----

$envFile = Join-Path $PSScriptRoot '.env'
$composePath = $SecretsDirectory.Replace('\', '/')
$line = "APIGW_SECRETS_DIR=$composePath"
if (-not (Test-Path -LiteralPath $envFile)) {
    $template = [System.IO.File]::ReadAllText((Join-Path $PSScriptRoot '.env.example'), $Utf8NoBom)
    $template = [regex]::Replace($template, '(?m)^#?\s*APIGW_SECRETS_DIR=.*$', $line)
    [System.IO.File]::WriteAllText($envFile, $template, $Utf8NoBom)
    Write-Host "created  deploy/.env with $line"
} else {
    $current = [System.IO.File]::ReadAllLines($envFile, $Utf8NoBom) | Where-Object { $_ -match '^APIGW_SECRETS_DIR=' }
    if (-not $current) {
        [System.IO.File]::AppendAllText($envFile, "`n$line`n", $Utf8NoBom)
        Write-Host "updated  deploy/.env with $line"
    } elseif (@($current)[-1] -ne $line) {
        Write-Warning "deploy/.env already sets $(@($current)[-1]); left unchanged. Compose uses that folder, not $composePath."
    } else {
        Write-Host "kept     deploy/.env ($line)"
    }
}

Write-Host ""
Write-Host "Secret files are in $SecretsDirectory (access: $([System.Security.Principal.WindowsIdentity]::GetCurrent().Name) only)."
Write-Host "No value was printed. The first administrator's user name and password are in BOOTSTRAP_ADMIN_USERNAME"
Write-Host "and BOOTSTRAP_ADMIN_PASSWORD; both files may be deleted once that administrator exists."
