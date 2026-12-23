import org.jenkinsci.plugins.pipeline.modeldefinition.Utils
def installCerts(cacheLocation){
    def cachedFile = "${cacheLocation}\\roots.sst".replaceAll(/\\\\+/, '\\\\')
    withEnv(["CACHED_FILE=${cachedFile}"]){
        lock("${cachedFile}-${env.NODE_NAME}"){
            powershell(
                label: 'Ensuring certs from windows update',
                script: '''if ([System.IO.File]::Exists("$Env:CACHED_FILE")){
                                Write-Host 'Found certs file'
                            } else {
                                Write-Host 'No certs file found'
                                Write-Host 'Generating new certs from Windows Update'
                                certutil -generateSSTFromWU $Env:CACHED_FILE
                            }
                   '''
                )
            powershell('certutil -addstore -f root $Env:CACHED_FILE')
        }
    }
}


def createWindowUVConfig(){
    def scriptFile = "ci\\scripts\\new-uv-global-config.ps1"
    if(! fileExists(scriptFile)){
        checkout scm
    }
    return powershell(
        label: 'Setting up uv.toml config file',
        script: "& ${scriptFile} \$env:UV_INDEX_URL \$env:UV_EXTRA_INDEX_URL",
        returnStdout: true
    ).trim()
}

def createUnixUvConfig(){

    def scriptFile = 'ci/scripts/create_uv_config.sh'
    if(! fileExists(scriptFile)){
        checkout scm
    }
    return sh(label: 'Setting up uv.toml config file', script: "sh ${scriptFile} " + '$UV_INDEX_URL $UV_EXTRA_INDEX_URL', returnStdout: true).trim()
}


def createUVConfig(){
    if(isUnix()){
        return createUnixUvConfig()
    } else {
        return createWindowUVConfig()
    }
}

def installMSVCRuntime(cacheLocation){
    def cachedFile = "${cacheLocation}\\vc_redist.x64.exe".replaceAll(/\\\\+/, '\\\\')
    withEnv(
        [
            "CACHED_FILE=${cachedFile}",
            "RUNTIME_DOWNLOAD_URL=https://aka.ms/vs/17/release/vc_redist.x64.exe"
        ]
    ){
        lock("${cachedFile}-${env.NODE_NAME}"){
            powershell(
                label: 'Ensuring vc_redist runtime installer is available',
                script: '''if ([System.IO.File]::Exists("$Env:CACHED_FILE"))
                           {
                                Write-Host 'Found installer'
                           } else {
                                Write-Host 'No installer found'
                                Write-Host 'Downloading runtime'
                                [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12;Invoke-WebRequest "$Env:RUNTIME_DOWNLOAD_URL' -OutFile '$Env:CACHED_FILE"
                           }
                        '''
            )
        }
        powershell(label: 'Install VC Runtime', script: 'Start-Process -filepath "$Env:CACHED_FILE" -ArgumentList "/install", "/passive", "/norestart" -Passthru | Wait-Process;')
    }
}

def getPypiConfig() {
    node(){
        configFileProvider([configFile(fileId: 'pypi_config', variable: 'CONFIG_FILE')]) {
            def config = readJSON( file: CONFIG_FILE)
            return config['deployment']['indexes']
        }
    }
}

def get_training_data(csvFile, path){
    if(! fileExists(csvFile)){
        error "CSV File not found: ${csvFile}"
    }
    def tasks = [failFast: true] << readCSV(file: csvFile ).collectEntries{ row ->
    ["tessdata: ${row[0]}": {
                def filename = "${path}/${row[0]}"
                if(!fileExists(filename)){
                    httpRequest url: row[1], outputFile: filename
                }
                verifySha256 file: filename, hash: row[2]
            }]
        }
        parallel(tasks)
}
def get_test_data(csvFile, path){
    if(! fileExists(csvFile)){
        error "CSV File not found: ${csvFile}"
    }
    def tasks = [failFast: true] << readCSV(file: csvFile ).collectEntries{ row ->
        ["Sample file: ${row[0]}": {
            def filename = "${path}/${row[0]}"
            if(!fileExists(filename)){
                httpRequest url: row[1], outputFile: filename
            }
            verifySha256 file: filename, hash: row[2]
        }]
    }
    parallel(tasks)
}

def getConfig(){
    node(){
        checkout scm
        def configCode = load('ci/jenkins/config.groovy')
        def config = configCode.getConfig(
            configId: 'uiucprescon_ocr_pipeline_config',
            defaultConfigFile: 'ci/config.json'
        )
        return config
    }
}

def linux_wheels(Map args){
    def selectedArches = []
    def allValidArches = ['arm64', 'x86_64']
    if(args.jobParams.INCLUDE_LINUX_ARM == true){
        selectedArches << 'arm64'
    }
    if(args.jobParams.INCLUDE_LINUX_X86_64 == true){
        selectedArches << 'x86_64'
    }
    parallel([failFast: true] << args.pythonVersions.collectEntries{ pythonVersion ->
        def newVersionStage = "Python ${pythonVersion} - Linux"
        def retryTimes = 3
        return [
            "${newVersionStage}": {
                stage(newVersionStage){
                    parallel([failFast: true] << allValidArches.collectEntries{ arch ->
                        def newStage = "Python ${pythonVersion} Linux ${arch} Wheel"
                        return [
                            "${newStage}": {
                                stage(newStage){
                                    if(selectedArches.contains(arch)){
                                        withEnv([
                                            'PIP_CACHE_DIR=/tmp/pipcache',
                                            'UV_TOOL_DIR=/tmp/uvtools',
                                            'UV_PYTHON_CACHE_DIR=/tmp/uvpython',
                                            'UV_CACHE_DIR=/tmp/uvcache',
                                        ]){
                                            stage("Build Wheel (${pythonVersion} Linux ${arch})"){
                                                retry(conditions: [agent()], count: 2) {
                                                    node("linux && docker && ${arch}"){
                                                        def dockerImageName = "${currentBuild.fullProjectName}_${UUID.randomUUID().toString()}".replaceAll('-', '_').replaceAll('/', '_').replaceAll(' ', "").toLowerCase()
                                                        try{
                                                            checkout scm
                                                            retry(retryTimes){
                                                                try{
                                                                    withEnv(["UV_CONFIG_FILE=${createUVConfig()}"]){
                                                                        timeout(45){
                                                                            sh(label:'Build Linux Wheel', script: "scripts/build_linux_wheels.sh --python-version ${pythonVersion} --docker-image-name ${dockerImageName}")
                                                                            stash includes: 'dist/*manylinux*.*whl', name: "python${pythonVersion} linux - ${arch} - wheel"
                                                                            args.wheelStashes << "python${pythonVersion} linux - ${arch} - wheel"
                                                                            archiveArtifacts artifacts: 'dist/*manylinux*.*whl'
                                                                        }
                                                                    }
                                                                } catch(e){
                                                                    sleep 5
                                                                    throw e
                                                                } finally{
                                                                    sh "${tool(name: 'Default', type: 'git')} clean -dfx"
                                                                }
                                                            }
                                                        } finally {
                                                            sh "docker rmi --force --no-prune ${dockerImageName}"
                                                        }
                                                    }
                                                }
                                            }
                                            def testWheelStageName = "Test Wheel (${pythonVersion} Linux ${arch})"
                                            stage(testWheelStageName){
                                                if(args.testPackages == true){
                                                    retry(retryTimes){
                                                        node("docker && linux && ${arch}"){
                                                            checkout scm
                                                            unstash "python${pythonVersion} linux - ${arch} - wheel"
                                                            try{
                                                                withEnv([
                                                                    "TOX_ENV=py${pythonVersion.replace('.', '')}",
                                                                    'UV_PYTHON_CACHE_DIR=/tmp/uvpython',
                                                                    "UV_CONFIG_FILE=${createUVConfig()}",
                                                                    "TESSDATA_PREFIX=${WORKSPACE}/tessdata",
                                                                    "SAMPLES_PATH=${WORKSPACE}/testdata",
                                                                ]){
                                                                    unstash 'testdata'
                                                                    unstash 'tessdata'
                                                                    findFiles(glob: 'dist/*.whl').each{
                                                                        docker.image('ghcr.io/astral-sh/uv:debian').inside("--label=purpose=ci --label \"absoluteUrl=${currentBuild.absoluteUrl}\" --label \"JOB_NAME=${env.JOB_NAME}\" --label \"BUILD_NUMBER=${currentBuild.number}\" --mount source=python-tmp-uiucpreson-ocr,target=/tmp --tmpfs /.local/share:exec --tmpfs /.local/bin:exec -e PATH=\"/.local/bin:\$PATH\""){
                                                                            withEnv(["UV_CONFIG_FILE=${createUVConfig()}"]){
                                                                                sh(label: 'Installing required Python version if not already installed', script: "uv python find cpython-${pythonVersion} --quiet 2>/dev/null || uv python install cpython-${pythonVersion}")
                                                                                def attempt = 0
                                                                                retry(2){
                                                                                    withEnv([(attempt == 0) ? 'UV_OFFLINE=1' : 'UV_OFFLINE=0']){
                                                                                        attempt += 1
                                                                                        sh(
                                                                                            label: "Testing with tox: ${(attempt == 1) ? 'Offline' : 'Online'}",
                                                                                            script: "uv run --python=${pythonVersion} --only-group=tox-uv --frozen tox --installpkg=${it.path} -- --integration"
                                                                                        )
                                                                                    }
                                                                                }
                                                                            }
                                                                        }
                                                                    }
                                                                }
                                                            } finally {
                                                                sh "${tool(name: 'Default', type: 'git')} clean -dfx"
                                                            }
                                                        }
                                                    }
                                                } else {
                                                    Utils.markStageSkippedForConditional(testWheelStageName)
                                                }
                                            }
                                        }
                                    } else {
                                        Utils.markStageSkippedForConditional(newStage)
                                    }
                                }
                            }
                        ]
                    })
                }
            }
        ]
    })
}

