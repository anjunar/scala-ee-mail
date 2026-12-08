# Publishes a release of Scala EE JSON Mapper to Maven Central: for the owner only (docs/release.md).
#
# The same procedure as the owner's other repositories under com.anjunar (json-mapper, scalajs-ui): `publishAllSigned`
# signs every published artifact with the owner's GnuPG key and stages them in target\sona-staging (`localStaging`,
# build.sbt); this script zips that bundle, uploads it through the Central Portal API and waits for its state.
#
# Credentials: SONATYPE_CENTRAL_USERNAME and SONATYPE_CENTRAL_PASSWORD, or the lines user=... and password=... of
# ~/.sbt/sonatype_central_credentials. Never commit them: the repository is public.
#
# Guards beyond the other repositories' script: a release is published from its tag, so HEAD must be the commit of the
# tag v<version> and the working tree clean, unless -AllowUntagged.
#
#   pwsh -File scripts/publish-central.ps1                           # the version of version.sbt, published at once
#   pwsh -File scripts/publish-central.ps1 -PublishingType USER_MANAGED  # validated, then released in the Portal by hand
param(
    [string]$Version = "",
    [ValidateSet("AUTOMATIC", "USER_MANAGED")]
    [string]$PublishingType = "AUTOMATIC",
    [string]$DeploymentName = "",
    [int]$PollSeconds = 10,
    [int]$MaxPolls = 90,
    [switch]$SkipPublishSigned,
    [switch]$AllowUntagged
)

$ErrorActionPreference = "Stop"

function Get-BuildVersion {
    $versionSbt = Join-Path $PSScriptRoot "..\version.sbt"
    $match = Select-String -Path $versionSbt -Pattern '^\s*ThisBuild\s*/\s*version\s*:=\s*"([^"]+)"' | Select-Object -First 1
    if (-not $match) {
        throw "Could not read the version from version.sbt."
    }
    return $match.Matches[0].Groups[1].Value
}

function Get-CentralCredentialValue {
    param(
        [string]$Key,
        [string]$EnvName
    )

    $envValue = [Environment]::GetEnvironmentVariable($EnvName)
    if ($envValue) {
        return $envValue
    }

    $credFile = Join-Path ([Environment]::GetFolderPath("UserProfile")) ".sbt\sonatype_central_credentials"
    if (-not (Test-Path $credFile)) {
        throw "Credentials file not found: $credFile"
    }

    $match = Select-String -Path $credFile -Pattern "^$Key=(.*)$" | Select-Object -First 1
    if (-not $match) {
        throw "Entry '$Key' is missing from $credFile"
    }
    return $match.Matches[0].Groups[1].Value
}

function Invoke-Curl {
    param(
        [Parameter(Mandatory = $true)]
        [string[]]$Arguments
    )

    $result = & curl.exe @Arguments
    if ($LASTEXITCODE -ne 0) {
        throw "curl failed with exit code $LASTEXITCODE"
    }
    return ($result | Out-String).Trim()
}

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
Set-Location $repoRoot

# sbt publishes whatever version.sbt says. An explicit -Version therefore cannot change what is uploaded; it only
# states what the caller expects to upload.
$buildVersion = Get-BuildVersion
if (-not $Version) {
    $Version = $buildVersion
}
elseif ($Version -ne $buildVersion) {
    throw "version.sbt is at $buildVersion, not $Version. Check out the tag v$Version first."
}

# publishTo in build.sbt sends -SNAPSHOT builds straight to the Central snapshot repository; nothing lands in
# target\sona-staging and there is no bundle to upload.
if ($Version.EndsWith("-SNAPSHOT")) {
    throw "$Version is a snapshot. This script uploads release bundles only, from the release's tag."
}

if (-not $AllowUntagged) {
    $tagCommit = (& git rev-parse -q --verify "refs/tags/v$Version^{commit}" 2>$null)
    if ($LASTEXITCODE -ne 0 -or -not $tagCommit) {
        throw "The tag v$Version does not exist. Releases are published from their tag (docs/release.md)."
    }
    $head = (& git rev-parse HEAD).Trim()
    if ($head -ne $tagCommit.Trim()) {
        throw "HEAD ($head) is not the commit of v$Version ($($tagCommit.Trim())). Run: git checkout v$Version"
    }
    $dirty = (& git status --porcelain --untracked-files=no)
    if ($dirty) {
        throw "The working tree has changes; publish from a clean checkout of v$Version."
    }
}

