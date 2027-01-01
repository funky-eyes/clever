# Windows PowerShell 5.1 or newer. Configuration is data in clever.properties;
# never evaluate POSIX shell syntax or a string of user-supplied JVM options.
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$run = Join-Path $root 'run'
$pidFile = Join-Path $run 'clever.pid'
$jar = Join-Path $root 'lib\clever-core.jar'
$logs = Join-Path $root 'logs'
$operation = $args[0]
$appArgs = @($args | Select-Object -Skip 1)

function Assert-Directory($path) {
    $entry = Get-Item -LiteralPath $path -Force
    if (!$entry.PSIsContainer -or ($entry.Attributes -band [IO.FileAttributes]::ReparsePoint)) {
        throw "Expected a real directory: $path"
    }
}

function Assert-File($path) {
    $entry = Get-Item -LiteralPath $path -Force
    if ($entry.PSIsContainer -or ($entry.Attributes -band [IO.FileAttributes]::ReparsePoint) -or !$entry.Length) {
        throw "Expected a non-empty regular file: $path"
    }
}

function Get-MemorySize($key, $value) {
    if ($value -cnotmatch '^0*[1-9][0-9]*[kKmMgG]?$') { throw "$key must be a positive memory size" }
    return $value
}

function Get-JavaVersion($java) {
    $probe = New-Object Diagnostics.ProcessStartInfo
    $probe.FileName = $java
    $probe.Arguments = '-version'
    $probe.UseShellExecute = $false
    $probe.RedirectStandardError = $true
    foreach ($key in 'JAVA_TOOL_OPTIONS','JDK_JAVA_OPTIONS','_JAVA_OPTIONS') {
        $probe.EnvironmentVariables.Remove($key)
    }
    $child = [Diagnostics.Process]::Start($probe)
    try {
        $output = $child.StandardError.ReadToEndAsync()
        if (!$child.WaitForExit(10000)) { $child.Kill(); throw 'Java version probe timed out' }
        $version = $output.Result
        if ($child.ExitCode -ne 0 -or $version -cnotmatch '^(java|openjdk) version "25[."-]') {
            throw 'Clever requires Java 25'
        }
        return $version
    } finally { $child.Dispose() }
}

function Get-JavaOptions($java) {
    $version = Get-JavaVersion $java
    $gc = $env:CLEVER_JVM_GC
    if (!$gc) { $gc = 'G1' }
    if ($gc -cnotin 'G1','Parallel','Serial','ZGC') { throw 'Invalid CLEVER_JVM_GC' }
    if ($gc -eq 'ZGC') { '-XX:+UseZGC' } else { "-XX:+Use$($gc)GC" }
    switch -CaseSensitive ($env:CLEVER_JVM_COMPACT_OBJECT_HEADERS) {
        'false' { '-XX:-UseCompactObjectHeaders' }
        'true'  { '-XX:+UseCompactObjectHeaders' }
        default {
            if ($env:CLEVER_JVM_COMPACT_OBJECT_HEADERS) { throw 'CLEVER_JVM_COMPACT_OBJECT_HEADERS must be true or false' }
            '-XX:+UseCompactObjectHeaders'
        }
    }
    if ($env:CLEVER_JVM_XMS) { '-Xms' + (Get-MemorySize CLEVER_JVM_XMS $env:CLEVER_JVM_XMS) }
    else { '-XX:InitialRAMPercentage=70' }
    if ($env:CLEVER_JVM_XMX) { '-Xmx' + (Get-MemorySize CLEVER_JVM_XMX $env:CLEVER_JVM_XMX) }
    else { '-XX:MaxRAMPercentage=70'; '-XX:MinRAMPercentage=70' }
    if ($env:CLEVER_JVM_XSS) { '-Xss' + (Get-MemorySize CLEVER_JVM_XSS $env:CLEVER_JVM_XSS) }
    else { '-Xss512k' }
    if ($version.Contains('Oracle GraalVM 25.4.4.1.1+1.1 (build ')) {
        '-XX:CompileCommand=exclude,com.sun.crypto.provider.AESCrypt::makeSessionKey'
    }
}

