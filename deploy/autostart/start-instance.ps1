# 启动一个 QD助手实例（计划任务调用）。用法：start-instance.ps1 -Dir <实例目录，如 D:\QD\deploy\local>
# 前置：用户级环境变量 QD_FEISHU_APP_SECRET、QD_JIRA_USERNAME、QD_JIRA_PASSWORD；实例目录下有 config\application.yml。
param([Parameter(Mandatory = $true)][string]$Dir)
$ErrorActionPreference = 'Stop'
Set-Location $Dir
$jar = Join-Path $Dir '..\..\backend\target\qd-assistant-0.1.0.jar'
if (-not (Test-Path $jar)) { throw "未找到 $jar" }
Start-Process -FilePath 'java' -ArgumentList '-jar', $jar -WorkingDirectory $Dir -NoNewWindow -Wait `
    -RedirectStandardOutput (Join-Path $Dir 'run.out') -RedirectStandardError (Join-Path $Dir 'run.err')
