param(
    [Parameter(Mandatory)]
    [string] $LavalinkJar
)

$ErrorActionPreference = 'Stop'
$serverJar = (Resolve-Path -LiteralPath $LavalinkJar).Path
$sources = Join-Path $PSScriptRoot 'src/main/java'
$resources = Join-Path $PSScriptRoot 'src/main/resources'
$outputJar = Join-Path $PSScriptRoot 'weblink.jar'
$work = New-Item -ItemType Directory -Path ([System.IO.Path]::Combine(
    [System.IO.Path]::GetTempPath(), 'weblink-' + [guid]::NewGuid().ToString('N')
))
$classes = New-Item -ItemType Directory -Path (Join-Path $work.FullName 'classes')

Push-Location -LiteralPath $work.FullName
try {
    & jar xf $serverJar BOOT-INF/lib
    if ($LASTEXITCODE -ne 0) { throw 'Could not read the Lavalink server JAR.' }
    $nestedLibraries = Join-Path $work.FullName 'BOOT-INF/lib'
    if (!(Test-Path -LiteralPath $nestedLibraries -PathType Container)) {
        throw 'Use the runnable Lavalink.jar that contains BOOT-INF/lib.'
    }

    $javaFiles = (Get-ChildItem -LiteralPath $sources -Recurse -File -Filter '*.java').FullName
    $classPath = $serverJar + [System.IO.Path]::PathSeparator + (Join-Path $nestedLibraries '*')
    & javac --release 21 -cp $classPath -d $classes.FullName $javaFiles
    if ($LASTEXITCODE -ne 0) { throw 'Plugin compilation failed.' }
    $stagedJar = Join-Path $work.FullName 'weblink.jar'
    & jar --create --file $stagedJar -C $classes.FullName . -C $resources .
    if ($LASTEXITCODE -ne 0) { throw 'Could not package the plugin.' }
    Copy-Item -LiteralPath $stagedJar -Destination $outputJar -Force
    Write-Output $outputJar
} finally {
    Pop-Location
    $resolvedWork = (Resolve-Path -LiteralPath $work.FullName).Path
    $resolvedTemp = (Resolve-Path -LiteralPath ([System.IO.Path]::GetTempPath())).Path
    if ([System.IO.Path]::GetDirectoryName($resolvedWork.TrimEnd([System.IO.Path]::DirectorySeparatorChar)) -eq $resolvedTemp.TrimEnd([System.IO.Path]::DirectorySeparatorChar)) {
        Remove-Item -LiteralPath $resolvedWork -Recurse -Force
    }
}