if (-not $DeploymentName) {
    $DeploymentName = "com.anjunar:scala-ee-json-mapper:$Version"
}

$bundleDir = Join-Path $repoRoot "target\sona-staging"
$bundleZip = Join-Path $repoRoot "target\central-bundle-$Version.zip"

if (-not $SkipPublishSigned) {
    $targetRoot = [IO.Path]::GetFullPath((Join-Path $repoRoot "target"))
    $resolvedBundleDir = [IO.Path]::GetFullPath($bundleDir)
    if (-not $resolvedBundleDir.StartsWith($targetRoot + [IO.Path]::DirectorySeparatorChar)) {
        throw "Refusing to clean staging outside target: $resolvedBundleDir"
    }
    if (Test-Path $resolvedBundleDir) {
        Remove-Item -LiteralPath $resolvedBundleDir -Recurse -Force
    }
    # The heap and stack this build is run with.
    $savedSbtOpts = $env:SBT_OPTS
    if (-not $env:SBT_OPTS) { $env:SBT_OPTS = "-Xmx4g -Xss4M" }
    try {
        & sbt --server -batch clean publishAllSigned
        if ($LASTEXITCODE -ne 0) {
            throw "sbt --server -batch clean publishAllSigned failed."
        }
    }
    finally {
        $env:SBT_OPTS = $savedSbtOpts
    }
}

if (-not (Test-Path $bundleDir)) {
    throw "Bundle directory not found: $bundleDir"
}

if (Test-Path $bundleZip) {
    Remove-Item $bundleZip -Force
}

Compress-Archive -Path (Join-Path $bundleDir "*") -DestinationPath $bundleZip -CompressionLevel Optimal

$user = Get-CentralCredentialValue -Key "user" -EnvName "SONATYPE_CENTRAL_USERNAME"
$password = Get-CentralCredentialValue -Key "password" -EnvName "SONATYPE_CENTRAL_PASSWORD"
$token = [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes("${user}:${password}"))
$encodedName = [uri]::EscapeDataString($DeploymentName)
$uploadUrl = "https://central.sonatype.com/api/v1/publisher/upload?name=$encodedName&publishingType=$PublishingType"

Write-Host "Uploading bundle: $bundleZip"
$deploymentId = Invoke-Curl -Arguments @(
    "--silent",
    "--show-error",
    "--fail",
    "--request", "POST",
    "--header", "Authorization: Bearer $token",
    "--form", "bundle=@$bundleZip",
    $uploadUrl
)

if (-not $deploymentId) {
    throw "Sonatype did not return a deployment ID."
}

Write-Host "Deployment ID: $deploymentId"

for ($attempt = 1; $attempt -le $MaxPolls; $attempt++) {
    Start-Sleep -Seconds $PollSeconds

    $statusJson = Invoke-Curl -Arguments @(
        "--silent",
        "--show-error",
        "--fail",
        "--request", "POST",
        "--header", "Authorization: Bearer $token",
        "https://central.sonatype.com/api/v1/publisher/status?id=$deploymentId"
    )

    $status = $statusJson | ConvertFrom-Json
    Write-Host "[$attempt/$MaxPolls] Status: $($status.deploymentState)"

    if ($status.deploymentState -eq "PUBLISHED") {
        Write-Host "Maven Central publishing completed."
        $status | ConvertTo-Json -Depth 10
        exit 0
    }

    if ($status.deploymentState -eq "FAILED") {
        Write-Host "Deployment ended with status $($status.deploymentState)."
        $status | ConvertTo-Json -Depth 10
        exit 1
    }

    # AUTOMATIC deployments pass through VALIDATED on their way to PUBLISHED.
    # USER_MANAGED deployments stop here and wait for the release in the portal.
    if ($status.deploymentState -eq "VALIDATED" -and $PublishingType -eq "USER_MANAGED") {
        Write-Host "Deployment validated. Publish it in the Central Portal to finish the release."
        $status | ConvertTo-Json -Depth 10
        exit 0
    }
}

throw "Timed out while waiting for the Sonatype status. Deployment ID: $deploymentId"
