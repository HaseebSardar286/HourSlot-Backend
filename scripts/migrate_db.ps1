# Copies the whole Postgres database from the current host (DATABASE_* in .env)
# to a new one (NEW_DATABASE_* in .env). Nothing in the source is changed.
#
#   powershell -File scripts\migrate_db.ps1            # check only (default)
#   powershell -File scripts\migrate_db.ps1 -Copy      # check, back up, copy, verify
#
# Steps: read .env -> check both servers + target extensions -> pg_dump source to
# backups\ -> pg_restore into target -> compare row counts table by table.

param([switch]$Copy)
$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot -Parent

# --- .env ---------------------------------------------------------------------
$envVars = @{}
foreach ($line in Get-Content (Join-Path $root '.env')) {
  if ($line -match '^\s*#' -or $line -notmatch '=') { continue }
  $k, $v = $line -split '=', 2
  $envVars[$k.Trim()] = $v.Trim().Trim('"').Trim("'")
}

function Get-Conn([string]$prefix) {
  $url = $envVars["${prefix}DATABASE_URL"]
  if (-not $url) { throw "Missing ${prefix}DATABASE_URL in .env" }
  $u = [Uri](($url -replace '^jdbc:', '') -replace '^postgres(ql)?', 'http')
  $port = if ($u.Port -gt 0 -and $u.Port -ne 80) { $u.Port } else { 5432 }
  $ssl = if ($u.Query -match 'sslmode=(\w+)') { $Matches[1] } else { 'require' }
  [pscustomobject]@{
    Host = $u.Host; Port = $port; Db = $u.AbsolutePath.TrimStart('/'); Ssl = $ssl
    User = $envVars["${prefix}DATABASE_USER"]; Password = $envVars["${prefix}DATABASE_PASSWORD"]
  }
}

$bin = Split-Path (Get-ChildItem "$env:USERPROFILE\scoop\apps" -Recurse -Filter psql.exe | Select-Object -First 1).FullName
$psql = Join-Path $bin 'psql.exe'; $dump = Join-Path $bin 'pg_dump.exe'; $restore = Join-Path $bin 'pg_restore.exe'

function ConnStr($c) { "host=$($c.Host) port=$($c.Port) dbname=$($c.Db) user=$($c.User) sslmode=$($c.Ssl) connect_timeout=20" }
function Q($c, [string]$sql) {
  $env:PGPASSWORD = $c.Password
  $out = & $psql (ConnStr $c) -X -A -t -v ON_ERROR_STOP=1 -c $sql 2>&1
  if ($LASTEXITCODE -ne 0) { throw "Query failed on $($c.Host): $out" }
  ($out | Out-String).Trim()
}

$src = Get-Conn ''
$dst = Get-Conn 'NEW_'
if ($src.Host -eq $dst.Host -and $src.Db -eq $dst.Db) { throw 'Source and target are the same database.' }

# --- checks -------------------------------------------------------------------
Write-Host "Source: $($src.Host) / $($src.Db)"
Write-Host "Target: $($dst.Host) / $($dst.Db)"
Write-Host ("Source version: " + (Q $src 'show server_version'))
Write-Host ("Target version: " + (Q $dst 'show server_version'))

$targetTables = [int](Q $dst "select count(*) from information_schema.tables where table_schema='public'")
if ($targetTables -gt 0) {
  throw "Target already has $targetTables tables in 'public'. Use an empty database (nothing was changed)."
}

$needed = (Q $src "select string_agg(extname, ',') from pg_extension where extname <> 'plpgsql'") -split ','
$available = (Q $dst "select string_agg(name, ',') from pg_available_extensions") -split ','
$missing = $needed | Where-Object { $_ -and ($available -notcontains $_) }
if ($missing) { throw "Target does not offer these extensions used by the app: $($missing -join ', '). Nothing was changed." }
Write-Host "Extensions OK on target: $($needed -join ', ')"

if (-not $Copy) { Write-Host "`nChecks passed. Run again with -Copy to copy the data."; exit 0 }

# --- back up source -------------------------------------------------------------
$backups = Join-Path $root 'backups'
New-Item -ItemType Directory -Force $backups | Out-Null
$file = Join-Path $backups ("source-{0:yyyyMMdd-HHmm}.dump" -f (Get-Date))
$env:PGPASSWORD = $src.Password
& $dump (ConnStr $src) -Fc --no-owner --no-acl -f $file
if ($LASTEXITCODE -ne 0) { throw 'pg_dump failed; nothing was changed on the target.' }
Write-Host "Backup written: $file ($([math]::Round((Get-Item $file).Length / 1MB, 1)) MB)"

# --- restore into target ----------------------------------------------------------
foreach ($ext in $needed) { if ($ext) { Q $dst "create extension if not exists $ext" | Out-Null } }
$env:PGPASSWORD = $dst.Password
& $restore -d (ConnStr $dst) --no-owner --no-acl --single-transaction --exit-on-error $file
if ($LASTEXITCODE -ne 0) { throw 'pg_restore failed and was rolled back; the target is unchanged. Source is untouched.' }

# --- verify --------------------------------------------------------------------
$countSql = @"
select string_agg(t || '=' || n, ';' order by t) from (
  select table_name t, (xpath('/row/c/text()', query_to_xml(format('select count(*) c from public.%I', table_name), false, true, '')))[1]::text n
  from information_schema.tables where table_schema='public' and table_type='BASE TABLE') s
"@
$a = Q $src $countSql; $b = Q $dst $countSql
if ($a -eq $b) {
  Write-Host "Verified: every table has the same row count on both servers."
  Write-Host "Next: point DATABASE_* in .env at the new server and restart the backend."
} else {
  $sa = @{}; foreach ($p in $a -split ';') { $k, $v = $p -split '='; $sa[$k] = $v }
  foreach ($p in $b -split ';') { $k, $v = $p -split '='; if ($sa[$k] -ne $v) { Write-Warning "$k : source $($sa[$k]) / target $v" } }
  throw 'Row counts differ (listed above). Keep using the old database until this is resolved.'
}
