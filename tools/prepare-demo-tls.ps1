<#
.SYNOPSIS
    Generates the local TLS material for the StudyLink private-notes demo (Member 4, TLS 1.3, port 45404).

.DESCRIPTION
    Uses the JDK's keytool to create:

      server\local\host.p12            Host keystore: one EC P-256 private key and its self-signed
                                       certificate. Keep it on the host computer only.
      client\local\host-trust.p12      Client truststore: only the host's public certificate, no private
                                       key. Copy it to each student laptop.
      server\local\untrusted-host.p12  Only with -WithUntrustedDemoStore: a second, unrelated host identity
                                       for the certificate-rejection demo. Its certificate is never added
                                       to the truststore.

    The certificate's Subject Alternative Names (SANs) always contain DNS:localhost and IP:127.0.0.1, plus
    the IPv4 address of every active network adapter (unless -SkipLanDetection) and any -IpAddress and
    -DnsName values. A client accepts the host only if the address or name it connects to is one of them.

    Passwords are prompted for securely, twice each. They reach keytool only through the environment of
    the keytool process, and are never printed, logged, written to a file or placed on a command line.

    Existing stores are never overwritten unless -Force is given. With -Force every requested store is
    regenerated into temporary files first, and the old stores are replaced only after all steps succeed.

.PARAMETER IpAddress
    Extra IPv4 addresses for the certificate, for example the address students will type.
    A list is accepted: -IpAddress 192.168.1.50,10.0.0.5
.PARAMETER DnsName
    Extra host names for the certificate. Only useful if the student laptops can resolve the name.
.PARAMETER SkipLanDetection
    Do not add this computer's adapter addresses: use only localhost, 127.0.0.1, -IpAddress and -DnsName.
.PARAMETER WithUntrustedDemoStore
    Also create the untrusted keystore for the certificate-rejection demo. It uses the keystore password.
.PARAMETER Force
    Regenerate and replace existing stores. Student laptops then need the new host-trust.p12.
.PARAMETER ValidityDays
    How many days from now the certificates stay valid: 1 to 365, default 90.
.PARAMETER PasswordsFromEnvironment
    Read the passwords from STUDYLINK_KEYSTORE_PASSWORD and STUDYLINK_TRUSTSTORE_PASSWORD instead of
    prompting, for example when regenerating in a window where both are already set.
.PARAMETER ServerStore
    Keystore path. Default: server\local\host.p12 in the repository.
.PARAMETER ClientTrustStore
    Truststore path. Default: client\local\host-trust.p12 in the repository.
.PARAMETER UntrustedStore
    Untrusted demo keystore path. Default: server\local\untrusted-host.p12 in the repository.

.EXAMPLE
    powershell -ExecutionPolicy Bypass -File tools\prepare-demo-tls.ps1

    Prompts for both passwords and creates the two stores with this computer's addresses.
.EXAMPLE
    powershell -ExecutionPolicy Bypass -File tools\prepare-demo-tls.ps1 -IpAddress 192.168.1.50 -WithUntrustedDemoStore -Force

    Regenerates all three stores and adds 192.168.1.50 to the certificate.
#>
[CmdletBinding()]
param(
    [string[]] $IpAddress = @(),
    [string[]] $DnsName = @(),
    [switch] $SkipLanDetection,
    [switch] $WithUntrustedDemoStore,
    [switch] $Force,
    [ValidateRange(1, 365)]
    [int] $ValidityDays = 90,
    [switch] $PasswordsFromEnvironment,
    [string] $ServerStore,
    [string] $ClientTrustStore,
    [string] $UntrustedStore
)

Set-StrictMode -Version 3.0
$ErrorActionPreference = 'Stop'

