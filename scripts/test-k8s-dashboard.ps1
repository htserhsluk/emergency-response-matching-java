. "$PSScriptRoot/k8s-common.ps1"
$api=Start-KubeForward api 19080 8080
$base='http://127.0.0.1:19080'
$tag=[Guid]::NewGuid().ToString('N')
function Send-DemoRecord([string]$Path,$Value,[string]$Key) {
    Invoke-RestMethod "$base/$Path" -Method Post -Headers @{'Idempotency-Key'="$tag-$Key"} -ContentType application/json -Body ($Value|ConvertTo-Json -Compress) -TimeoutSec 8
}
try {
    $config=Invoke-RestMethod "$base/web-config"
    if (!$config.attribution) {throw 'Missing map attribution'}
    foreach ($file in 'map.js','app.js','styles.css','vendor/leaflet/leaflet.js') {
        if ((Invoke-WebRequest "$base/$file").StatusCode -ne 200) {throw "Missing asset $file"}
    }
    $lon=Get-Random -Minimum -150 -Maximum 150
    $supply=Send-DemoRecord resources @{type='TRANSPORTATION';availability=$true;location=@{latitude=15;longitude=$lon}} supply
    $pins=Invoke-RestMethod "$base/map/locations?type=TRANSPORTATION"
    if(!$pins.items.Count){throw 'Expected saved locations'}
    $item=Send-DemoRecord requests @{type='TRANSPORTATION';details='Dashboard fixture';location=@{latitude=14;longitude=$lon}} request
    Kube-Wait {(Invoke-RestMethod "$base/requests/$($item.id)").status -eq 'ASSIGNED'} 'distant supply'
    $current=Invoke-RestMethod "$base/requests/$($item.id)"
    if ($current.assignedResourceId -ne $supply.id -or [Math]::Abs($current.assignment.distanceMeters - 111195) -gt 1) {
        throw 'Unexpected distance or owner. Check for other unallocated TRANSPORTATION resources in the lab.'
    }
    $related=Invoke-RestMethod "$base/resources/$($supply.id)/candidates"
    if($related.assignedRequest.id -ne $item.id -or $related.items.Count){throw 'Candidate ownership mismatch'}
    $history=Invoke-RestMethod "$base/resources?status=ALLOCATED&sort=allocated&limit=50"
    if($supply.id -notin $history.items.id){throw 'Missing allocation history'}
    $available=Invoke-RestMethod "$base/resources?sort=newest&status=UNALLOCATED&type=TRANSPORTATION"
    if($supply.id -in $available.items.id){throw 'Allocation still visible in unallocated directory'}
    Write-Output 'PASS: assets, tile configuration, map, 111 km assignment, owner and history.'
} finally {
    if(!$api.HasExited){$api.Kill()}
}
