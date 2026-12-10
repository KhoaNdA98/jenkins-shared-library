#!/usr/bin/env groovy
/**
 * Main pipeline function for building and deploying applications
 * 
 * @param config Map containing pipeline configuration:
 *   - environment: 'dev' | 'staging' | 'prod' (required)
 *   - appName: Application name (required)
 *   - repo: Git repository URL (required)
 *   - branch: Git branch name (default: 'main')
 *   - dockerfile: Path to Dockerfile (default: './Dockerfile')
 *   - buildContext: Docker build context (default: '.')
 *   - deployment: Kubernetes deployment name (optional)
 *   - namespace: Kubernetes namespace (optional, defaults to environment)
 *   - registry: Docker registry URL (optional)
 *   - credentialsId: Jenkins credentials ID for Git (default: 'git-credentials')
 *   - dockerCredentialsId: Jenkins credentials ID for Docker (optional)
 *   - kubeContext: Kubernetes context name (optional)
 *   - envFile: Create .env file (boolean, default: false)
 *   - envContent: Content for .env file (string, optional)
 *   - preDeployScript: Script to run before deployment (string, optional)
 *   - postDeployScript: Script to run after deployment (string, optional)
 *   - skipDeploy: Skip deployment stage (boolean, default: false)
 *   - buildArgs: Docker build arguments (Map, optional)
 *   - skipTests: Skip test stage (boolean, default: true)
 */
