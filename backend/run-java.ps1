param([switch]$Test)
$ErrorActionPreference = 'Stop'
Push-Location $PSScriptRoot
try {
    $jdk = $env:JAVA_HOME
    if (!$jdk -and (Get-Command javac -ErrorAction SilentlyContinue)) {
        $jdk = Split-Path (Split-Path (Get-Command javac).Source)
    }
    if (!$jdk) {
        $jdk = (Get-ChildItem 'C:\Program Files\Microsoft\jdk-*' -Directory | Sort-Object Name -Descending | Select-Object -First 1).FullName
    }
    if (!(Test-Path "$jdk\bin\javac.exe")) { throw 'Set JAVA_HOME to JDK 11 or newer.' }
    New-Item -ItemType Directory -Force target/classes | Out-Null
    $jar = 'target/gson-2.11.0.jar'
    if (!(Test-Path $jar)) {
        Invoke-WebRequest -UseBasicParsing 'https://repo.maven.apache.org/maven2/com/google/code/gson/gson/2.11.0/gson-2.11.0.jar' -OutFile $jar
    }
    if ((Get-FileHash $jar).Hash -ne '57928D6E5A6EDEB2ABD3770A8F95BA44DCE45F3B23B7A9DC2B309C581552A78B') {
        throw 'Unexpected Gson checksum'
    }
    $driver = 'target/postgresql-42.7.7.jar'
    if (!(Test-Path $driver)) {
        Invoke-WebRequest -UseBasicParsing 'https://repo.maven.apache.org/maven2/org/postgresql/postgresql/42.7.7/postgresql-42.7.7.jar' -OutFile $driver
    }
    if ((Get-FileHash $driver).Hash -ne '157963D60AE66D607E09466E8C0CDF8087E9CB20D0159899FFCA96BCA2528460') {
        throw 'Unexpected PostgreSQL driver checksum'
    }
    $sources = @(Get-ChildItem src/main/java -Recurse -Filter *.java)
    $main = 'travel.Server'
    if ($Test) {
        $sources += Get-ChildItem src/test/java -Recurse -Filter *.java
        $main = 'travel.ServerTest'
    }
    & "$jdk\bin\javac.exe" --release 11 -encoding UTF-8 -cp $jar -d target/classes $sources.FullName
    if ($LASTEXITCODE) { throw 'Compilation failed' }
    & "$jdk\bin\java.exe" "-Dfile.encoding=UTF-8" -cp "target/classes;$jar;$driver" $main
    if ($LASTEXITCODE) { throw 'Execution failed' }
} finally { Pop-Location }