$KeystorePasswordEnv = 'STUDYLINK_KEYSTORE_PASSWORD'
$TruststorePasswordEnv = 'STUDYLINK_TRUSTSTORE_PASSWORD'
# The only variable that carries a password to keytool. It is set on each keytool process, never here.
$KeytoolPasswordEnv = 'STUDYLINK_DEMO_TLS_STOREPASS'
$MinPasswordLength = 8
$HostAlias = 'studylink-host'
$UntrustedAlias = 'studylink-untrusted-host'
$HostDname = 'CN=StudyLink Demo Host, O=StudyLink'
$UntrustedDname = 'CN=StudyLink Untrusted Demo Host, O=StudyLink'
$KeytoolTimeoutMs = 120000
$Octet = '(25[0-5]|2[0-4][0-9]|1[0-9][0-9]|[1-9]?[0-9])'
$IPv4Pattern = '^' + $Octet + '(\.' + $Octet + '){3}$'
$DnsLabel = '[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?'
$DnsPattern = '^' + $DnsLabel + '(\.' + $DnsLabel + ')*$'

$RepoRoot = [System.IO.Path]::GetFullPath((Split-Path -Parent $PSScriptRoot))
# Temporary files of this run, deleted at the end whatever happens.
$StagedFiles = New-Object System.Collections.Generic.List[string]
# Stores already replaced by this run, reported if a later step fails.
$PublishedFiles = New-Object System.Collections.Generic.List[string]
$AllPublished = $false

# -----------------------------------------------------------------------------------------------------
# Helpers
# -----------------------------------------------------------------------------------------------------

function Resolve-StorePath([string] $Value, [string] $Default) {
    if ([string]::IsNullOrWhiteSpace($Value)) {
        $Value = $Default
    }
    $path = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($Value)
    return [System.IO.Path]::GetFullPath($path)
}

