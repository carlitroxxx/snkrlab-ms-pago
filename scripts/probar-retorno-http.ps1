param(
    [string]$MySqlUrl = 'jdbc:mysql://127.0.0.1:33361/snkrlab_fase3_test',
    [switch]$SinConexion
)

$ErrorActionPreference = 'Stop'
if ($MySqlUrl -notmatch '^jdbc:mysql://127\.0\.0\.1:[0-9]+/snkrlab_fase3_test(\?.*)?$') {
    throw 'Solo se admite la base MySQL local aislada snkrlab_fase3_test'
}
$pagoRepo = Split-Path -Parent $PSScriptRoot
$workspace = Split-Path -Parent $pagoRepo
$carritoRepo = Join-Path $workspace 'snkrlab-ms-carrito'
if (-not (Test-Path -LiteralPath (Join-Path $carritoRepo 'pom.xml'))) {
    throw 'Se necesita el checkout vecino de snkrlab-ms-carrito'
}
$mavenExe = (Get-Command mvn.cmd -ErrorAction Stop).Source
$mavenOptions = @()
if ($SinConexion) { $mavenOptions += '-o' }
$previousTestUrl = $env:SNKRLAB_MYSQL_TEST_URL
try {
    # Compila el controlador real, incluyendo su diagnostico actual. No copia fuentes ni lo simula.
    & $mavenExe @mavenOptions -f (Join-Path $carritoRepo 'pom.xml') '-DskipTests' compile
    if ($LASTEXITCODE -ne 0) { throw 'No se pudo compilar Carrito' }
    $env:SNKRLAB_MYSQL_TEST_URL = $MySqlUrl
    Push-Location -LiteralPath $pagoRepo
    try {
        & $mavenExe @mavenOptions '-Dtest=RetornoWebpayHttpMySqlTest' test
        if ($LASTEXITCODE -ne 0) { throw 'Fallo la suite HTTP de retorno Webpay' }
    } finally { Pop-Location }
} finally {
    $env:SNKRLAB_MYSQL_TEST_URL = $previousTestUrl
}