def windows_wheels(Map args){
    parallel([failFast: true] << args.pythonVersions.collectEntries{ pythonVersion ->
        [
            "Windows - Python ${pythonVersion}": {
                withEnv([
                    'PIP_CACHE_DIR=C:\\Users\\ContainerUser\\Documents\\cache\\pipcache',
                    'UV_TOOL_DIR=C:\\Users\\ContainerUser\\Documents\\cache\\uvtools',
                    'UV_PYTHON_CACHE_DIR=C:\\Users\\ContainerUser\\Documents\\cache\\uvpython',
                    'UV_CACHE_DIR=C:\\Users\\ContainerUser\\Documents\\cache\\uvcache',
                ]){
                    stage("Windows - Python ${pythonVersion}"){
                        if(args.jobParams.INCLUDE_WINDOWS_X86_64 == true){
                            stage("Windows - Python ${pythonVersion} x86_64: wheel"){
                                stage("Build Wheel (${pythonVersion} Windows)"){
                                    node('windows && docker && x86_64'){
                                        def retryTimes = 3
                                        def dockerImageName = "${currentBuild.fullProjectName}_${UUID.randomUUID().toString()}".replaceAll('-', '_').replaceAll('/', '_').replaceAll(' ', "").toLowerCase()
                                        try{
                                            checkout scm
                                            retry(retryTimes){
                                                try{
                                                    withEnv(["UV_CONFIG_FILE=${createWindowUVConfig()}"]){
                                                        powershell(label: 'Building Wheel for Windows', script: "scripts/build_windows.ps1 -PythonVersion ${pythonVersion} -DockerImageName ${dockerImageName} -UVPythonCacheDirPathInContainer \$ENV:UV_PYTHON_CACHE_DIR -PIPDowndloadCachePathInContainer \$ENV:PIP_CACHE_DIR -UVToolDirPathInContainer \$Env:UV_TOOL_DIR")
                                                        stash includes: 'dist/*.whl', name: "python${pythonVersion} windows wheel"
                                                        args.wheelStashes << "python${pythonVersion} windows wheel"
                                                    }
                                                } catch (e){
                                                    powershell('Get-ChildItem Env:')
                                                    throw e
                                                } finally {
                                                    bat "${tool(name: 'Default', type: 'git')} clean -dfx"
                                                }
                                            }
                                        } finally {
                                            powershell(
                                                label: 'Untagging Docker Image used',
                                                script: "docker image rm --no-prune ${dockerImageName}",
                                                returnStatus: true
                                            )
                                        }
                                    }
                                }
                                if(args.testPackages == true){
                                    stage("Test Wheel (${pythonVersion} Windows x86_64)"){
                                        node('windows && docker'){
                                            try{
                                                checkout scm
                                                docker.image(env.DEFAULT_PYTHON_DOCKER_IMAGE ? env.DEFAULT_PYTHON_DOCKER_IMAGE: 'python')
                                                    .inside(
                                                        "--label=purpose=ci --label \"absoluteUrl=${currentBuild.absoluteUrl}\" --label \"JOB_NAME=${env.JOB_NAME}\" --label \"BUILD_NUMBER=${currentBuild.number}\" " +
                                                        '--mount source=uv_python_cache_dir,target=C:\\Users\\ContainerUser\\Documents\\cache\\uvpython ' +
                                                        '--mount source=pipcache,target=C:\\Users\\ContainerUser\\Documents\\cache\\pipcache ' +
                                                        '--mount source=uv_cache_dir,target=C:\\Users\\ContainerUser\\Documents\\cache\\uvcache ' +
                                                        '--mount source=msvc-runtime,target=c:\\msvc_runtime --mount source=windows-certs,target=c:\\certs'
                                                    )
                                                {
                                                    withEnv([
                                                        "UV_CONFIG_FILE=${createUVConfig()}",
                                                        "TESSDATA_PREFIX=${WORKSPACE}/tessdata",
                                                        "SAMPLES_PATH=${WORKSPACE}/testdata"
                                                    ]){
                                                        installMSVCRuntime('c:\\msvc_runtime\\')
                                                        installCerts('c:\\certs\\')
                                                        unstash "python${pythonVersion} windows wheel"
                                                        unstash 'testdata'
                                                        unstash 'tessdata'
                                                        bat """python -m pip install --disable-pip-version-check uv
                                                               uv python update-shell
                                                            """
                                                        bat(label: 'Installing required Python version if not already installed', script: "uv python find cpython-${pythonVersion} --quiet 2>nul || uv python install cpython-${pythonVersion}")
                                                        findFiles(glob: 'dist/*.whl').each{
                                                            def attempt = 0
                                                            retry(2){
                                                                withEnv([(attempt == 0) ? 'UV_OFFLINE=1' : 'UV_OFFLINE=0']){
                                                                    attempt += 1
                                                                    bat(label: "Running Tox: ${(attempt == 1) ? 'Offline' : 'Online'}",
                                                                        script: "uv run --only-group=tox-uv --frozen -p ${pythonVersion} tox run -e py${pythonVersion.replace('.', '')}  --installpkg ${it.path} -- --integration")
                                                                }
                                                            }
                                                        }
                                                    }
                                                }
                                            } finally{
                                                bat "${tool(name: 'Default', type: 'git')} clean -dfx"
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        ]
    })
}

def mac_wheels(Map args){
    def selectedArches = []
    def allValidArches = ['arm64', 'x86_64']
    if(args.jobParams.INCLUDE_MACOS_X86_64 == true){
        selectedArches << 'x86_64'
    }
    if(args.jobParams.INCLUDE_MACOS_ARM == true){
        selectedArches << 'arm64'
    }
    parallel([failFast: true] << args.pythonVersions.collectEntries{ pythonVersion ->
        [
            "Python ${pythonVersion} - Mac":{
                stage("Python ${pythonVersion} - Mac"){
                    stage('Single architecture wheel'){
                        parallel([failFast: true] << allValidArches.collectEntries{arch ->
                            [
                                "Python ${pythonVersion} MacOS ${arch}": {
                                    stage("Python ${pythonVersion} MacOS ${arch}"){
                                        if(selectedArches.contains(arch)){
                                            stage("Build Wheel (${pythonVersion} ${arch}"){
                                                node("mac && python${pythonVersion} && ${arch}"){
                                                    checkout scm
                                                    try{
                                                        withEnv(["UV_CONFIG_FILE=${createUVConfig()}"]){
                                                            retry(3){
                                                                try{
                                                                    sh(label: 'Building wheel',
                                                                       script: "scripts/build_mac_wheel.sh . --python-version=${pythonVersion}"
                                                                    )
                                                                    stash includes: 'dist/*.whl', name: "python${pythonVersion} ${arch} mac wheel"
                                                                    args.wheelStashes << "python${pythonVersion} ${arch} mac wheel"
                                                                } catch(e) {
                                                                    cleanWs(
                                                                        patterns: [
                                                                            [pattern: 'build/', type: 'INCLUDE'],
                                                                            [pattern: '**/__pycache__/', type: 'INCLUDE'],
                                                                        ],
                                                                        notFailBuild: true,
                                                                        deleteDirs: true
                                                                    )
                                                                    sleep 5
                                                                    throw e
                                                                }
                                                            }
                                                        }
                                                    } finally {
                                                        sh "${tool(name: 'Default', type: 'git')} clean -dfx"
                                                    }
                                                }
                                            }
                                            if(args.testPackages == true){
                                                stage("Test Wheel (${pythonVersion} MacOS ${arch})"){
                                                    node("mac && python${pythonVersion} && ${arch}"){
                                                        checkout scm
                                                        withEnv([
                                                            "UV_CONFIG_FILE=${createUVConfig()}",
                                                            "TESSDATA_PREFIX=${WORKSPACE}/tessdata",
                                                            "SAMPLES_PATH=${WORKSPACE}/testdata"
                                                        ]){
                                                            unstash "python${pythonVersion} ${arch} mac wheel"
                                                            unstash 'testdata'
                                                            unstash 'tessdata'
                                                            try{
                                                                findFiles(glob: 'dist/*.whl').each{
                                                                    withEnv(["TOX_UV_PATH=${WORKSPACE}/venv/bin/uv"]){
                                                                        sh(label: "Installing uv",
                                                                           script: '''python3 -m venv venv --clear
                                                                                      ./venv/bin/pip install --disable-pip-version-check uv
                                                                                   ''')
                                                                        sh(label: 'Installing required Python version if not already installed', script: "uv python find cpython-${pythonVersion} --quiet 2>/dev/null || uv python install cpython-${pythonVersion}")
                                                                        def attempt = 0
                                                                        retry(2){
                                                                            withEnv([(attempt == 0) ? 'UV_OFFLINE=1' : 'UV_OFFLINE=0']){
                                                                                attempt += 1
                                                                                sh(label: "Running Tox: ${(attempt == 1) ? 'Offline' : 'Online'}",
                                                                                   script: "./venv/bin/uv run --only-group=tox-uv --frozen --python=${pythonVersion} tox run --installpkg ${it.path} -e py${pythonVersion.replace('.', '')} -- --integration"
                                                                                )
                                                                            }
                                                                        }
                                                                    }
                                                                }
                                                                archiveArtifacts artifacts: 'dist/*.whl'
                                                            } finally {
                                                                sh "${tool(name: 'Default', type: 'git')} clean -dfx"
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                        } else {
                                            Utils.markStageSkippedForConditional("Python ${pythonVersion} MacOS ${arch}")
                                        }
                                    }
                                }
                            ]}
                        )
                    }
                    def universalStageName = "Universal2 Wheel: Python ${pythonVersion}"
                        stage(universalStageName){
                            Utils.markStageSkippedForConditional(universalStageName)
//                 Universal Wheels are not possible with the current method until
//                 https://github.com/matthew-brett/delocate/issues/279 is addressed
                        }

//                     if(args.jobParams.INCLUDE_MACOS_X86_64 && args.jobParams.INCLUDE_MACOS_ARM){
//                         stage("Universal2 Wheel: Python ${pythonVersion}"){
//                             stage('Make Universal2 wheel'){
//                                 node("mac && python${pythonVersion}") {
//                                     checkout scm
//                                     withEnv(["UV_CONFIG_FILE=${createUVConfig()}"]){
//                                         unstash "python${pythonVersion} arm64 mac wheel"
//                                         unstash "python${pythonVersion} x86_64 mac wheel"
//                                         def wheelNames = []
//                                         findFiles(excludes: '', glob: 'dist/*.whl').each{wheelFile ->
//                                             wheelNames.add(wheelFile.path)
//                                         }
//                                         try{
//                                             withEnv(["TOX_UV_PATH=${WORKSPACE}/venv/bin/uv"]){
//                                                 sh(label: 'Make Universal2 wheel',
//                                                    script: """python3 -m venv venv
//                                                               trap "rm -rf venv" EXIT
//                                                               ./venv/bin/pip install --disable-pip-version-check uv
//                                                               mkdir -p out
//                                                               ./venv/bin/uv run --only-group package --python ${pythonVersion} delocate-merge  ${wheelNames.join(' ')} --verbose -w ./out/
//                                                               rm dist/*.whl
//                                                            """
//                                                    )
//                                             }
//                                            def fusedWheel = findFiles(excludes: '', glob: 'out/*.whl')[0]
//                                            def pythonVersionShort = pythonVersion.replace('.','')
//                                            def props = readTOML( file: 'pyproject.toml')['project']
//                                            def universalWheel = "uiucprescon.ocr-${props.version}-cp${pythonVersionShort}-cp${pythonVersionShort}-macosx_11_0_universal2.whl"
//                                            sh "mv ${fusedWheel.path} ./dist/${universalWheel}"
//                                            stash includes: 'dist/*.whl', name: "python${pythonVersion} mac-universal2 wheel"
//                                            args.wheelStashes << "python${pythonVersion} mac-universal2 wheel"
//                                            archiveArtifacts artifacts: 'dist/*.whl'
//                                         } finally {
//                                             cleanWs(
//                                                 patterns: [
//                                                         [pattern: 'out/', type: 'INCLUDE'],
//                                                         [pattern: 'dist/', type: 'INCLUDE'],
//                                                         [pattern: 'venv/', type: 'INCLUDE'],
//                                                     ],
//                                                 notFailBuild: true,
//                                                 deleteDirs: true
//                                             )
//                                        }
//                                    }
//                                 }
//                             }
//                             if(args.jobParams.TEST_PACKAGES == true){
//                                 stage('Test universal2 Wheel'){
//                                     parallel(selectedArches.collectEntries{arch ->
//                                         [
//                                             "Test Python ${pythonVersion} universal2 Wheel on ${arch} mac": {
//                                                 stage("Test Python ${pythonVersion} universal2 Wheel on ${arch} mac"){
//                                                     node("mac && python${pythonVersion} && ${arch}"){
//                                                         checkout scm
//                                                         withEnv([
//                                                             "UV_CONFIG_FILE=${createUVConfig()}",
//                                                             "TESSDATA_PREFIX=${WORKSPACE}/tessdata",
//                                                             "SAMPLES_PATH=${WORKSPACE}/testdata"
//                                                         ]){
//                                                             unstash "python${pythonVersion} mac-universal2 wheel"
//                                                             unstash 'testdata'
//                                                             unstash 'tessdata'
//                                                             try{
//                                                                 findFiles(glob: 'dist/*.whl').each{
//                                                                     withEnv(["TOX_UV_PATH=${WORKSPACE}/venv/bin/uv"]){
//                                                                         sh(label: 'Running Tox',
//                                                                            script: """python${pythonVersion} -m venv venv
//                                                                                       trap "rm -rf venv" EXIT
//                                                                                       ./venv/bin/python -m pip install --disable-pip-version-check uv
//                                                                                       trap "rm -rf venv && rm -rf .tox" EXIT
//                                                                                       ./venv/bin/uv run --only-group=tox-uv tox --installpkg ${it.path} -e py${pythonVersion.replace('.', '')} -- --integration
//                                                                                    """
//                                                                         )
//                                                                     }
//                                                                 }
//                                                                 archiveArtifacts artifacts: 'dist/*.whl'
//                                                             } finally {
//                                                                 sh "${tool(name: 'Default', type: 'git')} clean -dfx"
//                                                             }
//                                                         }
//                                                     }
//                                                 }
//                                             }
//                                         ]
//                                     })
//                                 }
//                             }
//                         }
//                     }
                }
            }
        ]
    })
}

def get_sonarqube_unresolved_issues(report_task_file){
    script{
        if(! fileExists(report_task_file)){
            error "Could not find ${report_task_file}"
        }
        def props = readProperties  file: report_task_file
        if(! props['serverUrl'] || ! props['projectKey']){
            error "Could not find serverUrl or projectKey in ${report_task_file}"
        }
        def response = httpRequest url : props['serverUrl'] + '/api/issues/search?componentKeys=' + props['projectKey'] + '&resolved=no'
        def outstandingIssues = readJSON text: response.content
        return outstandingIssues
    }
}

def calculateGCOV_PREFIX_STRIP(){
    return sh(returnStdout: true, label: 'configuring GCOV_PREFIX_STRIP', script:'echo "$PWD" | awk -F/ \'{c=0; for(i=1;i<=NF;i++) if($i!="") c++; print c+2}\'')
}

def testLinuxSdist(jobParams, supported_versions){
   return supported_versions.collectEntries{ pythonVersion ->
       def selectedArches = []
       def allValidArches = ['x86_64', 'arm64']
       if(jobParams.INCLUDE_LINUX_X86_64 == true){
           selectedArches << 'x86_64'
       }
       if(jobParams.INCLUDE_LINUX_ARM == true){
           selectedArches << 'arm64'
       }
       return allValidArches.collectEntries{ arch ->
           def newStageName = "Test sdist (Linux ${arch} - Python ${pythonVersion})"
           return [
               "${newStageName}": {
                   if(selectedArches.contains(arch)){
                       stage(newStageName){
                           retry(conditions: [agent()], count: 2) {
                                node("linux && docker && ${arch}"){
                                    def image
                                    try{
                                        checkout scm
                                        lock("${env.JOB_NAME} - ${env.NODE_NAME}"){
                                            image = docker.build(UUID.randomUUID().toString(), '-f ci/docker/linux/tox/Dockerfile --label=purpose=ci --build-arg CONAN_CENTER_PROXY_V2_URL --build-arg PIP_EXTRA_INDEX_URL --build-arg PIP_INDEX_URL --build-arg PIP_CACHE_DIR=/.cache/pip --build-arg UV_CACHE_DIR=/.cache/uv .')
                                        }
                                        image.inside("--label=purpose=ci --label \"absoluteUrl=${currentBuild.absoluteUrl}\" --label \"JOB_NAME=${env.JOB_NAME}\" --label \"BUILD_NUMBER=${currentBuild.number}\" --mount source=python-tmp-uiucpreson-ocr,target=/tmp"){
                                            withEnv([
                                                'PIP_CACHE_DIR=/tmp/pipcache',
                                                'UV_TOOL_DIR=/tmp/uvtools',
                                                'UV_PYTHON_CACHE_DIR=/tmp/uvpython',
                                                'UV_CACHE_DIR=/tmp/uvcache',
                                                "UV_CONFIG_FILE=${createUVConfig()}",
                                                "TESSDATA_PREFIX=${WORKSPACE}/tessdata",
                                                "SAMPLES_PATH=${WORKSPACE}/testdata"
                                            ]){
                                                unstash 'python sdist'
                                                unstash 'testdata'
                                                unstash 'tessdata'
                                                findFiles(glob: 'dist/*.tar.gz').each{
                                                    def attempt = 0
                                                    retry(3){
                                                        withEnv([(attempt == 0) ? 'UV_OFFLINE=1' : 'UV_OFFLINE=0']){
                                                            attempt += 1
                                                            try{
                                                                sh(
                                                                    label: "Running Tox: ${(attempt == 1) ? 'Offline' : 'Online'}",
                                                                    script: "uv run --only-group=tox-uv --frozen --python ${pythonVersion} tox --installpkg ${it.path} -e py${pythonVersion.replace('.', '')} -- --integration"
                                                                )
                                                            } catch(err){
                                                                cleanWs(
                                                                    patterns: [
                                                                            [pattern: '.tox/', type: 'INCLUDE'],
                                                                            [pattern: '**/__pycache__/', type: 'INCLUDE'],
                                                                        ],
                                                                    notFailBuild: true,
                                                                    deleteDirs: true
                                                                )
                                                                throw err
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    } finally {
                                        sh "${tool(name: 'Default', type: 'git')} clean -dfx"
                                    }
                                }
                           }
                       }
                    } else {
                        Utils.markStageSkippedForConditional(newStageName)
                    }
               }
           ]
       }
   }
}

def testWindowsSdist(jobParams, supported_versions){
   return supported_versions.collectEntries{ pythonVersion ->
       def selectedArches = []
       def allValidArches = ['x86_64']
       if(jobParams.INCLUDE_WINDOWS_X86_64 == true){
           selectedArches << 'x86_64'
       }
       return allValidArches.collectEntries{ arch ->
           def newStageName = "Test sdist (Windows x86_64 - Python ${pythonVersion})"
           return [
               "${newStageName}": {
                   if(selectedArches.contains(arch)){
                       withEnv([
                          'PIP_CACHE_DIR=C:\\Users\\ContainerUser\\Documents\\cache\\pipcache',
                          'UV_TOOL_DIR=C:\\Users\\ContainerUser\\Documents\\cache\\uvtools',
                          'UV_PYTHON_CACHE_DIR=C:\\Users\\ContainerUser\\Documents\\cache\\uvpython',
                          'UV_CACHE_DIR=C:\\Users\\ContainerUser\\Documents\\cache\\uvcache',
                       ]){
                            stage(newStageName){
                                node("windows && docker && ${arch}"){
                                   def dockerImage
                                   try{
                                       def dockerImageName = "${currentBuild.fullProjectName}_${UUID.randomUUID().toString()}".replaceAll('-', '_').replaceAll('/', '_').replaceAll(' ', "").toLowerCase()
                                       checkout scm
                                       def retryTimes = 3
                                       retry(retryTimes){
                                           lock("docker build-${env.NODE_NAME}"){
                                               dockerImage = docker.build(dockerImageName, '-f scripts/resources/windows/Dockerfile --label=purpose=ci --build-arg PIP_EXTRA_INDEX_URL --build-arg PIP_INDEX_URL --build-arg CONAN_CENTER_PROXY_V2_URL --build-arg UV_INDEX_URL --build-arg UV_EXTRA_INDEX_URL .')
                                           }
                                       }
                                       retry(retryTimes){
                                            try{
                                                dockerImage.inside(
                                                    "--label=purpose=ci --label \"absoluteUrl=${currentBuild.absoluteUrl}\" --label \"JOB_NAME=${env.JOB_NAME}\" --label \"BUILD_NUMBER=${currentBuild.number}\" " +
                                                    '--mount type=volume,source=uv_python_cache_dir,target=C:\\Users\\ContainerUser\\Documents\\cache\\uvpython ' +
                                                    '--mount type=volume,source=pipcache,target=C:\\Users\\ContainerUser\\Documents\\cache\\pipcache ' +
                                                    '--mount type=volume,source=uv_cache_dir,target=C:\\Users\\ContainerUser\\Documents\\cache\\uvcache'
                                                ){
                                                    checkout scm
                                                    withEnv([
                                                      "TESSDATA_PREFIX=${WORKSPACE}/tessdata",
                                                      "SAMPLES_PATH=${WORKSPACE}/testdata",
                                                    ]){
                                                        unstash 'python sdist'
                                                        unstash 'testdata'
                                                        unstash 'tessdata'
                                                        bat(label: 'Installing required Python version if not already installed', script: "uv python find cpython-${pythonVersion} --quiet 2>nul || uv python install cpython-${pythonVersion}")
                                                        findFiles(glob: 'dist/*.tar.gz').each{
                                                            def attempt = 0
                                                            retry(2){
                                                                withEnv([(attempt == 0) ? 'UV_OFFLINE=1' : 'UV_OFFLINE=0']){
                                                                    attempt += 1
                                                                    bat(
                                                                        label: "Running Tox: ${(attempt == 1) ? 'Offline' : 'Online'}",
                                                                        script: "uv run --only-group=tox-uv --frozen --python ${pythonVersion} tox --workdir %TEMP%\\tox --installpkg ${it.path} -e py${pythonVersion.replace('.', '')} -vv -- --integration"
                                                                    )
                                                                }
                                                            }
                                                        }
                                                    }
                                                }
                                            } finally{
                                               bat "${tool(name: 'Default', type: 'git')} clean -dfx"
                                            }
                                       }
                                   } finally {
                                       if (dockerImage){
                                           powershell(
                                               label: 'Untagging Docker Image used',
                                               script: "docker image rm --no-prune ${dockerImage.imageName()}",
                                               returnStatus: true
                                           )
                                       }
                                   }
                               }
                            }
                       }
                   } else {
                       Utils.markStageSkippedForConditional(newStageName)
                   }
               }
           ]
       }
   }
}

def testMacSdist(jobParams, supported_versions){
    return supported_versions.collectEntries{ pythonVersion ->
        def selectedArches = []
        def allValidArches = ['x86_64', 'arm64']
        if(jobParams.INCLUDE_MACOS_X86_64 == true){
            selectedArches << 'x86_64'
        }
        if(jobParams.INCLUDE_MACOS_ARM == true){
            selectedArches << 'arm64'
        }
        return allValidArches.collectEntries{ arch ->
            def newStageName = "Test sdist (MacOS ${arch} - Python ${pythonVersion})"
            return [
                "${newStageName}": {
                    if(selectedArches.contains(arch)){
                        stage(newStageName){
                            retry(3){
                                node("mac && python3 && ${arch}"){
                                    try{
                                        checkout scm
                                        withEnv([
                                            "TESSDATA_PREFIX=${WORKSPACE}/tessdata",
                                            "SAMPLES_PATH=${WORKSPACE}/testdata"
                                        ]){
                                            unstash 'python sdist'
                                            unstash 'testdata'
                                            unstash 'tessdata'
                                            findFiles(glob: 'dist/*.tar.gz').each{
                                                withEnv([
                                                    "TOX_UV_PATH=${WORKSPACE}/venv/bin/uv",
                                                ]){
                                                    def attempt = 0
                                                    retry(2){
                                                        withEnv([(attempt == 0) ? 'UV_OFFLINE=1' : 'UV_OFFLINE=0']){
                                                            attempt += 1
                                                            try{
                                                                sh(label: "Running Tox: ${(attempt == 1) ? 'Offline' : 'Online'}",
                                                                   script: """python3 -m venv venv
                                                                              trap "rm -rf venv" EXIT
                                                                              venv/bin/pip install  --disable-pip-version-check uv
                                                                              trap "rm -rf venv && rm -rf .tox" EXIT
                                                                              venv/bin/uv run --only-group=tox-uv --frozen --python ${pythonVersion} tox --installpkg ${it.path} -e py${pythonVersion.replace('.', '')} -- --integration
                                                                           """
                                                                )
                                                            } catch (e){
                                                                sh 'printenv'
                                                                throw e
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    } finally{
                                        sh "${tool(name: 'Default', type: 'git')} clean -dfx"
                                    }
                                }
                            }
                       }
                   } else {
                       Utils.markStageSkippedForConditional(newStageName)
                   }
               }
           ]
       }
   }
}

def testSdist(Map args){
    def testSdistStages = [
        failFast: true
    ]
    testSdistStages << testMacSdist(args.jobParams, args.supported_mac_versions)
    testSdistStages << testLinuxSdist(args.jobParams, args.supported_linux_versions)
    testSdistStages << testWindowsSdist(args.jobParams, args.supported_windows_versions)
   parallel(testSdistStages)
}

def startup(sonarCredentialId, defaultParameterValues){
    parallel(
        [
            failFast: true,
            'Checking sonarqube Settings': {
                stage('Checking sonarqube Settings'){
                    node(){
                        try{
                            withCredentials([string(credentialsId: sonarCredentialId, variable: 'dddd')]) {
                                echo 'Found credentials for sonarqube'
                            }
                            defaultParameterValues.USE_SONARQUBE = true
                        } catch(e){
                            echo "Setting defaultValue for USE_SONARQUBE to false. Reason: ${e}"
                            defaultParameterValues.USE_SONARQUBE = false
                        }
                    }
                }
            },
        ]
    )
}

def config = getConfig()
stage('Pipeline Pre-tasks'){
    startup(config['jenkins']['sonarqube']['credentialsId'], config['jenkins']['default_parameters'])
}
def call(){
    library identifier: 'JenkinsPythonHelperLibrary@2024.7.0', retriever: modernSCM(
      [$class: 'GitSCMSource',
       remote: 'https://github.com/UIUCLibrary/JenkinsPythonHelperLibrary.git',
       ])
    def wheelStashes = []

    pipeline {
        agent none
        options {
            timeout(time: 1, unit: 'DAYS')
        }
        parameters {
            booleanParam(name: 'RUN_CHECKS', defaultValue: true, description: 'Run checks on code')
            booleanParam(name: 'TEST_RUN_TOX', defaultValue: false, description: 'Run Tox Tests')
            booleanParam(name: 'USE_SONARQUBE', defaultValue: true, description: 'Send data test data to SonarQube')
            credentials(name: 'SONARCLOUD_TOKEN', credentialType: 'org.jenkinsci.plugins.plaincredentials.impl.StringCredentialsImpl', defaultValue: 'sonarcloud_token', required: false)
            booleanParam(name: 'BUILD_PACKAGES', defaultValue: false, description: 'Build Python packages')
            booleanParam(name: 'INCLUDE_MACOS_ARM', defaultValue: false, description: 'Include ARM(m1) architecture for Mac')
            booleanParam(name: 'INCLUDE_MACOS_X86_64', defaultValue: false, description: 'Include x86_64 architecture for Mac')
            booleanParam(name: 'INCLUDE_LINUX_ARM', defaultValue: false, description: 'Include ARM architecture for Linux')
            booleanParam(name: 'INCLUDE_LINUX_X86_64', defaultValue: true, description: 'Include x86_64 architecture for Linux')
            booleanParam(name: 'INCLUDE_WINDOWS_X86_64', defaultValue: true, description: 'Include x86_64 architecture for Windows')
            booleanParam(name: 'TEST_PACKAGES', defaultValue: true, description: 'Test Python packages by installing them and running tests on the installed package')
            booleanParam(name: 'DEPLOY_PYPI', defaultValue: false, description: 'Deploy to pypi')
            booleanParam(name: 'DEPLOY_DOCS', defaultValue: false, description: 'Update online documentation')
        }
        stages {
            stage('Download Tesseract Data and Sample Files'){
                agent any
                steps{
                    script{
                        parallel(
                            'tessdata':{
                                cache(caches: [arbitraryFileCache(cacheName: 'OCR_tesseract_datafiles', cacheValidityDecidingFile: 'tests/tessdata.csv', compressionMethod: 'TAR_ZSTD', includes: '**/*', path: 'tessdata')], maxCacheSize: 120) {
                                    get_training_data('tests/tessdata.csv', 'tessdata')
                                }
                                stash includes: 'tessdata/**', name: 'tessdata'
                            },
                            'testdata':{
                                cache(caches: [arbitraryFileCache(cacheName: 'OCR_sample_test_data', cacheValidityDecidingFile: 'tests/samplefiles.csv', compressionMethod: 'TAR_ZSTD', includes: '**/*', path: 'testdata')], maxCacheSize: 120) {
                                    get_test_data('tests/samplefiles.csv', 'testdata')
                                }
                                stash includes: 'testdata/**', name: 'testdata'
                            }
                        )
                    }
                }
            }
            stage('Building and Testing'){
                when{
                    anyOf{
                        equals expected: true, actual: params.RUN_CHECKS
                        equals expected: true, actual: params.TEST_RUN_TOX
                    }
                }
                stages{
                    stage('Building and Testing') {
                        environment{
                            PIP_CACHE_DIR='/tmp/pipcache'
                            UV_TOOL_DIR='/tmp/uvtools'
                            UV_PYTHON_CACHE_DIR='/tmp/uvpython'
                            UV_CACHE_DIR='/tmp/uvcache'
                            UV_FROZEN = '1'
                            UV_CONFIG_FILE="${createUVConfig()}"
                            TESSDATA_PREFIX="${WORKSPACE}/tessdata"
                            SAMPLES_PATH="${WORKSPACE}/testdata"
                        }
                        agent {
                            dockerfile {
                                filename 'ci/docker/linux/jenkins/Dockerfile'
                                label 'linux && docker && x86'
                                additionalBuildArgs '--label=purpose=ci --build-arg PIP_EXTRA_INDEX_URL --build-arg PIP_INDEX_URL --build-arg PIP_CACHE_DIR=/.cache/pip --build-arg UV_CACHE_DIR=/.cache/uv --build-arg CONAN_CENTER_PROXY_V2_URL'
                                args "--label=purpose=ci --label \"absoluteUrl=${currentBuild.absoluteUrl}\" --label \"JOB_NAME=${env.JOB_NAME}\" --label \"BUILD_NUMBER=${currentBuild.number}\" --mount source=python-tmp-uiucpreson-ocr,target=/tmp --tmpfs /.config --tmpfs /opt/sonar/.sonar/cache --tmpfs /tmp/test_dir --tmpfs /.tree-sitter:exec --tmpfs /.local/bin --tmpfs /.local/share:exec --tmpfs /tmp_venv:exec -e UV_PROJECT_ENVIRONMENT=/tmp_venv --tmpfs /myhome:exec -e HOME=/myhome"
                            }
                        }
                        stages{
                            stage('Setup'){
                                stages{
                                    stage('Setup Testing Environment'){
                                        steps{
                                            unstash 'testdata'
                                            unstash 'tessdata'
                                            retry(3){
                                                script{
                                                    try{
                                                        sh(
                                                            label: 'Create virtual environment',
                                                            script: '''mkdir -p build/python
                                                                       uv sync --group ci --no-install-project
                                                                       mkdir -p build/temp
                                                                       mkdir -p build/lib
                                                                       mkdir -p build/docs
                                                                       mkdir -p build/python
                                                                       mkdir -p build/coverage
                                                                       mkdir -p coverage_data/python_extension
                                                                       mkdir -p coverage_data/cpp
                                                                       mkdir -p logs
                                                                       mkdir -p reports
                                                                       mkdir -p reports/coverage
                                                                    '''
                                                       )
                                                    } catch(e){
                                                        cleanWs(
                                                            patterns: [
                                                                    [pattern: 'bootstrap_uv/', type: 'INCLUDE'],
                                                                    [pattern: '.venv/', type: 'INCLUDE'],
                                                                    [pattern: '**/__pycache__/', type: 'INCLUDE'],
                                                                ],
                                                            notFailBuild: true,
                                                            deleteDirs: true
                                                            )
                                                        throw e
                                                    }
                                                }
                                            }
                                        }
                                    }
                                    stage('Installing project as editable module'){
                                        environment{
                                            CXXFLAGS='-Wall -Wextra --coverage'
                                        }
                                        steps{
                                            timeout(10){
                                                sh(
                                                    label: 'Build python package',
                                                    script: '''VIRTUAL_ENV=$UV_PROJECT_ENVIRONMENT uv pip install "uiucprescon.build @ https://github.com/UIUCLibrary/uiucprescon_build/releases/download/v0.5.0/uiucprescon_build-0.5.0-py3-none-any.whl"
                                                               build-wrapper-linux --out-dir build/build_wrapper_output_directory uv run setup.py build_ext --inplace --build-temp build/temp  --build-lib build/lib --debug -v
                                                               find build -name "*.gcno"
                                                            '''
                                                )
                                            }
                                        }
                                        post{
                                            cleanup{
                                                cleanWs(
                                                    patterns: [
                                                        [pattern: 'CMakeUserPresets.json', type: 'INCLUDE'],
                                                    ]
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                            stage('Building Documentation'){
                                environment{
                                    GCOV_PREFIX='build/temp'
                                    GCOV_PREFIX_STRIP=calculateGCOV_PREFIX_STRIP()
                                }
                                steps{
                                    timeout(3){
                                        sh(label: 'Running Sphinx',
                                           script: '''mkdir -p logs
                                                      uv run -m sphinx docs/source build/docs/html -d build/docs/.doctrees -w logs/build_sphinx.log
                                                      find build/temp -name "*.gcda"
                                                   '''
                                       )
                                    }
                                    publishHTML([allowMissing: false, alwaysLinkToLastBuild: false, keepAll: false, reportDir: 'build/docs/html', reportFiles: 'index.html', reportName: 'Documentation', reportTitles: ''])
                                    script{
                                        def props = readTOML( file: 'pyproject.toml')['project']
                                        zip archive: true, dir: 'build/docs/html', glob: '', zipFile: "dist/${props.name}-${props.version}.doc.zip"
                                    }
                                    stash includes: 'dist/*.doc.zip,build/docs/html/**', name: 'DOCS_ARCHIVE'
                                }
                                post{
                                    always {
                                        recordIssues(tools: [sphinxBuild(name: 'Sphinx Documentation Build', pattern: 'logs/build_sphinx.log', id: 'sphinx_build')])
                                    }
                                }
                            }
                            stage('Checks'){
                                when{
                                    equals expected: true, actual: params.RUN_CHECKS
                                    beforeAgent true
                                }
                                stages{
                                    stage('Run Tests'){
                                        parallel{
                                            stage('Python Tests'){
                                                environment{
                                                    GCOV_PREFIX='build/temp'
                                                    GCOV_PREFIX_STRIP=calculateGCOV_PREFIX_STRIP()
                                                }
                                                steps{
                                                    script{
                                                        parallel([
                                                            failFast: false,
                                                            'Run Pytest Unit Tests': {
                                                                timeout(10){
                                                                    try{
                                                                        sh(
                                                                            label: 'Running pytest',
                                                                            script: '''mkdir -p reports/pytestcoverage
                                                                                       uv run coverage run --parallel-mode --source=src -m pytest --junitxml=./reports/pytest/junit-pytest.xml --basetemp=/tmp/pytest --integration
                                                                                    '''
                                                                        )
                                                                    } finally {
                                                                        junit 'reports/pytest/junit-pytest.xml'
                                                                    }
                                                                }
                                                            },
                                                            'Run Doctest Tests': {
                                                                timeout(3){
                                                                    try{
                                                                        sh 'uv run -m sphinx -b doctest docs/source build/docs -d build/docs/doctrees -w logs/doctest_warnings.log'
                                                                    } finally{
                                                                        recordIssues(tools: [sphinxBuild(name: 'Doctest', pattern: 'logs/doctest_warnings.log', id: 'doctest')])
                                                                    }
                                                                }
                                                            },
                                                            'Audit Lockfile Dependencies': {
                                                                catchError(buildResult: 'UNSTABLE', message: 'uv audit found issues', stageResult: 'UNSTABLE') {
                                                                    sh 'uv audit'
                                                                }
                                                            },
                                                            'Run Flake8 Static Analysis': {
                                                                timeout(2){
                                                                    catchError(buildResult: 'SUCCESS', message: 'Flake8 found issues', stageResult: 'UNSTABLE') {
                                                                        sh(
                                                                            label: 'Running Flake8',
                                                                            script: 'uv run flake8 src --tee --output-file logs/flake8.log'
                                                                        )
                                                                    }
                                                                    recordIssues(tools: [flake8(name: 'Flake8', pattern: 'logs/flake8.log')])
                                                                }
                                                            },
                                                            'Run MyPy Static Analysis': {
                                                                catchError(buildResult: 'SUCCESS', message: 'MyPy found issues', stageResult: 'UNSTABLE') {
                                                                    sh(
                                                                        label: 'Running MyPy',
                                                                        script: '''uv run stubgen -p uiucprescon.ocr -o mypy_stubs
                                                                                   mkdir -p reports/mypy/html
                                                                                   MYPYPATH="$WORKSPACE/mypy_stubs" uv run mypy src --cache-dir=nul --html-report reports/mypy/html > logs/mypy.log
                                                                                '''
                                                                    )
                                                                }
                                                                recordIssues(tools: [myPy(name: 'MyPy', pattern: 'logs/mypy.log')])
                                                                publishHTML([allowMissing: false, alwaysLinkToLastBuild: false, keepAll: false, reportDir: 'reports/mypy/html/', reportFiles: 'index.html', reportName: 'MyPy HTML Report', reportTitles: ''])
                                                            },
                                                            'Run Pylint Static Analysis': {
                                                            try{
                                                                    catchError(buildResult: 'SUCCESS', message: 'Pylint found issues', stageResult: 'UNSTABLE') {
                                                                        sh(label: 'Running pylint',
                                                                            script: '''mkdir -p logs
                                                                                       uv run pylint src -r n --msg-template="{path}:{line}: [{msg_id}({symbol}), {obj}] {msg}" --persistent=no > reports/pylint.txt
                                                                                    '''

                                                                        )
                                                                    }
                                                                    sh(
                                                                        label: 'Running pylint for sonarqube',
                                                                        script: 'uv run pylint  -r n --msg-template="{path}:{module}:{line}: [{msg_id}({symbol}), {obj}] {msg}" --persistent=no > reports/pylint_issues.txt',
                                                                        returnStatus: true
                                                                    )
                                                                } finally {
                                                                    recordIssues(tools: [pyLint(pattern: 'reports/pylint.txt', id: 'pylint')])
                                                                }
                                                            },
                                                            'Run Ruff Static Analysis': {
                                                                try{
                                                                    catchError(buildResult: 'SUCCESS', message: 'Ruff found issues', stageResult: 'UNSTABLE') {
                                                                        sh(
                                                                         label: 'Running Ruff',
                                                                         script: '''uv run ruff check --config=pyproject.toml -o reports/ruffoutput.txt --output-format pylint --extend-exclude build --exit-zero
                                                                                    uv run ruff check --config=pyproject.toml -o reports/ruffoutput.json --output-format json --extend-exclude build
                                                                                '''
                                                                         )
                                                                    }
                                                                } finally {
                                                                    recordIssues(tools: [pyLint(pattern: 'reports/ruffoutput.txt', name: 'Ruff', id: 'ruff')])
                                                                }
                                                            },
                                                            failFast: false
                                                        ])
                                                    }
                                                }
                                                post {
                                                    always{
                                                        script{
                                                            try{
                                                                sh(label: 'Creating gcovr coverage report',
                                                                   script: 'uv run gcovr --root $WORKSPACE --filter=$WORKSPACE/src/uiucprescon/ocr --keep --exclude-directories $WORKSPACE/build/cpp --exclude-directories $WORKSPACE/build/python/temp/conan_cache --print-summary --json=$WORKSPACE/reports/coverage/coverage-c-extension_tests.json --txt=$WORKSPACE/reports/coverage/coverage-c-extension_tests.txt --exclude-throw-branches --fail-under-line=1 --gcov-object-directory=$WORKSPACE/build/temp --verbose build/temp'
                                                                )
                                                            } catch (e){
                                                                sh(label: 'locating gcno and gcda files', script: 'find . \\( -name "*.gcno" -o -name "*.gcda" \\)')
                                                                throw e
                                                            } finally {
                                                                if(fileExists('reports/coverage/coverage-c-extension_tests.txt')){
                                                                    sh 'cat reports/coverage/coverage-c-extension_tests.txt'
                                                                }
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                            stage("C++ Tests"){
                                                steps{
                                                    script{
                                                        try{
                                                            cache(caches: [arbitraryFileCache(cacheName: 'pybind11-src', cacheValidityDecidingFile: 'CMakeLists.txt', compressionMethod: 'TAR_ZSTD', includes: '**/*', path: 'lib/libpybind11-src')], maxCacheSize: 120) {
                                                                sh(
                                                                    label: 'Setting up C++ project for metrics',
                                                                    script: '''uv run conan install conanfile.py -of $WORKSPACE/build/cpp --build=missing -pr:b=default -s build_type=Debug
                                                                               uv run cmake --preset conan-debug -B $WORKSPACE/build/cpp \
                                                                                -S $WORKSPACE \
                                                                                -DCMAKE_EXPORT_COMPILE_COMMANDS:BOOL=ON \
                                                                                -DCMAKE_C_FLAGS="-Wall -Wextra --coverage -fsanitize=address -fsanitize=undefined" \
                                                                                -DCMAKE_CXX_FLAGS="-Wall -Wextra --coverage -fsanitize=address -fsanitize=undefined" \
                                                                                -DCMAKE_CXX_OUTPUT_EXTENSION_REPLACE:BOOL=ON \
                                                                                -DCMAKE_MODULE_PATH=$WORKSPACE/build/cpp \
                                                                                -DFETCHCONTENT_BASE_DIR=$WORKSPACE/lib/
                                                                            '''
                                                                )
                                                            }
                                                            tee('logs/gcc.log'){
                                                                sh(
                                                                    label: 'Building C++ project for metrics',
                                                                    script: 'make -C $WORKSPACE/build/cpp tester'
                                                                )
                                                            }
                                                        } finally {
                                                            recordIssues sourceCodeRetention: 'LAST_BUILD', tools: [gcc(pattern: 'logs/gcc.log')]
                                                        }
                                                        parallel([
                                                            'Clang Format Analysis': {
                                                                catchError(buildResult: 'SUCCESS', message: 'clang-format found issues', stageResult: 'UNSTABLE') {
                                                                    sh(label: 'Run Clang Format', script: 'find src/ \\( -name "*.cpp" -o -name "*.h" \\) -print0 | xargs -0 clang-format --dry-run --Werror')
                                                                }
                                                            },
                                                            'Clang Tidy Analysis': {
                                                                tee('logs/clang-tidy.log') {
                                                                    catchError(buildResult: 'SUCCESS', message: 'clang tidy found issues', stageResult: 'UNSTABLE') {
                                                                        sh(label: 'Run Clang Tidy', script: 'run-clang-tidy -clang-tidy-binary clang-tidy -p ./build/cpp/ ./src/uiucprescon/ocr')
                                                                    }
                                                                }
                                                                recordIssues(tools: [clangTidy(pattern: 'logs/clang-tidy.log')])
                                                            },
                                                            'C++ Tests': {
                                                                unstash 'testdata'
                                                                unstash 'tessdata'
                                                                try{
                                                                    sh(
                                                                        label: 'Running CTest',
                                                                        script: 'cd build/cpp && uv run ctest --output-on-failure --no-compress-output -T Test',
                                                                        returnStatus: true
                                                                    )
                                                                    sh(
                                                                        label: 'Running cpp tests',
                                                                        script: 'build/cpp/tests/tester -r sonarqube -o reports/test-cpp.xml'
                                                                    )
                                                                } finally {
                                                                    xunit(
                                                                        testTimeMargin: '3000',
                                                                        thresholdMode: 1,
                                                                        thresholds: [
                                                                            failed(),
                                                                            skipped()
                                                                        ],
                                                                        tools: [
                                                                            CTest(
                                                                                deleteOutputFiles: true,
                                                                                failIfNotNew: true,
                                                                                pattern: 'build/cpp/Testing/**/*.xml',
                                                                                skipNoTestFiles: true,
                                                                                stopProcessingIfError: true
                                                                            )
                                                                        ]
                                                                    )
                                                                }
                                                            }, failFast: false
                                                        ])
                                                    }
                                                }
                                                post {
                                                    always{
                                                        sh(label: 'Creating gcovr coverage report',
                                                           script: '''uv run gcovr --root $WORKSPACE --filter=src/uiucprescon/ocr --keep --print-summary --json=$WORKSPACE/reports/coverage/coverage_cpp_tests.json --txt=$WORKSPACE/reports/coverage/text_cpp_tests_summary.txt --exclude-throw-branches --gcov-object-directory=$WORKSPACE/build/cpp build/cpp
                                                                      cat reports/coverage/text_cpp_tests_summary.txt
                                                                   '''
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                        post{
                                            always{
                                                script{
                                                    if(fileExists('reports/coverage/coverage_cpp_tests.json') && fileExists('reports/coverage/coverage-c-extension_tests.json')){
                                                        sh(script: '''uv run coverage combine
                                                                      uv run coverage xml -o ./reports/coverage/coverage-python.xml
                                                                      uv run gcovr --add-tracefile reports/coverage/coverage_cpp_tests.json --add-tracefile reports/coverage/coverage-c-extension_tests.json --keep --print-summary --cobertura reports/coverage/coverage_cpp.xml --txt reports/coverage/text_merged_summary.txt
                                                                      cat reports/coverage/text_merged_summary.txt
                                                                      '''
                                                            )
                                                    }
                                                }
                                                recordCoverage(tools: [[parser: 'COBERTURA', pattern: 'reports/coverage/*.xml']])
                                            }
                                        }
                                    }
                                    stage('Sonarcloud Analysis'){
                                        options{
                                            lock('uiucprescon.ocr-sonarcloud')
                                        }
                                        when{
                                            allOf{
                                                equals expected: true, actual: params.USE_SONARQUBE
                                                expression{
                                                    try{
                                                        withCredentials([string(credentialsId: params.SONARCLOUD_TOKEN, variable: 'dddd')]) {
                                                            echo 'Found credentials for sonarqube'
                                                        }
                                                    } catch(e){
                                                        return false
                                                    }
                                                    return true
                                                }
                                            }
                                            beforeOptions true
                                        }
                                        environment{
                                            SONAR_SCANNER_HOME='/tmp/sonar'
                                            UV_TOOL_DIR='/tmp/uvtools'
                                            UV_PYTHON_CACHE_DIR='/tmp/uvpython'
                                            UV_CACHE_DIR='/tmp/uvcache'
                                        }
                                        steps{
                                            milestone 1
                                            cleanWs(
                                                patterns: [
                                                    [pattern: '**/__pycache__/', type: 'INCLUDE'],
                                                ]
                                            )
                                            script{
                                                def props = readTOML( file: 'pyproject.toml')['project']
                                                withSonarQubeEnv(installationName:'sonarcloud', credentialsId: config['jenkins']['sonarqube']['credentialsId']) {
                                                    withCredentials([string(credentialsId: params.SONARCLOUD_TOKEN, variable: 'token')]) {
                                                        sh(
                                                            label: 'Running Sonar Scanner',
                                                            script: 'uv run pysonar -t $token ' +
                                                                    "-Dsonar.projectVersion=${props.version} -Dsonar.buildString=\"${env.BUILD_TAG}\" " +
                                                                    (env.CHANGE_ID ? '-Dsonar.pullrequest.key=$CHANGE_ID -Dsonar.pullrequest.base=$CHANGE_TARGET' : '-Dsonar.branch.name=$BRANCH_NAME') +
                                                                    ' -Dsonar.cfamily.cache.enabled=false -Dsonar.cfamily.threads=$(grep -c ^processor /proc/cpuinfo) -Dsonar.cfamily.compile-commands=build/build_wrapper_output_directory/compile_commands.json -Dsonar.python.coverage.reportPaths=./reports/coverage/coverage-python.xml -Dsonar.cfamily.cobertura.reportPaths=reports/coverage/coverage_cpp.xml -Dsonar.python.ruff.reportPaths=./reports/ruffoutput.json -Dsonar.python.flake8.reportPaths=logs/flake8.log -Dsonar.python.pylint.reportPaths=reports/pylint.txt -Dsonar.python.xunit.reportPath=reports/pytest/junit-pytest.xml -Dsonar.cfamily.gcov.reportsPath=build/coverage'
                                                        )
                                                    }
                                                }
                                                timeout(time: 1, unit: 'HOURS') {
                                                    def sonarqube_result = waitForQualityGate(abortPipeline: false)
                                                    if (sonarqube_result.status != 'OK') {
                                                        unstable "SonarQube quality gate: ${sonarqube_result.status}"
                                                    }
                                                    if(env.BRANCH_IS_PRIMARY){
                                                        writeJSON(file: 'reports/sonar-report.json', json: get_sonarqube_unresolved_issues('.sonar/report-task.txt'))
                                                        recordIssues(tools: [sonarQube(pattern: 'reports/sonar-report.json')])
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        post{
                            cleanup{
                                sh 'git clean -dfx'
                            }
                        }
                    }
                    stage('Run Tox test') {
                        when {
                           equals expected: true, actual: params.TEST_RUN_TOX
                        }
                        parallel{
                            stage('Linux'){
                                environment{
                                    PIP_CACHE_DIR='/tmp/pipcache'
                                    UV_TOOL_DIR='/tmp/uvtools'
                                    UV_PYTHON_CACHE_DIR='/tmp/uvpython'
                                    UV_CACHE_DIR='/tmp/uvcache'
                                }
                                when{
                                    expression {return nodesByLabel('linux && docker').size() > 0}
                                }
                                steps{
                                    script{
                                        def envs = []
                                        node('docker && linux'){
                                            try{
                                                checkout scm
                                                docker.image('ghcr.io/astral-sh/uv:debian').inside("--label=purpose=ci --label \"absoluteUrl=${currentBuild.absoluteUrl}\" --label \"JOB_NAME=${env.JOB_NAME}\" --label \"BUILD_NUMBER=${currentBuild.number}\" --mount source=python-tmp-uiucpreson-ocr,target=/tmp"){
                                                    withEnv(["UV_CONFIG_FILE=${createUVConfig()}"]){
                                                        envs = sh(
                                                            label: 'Get tox environments',
                                                            script: 'uv run --only-group=tox --frozen --quiet tox list -d --no-desc',
                                                            returnStdout: true,
                                                        ).trim().split('\n')
                                                    }
                                                }
                                            } finally{
                                                sh "${tool(name: 'Default', type: 'git')} clean -dfx"
                                            }
                                        }
                                        parallel(
                                            envs.collectEntries{toxEnv ->
                                                def version = toxEnv.replaceAll(/py(\d)(\d+)/, '$1.$2')
                                                [
                                                    "Tox Environment: ${toxEnv}",
                                                    {
                                                        retry(conditions: [agent()], count: 2) {
                                                            node('docker && linux'){
                                                                checkout scm
                                                                def image
                                                                try{
                                                                    lock("${env.JOB_NAME} - ${env.NODE_NAME}"){
                                                                        image = docker.build(UUID.randomUUID().toString(), '-f ci/docker/linux/tox/Dockerfile --label=purpose=ci --build-arg CONAN_CENTER_PROXY_V2_URL --build-arg PIP_EXTRA_INDEX_URL --build-arg PIP_INDEX_URL --build-arg PIP_CACHE_DIR=/.cache/pip --build-arg UV_CACHE_DIR=/.cache/uv .')
                                                                    }
                                                                    try{
                                                                        image.inside("--label=purpose=ci --label \"absoluteUrl=${currentBuild.absoluteUrl}\" --label \"JOB_NAME=${env.JOB_NAME}\" --label \"BUILD_NUMBER=${currentBuild.number}\" --mount source=python-tmp-uiucpreson-ocr,target=/tmp"){
                                                                            unstash 'testdata'
                                                                            unstash 'tessdata'
                                                                            withEnv([
                                                                                "UV_CONFIG_FILE=${createUVConfig()}",
                                                                                "TESSDATA_PREFIX=${WORKSPACE}/tessdata",
                                                                                "SAMPLES_PATH=${WORKSPACE}/testdata",
                                                                            ]){
                                                                                retry(3){
                                                                                    sh( label: 'Running Tox',
                                                                                        script: "uv run --only-group=tox-uv --frozen --python ${version} --python-preference system tox run --recreate --runner uv-venv-lock-runner -e ${toxEnv} -vv"
                                                                                        )
                                                                                }
                                                                            }
                                                                        }
                                                                    }finally{
                                                                        sh "${tool(name: 'Default', type: 'git')} clean -dfx"
                                                                    }
                                                                } finally {
                                                                    if (image){
                                                                        sh "docker rmi --no-prune ${image.id}"
                                                                    }
                                                                }
                                                            }
                                                        }
                                                    }
                                                ]
                                            }
                                        )
                                    }
                                }
                            }
                            stage('Windows'){
                                 when{
                                     expression {return nodesByLabel('windows && docker && x86').size() > 0}
                                 }
                                 environment{
                                     PIP_CACHE_DIR='C:\\Users\\ContainerUser\\Documents\\cache\\pipcache'
                                     UV_TOOL_DIR='C:\\Users\\ContainerUser\\Documents\\cache\\uvtools'
                                     UV_PYTHON_CACHE_DIR='C:\\Users\\ContainerUser\\Documents\\cache\\uvpython'
                                     UV_CACHE_DIR='C:\\Users\\ContainerUser\\Documents\\cache\\uvcache'
                                 }
                                 steps{
                                     script{
                                         def envs = []
                                         node('docker && windows'){
                                             try{
                                                checkout scm
                                                docker.image(env.DEFAULT_PYTHON_DOCKER_IMAGE ? env.DEFAULT_PYTHON_DOCKER_IMAGE: 'python')
                                                    .inside(
                                                        "--label=purpose=ci --label \"absoluteUrl=${currentBuild.absoluteUrl}\" --label \"JOB_NAME=${env.JOB_NAME}\" --label \"BUILD_NUMBER=${currentBuild.number}\"  " +
                                                        "--mount source=uv_python_cache_dir,target=${env.UV_PYTHON_CACHE_DIR} " +
                                                        "--mount source=pipcache,target=${env.PIP_CACHE_DIR} " +
                                                        "--mount source=uv_cache_dir,target=${env.UV_CACHE_DIR}"
                                                        )
                                                {
                                                    withEnv(["UV_CONFIG_FILE=${createUVConfig()}"]){
                                                        bat(script: 'python -m venv venv && venv\\Scripts\\pip install --disable-pip-version-check uv')
                                                        envs = bat(
                                                            label: 'Get tox environments',
                                                            script: '@.\\venv\\Scripts\\uv run --quiet --only-group=tox --frozen tox list -d --no-desc',
                                                            returnStdout: true,
                                                        ).trim().split('\r\n')
                                                    }
                                                }
                                             } finally{
                                                 bat "${tool(name: 'Default', type: 'git')} clean -dfx"
                                             }
                                         }
                                         parallel(
                                             envs.collectEntries{toxEnv ->
                                                 def version = toxEnv.replaceAll(/py(\d)(\d+)/, '$1.$2')
                                                 [
                                                     "Tox Environment: ${toxEnv}",
                                                     {
                                                         node('docker && windows'){
                                                            def image
                                                            checkout scm
                                                            lock("${env.JOB_NAME} - ${env.NODE_NAME}"){
                                                                retry(2){
                                                                    timeout(time: 4, unit: 'HOURS') {
                                                                        image = docker.build(UUID.randomUUID().toString(), '-f scripts/resources/windows/Dockerfile --label=purpose=ci --build-arg PIP_EXTRA_INDEX_URL --build-arg PIP_INDEX_URL --build-arg CONAN_CENTER_PROXY_V2_URL --build-arg UV_INDEX_URL --build-arg UV_EXTRA_INDEX_URL .')
                                                                    }
                                                                }
                                                            }
                                                            try{
                                                                try{
                                                                    image.inside(
                                                                        "--label=purpose=ci --label \"absoluteUrl=${currentBuild.absoluteUrl}\" --label \"JOB_NAME=${env.JOB_NAME}\" --label \"BUILD_NUMBER=${currentBuild.number}\" " +
                                                                        "--mount source=uv_python_cache_dir,target=${env.UV_PYTHON_CACHE_DIR} " +
                                                                        "--mount source=pipcache,target=${env.PIP_CACHE_DIR} " +
                                                                        "--mount source=uv_cache_dir,target=${env.UV_CACHE_DIR}"
                                                                    ){
                                                                        retry(3){
                                                                            try{
                                                                                unstash 'testdata'
                                                                                unstash 'tessdata'
                                                                                withEnv([
                                                                                    "UV_CONFIG_FILE=${createWindowUVConfig()}",
                                                                                    "TESSDATA_PREFIX=${WORKSPACE}/tessdata",
                                                                                    "SAMPLES_PATH=${WORKSPACE}/testdata",
                                                                                ]){
                                                                                    bat(label: 'Installing required Python version if not already installed', script: "uv python find cpython-${version} --quiet 2>nul || uv python install cpython-${version}")
                                                                                    bat(label: 'Running Tox',
                                                                                         script: "uv run --only-group=tox-uv --frozen -p ${version} tox run --recreate --runner uv-venv-lock-runner -e ${toxEnv} -vv"
                                                                                    )
                                                                                }
                                                                            } finally{
                                                                                cleanWs(
                                                                                    patterns: [
                                                                                        [pattern: 'venv/', type: 'INCLUDE'],
                                                                                        [pattern: '.tox', type: 'INCLUDE'],
                                                                                        [pattern: '**/__pycache__/', type: 'INCLUDE'],
                                                                                    ]
                                                                                )
                                                                            }
                                                                        }
                                                                    }
                                                                } finally {
                                                                    if(image){
                                                                        bat "docker rmi --no-prune ${image.id}"
                                                                    }
                                                                }
                                                            } finally {
                                                                bat "${tool(name: 'Default', type: 'git')} clean -dfx"
                                                            }
                                                         }
                                                     }
                                                 ]
                                             }
                                         )
                                     }
                                 }
                            }
                        }
                    }
                }
            }
            stage('Python Packaging'){
                when{
                    equals expected: true, actual: params.BUILD_PACKAGES
                }
                failFast true
                parallel{
                    stage('Platform Wheels: Mac'){
                        when {
                            anyOf {
                                equals expected: true, actual: params.INCLUDE_MACOS_X86_64
                                equals expected: true, actual: params.INCLUDE_MACOS_ARM
                            }
                        }
                        steps{
                            mac_wheels(
                                pythonVersions: config['supporting']['pythonVersions']['macos'],
                                testPackages: params.TEST_PACKAGES,
                                jobParams: params,
                                wheelStashes: wheelStashes
                            )
                        }
                    }
                    stage('Platform Wheels: Linux'){
                        when {
                            anyOf {
                                equals expected: true, actual: params.INCLUDE_LINUX_X86_64
                                equals expected: true, actual: params.INCLUDE_LINUX_ARM
                            }
                        }
                        steps{
                            linux_wheels(
                                pythonVersions: config['supporting']['pythonVersions']['linux'],
                                testPackages: params.TEST_PACKAGES,
                                jobParams: params,
                                wheelStashes: wheelStashes
                            )
                        }
                    }
                    stage('Platform Wheels: Windows'){
                        when {
                            equals expected: true, actual: params.INCLUDE_WINDOWS_X86_64
                        }
                        steps{
                            windows_wheels(
                                pythonVersions: config['supporting']['pythonVersions']['windows'],
                                testPackages: params.TEST_PACKAGES,
                                jobParams: params,
                                wheelStashes: wheelStashes
                            )
                        }
                    }
                    stage('Source Distribution'){
                        stages{
                            stage('Build sdist'){
                                agent {
                                    docker {
                                        image 'ghcr.io/astral-sh/uv:debian'
                                        label 'docker && linux'
                                        args "--label=purpose=ci --label \"absoluteUrl=${currentBuild.absoluteUrl}\" --label \"JOB_NAME=${env.JOB_NAME}\" --label \"BUILD_NUMBER=${currentBuild.number}\" --mount source=python-tmp-uiucpreson-ocr,target=/tmp"
                                    }
                                }
                               options {
                                   retry(3)
                               }
                                environment{
                                    PIP_CACHE_DIR='/tmp/pipcache'
                                    UV_CACHE_DIR='/tmp/uvcache'
                                }
                                steps{
                                    script{
                                        try{
                                            sh(label: 'Building sdist',
                                               script: 'uv build --sdist'
                                            )
                                            archiveArtifacts artifacts: 'dist/*.tar.gz,dist/*.zip'
                                            stash includes: 'dist/*.tar.gz,dist/*.zip', name: 'python sdist'
                                            wheelStashes << 'python sdist'
                                        } finally{
                                            cleanWs(
                                                patterns: [
                                                        [pattern: 'dist/', type: 'INCLUDE'],
                                                        [pattern: 'venv/', type: 'INCLUDE'],
                                                    ],
                                                notFailBuild: true,
                                                deleteDirs: true
                                            )
                                        }
                                    }
                                }
                            }
                            stage('Test sdist'){
                                when{
                                   equals expected: true, actual: params.TEST_PACKAGES
                                }
                                steps{
                                    testSdist(
                                        jobParams: params,
                                        supported_mac_versions: config['supporting']['pythonVersions']['macos'],
                                        supported_linux_versions: config['supporting']['pythonVersions']['linux'],
                                        supported_windows_versions:config['supporting']['pythonVersions']['windows']
                                    )
                                }
                            }
                        }
                    }
                }
            }
            stage('Deploy'){
                parallel{
                    stage('Deploy to pypi') {
                        environment{
                            PIP_CACHE_DIR='/tmp/pipcache'
                            UV_TOOL_DIR='/tmp/uvtools'
                            UV_PYTHON_CACHE_DIR='/tmp/uvpython'
                            UV_CACHE_DIR='/tmp/uvcache'
                        }
                        agent {
                            docker{
                                image 'ghcr.io/astral-sh/uv:debian'
                                label 'docker && linux'
                                args "--label=purpose=ci --label \"absoluteUrl=${currentBuild.absoluteUrl}\" --label \"JOB_NAME=${env.JOB_NAME}\" --label \"BUILD_NUMBER=${currentBuild.number}\" --mount source=python-tmp-uiucpreson-ocr,target=/tmp"
                            }
                        }
                        when{
                            allOf{
                                equals expected: true, actual: params.BUILD_PACKAGES
                                equals expected: true, actual: params.DEPLOY_PYPI
                            }
                            beforeAgent true
                            beforeInput true
                        }
                        options{
                            retry(3)
                        }
                        input {
                            message 'Upload to pypi server?'
                            parameters {
                                choice(
                                    choices: getPypiConfig(),
                                    description: 'Url to the pypi index to upload python packages.',
                                    name: 'SERVER_URL'
                                )
                            }
                        }
                        steps{
                            unstash 'python sdist'
                            script{
                                wheelStashes.each{
                                    unstash it
                                }
                            }
                             withEnv(["TWINE_REPOSITORY_URL=${SERVER_URL}"]){
                                withCredentials(
                                    [
                                        usernamePassword(
                                            credentialsId: 'jenkins-nexus',
                                            passwordVariable: 'TWINE_PASSWORD',
                                            usernameVariable: 'TWINE_USERNAME'
                                        )
                                    ]){
                                        sh(
                                            label: 'Uploading to pypi',
                                            script: 'uv run --only-group publish twine upload --disable-progress-bar --non-interactive dist/*'
                                        )
                                }
                            }
                        }
                        post{
                            cleanup{
                                cleanWs(
                                    deleteDirs: true,
                                    patterns: [
                                            [pattern: 'dist/', type: 'INCLUDE']
                                        ]
                                )
                            }
                        }
                    }
                     stage('Deploy Online Documentation') {
                        when{
                            equals expected: true, actual: params.DEPLOY_DOCS
                            beforeAgent true
                            beforeInput true
                        }
                        agent {
                            dockerfile {
                                filename 'ci/docker/linux/jenkins/Dockerfile'
                                label 'linux && docker'
                                additionalBuildArgs '--label=purpose=ci --build-arg PIP_EXTRA_INDEX_URL --build-arg PIP_INDEX_URL --build-arg PIP_CACHE_DIR=/.cache/pip --build-arg UV_CACHE_DIR=/.cache/uv --build-arg CONAN_CENTER_PROXY_V2_URL'
                            }
                        }
                        options{
                            timeout(time: 1, unit: 'DAYS')
                        }
                        input {
                            message 'Update project documentation?'
                        }
                        steps{
                            unstash 'DOCS_ARCHIVE'
                            withCredentials([usernamePassword(credentialsId: 'dccdocs-server', passwordVariable: 'docsPassword', usernameVariable: 'docsUsername')]) {
                                sh 'python utils/upload_docs.py --username=$docsUsername --password=$docsPassword --subroute=ocr build/docs/html apache-ns.library.illinois.edu'
                            }
                        }
                        post{
                            cleanup{
                                cleanWs(
                                    deleteDirs: true,
                                    patterns: [
                                        [pattern: 'build/', type: 'INCLUDE'],
                                        [pattern: 'dist/', type: 'INCLUDE'],
                                    ]
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}