def call(Map config) {
    // Load configuration
    def envConfig = new org.pipeline.utils.EnvironmentConfig().getConfig(config.environment)
    def pipelineConfig = buildPipelineConfig(config, envConfig)
    
    pipeline {
        agent any
        
        stages {
            stage('Validation') {
                steps {
                    script {
                        validateConfig(config)
                        
                        // Set environment variables dynamically
                        env.VERSION = pipelineConfig.version
                        env.IMAGE_NAME = pipelineConfig.imageName
                        env.FULL_IMAGE_NAME = pipelineConfig.fullImageName
                        env.APP_NAME = config.appName
                        env.ENVIRONMENT = config.environment
                        
                        echo "==================================="
                        echo "Pipeline Configuration:"
                        echo "App: ${config.appName}"
                        echo "Environment: ${config.environment}"
                        echo "Version: ${pipelineConfig.version}"
                        echo "Image: ${pipelineConfig.fullImageName}"
                        echo "==================================="
                    }
                }
            }
            
            stage('Confirmation') {
                when {
                    expression { return envConfig.requiresConfirmation && config.skipConfirmation != true }
                }
                steps {
                    script {
                        timeout(time: 10, unit: 'MINUTES') {
                            input message: "Deploy to ${config.environment.toUpperCase()}?",
                                  ok: "YES - Deploy to ${config.environment.toUpperCase()}"
                        }
                    }
                }
            }
            
            stage('Checkout') {
                steps {
                    script {
                        if (config.cleanWorkspace == true) {
                            cleanWs()
                        }
                        checkoutCode(config)
                    }
                }
            }

            // Optional, opt-in stage — chỉ chạy khi job truyền config.buildAgentBinaries
            // = true. Mọi job KHÔNG set flag này (mặc định) đi qua stage này y hệt bản
            // cũ, hoàn toàn không đổi hành vi — thêm an toàn cho các job khác đang dùng
            // chung thư viện. Đóng gói mcp-server/ (Node.js) thành binary Windows/Linux
            // không liên quan gì Docker/K8s ở dưới, nên build trong 1 container node:22
            // tạm thời (agent Jenkins không có sẵn Node.js) — lỗi ở stage này KHÔNG được
            // làm fail cả pipeline (đánh dấu UNSTABLE, để 'Build Image'/'Deploy' vẫn chạy
            // tiếp — deploy gateway là quan trọng nhất, build binary là phụ).
            //
            // VỊ TRÍ STAGE (đã sửa — trước đây đứng SAU CÙNG, sau cả 'Deploy'): bug thật
            // user report ("Downloads not available yet" dù Windows đã build xong) —
            // root cause là 2 lỗi cộng dồn: (1) stage này trước đây chỉ archiveArtifacts
            // lên Jenkins, KHÔNG hề copy vào backend/public/download/ để Dockerfile's
            // `COPY backend ./backend` đóng gói theo, và (2) dù có copy thì cũng đã TRỄ —
            // 'Build Image' chạy TRƯỚC stage này nên image build ra không thể chứa file
            // chưa tồn tại. Dời hẳn lên đây (ngay sau Checkout, TRƯỚC 'Build Image') +
            // thêm bước copy thẳng vào $WORKSPACE/backend/public/download/ bên dưới —
            // giờ file có mặt trong workspace TRƯỚC khi Docker build đọc, tự động lọt vào
            // image qua COPY backend ./backend sẵn có, không cần sửa gì Dockerfile.
            //
            // --volumes-from "$HOSTNAME" (KHÔNG dùng -v "$WORKSPACE":/workspace) —
            // đã tự verify lỗi thật trên build live: Jenkins agent ở đây chạy bằng
            // Docker-outside-of-Docker (chỉ mount docker.sock, không phải Docker
            // lồng Docker), nên `docker run` ở đây thực chất nhờ DAEMON CỦA HOST tạo
            // container SIBLING — path kiểu "$WORKSPACE" (VD
            // /var/jenkins_home/workspace/...) chỉ tồn tại BÊN TRONG container
            // Jenkins, KHÔNG map được sang path thật trên host (-v báo lỗi
            // "read-only file system" vì host không hề có thư mục đó). Container
            // Jenkins tự có hostname = chính container ID của nó (Docker mặc định) —
            // --volumes-from "$HOSTNAME" mượn lại NGUYÊN mount hiện có của chính nó
            // (đã tự verify bằng tay: `docker run --volumes-from <jenkins-id> node:22
            // node --version` chạy được, thấy đúng file) — né hẳn việc phải biết path
            // thật trên host.
            stage('Build Agent Binaries') {
                when {
                    expression { return config.buildAgentBinaries == true }
                }
                steps {
                    script {
                        try {
                            // Backend (Node, đóng gói qua pkg) build cho Windows/Linux — CHỦ Ý
                            // KHÔNG còn macOS nữa (xem quyết định dưới). Rồi tới neutralino-shell/
                            // — launcher native (cửa sổ + tray) mỏng, `neu build` KHÔNG compile gì
                            // (tự tải binary framework build sẵn), build được luôn trong image
                            // node:22-slim, không cần thêm lib GTK/WebKit ở bước ĐÓNG GÓI này (chỉ
                            // cần lúc CHẠY thật trên máy có desktop). `neu build --embed-resources`
                            // nhúng THẲNG backend vào launcher, ra ĐÚNG 1 file thật thi hành cho
                            // mỗi platform — launcher tự giải nén backend ra os.getPath('data')
                            // lúc khởi động lần đầu rồi spawn từ đó (xem
                            // neutralino-shell/resources/js/main.js's extractBackend()). Vì
                            // `neu build` không có flag chọn platform (luôn build đủ 7 kiến trúc
                            // dùng CHUNG 1 bộ resources/ mỗi lần gọi), phải chạy riêng cho từng
                            // platform, mỗi lần đổi backend nào nằm trong
                            // resources/backend/agent-backend(.exe) trước khi build, rồi chỉ lấy
                            // đúng 1 launcher cần.
                            //
                            // CẬP NHẬT: macOS quay lại có bản build thật (ClickAI đã đầu tư Apple
                            // Developer Program — xem apple-developer-setup.md bên repo
                            // clickai-mcp-filesystem) — nhưng KHÔNG build ở stage này. Container
                            // node:22-slim (Linux, Docker-outside-of-Docker) không thể tự build
                            // .dmg được — cần `hdiutil` (chỉ có trên macOS thật). File .dmg
                            // (đã ký+notarize+staple) được build ở nơi khác: GitHub Actions job
                            // "macos-dmg" (repo clickai-mcp-filesystem, chạy trên runner
                            // macos-latest — máy Apple thật, chỉ trigger khi push tag vX.Y.Z),
                            // đính vào GitHub Release. Khối try/catch RIÊNG ngay dưới đây
                            // (fetchMacosDmgFromGithubRelease) chỉ đi LẤY file đã làm sẵn đó về,
                            // không tự build lại — xem resources/scripts/fetch-macos-dmg.mjs.
                            //
                            // Tên file output pkg đổi khi bớt xuống còn 2 target (linux/win): pkg
                            // chỉ thêm hậu tố kiến trúc (-x64) khi CÓ NHIỀU HƠN 1 biến thể cho
                            // cùng 1 OS cần phân biệt — giờ mỗi OS chỉrun đúng 1 biến thể nên pkg
                            // tự bỏ hậu tố (clickai-mcp-win.exe, clickai-mcp-linux — đã tự verify
                            // build thật để xác nhận tên chính xác, không đoán suông).
                            //
                            // Copy CẢ VÀO ../backend/public/download/ (mới, cùng tên file mà
                            // backend/src/routes/mcp.js's GET /api/mcp/download/:platform matcher
                            // đang dò — xem ghi chú ở đó) — để Docker COPY backend ./backend ở
                            // stage 'Build Image' ngay sau đây đóng gói theo, khác hẳn
                            // release-bundles/ (chỉ để archiveArtifacts, tải thủ công qua Jenkins
                            // UI, không liên quan gì tới app thật đang chạy).
                            sh '''
                                docker run --rm \
                                    --volumes-from "$HOSTNAME" \
                                    -w "$WORKSPACE" \
                                    node:22-slim \
                                    sh -c "
                                        npm ci &&
                                        npm run build:binaries &&
                                        cd neutralino-shell &&
                                        npm ci &&
                                        npx neu update &&
                                        mkdir -p ../release-bundles ../backend/public/download resources/backend &&
                                        cp ../dist/clickai-mcp-win*.exe resources/backend/agent-backend.exe &&
                                        npx neu build --release --embed-resources &&
                                        cp dist/ClickAI-Filesystem-Agent/ClickAI-Filesystem-Agent-win_x64.exe ../release-bundles/ClickAI-Filesystem-Agent-windows-x64.exe &&
                                        cp dist/ClickAI-Filesystem-Agent/ClickAI-Filesystem-Agent-win_x64.exe ../backend/public/download/ClickAI-Filesystem-Agent-windows-x64.exe &&
                                        rm -rf dist resources/backend/agent-backend.exe &&
                                        cp ../dist/clickai-mcp-linux* resources/backend/agent-backend &&
                                        chmod +x resources/backend/agent-backend &&
                                        npx neu build --release --embed-resources &&
                                        cp dist/ClickAI-Filesystem-Agent/ClickAI-Filesystem-Agent-linux_x64 ../release-bundles/ClickAI-Filesystem-Agent-linux-x64 &&
                                        chmod +x ../release-bundles/ClickAI-Filesystem-Agent-linux-x64 &&
                                        cp dist/ClickAI-Filesystem-Agent/ClickAI-Filesystem-Agent-linux_x64 ../backend/public/download/ClickAI-Filesystem-Agent-linux-x64 &&
                                        chmod +x ../backend/public/download/ClickAI-Filesystem-Agent-linux-x64 &&
                                        rm -rf dist resources/backend/agent-backend
                                    "
                            '''
                            archiveArtifacts artifacts: 'release-bundles/*', fingerprint: true, allowEmptyArchive: true
                            echo "✅ Built self-contained launcher binaries cho Windows + Linux — đã copy vào backend/public/download/ (Docker build ngay sau sẽ đóng gói theo) và archive lên Jenkins (macOS dùng npx, xem ghi chú)."
                        } catch (Exception e) {
                            echo "⚠️ Agent binaries build failed (không chặn 'Build Image'/'Deploy' chạy tiếp — thiếu binary chỉ khiến GET /api/mcp/download trả 503/404 như cũ, không ảnh hưởng gateway): ${e.message}"
                            currentBuild.result = 'UNSTABLE'
                        }

                        // Lấy file .dmg macOS (đã ký+notarize+staple sẵn) từ GitHub Release mới
                        // nhất — xem ghi chú "CẬP NHẬT" ở khối build Win/Linux phía trên để biết
                        // vì sao KHÔNG tự build .dmg ngay tại đây được. Tách hẳn try/catch riêng
                        // với khối Win/Linux ở trên: 2 việc độc lập nhau, macOS chưa có Release
                        // nào (VD lần đầu bật tính năng này, hoặc job macos-dmg đang chạy dở) thì
                        // KHÔNG được kéo theo làm hỏng luôn cả Windows/Linux đã build thành công.
                        try {
                            def githubRepo = config.repo
                                .replaceAll(/^https?:\/\/github\.com\//, '')
                                .replaceAll(/\.git$/, '')
                            def credId = config.credentialsId ?: 'git-credentials'

                            writeFile file: "${env.WORKSPACE}/fetch-macos-dmg.mjs", text: libraryResource('scripts/fetch-macos-dmg.mjs')

                            withCredentials([string(credentialsId: credId, variable: 'GIT_TOKEN')]) {
                                sh """
                                    docker run --rm \\
                                        --volumes-from "\$HOSTNAME" \\
                                        -w "\$WORKSPACE" \\
                                        -e GIT_TOKEN \\
                                        -e GITHUB_REPO="${githubRepo}" \\
                                        -e OUT_DIR="\$WORKSPACE/backend/public/download" \\
                                        node:22-slim \\
                                        node fetch-macos-dmg.mjs
                                """
                            }
                            echo "✅ Đã lấy .dmg macOS mới nhất từ GitHub Release, copy vào backend/public/download/ (Docker build ngay sau sẽ đóng gói theo)."
                        } catch (Exception e) {
                            echo "⚠️ Không lấy được .dmg macOS từ GitHub Release (không chặn 'Build Image'/'Deploy' chạy tiếp — thiếu file chỉ khiến GET /api/mcp/download/mac trả 404 như trước, Windows/Linux vẫn phục vụ bình thường): ${e.message}"
                            currentBuild.result = 'UNSTABLE'
                        } finally {
                            sh "rm -f '${env.WORKSPACE}/fetch-macos-dmg.mjs'"
                        }
                    }
                }
            }

            stage('Prepare Environment') {
                when {
                    expression { return config.envFile == true }
                }
                steps {
                    script {
                        if (config.envContent) {
                            def envPath = config.envFilePath ?: './.env'
                            writeFile file: envPath, text: config.envContent
                            echo "Environment file created at: ${envPath}"
                        }
                    }
                }
            }
            
            stage('Build Image') {
                steps {
                    script {
                        dockerBuild(config, pipelineConfig, envConfig)
                    }
                }
            }
            
            stage('Push Image') {
                steps {
                    script {
                        dockerPushImage(config, pipelineConfig, envConfig)
                    }
                }
            }
            
            stage('Deploy') {
                when {
                    expression { return config.skipDeploy != true }
                }
                steps {
                    script {
                        deployApplication(config, pipelineConfig, envConfig)
                    }
                }
            }
            
            stage('Post Deploy Verification') {
                when {
                    expression { return config.skipDeploy != true && config.healthCheckUrl }
                }
                steps {
                    script {
                        healthCheck(config)
                    }
                }
            }
        }

        post {
            success {
                script {
                    echo "✅ ${config.appName} build and deployment completed successfully!"
                    echo "Version: ${pipelineConfig.version}"
                    echo "Environment: ${config.environment}"
                    
                    if (config.notificationWebhook) {
                        sendNotification(config, 'success', pipelineConfig)
                    }
                }
            }
            failure {
                script {
                    echo "❌ ${config.appName} build or deployment failed!"
                    
                    if (config.notificationWebhook) {
                        sendNotification(config, 'failure', pipelineConfig)
                    }
                }
            }
            always {
                script {
                    cleanup(config, pipelineConfig, envConfig)
                }
            }
        }
    }
}

def buildPipelineConfig(Map config, def envConfig) {
    def version = config.version ?: "v1.0.${env.BUILD_NUMBER}"
    def imageNameBase = config.imageName ?: config.appName
    
    // Build image name based on environment config
    def imageName = envConfig.imageNameTemplate ? 
        envConfig.imageNameTemplate.replace('{{appName}}', imageNameBase).replace('{{environment}}', config.environment) :
        "${imageNameBase}-${config.environment}"
    
    def registry = config.registry ?: envConfig.registry
    def fullImageName = "${registry}/${imageName}:${version}"
    def deploymentType = config.deploymentType ?: 'kubernetes'
    def useDirectPush = (config.directPush != false) && !(deploymentType in ['docker', 'docker-compose']) && (config.skipPush != true)
    
    return [
        version: version,
        imageName: imageName,
        fullImageName: fullImageName,
        registry: registry,
        useDirectPush: useDirectPush
    ]
}

def validateConfig(Map config) {
    // Validate required fields
    def required = ['environment', 'appName', 'repo']
    required.each { field ->
        if (!config[field]) {
            error "Missing required configuration: ${field}"
        }
    }
    
    // Validate environment
    def validEnvironments = ['dev', 'staging', 'prod']
    if (!(config.environment in validEnvironments)) {
        error "Invalid environment: ${config.environment}. Must be one of: ${validEnvironments.join(', ')}"
    }
    
    // Validate registry is provided (either in config or as parameter)
    def envConfig = new org.pipeline.utils.EnvironmentConfig().getConfig(config.environment)
    def registry = config.registry ?: envConfig.registry
    if (!registry) {
        error """
Missing required configuration: 'registry'

You must specify a Docker registry in your pipeline configuration:
  registry: 'your-registry.example.com'  // Or 'localhost:5000' for local dev

Examples:
  - Local registry: 'localhost:5000'
  - Docker Hub: 'your-dockerhub-username'
  - AWS ECR: '123456789.dkr.ecr.us-east-1.amazonaws.com'
  - GCR: 'gcr.io/your-project-id'
  - Custom: 'registry.example.com/project'
        """
    }
    
    // Validate kubeconfigPath for deployment
    if (config.skipDeploy != true) {
        def kubeconfigPath = config.kubeconfigPath ?: envConfig.kubeconfigPath
        if (!kubeconfigPath) {
            error """
Missing required configuration: 'kubeconfigPath'

You must specify the path to your Kubernetes config file:
  kubeconfigPath: '/path/to/your/kubeconfig'

Common examples:
  - Jenkins container: '/var/jenkins_home/.kube/config'
  - Local: '\$HOME/.kube/config' or '/root/.kube/config'
  - Custom path: '/path/to/custom-kubeconfig.yaml'

Tip: Mount your kubeconfig file into Jenkins container.
            """
        }
    }
}
