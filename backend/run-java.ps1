param([switch]$Test)
$ErrorActionPreference = 'Stop'
Push-Location $PSScriptRoot
$previousJavaHome = $env:JAVA_HOME
try {
    $portable = Get-ChildItem -Path .tools -Directory -Filter 'jdk21*' -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($portable) { $env:JAVA_HOME = $portable.FullName }
    $maven = Get-ChildItem -Path '.tools/apache-maven-*/bin/mvn.cmd' -ErrorAction SilentlyContinue | Select-Object -First 1
    if (!$maven) { $maven = Get-Command mvn.cmd -ErrorAction SilentlyContinue }
    if (!$maven) { throw 'Install JDK 21 and Maven 3.9+ or unpack them under backend/.tools.' }
    $command = if ($maven -is [System.IO.FileInfo]) { $maven.FullName } else { $maven.Source }
    if ($Test) {
        & $command -B -ntp test
    } else {
        & $command -B -ntp -DskipTests package
        if ($LASTEXITCODE) { throw 'Maven build failed' }
        $java = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME 'bin/java.exe' } else { 'java.exe' }
        & $java -jar target/trip-planner-1.0.0.jar
    }
    if ($LASTEXITCODE) { throw 'Execution failed' }
} finally {
    $env:JAVA_HOME = $previousJavaHome
    Pop-Location
}
