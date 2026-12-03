# 为【魔法原子】与【急速搬运】两个实例各注册一个"登录时自动启动"的计划任务，并立即启动。
# 用法：.install-autostart.ps1        （登录当前 Windows 用户后启动，并每 10 分钟检查一次、进程不在就自动拉起；进程异常退出也会自动重启，最多 5 次，间隔 1 分钟）
# 注意：运行前请先停掉已手动启动的实例，同一台机器上不能有重复实例（同一飞书应用，会重复发消息）。
$ErrorActionPreference = 'Stop'
$here = $PSScriptRoot
$script = Join-Path $here 'start-instance.ps1'
$user = "$env:USERDOMAIN\$env:USERNAME"
$instances = @(
    @{ Name = 'QD-Assistant-Magic'; Dir = (Resolve-Path (Join-Path $here '..\local')).Path; Desc = 'QD助手【魔法原子】' },
    @{ Name = 'QD-Assistant-Move';  Dir = (Resolve-Path (Join-Path $here '..\local-move')).Path; Desc = 'QD助手【急速搬运】' }
)
foreach ($i in $instances) {
    $action = New-ScheduledTaskAction -Execute 'powershell.exe' `
        -Argument "-NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File `"$script`" -Dir `"$($i.Dir)`"" -WorkingDirectory $here
    # 触发器 1：登录时启动；触发器 2：每 10 分钟检查一次（任务已在运行则忽略，不在运行就拉起来，用于休眠 / 注销 / 被结束后的自愈）
    $trigger = @(
        (New-ScheduledTaskTrigger -AtLogOn -User $user),
        (New-ScheduledTaskTrigger -Once -At (Get-Date).AddMinutes(1) -RepetitionInterval (New-TimeSpan -Minutes 10))
    )
    $settings = New-ScheduledTaskSettingsSet -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries -StartWhenAvailable `
        -RestartCount 5 -RestartInterval (New-TimeSpan -Minutes 1) -ExecutionTimeLimit ([TimeSpan]::Zero) -MultipleInstances IgnoreNew
    $principal = New-ScheduledTaskPrincipal -UserId $user -LogonType Interactive -RunLevel Limited
    Register-ScheduledTask -TaskName $i.Name -Action $action -Trigger $trigger -Settings $settings -Principal $principal -Description $i.Desc -Force | Out-Null
    Start-ScheduledTask -TaskName $i.Name
    Write-Host "已注册并启动 $($i.Name)（$($i.Dir)）"
}
