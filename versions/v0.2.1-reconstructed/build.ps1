$ErrorActionPreference = 'Stop'
Set-Location $PSScriptRoot

$classesDir = Join-Path $PSScriptRoot 'build\classes'
$outJar = Join-Path $PSScriptRoot 'build\db-migration-tester.jar'

if (Test-Path $classesDir) {
  Remove-Item -Recurse -Force $classesDir
}
New-Item -ItemType Directory -Force -Path $classesDir | Out-Null

$javac = if ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME 'bin\javac.exe'))) {
  Join-Path $env:JAVA_HOME 'bin\javac.exe'
} else {
  'javac'
}

$cp = (Get-ChildItem (Join-Path $PSScriptRoot 'lib\*.jar') | Sort-Object Name | ForEach-Object { $_.FullName }) -join ';'
$sources = Get-ChildItem (Join-Path $PSScriptRoot 'src\main\java\*.java') | Sort-Object Name | ForEach-Object { $_.FullName }

& $javac -source 8 -target 8 -encoding UTF-8 -cp $cp -d $classesDir @sources
if ($LASTEXITCODE -ne 0) {
  throw "javac failed with exit code $LASTEXITCODE"
}

Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem

if (Test-Path $outJar) {
  Remove-Item -Force $outJar
}

$seen = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::Ordinal)

function Add-EntryBytes([System.IO.Compression.ZipArchive]$zip, [string]$name, [byte[]]$bytes) {
  $norm = $name -replace '\\', '/'
  if ($seen.Add($norm)) {
    $entry = $zip.CreateEntry($norm, [System.IO.Compression.CompressionLevel]::Optimal)
    $s = $entry.Open()
    try {
      $s.Write($bytes, 0, $bytes.Length)
    } finally {
      $s.Dispose()
    }
  }
}

$fs = [System.IO.File]::Open($outJar, [System.IO.FileMode]::Create)
try {
  $zip = New-Object System.IO.Compression.ZipArchive($fs, [System.IO.Compression.ZipArchiveMode]::Create, $false)
  try {
    Add-EntryBytes $zip 'META-INF/MANIFEST.MF' ([System.Text.Encoding]::ASCII.GetBytes("Manifest-Version: 1.0`r`nMain-Class: App`r`n`r`n"))

    foreach ($jar in (Get-ChildItem (Join-Path $PSScriptRoot 'lib\*.jar') | Sort-Object Name)) {
      if ($jar.Name.StartsWith('h2-')) { continue }
      $dep = [System.IO.Compression.ZipFile]::OpenRead($jar.FullName)
      try {
        foreach ($e in $dep.Entries) {
          $n = $e.FullName
          if ($n.EndsWith('/') -or $n -eq 'META-INF/MANIFEST.MF' -or $n.EndsWith('module-info.class') -or $n.EndsWith('.SF') -or $n.EndsWith('.RSA') -or $n.EndsWith('.DSA') -or $n.StartsWith('META-INF/versions/')) {
            continue
          }
          $ms = New-Object System.IO.MemoryStream
          $es = $e.Open()
          try {
            $es.CopyTo($ms)
          } finally {
            $es.Dispose()
          }
          $data = $ms.ToArray()
          $ms.Dispose()
          $upper = $n.ToUpperInvariant()
          if ($n.StartsWith('META-INF/') -and ($upper.Contains('LICENSE') -or $upper.Contains('NOTICE') -or $upper.Contains('DEPENDENCIES'))) {
            $leaf = $n.Split('/')[-1]
            Add-EntryBytes $zip ("META-INF/third-party/" + $jar.BaseName + "/" + $leaf) $data
          } else {
            Add-EntryBytes $zip $n $data
          }
        }
      } finally {
        $dep.Dispose()
      }
    }

    foreach ($rootDir in @($classesDir, (Join-Path $PSScriptRoot 'src\main\resources'))) {
      $rootFull = (Resolve-Path $rootDir).Path
      foreach ($file in (Get-ChildItem -Path $rootFull -Recurse -File | Sort-Object FullName)) {
        $rel = $file.FullName.Substring($rootFull.Length + 1) -replace '\\', '/'
        Add-EntryBytes $zip $rel ([System.IO.File]::ReadAllBytes($file.FullName))
      }
    }
  } finally {
    $zip.Dispose()
  }
} finally {
  $fs.Dispose()
}

Write-Output $outJar