function Get-ClassPath {
    Assert-File $jar
    if ($jar.Contains(';')) { throw 'Installation path contains classpath separator' }
    $libs = Join-Path $root 'libs'
    Assert-Directory $libs
    $drivers = @(Get-ChildItem -LiteralPath $libs -Filter '*.jar' -Force | Sort-Object Name | ForEach-Object { $_.FullName })
    if ($env:CLEVER_MYSQL_DRIVER_JAR) {
        if ($env:CLEVER_MYSQL_DRIVER_JAR -notmatch '^[a-z]:[\\/].+\.jar$') {
            throw 'CLEVER_MYSQL_DRIVER_JAR must be an absolute JAR path'
        }
        $drivers = @($env:CLEVER_MYSQL_DRIVER_JAR)
    }
    foreach ($driver in $drivers) {
        Assert-File $driver
        if ($driver.Contains(';')) { throw 'Driver path contains classpath separator' }
    }
    if ($drivers.Count) { '-cp'; (@($jar) + $drivers) -join ';'; 'icu.funkye.clever.CleverApplication' }
    else { '-jar'; $jar }
}

# Take the same Get-Process snapshot at startup and on later invocations.
# Pin the handle before reading the command and retain it through termination.
function Get-LaunchProcess([int]$number, [string]$marker, [string]$stamp) {
    $child = Get-Process -Id $number -ErrorAction SilentlyContinue
    if (!$child) { return }
    $null = $child.Handle
    if ($child.HasExited) { return }
    if ($stamp -and $child.StartTime.ToUniversalTime().Ticks.ToString() -cne $stamp) { return }
    $info = Get-CimInstance -ClassName Win32_Process -Filter "ProcessId=$number"
    if ($child.HasExited) { return }
    if (!$info.CommandLine) { throw 'Windows did not provide the process command line' }
    $command = $info.CommandLine.TrimEnd()
    $prefix = " -Dclever.launch=$marker "
    if ($command.EndsWith($prefix + '-jar "' + $jar + '"', [StringComparison]::OrdinalIgnoreCase) -or
        ($command.Contains($prefix + '-cp "' + $jar + ';') -and
         $command.EndsWith('" icu.funkye.clever.CleverApplication'))) {
        return $child
    }
}

function Get-CleverProcess {
    if (![IO.File]::Exists($pidFile)) { return }
    Assert-File $pidFile
    $record = [IO.File]::ReadAllText($pidFile).Trim()
    $fields = [regex]::Match($record, '^([1-9][0-9]{0,9}) ([0-9]+) ([a-f0-9]{32})$')
    if (!$fields.Success) { return }
    $number = [long]$fields.Groups[1].Value
    if ($number -le 1 -or $number -gt [int]::MaxValue) { return }
    Get-LaunchProcess -number $number -marker ($fields.Groups[3].Value) -stamp ($fields.Groups[2].Value)
}

