# BeatBridge: reports what Windows is playing (Spotify, browsers, Windows media players...)
# through Windows' media session API (GlobalSystemMediaTransportControls), one JSON line
# every 2 s on stdout. Reads commands on stdin: "skip", "prev", "toggle". Exits when stdin closes.
# Runs in Windows PowerShell 5.1 (built into Windows 10/11). Started by DesktopDj.kt.
param([switch]$Once)
$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
try {
    Add-Type -AssemblyName System.Runtime.WindowsRuntime
    $asTask = ([System.WindowsRuntimeSystemExtensions].GetMethods() | Where-Object {
        $_.Name -eq 'AsTask' -and $_.GetParameters().Count -eq 1 -and $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncOperation`1'
    })[0]
    function Await($op, [Type]$type) {
        $task = $asTask.MakeGenericMethod($type).Invoke($null, @($op))
        [void]$task.Wait(5000)
        $task.Result
    }
    [void][Windows.Media.Control.GlobalSystemMediaTransportControlsSessionManager, Windows.Media.Control, ContentType = WindowsRuntime]
    $mgrType = [Windows.Media.Control.GlobalSystemMediaTransportControlsSessionManager]
    $propsType = [Windows.Media.Control.GlobalSystemMediaTransportControlsSessionMediaProperties]
    $mgr = Await ($mgrType::RequestAsync()) $mgrType
} catch {
    [Console]::Out.WriteLine((@{ error = "$($_.Exception.Message)" } | ConvertTo-Json -Compress))
    exit 2
}

$stdin = [Console]::In
$pending = $null
while ($true) {
    $out = @{ title = ''; artist = ''; album = ''; app = ''; playing = $false }
    try {
        $s = $mgr.GetCurrentSession()
        if ($s) {
            $p = Await ($s.TryGetMediaPropertiesAsync()) $propsType
            $out.title = "$($p.Title)"; $out.artist = "$($p.Artist)"; $out.album = "$($p.AlbumTitle)"
            $out.app = "$($s.SourceAppUserModelId)"
            $out.playing = ($s.GetPlaybackInfo().PlaybackStatus.ToString() -eq 'Playing')
        }
    } catch { $out.error = "$($_.Exception.Message)" }
    [Console]::Out.WriteLine(($out | ConvertTo-Json -Compress))
    [Console]::Out.Flush()
    if ($Once) { exit 0 }

    # Wait ~2 s, handling any commands that arrive meanwhile.
    $deadline = [DateTime]::UtcNow.AddSeconds(2)
    while ([DateTime]::UtcNow -lt $deadline) {
        if ($null -eq $pending) { $pending = $stdin.ReadLineAsync() }
        if ($pending.Wait(200)) {
            $cmd = $pending.Result; $pending = $null
            if ($null -eq $cmd) { exit 0 }      # BeatBridge closed
            try {
                $s = $mgr.GetCurrentSession()
                if ($s) {
                    switch ($cmd.Trim()) {
                        'skip'   { [void]$s.TrySkipNextAsync() }
                        'prev'   { [void]$s.TrySkipPreviousAsync() }
                        'toggle' { [void]$s.TryTogglePlayPauseAsync() }
                    }
                }
            } catch {}
            break
        }
    }
}
