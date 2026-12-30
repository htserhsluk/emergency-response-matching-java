# Validate rendered objects without contacting a cluster.
$ErrorActionPreference='Stop'
Set-Location (Split-Path $PSScriptRoot -Parent)
$objects=foreach($file in Get-ChildItem infra/k8s/*.yaml){
    (Get-Content $file -Raw | ConvertFrom-Json).items
}
$expected=@{coordinator='coordinator';api='api';matching='matching'}
foreach($node in '0a','0b','1a','1b','2a','2b'){$expected["node-$node"]='storage'}
foreach($name in $expected.Keys){
    $workload=@($objects | Where-Object {$_.kind -in 'StatefulSet','Deployment' -and $_.metadata.name -eq $name})
    if($workload.Count -ne 1){throw "Expected one workload for $name"}
    $app=$workload[0].spec.template.spec.containers | Where-Object name -ne db
    if($app.image -ne 'erm-java:local' -or ($app.env | Where-Object name -eq ROLE).value -ne $expected[$name]){throw "Wrong image or role for $name"}
    if($name -like 'node-*'){
        if($workload[0].spec.replicas -ne 0){throw "Applying storage must never start a fenced node"}
        $service=$objects | Where-Object {$_.kind -eq 'Service' -and $_.metadata.name -eq $name.Replace('node-', 'db-')}
        if($service.spec.selector.node -ne $name -or $service.spec.ports.port -ne 5432){throw "Missing JDBC service for $name"}
    }
}
'PASS: all application roles, fenced storage defaults and JDBC services'
