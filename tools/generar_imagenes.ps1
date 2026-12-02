# Multimediapp · Copyright (c) 2026 Alberto Marín · Licencia MIT.
# Genera el logo, el fondo de la cabecera, el banner de Android TV y los iconos de Multimediapp.
# Estilo: fondo grafito con degradado radial, logo de triángulos (verde y azul) y onda en degradado lima -> azul.
# Uso (desde la carpeta del proyecto):  powershell -ExecutionPolicy Bypass -File tools\generar_imagenes.ps1
param([string]$Res = "app\src\main\res")

Add-Type -AssemblyName System.Drawing
$ErrorActionPreference = "Stop"

function C([string]$hex, [int]$a = 255) {
  $h = $hex.TrimStart('#')
  [System.Drawing.Color]::FromArgb($a, [Convert]::ToInt32($h.Substring(0,2),16), [Convert]::ToInt32($h.Substring(2,2),16), [Convert]::ToInt32($h.Substring(4,2),16))
}

# ---------- Logo: dos hexágonos de 6 triángulos (azul arriba-derecha, verde abajo-izquierda) ----------
$blue  = @("3F51B5", "2196F3", "29B6F6", "1E88E5", "3949AB", "42A5F5")
$green = @("8BC34A", "C0D72E", "AED581", "7CB342", "9CCC65", "CDDC39")
function Draw-Hex($g, [float]$cx, [float]$cy, [float]$r, $colors, [int]$alpha = 255) {
  for ($k = 0; $k -lt 6; $k++) {
    $a1 = [Math]::PI / 180 * (-90 + 60 * $k); $a2 = [Math]::PI / 180 * (-30 + 60 * $k)
    $pts = @(
      [System.Drawing.PointF]::new($cx, $cy),
      [System.Drawing.PointF]::new($cx + $r * [Math]::Cos($a1), $cy + $r * [Math]::Sin($a1)),
      [System.Drawing.PointF]::new($cx + $r * [Math]::Cos($a2), $cy + $r * [Math]::Sin($a2)))
    $g.FillPolygon([System.Drawing.SolidBrush]::new((C $colors[$k] $alpha)), $pts)
  }
}
# Logo en una caja de lado $s con esquina superior izquierda ($x,$y)
function Draw-Logo($g, [float]$x, [float]$y, [float]$s, [int]$alpha = 255) {
  $r = $s * 0.26
  Draw-Hex $g ($x + $s * 0.64) ($y + $s * 0.33) $r $blue $alpha
  Draw-Hex $g ($x + $s * 0.36) ($y + $s * 0.67) $r $green $alpha
}

# ---------- Onda con degradado lima -> azul cielo -> índigo (misma curva que la web) ----------
function Add-Cubic($pts, $p0, $p1, $p2, $p3) {
  for ($i = 1; $i -le 40; $i++) {
    $t = $i / 40; $u = 1 - $t
    $pts.Add([System.Drawing.PointF]::new(($u*$u*$u*$p0[0] + 3*$u*$u*$t*$p1[0] + 3*$u*$t*$t*$p2[0] + $t*$t*$t*$p3[0]),
                                          ($u*$u*$u*$p0[1] + 3*$u*$u*$t*$p1[1] + 3*$u*$t*$t*$p2[1] + $t*$t*$t*$p3[1])))
  }
}
function Draw-Wave($g, [float]$W, [float]$top, [float]$h) {
  $sx = $W / 1440; $sy = $h / 90
  $i = 0
  foreach ($p in @(@(@(0,62), @(380,64), @(820,58), @(1120,34), @(1260,23), @(1360,10), @(1440,0)),
                   @(@(0,80), @(420,80), @(860,74), @(1160,54), @(1290,46), @(1380,36), @(1440,30)))) {
    $q = $p | ForEach-Object { ,@(($_[0] * $sx), ($top + $_[1] * $sy)) }
    $pts = [System.Collections.Generic.List[System.Drawing.PointF]]::new()
    $pts.Add([System.Drawing.PointF]::new($q[0][0], $q[0][1]))
    Add-Cubic $pts $q[0] $q[1] $q[2] $q[3]; Add-Cubic $pts $q[3] $q[4] $q[5] $q[6]
    $pts.Add([System.Drawing.PointF]::new($W, $top + $h + 2)); $pts.Add([System.Drawing.PointF]::new(0, $top + $h + 2))
    if ($i -eq 0) {
      $b = [System.Drawing.Drawing2D.LinearGradientBrush]::new([System.Drawing.PointF]::new(0, 0), [System.Drawing.PointF]::new($W, 0), (C "8BC34A"), (C "3F51B5"))
      $cb = [System.Drawing.Drawing2D.ColorBlend]::new(3)
      $cb.Colors = @((C "8BC34A"), (C "1E9BE0"), (C "3F51B5")); $cb.Positions = @([float]0, [float]0.55, [float]1)
      $b.InterpolationColors = $cb
    } else { $b = [System.Drawing.SolidBrush]::new((C "0d0f12")) }
    $g.FillPolygon($b, $pts.ToArray()); $i++
  }
}

