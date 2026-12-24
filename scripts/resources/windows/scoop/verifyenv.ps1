cmd /S /C 'nasm --version'
if ($LASTEXITCODE -ne 0) { throw "Exit code for nasm was $LASTEXITCODE" }

cmd /S /C 'git --version'
if ($LASTEXITCODE -ne 0) { throw "Exit code for git was $LASTEXITCODE" }

cmd /S /C 'uv --version'
if ($LASTEXITCODE -ne 0) { throw "Exit code for uv was $LASTEXITCODE" }

reg import "C:\Users\ContainerAdministrator\scoop\apps\python313\current\install-pep-514.reg"
cmd /S /C 'py -3.13 --version'
if ($LASTEXITCODE -ne 0) { throw "Exit code for python 3.13 was $LASTEXITCODE" }

reg import "C:\Users\ContainerAdministrator\scoop\apps\python314\current\install-pep-514.reg"
cmd /S /C 'py -3.14 --version'
if ($LASTEXITCODE -ne 0) { throw "Exit code for python 3.14 was $LASTEXITCODE" }
