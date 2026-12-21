# Generates every platform icon from assets/sti-logo.png
# Usage: powershell -ExecutionPolicy Bypass -File scripts\make-icons.ps1
$ErrorActionPreference = "Stop"
Add-Type -AssemblyName System.Drawing

$root = Split-Path -Parent $PSScriptRoot
$source = [System.Drawing.Bitmap]::FromFile((Join-Path $root "assets\sti-logo.png"))

# Background colour: most frequent colour in the logo (the yellow plate),
# so the square icon is seamless above and below the wide logo.
$counts = @{}
for ($y = 0; $y -lt $source.Height; $y += 4) {
    for ($x = 0; $x -lt $source.Width; $x += 4) {
        $c = $source.GetPixel($x, $y)
        if ($c.A -lt 250) { continue }
        $key = "$($c.R),$($c.G),$($c.B)"
        if ($counts.ContainsKey($key)) { $counts[$key]++ } else { $counts[$key] = 1 }
    }
}
$dominant = ($counts.GetEnumerator() | Sort-Object Value -Descending | Select-Object -First 1).Key
$rgb = $dominant.Split(",")
$bg = [System.Drawing.Color]::FromArgb(255, [int]$rgb[0], [int]$rgb[1], [int]$rgb[2])
Write-Output "background colour: $dominant"

# Crop away the white padding baked into the logo PNG, so the yellow plate
# can span the full square icon seamlessly.
$minX = $source.Width; $minY = $source.Height; $maxX = -1; $maxY = -1
for ($y = 0; $y -lt $source.Height; $y += 2) {
    for ($x = 0; $x -lt $source.Width; $x += 2) {
        $c = $source.GetPixel($x, $y)
        if ($c.A -lt 10) { continue }
        if ($c.R -gt 240 -and $c.G -gt 240 -and $c.B -gt 240) { continue }
        if ($x -lt $minX) { $minX = $x }
        if ($x -gt $maxX) { $maxX = $x }
        if ($y -lt $minY) { $minY = $y }
        if ($y -gt $maxY) { $maxY = $y }
    }
}
$crop = New-Object System.Drawing.Rectangle $minX, $minY, ($maxX - $minX + 1), ($maxY - $minY + 1)
Write-Output "logo crop: $($crop.Width)x$($crop.Height) at $minX,$minY"

function New-IconBitmap([int]$size) {
    $bmp = New-Object System.Drawing.Bitmap $size, $size
    $g = [System.Drawing.Graphics]::FromImage($bmp)
    $g.Clear($bg)
    $g.InterpolationMode = [System.Drawing.Drawing2D.InterpolationMode]::HighQualityBicubic
    $g.PixelOffsetMode = [System.Drawing.Drawing2D.PixelOffsetMode]::HighQuality

    $maxW = $size * 0.96
    $maxH = $size * 0.96
    $scale = [Math]::Min($maxW / $crop.Width, $maxH / $crop.Height)
    $w = [int]($crop.Width * $scale)
    $h = [int]($crop.Height * $scale)
    $x = [int](($size - $w) / 2)
    $y = [int](($size - $h) / 2)
    $dest = New-Object System.Drawing.Rectangle $x, $y, $w, $h
    $g.DrawImage($source, $dest, $crop, [System.Drawing.GraphicsUnit]::Pixel)
    $g.Dispose()
    return $bmp
}

function Save-IconPng([int]$size, [string]$path) {
    $dir = Split-Path -Parent $path
    if (-not (Test-Path $dir)) { New-Item -ItemType Directory -Force $dir | Out-Null }
    $bmp = New-IconBitmap $size
    $bmp.Save($path, [System.Drawing.Imaging.ImageFormat]::Png)
    $bmp.Dispose()
    Write-Output "icon $size -> $path"
}

# ---- Android launcher icons ----
$android = @{ "mdpi" = 48; "hdpi" = 72; "xhdpi" = 96; "xxhdpi" = 144; "xxxhdpi" = 192 }
foreach ($density in $android.Keys) {
    Save-IconPng $android[$density] (Join-Path $root "android\app\src\main\res\mipmap-$density\ic_launcher.png")
}

# ---- Linux icon ----
Save-IconPng 256 (Join-Path $root "linux\data\sti-elms.png")

# ---- iOS app icon (single-size asset catalog) ----
Save-IconPng 1024 (Join-Path $root "ios\STIeLMSCache\Assets.xcassets\AppIcon.appiconset\AppIcon-1024.png")

# ---- Windows .ico (PNG-compressed entries) ----
$icoSizes = @(16, 24, 32, 48, 64, 128, 256)
$pngs = @()
foreach ($size in $icoSizes) {
    $bmp = New-IconBitmap $size
    $ms = New-Object System.IO.MemoryStream
    $bmp.Save($ms, [System.Drawing.Imaging.ImageFormat]::Png)
    $pngs += ,($ms.ToArray())
    $ms.Dispose()
    $bmp.Dispose()
}
$icoPath = Join-Path $root "windows\STIeLMSCache.Win\app.ico"
$fs = [System.IO.File]::Create($icoPath)
$bw = New-Object System.IO.BinaryWriter $fs
$bw.Write([UInt16]0)             # reserved
$bw.Write([UInt16]1)             # type: icon
$bw.Write([UInt16]$pngs.Count)
$offset = 6 + 16 * $pngs.Count
for ($i = 0; $i -lt $pngs.Count; $i++) {
    $size = $icoSizes[$i]
    $bw.Write([Byte]($(if ($size -ge 256) { 0 } else { $size })))  # width
    $bw.Write([Byte]($(if ($size -ge 256) { 0 } else { $size })))  # height
    $bw.Write([Byte]0)          # palette
    $bw.Write([Byte]0)          # reserved
    $bw.Write([UInt16]1)        # planes
    $bw.Write([UInt16]32)       # bits per pixel
    $bw.Write([UInt32]$pngs[$i].Length)
    $bw.Write([UInt32]$offset)
    $offset += $pngs[$i].Length
}
foreach ($png in $pngs) { $bw.Write($png) }
$bw.Flush()
$bw.Close()
$fs.Close()
Write-Output "icon ico -> $icoPath"

$source.Dispose()
Write-Output "ICONS_DONE"