function Start-Clever {
    if ($operation -ne 'run' -and (Get-CleverProcess)) { Write-Host 'Clever is already running'; return }
    $conf = Join-Path $root 'conf'
    Assert-Directory $conf
    if (Get-ChildItem -LiteralPath $conf -Filter 'clever.env' -Force) {
        throw 'Windows uses conf\clever.properties and environment variables. Remove the POSIX clever.env file.'
    }
    $env:CLEVER_DISTRIBUTION_PROFILE = 'jvm'
    $env:CLEVER_LOG_CONFIGURATION = 'logback-file.xml'
    if (!$env:CLEVER_LOG_HOME) { $env:CLEVER_LOG_HOME = Join-Path $HOME 'logs\clever' }
    $null = [IO.Directory]::CreateDirectory((Join-Path $env:CLEVER_LOG_HOME 'history'))
    foreach ($name in 'access.log','clever.log') {
        [IO.File]::Open((Join-Path $env:CLEVER_LOG_HOME $name), 'Append', 'Write', 'ReadWrite').Dispose()
    }
    $java = $env:CLEVER_JAVA
    if (!$java) {
        if ($env:JAVA_HOME) { $java = Join-Path $env:JAVA_HOME 'bin\java.exe' }
        else { $java = (Get-Command java.exe -CommandType Application).Source }
    }
    $java = (Get-Item -LiteralPath $java).FullName
    $options = @(Get-JavaOptions $java)
    $target = @(Get-ClassPath)
    if ($operation -eq 'run') {
        & $java @options @target @appArgs
        exit $LASTEXITCODE
    }
    $marker = [guid]::NewGuid().ToString('N')
    # Keep the switches literal. Only the JAR or classpath can contain spaces.
    $line = ($options -join ' ') + " -Dclever.launch=$marker " + $target[0] + ' "' + $target[1] + '"'
    if ($target[0] -eq '-cp') { $line += ' icu.funkye.clever.CleverApplication' }
    # Shell execution creates an independent hidden console. Redirecting either
    # stream here can leave the caller's pipe open for the lifetime of the JVM.
    # Application logging already goes to CLEVER_LOG_HOME.
    $launch = New-Object Diagnostics.ProcessStartInfo
    $launch.FileName = $java
    $launch.Arguments = $line
    $launch.WorkingDirectory = $root
    $launch.UseShellExecute = $true
    $launch.WindowStyle = 'Hidden'
    $child = [Diagnostics.Process]::Start($launch)
    try {
        if ($child.WaitForExit(1000)) { throw 'Clever exited during startup. Check CLEVER_LOG_HOME or use run for diagnostics.' }
        $launched = Get-LaunchProcess -number $child.Id -marker $marker
        if (!$launched -or $child.HasExited) { throw 'Cannot confirm JVM command and launch identifier' }
        $stamp = $launched.StartTime.ToUniversalTime().Ticks
        [IO.File]::WriteAllText($pidFile, "$($child.Id) $stamp $marker")
        if (!(Get-CleverProcess)) { throw 'Cannot confirm JVM creation time from PID file' }
        Write-Host "Clever started (pid $($child.Id))"
    } catch {
        if (!$child.HasExited) { $child.Kill() }
        [IO.File]::Delete($pidFile)
        throw
    } finally { $child.Dispose() }
}

function Stop-Clever {
    $child = Get-CleverProcess
    if (!$child) {
        if ($operation -eq 'stop') { Write-Host 'Clever is not running'; exit 3 }
        return
    }
    try {
        $child.Kill()
        if (!$child.WaitForExit(30000)) { throw 'Clever did not stop within 30 seconds' }
        [IO.File]::Delete($pidFile)
        Write-Host 'Clever stopped'
    } finally { $child.Dispose() }
}

try {
    if ($operation -cnotin 'run','start','stop','restart','status' -or
        ($operation -ne 'run' -and $appArgs.Count)) {
        throw 'Usage: bin\clever.cmd {run|start|stop|restart|status}'
    }
    Set-Location -LiteralPath $root
    if ([IO.File]::ReadAllText((Join-Path $root 'meta\runtime')).Trim() -cne 'jvm') { throw 'Expected JVM distribution' }
    foreach ($dir in $run, $logs, (Join-Path $root 'data')) {
        $null = [IO.Directory]::CreateDirectory($dir)
        Assert-Directory $dir
    }
    if ($operation -eq 'run') { Start-Clever; exit 0 }
    if ($operation -eq 'status') {
        $current = Get-CleverProcess
        if (!$current) { Write-Host 'Clever not running'; exit 3 }
        Write-Host "Clever running (pid $($current.Id))"
        exit 0
    }
    $lock = [IO.File]::Open((Join-Path $run '.clever.lock'), 'OpenOrCreate', 'ReadWrite', 'None')
    try {
        if ($operation -ne 'start') { Stop-Clever }
        if ($operation -ne 'stop') { Start-Clever }
    } finally { $lock.Dispose() }
} catch {
    [Console]::Error.WriteLine($_.Exception.Message)
    exit 2
}
exit 0