# The value for config\studylink.properties: relative to the repository root when possible, with forward
# slashes (a backslash is an escape character in a .properties file).
function Get-ConfigValue([string] $Path) {
    $root = $RepoRoot.TrimEnd([char[]]@('\', '/')) + [System.IO.Path]::DirectorySeparatorChar
    if ($Path.StartsWith($root, [System.StringComparison]::OrdinalIgnoreCase)) {
        $Path = $Path.Substring($root.Length)
    }
    return $Path.Replace('\', '/')
}

# Splits "-IpAddress a,b" values: powershell -File passes a comma list as one string.
function Split-ListArgument([string[]] $Values) {
    $items = @()
    foreach ($value in $Values) {
        if ($null -ne $value) {
            $items += @($value -split '[,;\s]+' | Where-Object { $_ -ne '' })
        }
    }
    return $items
}

function Test-IPv4Address([string] $Value) {
    if ($Value -notmatch $IPv4Pattern) {
        if ($Value.Contains(':')) {
            throw "-IpAddress '$Value' is not an IPv4 address. StudyLink runs on IPv4 only."
        }
        throw "-IpAddress '$Value' is not a valid IPv4 address (four numbers 0-255, no leading zeros)."
    }
    $first = [int]($Value.Split('.')[0])
    if ($Value -eq '0.0.0.0' -or $Value -eq '255.255.255.255' -or ($first -ge 224 -and $first -le 239)) {
        throw "-IpAddress '$Value' is not an address a student can connect to."
    }
}

function Test-DnsName([string] $Value) {
    if ($Value -match '^[0-9.]+$') {
        throw "-DnsName '$Value' looks like an IP address: pass it with -IpAddress instead."
    }
    if ($Value.Length -gt 253 -or $Value -notmatch $DnsPattern) {
        throw "-DnsName '$Value' is not a valid host name (letters, digits, hyphens and dots only)."
    }
}

# IPv4 addresses of the adapters that are up, without loopback (127.x) and link-local (169.254.x).
function Get-AdapterAddresses {
    $found = @()
    foreach ($nic in [System.Net.NetworkInformation.NetworkInterface]::GetAllNetworkInterfaces()) {
        if ($nic.OperationalStatus -ne [System.Net.NetworkInformation.OperationalStatus]::Up) { continue }
        if ($nic.NetworkInterfaceType -eq [System.Net.NetworkInformation.NetworkInterfaceType]::Loopback) { continue }
        foreach ($unicast in $nic.GetIPProperties().UnicastAddresses) {
            if ($unicast.Address.AddressFamily -ne [System.Net.Sockets.AddressFamily]::InterNetwork) { continue }
            $text = $unicast.Address.ToString()
            if ($text.StartsWith('127.') -or $text.StartsWith('169.254.')) { continue }
            $found += [pscustomobject]@{ Address = $text; Adapter = "$($nic.Name) - $($nic.Description)" }
        }
    }
    return $found
}

function Find-Keytool {
    if ($env:JAVA_HOME) {
        foreach ($name in @('keytool.exe', 'keytool')) {
            $candidate = Join-Path (Join-Path $env:JAVA_HOME 'bin') $name
            if (Test-Path -LiteralPath $candidate -PathType Leaf) {
                return $candidate
            }
        }
    }
    $command = Get-Command keytool -CommandType Application -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($null -ne $command) {
        return $command.Path
    }
    throw 'keytool was not found. Install JDK 21 and set JAVA_HOME, or put the JDK bin folder on PATH for this window.'
}

# Quotes one argument for a Windows command line (the rules the Java launcher uses).
function ConvertTo-ProcessArgument([string] $Value) {
    if ($Value.Length -gt 0 -and $Value.IndexOfAny([char[]]@(' ', "`t", '"')) -lt 0) {
        return $Value
    }
    $backslash = [char]92
    $quote = [char]34
    $builder = New-Object System.Text.StringBuilder
    [void]$builder.Append($quote)
    $pending = 0
    foreach ($ch in $Value.ToCharArray()) {
        if ($ch -eq $backslash) {
            $pending++
            continue
        }
        if ($ch -eq $quote) {
            [void]$builder.Append($backslash, 2 * $pending + 1)
        } elseif ($pending -gt 0) {
            [void]$builder.Append($backslash, $pending)
        }
        [void]$builder.Append($ch)
        $pending = 0
    }
    [void]$builder.Append($backslash, 2 * $pending)
    [void]$builder.Append($quote)
    return $builder.ToString()
}

# Runs keytool with standard input closed, so it can never wait for a prompt. The store password, if
# any, is placed only in the environment of the keytool process. Returns keytool's output.
function Invoke-Keytool([string[]] $Arguments, [string] $StorePassword) {
    $info = New-Object System.Diagnostics.ProcessStartInfo
    $info.FileName = $script:Keytool
    $info.Arguments = (@($Arguments | ForEach-Object { ConvertTo-ProcessArgument $_ })) -join ' '
    $info.UseShellExecute = $false
    $info.CreateNoWindow = $true
    $info.RedirectStandardInput = $true
    $info.RedirectStandardOutput = $true
    $info.RedirectStandardError = $true
    foreach ($name in @($KeystorePasswordEnv, $TruststorePasswordEnv, $KeytoolPasswordEnv)) {
        if ($info.EnvironmentVariables.ContainsKey($name)) {
            $info.EnvironmentVariables.Remove($name)
        }
    }
    if ($StorePassword) {
        $info.EnvironmentVariables[$KeytoolPasswordEnv] = $StorePassword
    }
    $process = [System.Diagnostics.Process]::Start($info)
    try {
        $process.StandardInput.Close()
        $stdout = $process.StandardOutput.ReadToEndAsync()
        $stderr = $process.StandardError.ReadToEndAsync()
        if (-not $process.WaitForExit($KeytoolTimeoutMs)) {
            try { $process.Kill() } catch { }
            throw "keytool $($Arguments[0]) did not finish within $($KeytoolTimeoutMs / 1000) seconds."
        }
        $process.WaitForExit()
        $output = ($stdout.Result + $stderr.Result).Trim()
        if ($process.ExitCode -ne 0) {
            throw "keytool $($Arguments[0]) failed (exit code $($process.ExitCode)): $output"
        }
        return $output
    } finally {
        $process.Dispose()
    }
}

function ConvertTo-PlainText([System.Security.SecureString] $Secure) {
    return [System.Net.NetworkCredential]::new('', $Secure).Password
}

# Returns why a password is not acceptable, or $null. Never includes the password itself.
function Get-PasswordProblem([string] $Password, [string] $KeystorePassword) {
    if ([string]::IsNullOrEmpty($Password) -or $Password.Length -lt $MinPasswordLength) {
        return "must be at least $MinPasswordLength characters long"
    }
    if ([string]::IsNullOrWhiteSpace($Password)) {
        return 'must not consist only of spaces'
    }
    if ($null -ne $KeystorePassword -and $Password -ieq $KeystorePassword) {
        return 'must be different from the keystore password (students receive the truststore password)'
    }
    return $null
}

function Read-NewPassword([string] $Label, [string] $KeystorePassword) {
    for ($attempt = 1; $attempt -le 3; $attempt++) {
        $first = ConvertTo-PlainText (Read-Host -AsSecureString -Prompt "  New $Label password")
        $second = ConvertTo-PlainText (Read-Host -AsSecureString -Prompt "  Repeat the $Label password")
        if ($first -cne $second) {
            Write-Host '  The two entries are different. Try again.'
            continue
        }
        $problem = Get-PasswordProblem $first $KeystorePassword
        if ($null -ne $problem) {
            Write-Host "  The $Label password $problem. Try again."
            continue
        }
        return $first
    }
    throw "No acceptable $Label password was entered."
}

function Get-EnvironmentPassword([string] $Name, [string] $KeystorePassword) {
    $value = [System.Environment]::GetEnvironmentVariable($Name)
    if ([string]::IsNullOrEmpty($value)) {
        throw "-PasswordsFromEnvironment was given, but $Name is not set in this window."
    }
    $problem = Get-PasswordProblem $value $KeystorePassword
    if ($null -ne $problem) {
        throw "$Name $problem."
    }
    return $value
}

function New-StagedPath([string] $Directory, [string] $FileName) {
    $path = Join-Path $Directory ('{0}.{1}.tmp' -f $FileName, $script:RunTag)
    $script:StagedFiles.Add($path)
    return $path
}

function New-HostIdentity([string] $Store, [string] $Alias, [string] $Dname, [string] $San, [string] $Password) {
    # Starts one day in the past, so a laptop whose clock is a little behind still accepts the certificate.
    [void](Invoke-Keytool @('-genkeypair', '-alias', $Alias,
            '-keyalg', 'EC', '-groupname', 'secp256r1', '-sigalg', 'SHA256withECDSA',
            '-dname', $Dname,
            '-ext', $San,
            '-ext', 'KeyUsage:critical=digitalSignature',
            '-ext', 'ExtendedKeyUsage=serverAuth',
            '-startdate', '-1d', '-validity', [string]($ValidityDays + 1),
            '-storetype', 'PKCS12', '-keystore', $Store,
            '-storepass:env', $KeytoolPasswordEnv) $Password)
}

function Export-HostCertificate([string] $Store, [string] $Alias, [string] $Password, [string] $CertFile) {
    [void](Invoke-Keytool @('-exportcert', '-alias', $Alias,
            '-storetype', 'PKCS12', '-keystore', $Store,
            '-storepass:env', $KeytoolPasswordEnv, '-file', $CertFile) $Password)
    return New-Object System.Security.Cryptography.X509Certificates.X509Certificate2 -ArgumentList $CertFile
}

function Get-Sha256Fingerprint($Certificate) {
    $sha = [System.Security.Cryptography.SHA256]::Create()
    try {
        return (@($sha.ComputeHash($Certificate.RawData) | ForEach-Object { $_.ToString('X2') })) -join ':'
    } finally {
        $sha.Dispose()
    }
}

# Checks, independently of keytool, that the certificate really lists every requested name.
function Assert-CertificateNames($Certificate, [string[]] $Values) {
    $extension = $Certificate.Extensions | Where-Object { $_.Oid.Value -eq '2.5.29.17' } | Select-Object -First 1
    if ($null -eq $extension) {
        throw 'The generated certificate has no Subject Alternative Name extension.'
    }
    $decoded = $extension.Format($false)
    foreach ($value in $Values) {
        if ($decoded -notmatch ('(?<![\w.])' + [regex]::Escape($value) + '(?![\w.])')) {
            throw "The generated certificate does not list '$value' as a Subject Alternative Name."
        }
    }
}

function Publish-StagedFile([string] $Staged, [string] $Final) {
    if ([System.IO.File]::Exists($Final)) {
        [System.IO.File]::Replace($Staged, $Final, [NullString]::Value)
    } else {
        [System.IO.File]::Move($Staged, $Final)
    }
    [void]$script:StagedFiles.Remove($Staged)
    $script:PublishedFiles.Add($Final)
}

# -----------------------------------------------------------------------------------------------------
# Main
# -----------------------------------------------------------------------------------------------------

function Invoke-Main {
    Write-Host 'StudyLink demo TLS setup (private notes over TLS 1.3)'
    Write-Host ''

    # 1. Where the stores go.
    $serverPath = Resolve-StorePath $ServerStore (Join-Path $RepoRoot 'server\local\host.p12')
    $trustPath = Resolve-StorePath $ClientTrustStore (Join-Path $RepoRoot 'client\local\host-trust.p12')
    $untrustedPath = Resolve-StorePath $UntrustedStore (Join-Path $RepoRoot 'server\local\untrusted-host.p12')
    $targets = @($serverPath, $trustPath)
    if ($WithUntrustedDemoStore) {
        $targets += $untrustedPath
    }
    $distinct = @($targets | ForEach-Object { $_.ToLowerInvariant() } | Sort-Object -Unique)
    if ($distinct.Count -ne $targets.Count) {
        throw 'The keystore, truststore and untrusted keystore paths must all be different.'
    }

    # 2. Subject Alternative Names.
    $dnsNames = New-Object System.Collections.Generic.List[string]
    $ipAddresses = New-Object System.Collections.Generic.List[string]
    $sources = @{}
    $dnsNames.Add('localhost')
    $sources['DNS:localhost'] = 'always included'
    $ipAddresses.Add('127.0.0.1')
    $sources['IP:127.0.0.1'] = 'always included'

    $explicitIps = @(Split-ListArgument $IpAddress)
    $explicitNames = @(Split-ListArgument $DnsName | ForEach-Object { $_.ToLowerInvariant() })
    foreach ($ip in $explicitIps) { Test-IPv4Address $ip }
    foreach ($name in $explicitNames) { Test-DnsName $name }

    if ($SkipLanDetection) {
        Write-Host 'Network adapters: not checked (-SkipLanDetection).'
    } else {
        $detected = @()
        try {
            $detected = @(Get-AdapterAddresses)
        } catch {
            Write-Host "WARNING: this computer's network addresses could not be read ($($_.Exception.Message))."
        }
        foreach ($entry in $detected) {
            if (-not $ipAddresses.Contains($entry.Address)) {
                $ipAddresses.Add($entry.Address)
                $sources["IP:$($entry.Address)"] = "adapter $($entry.Adapter)"
            }
        }
        if ($detected.Count -eq 0 -and $explicitIps.Count -eq 0) {
            Write-Host 'WARNING: no LAN IPv4 address was found, so only this computer will be able to verify the host.'
            Write-Host '         Connect to the classroom network and run this again, or pass -IpAddress.'
        }
    }
    foreach ($ip in $explicitIps) {
        if (-not $ipAddresses.Contains($ip)) {
            $ipAddresses.Add($ip)
            $sources["IP:$ip"] = '-IpAddress'
        }
    }
    foreach ($name in $explicitNames) {
        if (-not $dnsNames.Contains($name)) {
            $dnsNames.Add($name)
            $sources["DNS:$name"] = '-DnsName'
        }
    }
    $sanEntries = @($dnsNames | ForEach-Object { "DNS:$_" }) + @($ipAddresses | ForEach-Object { "IP:$_" })
    $sanExtension = 'SAN=' + ($sanEntries -join ',')

    Write-Host 'The certificate will be valid for these names (Subject Alternative Names):'
    foreach ($entry in $sanEntries) {
        Write-Host ('  {0,-22} {1}' -f $entry, $sources[$entry])
    }
    Write-Host ''

    # 3. Never overwrite without -Force.
    foreach ($target in $targets) {
        if (Test-Path -LiteralPath $target -PathType Container) {
            throw "$target is a folder, not a store file."
        }
    }
    $existing = @($targets | Where-Object { Test-Path -LiteralPath $_ -PathType Leaf })
    if ($existing.Count -gt 0 -and -not $Force) {
        $list = ($existing | ForEach-Object { "  $_" }) -join [Environment]::NewLine
        throw ("These stores already exist, so nothing was changed:" + [Environment]::NewLine + $list +
               [Environment]::NewLine + 'To replace them, run this again with -Force. Student laptops then need the new host-trust.p12.')
    }
    if (-not $WithUntrustedDemoStore -and (Test-Path -LiteralPath $untrustedPath -PathType Leaf)) {
        Write-Host "Note: $untrustedPath already exists and is left unchanged."
    }

    # 4. keytool.
    $script:Keytool = Find-Keytool
    $version = ''
    try {
        $version = (Invoke-Keytool @('-version') $null)
    } catch {
        $version = ''
    }
    if ($version -notmatch 'keytool (\d+)' -or [int]$Matches[1] -lt 21) {
        throw "$($script:Keytool) is not the keytool of JDK 21 or newer. Set JAVA_HOME to a JDK 21 for this window."
    }
    Write-Host "Using $version ($($script:Keytool))"
    Write-Host ''

    # 5. Passwords: prompted (or taken from the environment), never shown.
    if ($PasswordsFromEnvironment) {
        $keystorePassword = Get-EnvironmentPassword $KeystorePasswordEnv $null
        $truststorePassword = Get-EnvironmentPassword $TruststorePasswordEnv $keystorePassword
        Write-Host "Passwords: taken from $KeystorePasswordEnv and $TruststorePasswordEnv."
    } else {
        Write-Host "Choose two different passwords of at least $MinPasswordLength characters. Nothing you type is shown."
        Write-Host 'Keystore password: protects the host private key. Only the host operator needs it.'
        $keystorePassword = Read-NewPassword 'keystore' $null
        Write-Host 'Truststore password: shared with the students together with host-trust.p12.'
        $truststorePassword = Read-NewPassword 'truststore' $keystorePassword
    }
    Write-Host ''

    # 6. Generate everything into temporary files next to the final locations.
    foreach ($target in $targets) {
        [void][System.IO.Directory]::CreateDirectory([System.IO.Path]::GetDirectoryName($target))
    }
    $script:RunTag = [guid]::NewGuid().ToString('N').Substring(0, 8)
    $serverDir = [System.IO.Path]::GetDirectoryName($serverPath)
    $stagedServer = New-StagedPath $serverDir ([System.IO.Path]::GetFileName($serverPath))
    $stagedTrust = New-StagedPath ([System.IO.Path]::GetDirectoryName($trustPath)) ([System.IO.Path]::GetFileName($trustPath))
    $certFile = New-StagedPath $serverDir 'host-certificate.cer'

    Write-Host 'Generating the host key pair and certificate...'
    New-HostIdentity $stagedServer $HostAlias $HostDname $sanExtension $keystorePassword
    $certificate = Export-HostCertificate $stagedServer $HostAlias $keystorePassword $certFile
    Assert-CertificateNames $certificate (@($dnsNames) + @($ipAddresses))

    Write-Host 'Creating the client truststore (public certificate only)...'
    [void](Invoke-Keytool @('-importcert', '-noprompt', '-alias', $HostAlias, '-file', $certFile,
            '-storetype', 'PKCS12', '-keystore', $stagedTrust,
            '-storepass:env', $KeytoolPasswordEnv) $truststorePassword)

    $untrustedCertificate = $null
    if ($WithUntrustedDemoStore) {
        Write-Host 'Generating the untrusted demo identity (never added to the truststore)...'
        $stagedUntrusted = New-StagedPath ([System.IO.Path]::GetDirectoryName($untrustedPath)) ([System.IO.Path]::GetFileName($untrustedPath))
        $untrustedCertFile = New-StagedPath $serverDir 'untrusted-certificate.cer'
        New-HostIdentity $stagedUntrusted $UntrustedAlias $UntrustedDname $sanExtension $keystorePassword
        $untrustedCertificate = Export-HostCertificate $stagedUntrusted $UntrustedAlias $keystorePassword $untrustedCertFile
    }

    # 7. Every step succeeded: replace the old stores.
    Publish-StagedFile $stagedServer $serverPath
    Publish-StagedFile $stagedTrust $trustPath
    if ($WithUntrustedDemoStore) {
        Publish-StagedFile $stagedUntrusted $untrustedPath
    }
    $script:AllPublished = $true

    # 8. Summary and next steps.
    $fingerprint = Get-Sha256Fingerprint $certificate
    $serverValue = Get-ConfigValue $serverPath
    $trustValue = Get-ConfigValue $trustPath
    Write-Host ''
    Write-Host 'Done. Created:'
    Write-Host "  Host keystore (keep on this computer):      $serverPath"
    Write-Host "  Client truststore (copy to student laptops): $trustPath"
    if ($WithUntrustedDemoStore) {
        Write-Host "  Untrusted demo keystore (rejection demo):    $untrustedPath"
    }
    Write-Host ''
    Write-Host "  Certificate:         $($certificate.Subject)"
    Write-Host ('  Valid until:         {0:yyyy-MM-dd HH:mm} (local time)' -f $certificate.NotAfter)
    Write-Host "  SHA-256 fingerprint: $fingerprint"
    if ($null -ne $untrustedCertificate) {
        Write-Host "  Untrusted demo certificate fingerprint (must differ): $(Get-Sha256Fingerprint $untrustedCertificate)"
    }

    $nextSteps = @'

Next steps<<HEADING>>

1. In config\studylink.properties (if it does not exist, copy config\studylink.example.properties to it),
   set these two lines:
       tls.serverStore=<<SERVER>>
       tls.clientTrustStore=<<TRUST>>
   For other computers to connect, also set server.host to this computer's LAN address (README section 8).

2. Server window (PowerShell):
       $env:STUDYLINK_KEYSTORE_PASSWORD = [System.Net.NetworkCredential]::new('', (Read-Host -AsSecureString 'Keystore password')).Password
       java -jar server\target\studylink-server.jar
   The banner must show "M4 ... LISTENING on ... (TLSv1.3)".

3. Client window (a second PowerShell):
       $env:STUDYLINK_TRUSTSTORE_PASSWORD = [System.Net.NetworkCredential]::new('', (Read-Host -AsSecureString 'Truststore password')).Password
       java -jar client\target\studylink-client.jar

4. Student laptops: copy only host-trust.p12 (never host.p12) into client\local\, give students the
   truststore password separately, and have them compare the SHA256 line of
       keytool -list -v -keystore client\local\host-trust.p12 -storepass:env STUDYLINK_TRUSTSTORE_PASSWORD
   with the fingerprint above.

The password variables last only as long as the PowerShell window. Do not use setx: it saves the
password permanently in plain text. If this computer's address changes, run this script again with
-Force and copy the new host-trust.p12 to the students.
'@
    $heading = ':'
    if (-not [System.IO.Path]::IsPathRooted($serverValue) -and -not [System.IO.Path]::IsPathRooted($trustValue)) {
        $heading = ' (start the jars from the repository root: these paths are relative to it):'
    }
    Write-Host $nextSteps.Replace('<<HEADING>>', $heading).Replace('<<SERVER>>', $serverValue).Replace('<<TRUST>>', $trustValue)

    if ($WithUntrustedDemoStore) {
        $rejectionDemo = @'

Certificate-rejection demo: stop the server, set
       tls.serverStore=<<UNTRUSTED>>
   and start it again with the same keystore password. A client that sends a private note is refused
   ("The host's identity could not be verified") and nothing is sent. Afterwards set tls.serverStore
   back to <<SERVER>> and restart the server.
'@
        Write-Host $rejectionDemo.Replace('<<UNTRUSTED>>', (Get-ConfigValue $untrustedPath)).Replace('<<SERVER>>', $serverValue)
    }
}

$exitCode = 0
try {
    Invoke-Main
} catch {
    [Console]::Error.WriteLine('')
    [Console]::Error.WriteLine("ERROR: $($_.Exception.Message)")
    if ($AllPublished) {
        [Console]::Error.WriteLine('The stores were created, but the summary could not be shown.')
    } elseif ($PublishedFiles.Count -eq 0) {
        [Console]::Error.WriteLine('No store was created or changed.')
    } else {
        [Console]::Error.WriteLine('Only some stores were replaced: ' + ($PublishedFiles -join ', '))
        [Console]::Error.WriteLine('They no longer match. Run this script again with -Force.')
    }
    $exitCode = 1
} finally {
    foreach ($file in @($StagedFiles)) {
        if (Test-Path -LiteralPath $file) {
            Remove-Item -LiteralPath $file -Force -ErrorAction SilentlyContinue
        }
    }
}
exit $exitCode