function Draw-Background($g, [float]$W, [float]$H) {
  $g.Clear((C "0b0d10"))
  $path = [System.Drawing.Drawing2D.GraphicsPath]::new()
  $cx = 0.72 * $W; $cy = 0.35 * $H; $rx = 0.95 * $W; $ry = 1.3 * $H
  $path.AddEllipse($cx - $rx, $cy - $ry, 2 * $rx, 2 * $ry)
  $b = [System.Drawing.Drawing2D.PathGradientBrush]::new($path)
  $b.CenterPoint = [System.Drawing.PointF]::new($cx, $cy)
  $blend = [System.Drawing.Drawing2D.ColorBlend]::new(4)
  $blend.Colors = @((C "0b0d10"), (C "0b0d10"), (C "1a1e24"), (C "333c47"))
  $blend.Positions = @([float]0, [float]0.2, [float]0.55, [float]1)
  $b.InterpolationColors = $blend
  $g.FillRectangle($b, 0, 0, $W, $H)
}

function New-Canvas([int]$W, [int]$H) {
  $bmp = [System.Drawing.Bitmap]::new($W, $H, [System.Drawing.Imaging.PixelFormat]::Format32bppArgb)
  $g = [System.Drawing.Graphics]::FromImage($bmp)
  $g.SmoothingMode = "AntiAlias"; $g.InterpolationMode = "HighQualityBicubic"; $g.TextRenderingHint = "AntiAliasGridFit"; $g.PixelOffsetMode = "HighQuality"
  return @($bmp, $g)
}
function Save-Scaled($bmp, [int]$w, [int]$h, [string]$file) {
  $out = [System.Drawing.Bitmap]::new($w, $h, [System.Drawing.Imaging.PixelFormat]::Format32bppArgb)
  $g = [System.Drawing.Graphics]::FromImage($out)
  $g.InterpolationMode = "HighQualityBicubic"; $g.PixelOffsetMode = "HighQuality"; $g.SmoothingMode = "AntiAlias"
  $g.DrawImage($bmp, 0, 0, $w, $h)
  New-Item -ItemType Directory -Force (Split-Path $file) | Out-Null
  $out.Save($file, [System.Drawing.Imaging.ImageFormat]::Png)
  $g.Dispose(); $out.Dispose()
  Write-Output "  $file ($w x $h)"
}

# ---------- Logo (transparente) ----------
$bmp, $g = New-Canvas 1024 1024
Draw-Logo $g 0 0 1024
Write-Output "Logo:"
Save-Scaled $bmp 256 256 (Join-Path $Res "drawable-nodpi\logo.png")
Save-Scaled $bmp 512 512 "branding\logo.png"
$g.Dispose(); $bmp.Dispose()

# ---------- Banner de Android TV ----------
$W = 1280; $H = 720
$bmp, $g = New-Canvas $W $H
Draw-Background $g $W $H
Draw-Logo $g ($W * 0.62) ($H * 0.02) ($H * 0.80) 70
Draw-Logo $g ($W * 0.07) ($H * 0.22) ($H * 0.30)
$tf = [System.Drawing.Font]::new("Segoe UI", [float]($H * 0.135), [System.Drawing.FontStyle]::Bold, [System.Drawing.GraphicsUnit]::Pixel)
$sf = [System.Drawing.Font]::new("Segoe UI", [float]($H * 0.075), [System.Drawing.FontStyle]::Bold, [System.Drawing.GraphicsUnit]::Pixel)
$g.DrawString("Multimediapp", $tf, [System.Drawing.SolidBrush]::new((C "ffffff")), [float]($W * 0.06), [float]($H * 0.52))
$g.DrawString("Servicio multimedia", $sf, [System.Drawing.SolidBrush]::new((C "6fcbf5")), [float]($W * 0.07), [float]($H * 0.69))
Draw-Wave $g $W ($H * 0.84) ($H * 0.16)
Write-Output "Banner:"
Save-Scaled $bmp 320 180 (Join-Path $Res "drawable-xhdpi\banner.png")
Save-Scaled $bmp 640 360 (Join-Path $Res "drawable-xxxhdpi\banner.png")
$g.Dispose(); $bmp.Dispose()

# ---------- Icono cuadrado ----------
$S = 768
$bmp, $g = New-Canvas $S $S
Draw-Background $g $S $S
Draw-Logo $g ($S * 0.14) ($S * 0.06) ($S * 0.72)
Draw-Wave $g $S ($S * 0.76) ($S * 0.24)
Write-Output "Icono:"
foreach ($d in @(@("mdpi", 48), @("hdpi", 72), @("xhdpi", 96), @("xxhdpi", 144), @("xxxhdpi", 192))) {
  Save-Scaled $bmp $d[1] $d[1] (Join-Path $Res "mipmap-$($d[0])\ic_launcher.png")
}
$g.Dispose(); $bmp.Dispose()

# ---------- Fondo de la cabecera de la app en la tele ----------
$W = 3840; $H = 416
$bmp, $g = New-Canvas $W $H
Draw-Background $g $W $H
Draw-Logo $g ($W * 0.62) (-$H * 0.20) ($H * 1.15) 45
Draw-Wave $g $W ($H * 0.56) ($H * 0.44)
Write-Output "Cabecera:"
Save-Scaled $bmp 1920 208 (Join-Path $Res "drawable-nodpi\header_bg.png")
$g.Dispose(); $bmp.Dispose()
