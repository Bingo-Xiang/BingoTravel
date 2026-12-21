# Optional local dataset. Do not commit the PDF files or the extracted text.
$ErrorActionPreference = 'Stop'
$revision = 'ead1e3e3f34cba05732a6560776c4bb924ace435'
$url = 'https://github.com/yaosenJ/LvBanGPT.git'
$repo = Join-Path $PSScriptRoot '.tools/lvban'
if (!(Test-Path -LiteralPath $repo)) {
    New-Item -ItemType Directory -Force -Path $repo | Out-Null
    git -C $repo init --quiet
    if ($LASTEXITCODE) { throw 'git init failed' }
    git -C $repo remote add origin $url
    if ($LASTEXITCODE) { throw 'git remote failed' }
}
if (!(Test-Path -LiteralPath "$repo/.git") -or (git -C $repo remote get-url origin) -ne $url) {
    throw 'Existing .tools/lvban directory is not the expected upstream repository.'
}
if (Test-Path -LiteralPath "$repo/dataset") {
    throw "Dataset already exists at $repo/dataset. No files were overwritten."
}
git -C $repo config remote.origin.promisor true
git -C $repo config remote.origin.partialclonefilter blob:none
git -C $repo fetch --no-tags --depth=1 --filter=blob:none origin $revision
if ($LASTEXITCODE) { throw 'Cannot fetch the pinned LvBanGPT revision' }

# Preload only PDF objects, never upstream application code or .env.
$entries = @(git -C $repo -c core.quotepath=false ls-tree -r $revision -- dataset)
if ($LASTEXITCODE -or $entries.Count -ne 126) { throw 'Unexpected dataset tree' }
$i = 0
foreach ($entry in $entries) {
    if ($entry -notmatch '^100644 blob ([0-9a-f]{40})\s+dataset/[^/]+\.pdf$') { throw 'Unexpected file' }
    $oid = $Matches[1]
    $i++
    Write-Progress -Activity 'Downloading LvBanGPT guides' -Status "$i / 126" -PercentComplete ($i*100/126)
    git -C $repo cat-file -s $oid | Out-Null
    if ($LASTEXITCODE) { throw "Missing guide $oid. Run the script again to resume." }
}
git -C $repo restore --worktree --source=$revision -- dataset
if ($LASTEXITCODE) { throw 'Cannot materialize the dataset' }
Write-Progress -Activity 'Downloading LvBanGPT guides' -Completed
Write-Host 'Installed 126 local PDF guides. Restart BingoTravel to load them.'
