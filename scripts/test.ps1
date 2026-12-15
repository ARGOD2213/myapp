# Runs backend tests. Integration tests start their own throw-away PostgreSQL (and Redis) containers with
# Testcontainers, so Docker Desktop must be running; no local database or password is needed.
# Usage: .\scripts\test.ps1                      (all services)
#        .\scripts\test.ps1 -Service core-service [-Tests 'Postgres*']
param([string]$Service = "", [string]$Tests = "")
Set-Location (Split-Path $PSScriptRoot -Parent)
$args = @('-B')
if ($Service) { $args += @('-pl', "services/$Service", '-am') }
$args += 'test'
if ($Tests) { $args += "-Dtest=$Tests"; $args += '-Dsurefire.failIfNoSpecifiedTests=false' }
.\mvnw.cmd @args
